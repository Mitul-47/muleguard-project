package com.muleguard.switchcore;

import com.muleguard.config.MuleGuardProperties;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.RiskDecision;
import com.muleguard.privacy.TokenizedTransferEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Decouples backend TPS from browser FPS via STOMP WebSocket topics:
 * <ul>
 *   <li>{@code /topic/alerts} — 100% of {@code WATCH} and {@code FREEZE} alerts immediately.</li>
 *   <li>{@code /topic/transfers} — normal background transfers throttled to {@code max-normal-edges-per-sec}.</li>
 *   <li>{@code /topic/metrics} — rolled-up scoreboard metrics every {@code metrics-interval-ms}.</li>
 * </ul>
 */
@Service
public class LiveGraphWebSocketPublisher {

    public record AlertMessage(
            String caseId,
            String eventId,
            String fromToken,
            String toToken,
            String fromBank,
            String toBank,
            double amountInr,
            String rail,
            RiskDecision decision,
            String tier,
            float score,
            List<String> reasonCodes,
            List<FeatureContribution> topContributors,
            boolean overridden,
            boolean seedLeg,
            long epochSec) {
    }

    public record TransferSampleMessage(
            String eventId,
            String fromToken,
            String toToken,
            String fromBank,
            String toBank,
            double amountInr,
            String rail,
            long epochSec) {
    }

    public record MetricsSnapshot(
            long totalScored,
            long totalWatch,
            long totalFreeze,
            double amountInterceptedInr,
            double amountLostSingleBankInr,
            double currentTps,
            double p99LatencyMs,
            int activeWindowEdges,
            long timestampEpochMs) {
    }

    private final SimpMessagingTemplate messagingTemplate;
    private final MuleGuardProperties properties;
    private final AtomicLong currentSecond = new AtomicLong(0L);
    private final AtomicLong emittedInSecond = new AtomicLong(0L);

    private ScheduledExecutorService metricsScheduler;
    private volatile Supplier<MetricsSnapshot> metricsSupplier;

    public LiveGraphWebSocketPublisher(
            SimpMessagingTemplate messagingTemplate,
            MuleGuardProperties properties) {
        this.messagingTemplate = messagingTemplate;
        this.properties = properties;
    }

    public void setMetricsSupplier(Supplier<MetricsSnapshot> metricsSupplier) {
        this.metricsSupplier = metricsSupplier;
    }

    @PostConstruct
    public void startMetricsBroadcast() {
        long intervalMs = Math.max(100L, properties.getWs().getMetricsIntervalMs());
        metricsScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "muleguard-ws-metrics");
            t.setDaemon(true);
            return t;
        });
        metricsScheduler.scheduleAtFixedRate(this::broadcastMetricsSafely, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stopMetricsBroadcast() {
        if (metricsScheduler != null) {
            metricsScheduler.shutdownNow();
        }
    }

    public void publishAlert(AlertMessage alert) {
        messagingTemplate.convertAndSend("/topic/alerts", alert);
    }

    public void publishNormalTransferSampled(TokenizedTransferEvent event) {
        int cap = Math.max(1, properties.getWs().getMaxNormalEdgesPerSec());
        long sec = Instant.now().getEpochSecond();
        long prev = currentSecond.get();
        if (sec != prev && currentSecond.compareAndSet(prev, sec)) {
            emittedInSecond.set(0L);
        }
        if (emittedInSecond.incrementAndGet() <= cap) {
            messagingTemplate.convertAndSend("/topic/transfers", new TransferSampleMessage(
                    event.eventId(),
                    event.fromToken(),
                    event.toToken(),
                    event.fromBank(),
                    event.toBank(),
                    event.amountInr(),
                    event.rail(),
                    event.epochSec()));
        }
    }

    private void broadcastMetricsSafely() {
        try {
            Supplier<MetricsSnapshot> supplier = this.metricsSupplier;
            if (supplier != null) {
                messagingTemplate.convertAndSend("/topic/metrics", supplier.get());
            }
        } catch (Exception ignored) {
            // Keep scheduler alive on transient WebSocket disconnect
        }
    }
}
