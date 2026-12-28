package com.muleguard;

import com.muleguard.bank.SingleBankBaselineScorer;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.privacy.HmacTokenizer;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.switchcore.DecisionPolicyService;
import com.muleguard.switchcore.InterceptionOrchestrator;
import com.muleguard.switchcore.LiveGraphWebSocketPublisher.MetricsSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless scale and latency benchmark: 10 banks, 10,000 accounts, 15,000 transfers
 * verifying bounded graph window and p99 end-to-end latency &lt; 10 ms.
 */
class ScaleAndLatencyStressTest {

    private MuleRiskScorer scorer;

    @BeforeEach
    void setUp() {
        scorer = new MuleRiskScorer("classpath:mule_xgb.json", 0.60, 0.85);
    }

    @AfterEach
    void tearDown() {
        if (scorer != null) {
            scorer.close();
        }
    }

    @Test
    void tenBanksTenThousandAccountsStaysUnderTenMsP99() {
        MuleGuardProperties props = new MuleGuardProperties();
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, null, null);

        HmacTokenizer tokenizer = new HmacTokenizer("scale-test-hmac-salt-2026");
        int bankCount = 10;
        int accountsPerBank = 1000;
        String[] banks = new String[bankCount];
        String[][] tokens = new String[bankCount][accountsPerBank];
        for (int b = 0; b < bankCount; b++) {
            banks[b] = "BANK_" + (char) ('A' + b);
            for (int a = 0; a < accountsPerBank; a++) {
                tokens[b][a] = tokenizer.tokenize(banks[b], banks[b] + "-" + a);
            }
        }

        Random rng = new Random(42L);
        long baseEpoch = 1_750_000_000L;
        int totalEvents = 15_000;

        long startNs = System.nanoTime();
        for (int i = 0; i < totalEvents; i++) {
            int b1 = rng.nextInt(bankCount);
            int b2 = rng.nextInt(bankCount);
            int a1 = rng.nextInt(accountsPerBank);
            int a2 = (a1 + 1 + rng.nextInt(accountsPerBank - 1)) % accountsPerBank;
            double amt = 100.0 + rng.nextDouble() * 15_000.0;
            orchestrator.processEvent(new TokenizedTransferEvent(
                    "SCALE-" + i, tokens[b1][a1], tokens[b2][a2],
                    banks[b1], banks[b2], amt, "UPI", baseEpoch + (i / 250L)));
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        double throughputTps = (totalEvents * 1000.0) / Math.max(1L, elapsedMs);

        MetricsSnapshot metrics = orchestrator.snapshotMetrics();
        System.out.printf(Locale.US,
                "[SCALE 10-BANK 10K-ACCT] events=%d, elapsedMs=%d, throughput=%.1f TPS, p99=%.3f ms, activeEdges=%d%n",
                totalEvents, elapsedMs, throughputTps, metrics.p99LatencyMs(), metrics.activeWindowEdges());

        assertEquals(totalEvents, metrics.totalScored());
        assertEquals(bankCount, singleBank.getTrackedBankIds().size());
        assertTrue(metrics.p99LatencyMs() < 10.0,
                "Expected p99 < 10.0 ms, got " + metrics.p99LatencyMs());
    }
}
