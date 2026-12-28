package com.muleguard.simulator;

import com.muleguard.bank.BankAccount;
import com.muleguard.bank.BankLedgerService;
import com.muleguard.bank.BankLedgerService.TransferResult;
import com.muleguard.bank.BankLedgerService.TransferStatus;
import com.muleguard.config.MuleGuardProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Generates realistic Indian UPI/IMPS/NEFT background traffic at
 * {@code muleguard.sim.target-tps} using 50 ms paced micro-batches.
 */
@Service
public class BackgroundTrafficGenerator {

    public enum TrafficTier {
        MICRO,
        MID,
        HIGH,
        LARGE
    }

    public record SampledTransfer(
            TrafficTier tier,
            BigDecimal amountInr,
            String rail,
            boolean preferBusinessSender) {
    }

    private static final long TICK_INTERVAL_MS = 50L;
    private static final double TICKS_PER_SECOND = 1000.0 / TICK_INTERVAL_MS;

    private final BankLedgerService ledgerService;
    private final MuleGuardProperties properties;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong totalAttempted = new AtomicLong(0L);
    private final AtomicLong totalSucceeded = new AtomicLong(0L);
    private final Map<String, Long> lastInboundEpochByAccount = new ConcurrentHashMap<>();

    private ScheduledExecutorService executor;
    private double fractionalAccumulator = 0.0;

    public BackgroundTrafficGenerator(BankLedgerService ledgerService, MuleGuardProperties properties) {
        this.ledgerService = ledgerService;
        this.properties = properties;
    }

