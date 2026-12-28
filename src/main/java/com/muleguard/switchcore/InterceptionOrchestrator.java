package com.muleguard.switchcore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muleguard.bank.SingleBankBaselineScorer;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.switchcore.DecisionPolicyService.PolicyDecision;
import com.muleguard.switchcore.LiveGraphWebSocketPublisher.AlertMessage;
import com.muleguard.switchcore.LiveGraphWebSocketPublisher.MetricsSnapshot;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Central real-time interception orchestrator running Federated and Single-Bank
 * pipelines in parallel, applying {@link DecisionPolicyService}, enforcing bounded
 * {@code eventId} idempotency, persisting ONLY {@code WATCH}/{@code FREEZE} audit
 * cases with DB-failure resilience, and publishing to WebSocket.
 */
@Service
public class InterceptionOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(InterceptionOrchestrator.class);

    public record InterceptionOutcome(
            String caseId,
            PolicyDecision policyDecision,
            RiskScoreResult singleBankResult,
            long latencyMicros,
            boolean idempotentReplay) {
    }

    private record CachedOutcome(InterceptionOutcome outcome, long cachedAtMs) {
    }

    private static final int LATENCY_RING_SIZE = 1024;

    private final TemporalGraphExtractor federatedExtractor;
    private final MuleRiskScorer riskScorer;
    private final SingleBankBaselineScorer singleBankScorer;
    private final DecisionPolicyService policyService;
    private final FrozenCaseRepository caseRepository;
    private final LiveGraphWebSocketPublisher wsPublisher;
    private final ObjectMapper objectMapper;
    private final long idempotencyTtlMs;
    private final Map<String, CachedOutcome> idempotencyCache;

    private final AtomicLong totalScored = new AtomicLong(0L);
    private final AtomicLong totalWatch = new AtomicLong(0L);
    private final AtomicLong totalFreeze = new AtomicLong(0L);
    private final AtomicLong persistenceFailures = new AtomicLong(0L);
    private final AtomicLong caseSeq = new AtomicLong(0L);
    private final AtomicReference<BigDecimal> amountInterceptedInr =
            new AtomicReference<>(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
    private final AtomicReference<BigDecimal> amountLostSingleBankInr =
            new AtomicReference<>(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));

    private final long[] latencyRingNs = new long[LATENCY_RING_SIZE];
    private int latencyWritePos = 0;
    private int latencyCount = 0;
    private final Object latencyLock = new Object();

    private final AtomicLong tpsWindowStartMs = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong tpsWindowCount = new AtomicLong(0L);
    private volatile double lastComputedTps = 0.0;

    @Autowired
    public InterceptionOrchestrator(
            MuleGuardProperties properties,
            MuleRiskScorer riskScorer,
            SingleBankBaselineScorer singleBankScorer,
            DecisionPolicyService policyService,
            FrozenCaseRepository caseRepository,
            LiveGraphWebSocketPublisher wsPublisher) {
        this.federatedExtractor = new TemporalGraphExtractor(
                properties.getGraph().getWindowSeconds(),
                properties.getGraph().getMaxCycleDepth(),
                properties.getGraph().getDefaultMedianInr());
        this.riskScorer = riskScorer;
        this.singleBankScorer = singleBankScorer;
        this.policyService = policyService;
        this.caseRepository = caseRepository;
        this.wsPublisher = wsPublisher;
        this.objectMapper = new ObjectMapper();

        int cacheSize = Math.max(100, properties.getSwitchcore().getIdempotencyCacheSize());
        this.idempotencyTtlMs = Math.max(1L, properties.getSwitchcore().getIdempotencyTtlSeconds()) * 1000L;
        this.idempotencyCache = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedOutcome> eldest) {
                return size() > cacheSize;
            }
        });
    }

    @PostConstruct
    void initMetricsSupplier() {
        if (wsPublisher != null) {
            wsPublisher.setMetricsSupplier(this::snapshotMetrics);
        }
    }

    public InterceptionOutcome processEvent(TokenizedTransferEvent event) {
        long nowMs = System.currentTimeMillis();
        if (event.eventId() != null && !event.eventId().isBlank()) {
            CachedOutcome cached = idempotencyCache.get(event.eventId());
            if (cached != null && (nowMs - cached.cachedAtMs()) <= idempotencyTtlMs) {
                InterceptionOutcome prev = cached.outcome();
                return new InterceptionOutcome(
                        prev.caseId(),
                        prev.policyDecision(),
                        prev.singleBankResult(),
                        prev.latencyMicros(),
                        true);
            }
        }

        long t0 = System.nanoTime();

        CompletableFuture<RiskScoreResult> singleBankFuture =
                CompletableFuture.supplyAsync(() -> singleBankScorer.scoreLocalView(event));

        FeatureVector fv = federatedExtractor.extractAndInsert(new TransferEdge(
                event.fromToken(),
                event.toToken(),
                event.fromBank(),
                event.toBank(),
                event.amountInr(),
                event.epochSec()));
        RiskScoreResult fedResult = riskScorer.score(fv);
        PolicyDecision policyDecision = policyService.evaluate(event, fv, fedResult);

        RiskScoreResult singleBankResult = singleBankFuture.join();

        long elapsedNs = System.nanoTime() - t0;
        recordLatency(elapsedNs);
        totalScored.incrementAndGet();
        updateTps();

        String caseId = null;
        if (policyDecision.decision() == RiskDecision.WATCH || policyDecision.decision() == RiskDecision.FREEZE) {
            caseId = "CASE-" + caseSeq.incrementAndGet();
            BigDecimal exactAmount = BigDecimal.valueOf(event.amountInr()).setScale(2, RoundingMode.HALF_UP);
            if (policyDecision.decision() == RiskDecision.WATCH) {
                totalWatch.incrementAndGet();
            } else {
                totalFreeze.incrementAndGet();
                amountInterceptedInr.accumulateAndGet(exactAmount, (a, b) -> a.add(b).setScale(2, RoundingMode.HALF_UP));
                if (singleBankResult.decision() != RiskDecision.FREEZE) {
                    amountLostSingleBankInr.accumulateAndGet(exactAmount, (a, b) -> a.add(b).setScale(2, RoundingMode.HALF_UP));
                }
            }

            boolean isSeedLeg = fv.get(FeatureVector.IDX_PASS_THROUGH_SEC) < 0.0f
                    && event.amountInr() >= 100_000.0;
            double transferAmt = exactAmount.doubleValue();
            double interceptedAmt = policyDecision.decision() == RiskDecision.FREEZE ? transferAmt : 0.0;
            if (caseRepository != null) {
                try {
                    caseRepository.save(new FrozenCaseEntity(
                            caseId,
                            event.eventId(),
                            event.fromToken(),
                            event.fromBank(),
                            event.toBank(),
                            event.rail(),
                            isSeedLeg,
                            policyDecision.score(),
                            policyDecision.decision().name(),
                            toJsonQuietly(policyDecision.reasonCodes()),
                            toJsonQuietly(policyDecision.topContributors()),
                            transferAmt,
                            interceptedAmt,
                            Instant.now()));
                } catch (RuntimeException ex) {
                    persistenceFailures.incrementAndGet();
                    log.warn("Case persistence fallback triggered for caseId={}, eventId={}, errorType={}",
                            caseId, event.eventId(), ex.getClass().getSimpleName());
                }
            }

            if (wsPublisher != null) {
                wsPublisher.publishAlert(new AlertMessage(
                        caseId,
                        event.eventId(),
                        event.fromToken(),
                        event.toToken(),
                        event.fromBank(),
                        event.toBank(),
                        event.amountInr(),
                        event.rail(),
                        policyDecision.decision(),
                        policyDecision.tier(),
                        policyDecision.score(),
                        policyDecision.reasonCodes(),
                        policyDecision.topContributors(),
                        policyDecision.overridden(),
                        isSeedLeg,
                        event.epochSec()));
            }
        } else if (wsPublisher != null) {
            wsPublisher.publishNormalTransferSampled(event);
        }

        InterceptionOutcome outcome = new InterceptionOutcome(
                caseId, policyDecision, singleBankResult, elapsedNs / 1_000L, false);
        if (event.eventId() != null && !event.eventId().isBlank()) {
            idempotencyCache.put(event.eventId(), new CachedOutcome(outcome, nowMs));
        }
        return outcome;
    }

    public MetricsSnapshot snapshotMetrics() {
        return new MetricsSnapshot(
                totalScored.get(),
                totalWatch.get(),
                totalFreeze.get(),
                amountInterceptedInr.get().doubleValue(),
                amountLostSingleBankInr.get().doubleValue(),
                lastComputedTps,
                computeP99LatencyMs(),
                federatedExtractor.getActiveEdgeCount(),
                System.currentTimeMillis());
    }

    public long getPersistenceFailures() {
        return persistenceFailures.get();
    }

    public TemporalGraphExtractor getFederatedExtractor() {
        return federatedExtractor;
    }

    private void recordLatency(long elapsedNs) {
        synchronized (latencyLock) {
            latencyRingNs[latencyWritePos] = elapsedNs;
            latencyWritePos = (latencyWritePos + 1) % LATENCY_RING_SIZE;
            if (latencyCount < LATENCY_RING_SIZE) {
                latencyCount++;
            }
        }
    }

    private double computeP99LatencyMs() {
        long[] copy;
        synchronized (latencyLock) {
            if (latencyCount == 0) {
                return 0.0;
            }
            copy = Arrays.copyOf(latencyRingNs, latencyCount);
        }
        Arrays.sort(copy);
        int idx = Math.min(copy.length - 1, (int) (copy.length * 0.99));
        return copy[idx] / 1_000_000.0;
    }

    private void updateTps() {
        long count = tpsWindowCount.incrementAndGet();
        long now = System.currentTimeMillis();
        long start = tpsWindowStartMs.get();
        long elapsed = now - start;
        if (elapsed >= 1000L && tpsWindowStartMs.compareAndSet(start, now)) {
            tpsWindowCount.set(0L);
            lastComputedTps = (count * 1000.0) / elapsed;
        }
    }

    private String toJsonQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
