package com.muleguard;

import com.muleguard.graph.FeatureVector;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MuleRiskScorerTest {

    private static final String MODEL_LOCATION = "classpath:mule_xgb.json";

    private MuleRiskScorer scorer;

    @BeforeEach
    void setUp() {
        scorer = new MuleRiskScorer(MODEL_LOCATION, 0.60, 0.85);
    }

    @AfterEach
    void tearDown() {
        if (scorer != null) {
            scorer.close();
        }
    }

    private static float[] benignVector() {
        // Low-activity single intra-bank retail transfer
        return new float[]{
                1.0f,    // u_in_count
                1.0f,    // u_out_count
                1.0f,    // v_in_count
                1.0f,    // u_unique_senders
                1.0f,    // u_unique_receivers
                7200.0f, // pass_through_sec (2 hours)
                0.2f,    // forward_ratio
                0.0f,    // is_cross_bank
                1.0f,    // distinct_banks
                0.0f,    // has_short_cycle
                3600.0f, // dormancy_gap_sec
                -0.5f,   // log_amount_to_window_median
                1.0f     // sender_amount_ratio
        };
    }

    private static float[] highVelocityMuleVector() {
        // High-velocity cross-bank smurfing / pass-through mule
        return new float[]{
                15.0f,  // u_in_count
                14.0f,  // u_out_count
                8.0f,   // v_in_count
                12.0f,  // u_unique_senders
                10.0f,  // u_unique_receivers
                12.0f,  // pass_through_sec (12s rapid pass-through)
                0.98f,  // forward_ratio
                1.0f,   // is_cross_bank
                5.0f,   // distinct_banks
                1.0f,   // has_short_cycle
                5.0f,   // dormancy_gap_sec
                2.8f,   // log_amount_to_window_median
                25.0f   // sender_amount_ratio
        };
    }

    @Test
    void modelLoadsCleanlyAndInitializesBooster() {
        assertTrue(scorer.isInitialized());
        assertEquals(0.60, scorer.getWatchThreshold());
        assertEquals(0.85, scorer.getFreezeThreshold());
    }

    @Test
    void invalidFeatureLengthsAndThresholdsThrowIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> scorer.score((float[]) null));
        assertThrows(IllegalArgumentException.class, () -> scorer.score(new float[0]));
        assertThrows(IllegalArgumentException.class, () -> scorer.score(new float[12]));
        assertThrows(IllegalArgumentException.class, () -> scorer.score(new float[14]));

        assertThrows(IllegalArgumentException.class, () -> new MuleRiskScorer(MODEL_LOCATION, 0.0, 0.85));
        assertThrows(IllegalArgumentException.class, () -> new MuleRiskScorer(MODEL_LOCATION, 0.85, 0.60));
        assertThrows(IllegalArgumentException.class, () -> new MuleRiskScorer(MODEL_LOCATION, 0.60, 1.0));
    }

    @Test
    void benignLowActivityVectorMapsToAllowWithEmptyContributors() {
        RiskScoreResult result = scorer.score(benignVector());

        assertTrue(result.score() >= 0.0f && result.score() <= 1.0f,
                "Expected probability in [0, 1], got " + result.score());
        assertEquals(RiskDecision.ALLOW, result.decision());
        assertTrue(result.topContributors().isEmpty(),
                "ALLOW path must skip TreeSHAP and return empty topContributors");
    }

    @Test
    void alertAndFreezePathsComputeValidTreeShapTopContributors() {
        Set<String> canonicalNames = Set.of(FeatureVector.FEATURE_NAMES);

        // 1. Score realistic high-velocity mule vector with production thresholds
        RiskScoreResult muleResult = scorer.score(highVelocityMuleVector());
        assertTrue(muleResult.score() >= 0.0f && muleResult.score() <= 1.0f);

        // 2. Deterministically exercise WATCH and FREEZE branches using calibrated thresholds
        float muleProb = muleResult.score();
        float benignProb = scorer.score(benignVector()).score();
        assertTrue(muleProb > benignProb, "Mule vector should score higher than benign vector");

        // Exercise FREEZE deterministically
        double lowWatch = Math.max(0.0001, muleProb * 0.5);
        double lowFreeze = Math.max(lowWatch + 0.0001, muleProb * 0.8);
        try (AutoCloseable ignored = null;
             var freezeScorer = new AutoCloseScorer(MODEL_LOCATION, lowWatch, lowFreeze)) {
            RiskScoreResult freezeRes = freezeScorer.scorer.score(highVelocityMuleVector());
            assertEquals(RiskDecision.FREEZE, freezeRes.decision());
            assertValidContributors(freezeRes.topContributors(), canonicalNames);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        // Exercise WATCH deterministically
        double watchTh = Math.max(0.0001, muleProb * 0.5);
        double highFreeze = Math.min(0.9999, Math.max(watchTh + 0.0001, muleProb + 0.05));
        try (var watchScorer = new AutoCloseScorer(MODEL_LOCATION, watchTh, highFreeze)) {
            RiskScoreResult watchRes = watchScorer.scorer.score(highVelocityMuleVector());
            assertEquals(RiskDecision.WATCH, watchRes.decision());
            assertValidContributors(watchRes.topContributors(), canonicalNames);
        }
    }

    private static void assertValidContributors(
            List<FeatureContribution> contributors,
            Set<String> canonicalNames) {
        assertFalse(contributors.isEmpty(), "Alert path must return non-empty topContributors");
        assertTrue(contributors.size() <= 5, "Expected at most 5 topContributors");
        for (FeatureContribution c : contributors) {
            assertTrue(canonicalNames.contains(c.featureName()),
                    "Unexpected feature name (bias term leaked?): " + c.featureName());
            assertFalse(Float.isNaN(c.shapValue()) || Float.isInfinite(c.shapValue()));
            assertFalse(Float.isNaN(c.featureValue()) || Float.isInfinite(c.featureValue()));
        }
    }

    @Test
    void concurrentScoringIsThreadSafeAndDeterministic() throws InterruptedException {
        float[] benign = benignVector();
        float[] mule = highVelocityMuleVector();
        float expectedBenign = scorer.score(benign).score();
        float expectedMule = scorer.score(mule).score();

        int threads = 8;
        int callsPerThread = 60;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());

        for (int t = 0; t < threads; t++) {
            final int threadIdx = t;
            pool.submit(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < callsPerThread; i++) {
                        boolean useMule = ((threadIdx + i) & 1) == 0;
                        float[] input = useMule ? mule : benign;
                        RiskScoreResult res = scorer.score(input);
                        assertEquals(useMule ? expectedMule : expectedBenign, res.score(), 1e-6f);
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

        assertTrue(errors.isEmpty(), "Unexpected concurrent scoring errors: " + errors);
    }

    private static final class AutoCloseScorer implements AutoCloseable {
        final MuleRiskScorer scorer;

        AutoCloseScorer(String modelLocation, double watch, double freeze) {
            this.scorer = new MuleRiskScorer(modelLocation, watch, freeze);
        }

        @Override
        public void close() {
            scorer.close();
        }
    }
}