    @PostConstruct
    public void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "muleguard-bg-traffic");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleAtFixedRate(this::tickSafely, TICK_INTERVAL_MS, TICK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public void setRunning(boolean enabled) {
        running.set(enabled);
    }

    public boolean toggle() {
        while (true) {
            boolean current = running.get();
            if (running.compareAndSet(current, !current)) {
                return !current;
            }
        }
    }

    public long getTotalAttempted() {
        return totalAttempted.get();
    }

    public long getTotalSucceeded() {
        return totalSucceeded.get();
    }

    private void tickSafely() {
        if (!running.get()) {
            return;
        }
        try {
            int targetTps = Math.max(0, properties.getSim().getTargetTps());
            if (targetTps == 0) {
                return;
            }
            fractionalAccumulator += targetTps / TICKS_PER_SECOND;
            int batchSize = (int) fractionalAccumulator;
            fractionalAccumulator -= batchSize;

            for (int i = 0; i < batchSize; i++) {
                emitSingleBackgroundTransfer();
            }
        } catch (Exception ignored) {
            // Keep scheduler alive on transient errors
        }
    }

    public TransferResult emitSingleBackgroundTransfer() {
        List<String> bankIds = ledgerService.getBankIds();
        if (bankIds.isEmpty()) {
            return null;
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        SampledTransfer sample = sampleTransferProfile(rng);

        String fromBank = bankIds.get(rng.nextInt(bankIds.size()));
        // ~60% intra-bank, ~40% cross-bank normal traffic when multiple banks exist
        String toBank = (bankIds.size() > 1 && rng.nextDouble() < 0.40)
                ? bankIds.get(rng.nextInt(bankIds.size()))
                : fromBank;

        BankAccount from = pickSenderAccount(fromBank, sample.preferBusinessSender(), rng);
        BankAccount to = pickPayeeAccount(toBank, sample.preferBusinessSender(), rng);
        if (from == null || to == null) {
            return null;
        }
        if (from.getBankId().equals(to.getBankId()) && from.getAccountId().equals(to.getAccountId())) {
            List<BankAccount> pool = ledgerService.getAccounts(toBank);
            if (pool.size() > 1) {
                to = pool.get((pool.indexOf(from) + 1) % pool.size());
            } else {
                return null;
            }
        }

        totalAttempted.incrementAndGet();
        TransferResult result = ledgerService.executeTransfer(
                from.getBankId(),
                from.getAccountId(),
                to.getBankId(),
                to.getAccountId(),
                sample.amountInr(),
                sample.rail());

        if (result.status() == TransferStatus.SUCCESS) {
            totalSucceeded.incrementAndGet();
            lastInboundEpochByAccount.put(accountKey(to), result.epochSec());
        }
        return result;
    }

    /**
     * Samples a transfer amount, rail, and sender preference from the 4-tier
     * Indian rupee distribution (65% Micro / 25% Mid / 8% High / 2% Large).
     */
    public SampledTransfer sampleTransferProfile(ThreadLocalRandom rng) {
        MuleGuardProperties.Sim sim = properties.getSim();
        double microW = sim.getNormalMicroWeight();
        double midW = sim.getNormalMidWeight();
        double highW = sim.getNormalHighWeight();
        double largeW = sim.getNormalLargeWeight();
        double totalW = microW + midW + highW + largeW;

        double roll = rng.nextDouble() * totalW;

        if (roll < microW) {
            long min = 100L;
            long max = Math.max(min, sim.getNormalMicroMaxInr());
            BigDecimal amt = randomInrAmount(min, max, rng);
            return new SampledTransfer(TrafficTier.MICRO, amt, "UPI", false);
        }
        roll -= microW;

        if (roll < midW) {
            long min = sim.getNormalMicroMaxInr() + 1L;
            long max = Math.max(min, sim.getNormalMidMaxInr());
            BigDecimal amt = randomInrAmount(min, max, rng);
            String rail = rng.nextBoolean() ? "UPI" : "IMPS";
            return new SampledTransfer(TrafficTier.MID, amt, rail, false);
        }
        roll -= midW;

        if (roll < highW) {
            long min = sim.getNormalMidMaxInr() + 1L;
            long max = Math.max(min, sim.getNormalHighMaxInr());
            BigDecimal amt = randomInrAmount(min, max, rng);
            String rail = rng.nextDouble() < 0.70 ? "IMPS" : "NEFT";
            return new SampledTransfer(TrafficTier.HIGH, amt, rail, rng.nextDouble() < 0.75);
        }

        long min = sim.getNormalHighMaxInr() + 1L;
        long max = Math.max(min, sim.getNormalLargeMaxInr());
        BigDecimal amt = randomInrAmount(min, max, rng);
        String rail = rng.nextDouble() < 0.75 ? "NEFT" : "IMPS";
        return new SampledTransfer(TrafficTier.LARGE, amt, rail, rng.nextDouble() < 0.85);
    }

    private static BigDecimal randomInrAmount(long minInclusive, long maxInclusive, ThreadLocalRandom rng) {
        long whole = (maxInclusive <= minInclusive)
                ? minInclusive
                : rng.nextLong(minInclusive, maxInclusive + 1L);
        return BigDecimal.valueOf(whole).setScale(2, RoundingMode.HALF_UP);
    }

    private BankAccount pickSenderAccount(String bankId, boolean preferBusiness, ThreadLocalRandom rng) {
        long cooldownSec = Math.max(0L, properties.getSim().getBackgroundPassThroughCooldownSeconds());
        long nowEpoch = Instant.now().getEpochSecond();

        if (preferBusiness) {
            List<BankAccount> biz = ledgerService.getBusinessAccounts(bankId);
            BankAccount picked = pickWithCooldown(biz, 0, biz.size(), cooldownSec, nowEpoch, rng);
            if (picked != null) {
                return picked;
            }
        }

        List<BankAccount> retail = ledgerService.getRetailAccounts(bankId);
        if (!retail.isEmpty()) {
            double payerRatio = Math.min(0.95, Math.max(0.20, properties.getSim().getBackgroundConsumerPayerRatio()));
            int payerLimit = Math.max(1, (int) Math.floor(retail.size() * payerRatio));
            return pickWithCooldown(retail, 0, payerLimit, cooldownSec, nowEpoch, rng);
        }

        List<BankAccount> all = ledgerService.getAccounts(bankId);
        return pickWithCooldown(all, 0, all.size(), cooldownSec, nowEpoch, rng);
    }

    private BankAccount pickPayeeAccount(String bankId, boolean fromBusiness, ThreadLocalRandom rng) {
        if (!fromBusiness && rng.nextDouble() < 0.55) {
            List<BankAccount> biz = ledgerService.getBusinessAccounts(bankId);
            if (!biz.isEmpty()) {
                return biz.get(rng.nextInt(biz.size()));
            }
        }

        List<BankAccount> retail = ledgerService.getRetailAccounts(bankId);
        if (retail.size() > 1) {
            double payerRatio = Math.min(0.95, Math.max(0.20, properties.getSim().getBackgroundConsumerPayerRatio()));
            int sinkStart = Math.min(retail.size() - 1, Math.max(1, (int) Math.floor(retail.size() * payerRatio)));
            return retail.get(sinkStart + rng.nextInt(retail.size() - sinkStart));
        }

        List<BankAccount> all = ledgerService.getAccounts(bankId);
        return all.isEmpty() ? null : all.get(rng.nextInt(all.size()));
    }

    private BankAccount pickWithCooldown(
            List<BankAccount> pool,
            int startInclusive,
            int endExclusive,
            long cooldownSec,
            long nowEpoch,
            ThreadLocalRandom rng) {
        if (pool == null || endExclusive <= startInclusive) {
            return null;
        }
        int span = endExclusive - startInclusive;
        int attempts = Math.min(8, span);
        for (int i = 0; i < attempts; i++) {
            BankAccount candidate = pool.get(startInclusive + rng.nextInt(span));
            if (cooldownSec <= 0L) {
                return candidate;
            }
            Long lastIn = lastInboundEpochByAccount.get(accountKey(candidate));
            if (lastIn == null || (nowEpoch - lastIn) >= cooldownSec) {
                return candidate;
            }
        }
        return null;
    }

    private static String accountKey(BankAccount account) {
        return account.getBankId() + ":" + account.getAccountId();
    }
}
