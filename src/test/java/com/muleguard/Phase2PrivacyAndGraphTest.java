package com.muleguard;

import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.privacy.HmacTokenizer;
import com.muleguard.privacy.TokenizedTransferEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Phase2PrivacyAndGraphTest {

    @Test
    void hmacTokenizerIsDeterministicAcrossCallersAndContainsZeroPii() {
        String salt = "0e0862e3e67a3c6f52803f4b70a9b3cdab529739e14261a4cda0feab0f286747";
        HmacTokenizer callerA = new HmacTokenizer(salt);
        HmacTokenizer callerB = new HmacTokenizer(salt);

        String token1 = callerA.tokenize("BANK_A", "BANK_A-0042");
        String token2 = callerB.tokenize("BANK_A", "BANK_A-0042");
        String tokenOtherBank = callerA.tokenize("BANK_B", "BANK_A-0042");

        assertEquals(64, token1.length());
        assertEquals(token1, token2);
        assertNotEquals(token1, tokenOtherBank);
        assertFalse(token1.contains("BANK_A"));
        assertFalse(token1.contains("0042"));

        TokenizedTransferEvent event = new TokenizedTransferEvent(
                "TX-1", token1, tokenOtherBank, "BANK_A", "BANK_B", 25000.0, "IMPS", 1700000000L);
        assertEquals(token1, event.fromToken());
        assertEquals(tokenOtherBank, event.toToken());
    }

    @Test
    void temporalGraphExtractorIsPureJavaWithZeroSpringAnnotations() {
        assertEquals(0, TemporalGraphExtractor.class.getAnnotations().length);
    }

    @Test
    void eightyFiveXAmountScalingPreservesScaleInvariantFeatures() {
        double scale = 85.0;
        TemporalGraphExtractor base = new TemporalGraphExtractor(1800, 3, 2000.0);
        TemporalGraphExtractor scaled = new TemporalGraphExtractor(1800, 3, 2000.0 * scale);

        long t = 1_700_000_000L;
        // Warmup 300 edges so ring buffer refreshes cachedMedian on both extractors
        for (int i = 0; i < 300; i++) {
            double amt = 500.0 + (i % 10) * 300.0;
            String u = "U_" + (i % 20);
            String v = "V_" + ((i + 1) % 20);
            base.extractAndInsert(new TransferEdge(u, v, "BANK_A", "BANK_B", amt, t + i));
            scaled.extractAndInsert(new TransferEdge(u, v, "BANK_A", "BANK_B", amt * scale, t + i));
        }

        // Send inbound to MULE_X, then outbound pass-through from MULE_X
        base.extractAndInsert(new TransferEdge("SRC_1", "MULE_X", "BANK_A", "BANK_B", 10_000.0, t + 301));
        scaled.extractAndInsert(new TransferEdge("SRC_1", "MULE_X", "BANK_A", "BANK_B", 10_000.0 * scale, t + 301));

        // Establish a prior average for MULE_X
        base.extractAndInsert(new TransferEdge("MULE_X", "DST_0", "BANK_B", "BANK_C", 1_000.0, t + 302));
        scaled.extractAndInsert(new TransferEdge("MULE_X", "DST_0", "BANK_B", "BANK_C", 1_000.0 * scale, t + 302));

        // Probe transfer
        FeatureVector fBase = base.extractAndInsert(
                new TransferEdge("MULE_X", "DST_1", "BANK_B", "BANK_D", 9_500.0, t + 303));
        FeatureVector fScaled = scaled.extractAndInsert(
                new TransferEdge("MULE_X", "DST_1", "BANK_B", "BANK_D", 9_500.0 * scale, t + 303));

        assertEquals(
                fBase.get(FeatureVector.IDX_FORWARD_RATIO),
                fScaled.get(FeatureVector.IDX_FORWARD_RATIO),
                1e-5f);
        assertEquals(
                fBase.get(FeatureVector.IDX_SENDER_AMOUNT_RATIO),
                fScaled.get(FeatureVector.IDX_SENDER_AMOUNT_RATIO),
                1e-5f);
        assertEquals(
                fBase.get(FeatureVector.IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN),
                fScaled.get(FeatureVector.IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN),
                1e-3f);
    }

    @Test
    void boundedEvictionDeletesExpiredEdgesAndEmptyNodeKeys() {
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(100, 3, 2000.0);
        long start = 1_000L;
        for (int i = 0; i < 500; i++) {
            extractor.extractAndInsert(new TransferEdge(
                    "U_" + i, "V_" + i, "BANK_A", "BANK_B", 1500.0, start + i));
        }
        assertTrue(extractor.getActiveEdgeCount() <= 101);

        // Jump past window so all 500 previous edges expire
        extractor.extractAndInsert(new TransferEdge(
                "FRESH_U", "FRESH_V", "BANK_A", "BANK_C", 2500.0, start + 2000));

        assertEquals(1, extractor.getActiveEdgeCount());
        assertEquals(1, extractor.getOutNodeCount());
        assertEquals(1, extractor.getInNodeCount());
    }

    @Test
    void concurrentExtractAndInsertIsThreadSafe() throws InterruptedException {
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);
        int threads = 8;
        int opsPerThread = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());

        long baseEpoch = 1_700_000_000L;
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    startLatch.await();
                    ThreadLocalRandom rng = ThreadLocalRandom.current();
                    for (int i = 0; i < opsPerThread; i++) {
                        String u = "TOK_" + rng.nextInt(100);
                        String v = "TOK_" + rng.nextInt(100);
                        String b1 = "BANK_" + (char) ('A' + rng.nextInt(6));
                        String b2 = "BANK_" + (char) ('A' + rng.nextInt(6));
                        FeatureVector fv = extractor.extractAndInsert(new TransferEdge(
                                u, v, b1, b2, rng.nextDouble(100.0, 50_000.0), baseEpoch + i));
                        for (float val : fv.features()) {
                            assertFalse(Float.isNaN(val));
                            assertFalse(Float.isInfinite(val));
                        }
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertTrue(errors.isEmpty(), "Unexpected concurrent errors: " + errors);
        assertTrue(extractor.getActiveEdgeCount() > 0);
        assertTrue(extractor.getActiveEdgeCount() <= threads * opsPerThread);
    }

    @Test
    void smurfingAndCircularLayeringProduceDistinctBehavioralSignals() {
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);
        long t = 1_700_000_000L;

        // Baseline normal sender
        FeatureVector normal = extractor.extractAndInsert(
                new TransferEdge("NORM_U", "NORM_V", "BANK_A", "BANK_A", 1200.0, t));
        assertEquals(0.0f, normal.get(FeatureVector.IDX_U_OUT_COUNT));
        assertEquals(1.0f, normal.get(FeatureVector.IDX_SENDER_AMOUNT_RATIO));

        // Smurfing burst from SMURF_U across 4 banks
        extractor.extractAndInsert(new TransferEdge("SMURF_U", "M1", "BANK_A", "BANK_B", 1_000.0, t + 1));
        extractor.extractAndInsert(new TransferEdge("SMURF_U", "M2", "BANK_A", "BANK_C", 1_000.0, t + 2));
        extractor.extractAndInsert(new TransferEdge("SMURF_U", "M3", "BANK_A", "BANK_D", 1_000.0, t + 3));
        FeatureVector smurfBurst = extractor.extractAndInsert(
                new TransferEdge("SMURF_U", "M4", "BANK_A", "BANK_E", 30_000.0, t + 4));

        assertEquals(3.0f, smurfBurst.get(FeatureVector.IDX_U_OUT_COUNT));
        assertEquals(3.0f, smurfBurst.get(FeatureVector.IDX_U_UNIQUE_RECEIVERS));
        assertEquals(5.0f, smurfBurst.get(FeatureVector.IDX_DISTINCT_BANKS));
        assertTrue(smurfBurst.get(FeatureVector.IDX_SENDER_AMOUNT_RATIO) >= 25.0f);

        // 3-hop circular layering ring: C1 -> C2 -> C3 -> C1
        extractor.extractAndInsert(new TransferEdge("C1", "C2", "BANK_A", "BANK_B", 50_000.0, t + 10));
        extractor.extractAndInsert(new TransferEdge("C2", "C3", "BANK_B", "BANK_C", 49_000.0, t + 11));
        FeatureVector ringClose = extractor.extractAndInsert(
                new TransferEdge("C3", "C1", "BANK_C", "BANK_A", 48_000.0, t + 12));
        assertEquals(1.0f, ringClose.get(FeatureVector.IDX_HAS_SHORT_CYCLE));
    }

    @Test
    void inboundTransfersDoNotResetDormancyGapBeforeFirstOutboundHop() {
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);

        // Account M receives 3 inbound transfers at t = 1000..1002
        extractor.extractAndInsert(new TransferEdge("A", "M", "BANK_A", "BANK_B", 10_000.0, 1000L));
        extractor.extractAndInsert(new TransferEdge("B", "M", "BANK_C", "BANK_B", 10_000.0, 1001L));
        extractor.extractAndInsert(new TransferEdge("C", "M", "BANK_D", "BANK_B", 10_000.0, 1002L));

        // First outbound hop from M at t = 1003 must still report dormant/default gap (864000.0s), NOT 1.0s
        FeatureVector firstOut = extractor.extractAndInsert(
                new TransferEdge("M", "D", "BANK_B", "BANK_E", 25_000.0, 1003L));
        assertEquals(864_000.0f, firstOut.get(FeatureVector.IDX_DORMANCY_GAP_SEC));

        // Second outbound hop from M at t = 1005 reports 1005 - 1003 = 2.0s
        FeatureVector secondOut = extractor.extractAndInsert(
                new TransferEdge("M", "E", "BANK_B", "BANK_F", 25_000.0, 1005L));
        assertEquals(2.0f, secondOut.get(FeatureVector.IDX_DORMANCY_GAP_SEC));
    }
}
