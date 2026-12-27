package com.muleguard;

import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MuleRiskScorerSoakAndE2ETest {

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

    @Test
    void fiftyThousandCallSoakAndLatencyTest() throws Exception {
        float[] hotPathVector = new float[]{
                1.0f, 1.0f, 1.0f, 1.0f, 1.0f,
                7200.0f, 0.2f, 0.0f, 1.0f, 0.0f,
                3600.0f, -0.5f, 1.0f
        };

        // 1. Warm up 1,000 calls
        for (int i = 0; i < 1_000; i++) {
            RiskScoreResult res = scorer.score(hotPathVector);
            assertEquals(RiskDecision.ALLOW, res.decision());
        }

        long pid = ProcessHandle.current().pid();
        List<Double> rssCheckpointsMb = new ArrayList<>();
        rssCheckpointsMb.add(sampleRssMb(pid));

        // 2. Measure 50,000 hot-path calls
        int totalCalls = 50_000;
        long[] latenciesNs = new long[totalCalls];
        long startAll = System.nanoTime();

        for (int i = 0; i < totalCalls; i++) {
            long t0 = System.nanoTime();
            RiskScoreResult res = scorer.score(hotPathVector);
            long t1 = System.nanoTime();
            latenciesNs[i] = t1 - t0;
            assertEquals(RiskDecision.ALLOW, res.decision());

            if ((i + 1) % 10_000 == 0) {
                rssCheckpointsMb.add(sampleRssMb(pid));
            }
        }
        long elapsedMs = (System.nanoTime() - startAll) / 1_000_000L;

        Arrays.sort(latenciesNs);
        double p50Ms = latenciesNs[(int) (totalCalls * 0.50)] / 1_000_000.0;
        double p95Ms = latenciesNs[(int) (totalCalls * 0.95)] / 1_000_000.0;
        double p99Ms = latenciesNs[(int) (totalCalls * 0.99)] / 1_000_000.0;

        double baselineRssMb = rssCheckpointsMb.get(0);
        double maxRssMb = rssCheckpointsMb.stream().mapToDouble(Double::doubleValue).max().orElse(baselineRssMb);
        double rssGrowthMb = maxRssMb - baselineRssMb;

        System.out.printf(Locale.US,
                "[SOAK 50K] totalElapsedMs=%d, p50=%.4f ms, p95=%.4f ms, p99=%.4f ms, rssCheckpointsMB=%s (growth=%.2f MB)%n",
                elapsedMs, p50Ms, p95Ms, p99Ms,
                rssCheckpointsMb.stream().map(v -> String.format(Locale.US, "%.1f", v)).toList(),
                rssGrowthMb);

        assertTrue(p99Ms < 10.0, String.format(Locale.US, "Expected p99 < 10.0 ms, got %.4f ms", p99Ms));
        assertTrue(rssGrowthMb < 64.0,
                String.format(Locale.US, "Expected flat/bounded RSS after warmup, grew by %.2f MB", rssGrowthMb));
    }

    @Test
    void smurfingBurstsVsLegitimatePayoutsEndToEndTest() {
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);
        Random rng = new Random(42L);
        String[] banks = {"BANK_A", "BANK_B", "BANK_C", "BANK_D", "BANK_E", "BANK_F"};
        long t = 1_700_000_000L;

        // 1. Seed 300 realistic background UPI transfers to warm up rolling median & account baselines
        RiskScoreResult maxNormalRes = null;
        FeatureVector maxNormalFv = null;
        for (int i = 0; i < 300; i++) {
            String u = "NORM_" + (i % 60);
            String v = "NORM_" + ((i + 7) % 60);
            String b1 = banks[i % banks.length];
            String b2 = (i % 3 == 0) ? banks[(i + 1) % banks.length] : b1;
            double amt = 100.0 + rng.nextDouble() * 2400.0;
            FeatureVector fv = extractor.extractAndInsert(new TransferEdge(u, v, b1, b2, amt, t + i));
            RiskScoreResult res = scorer.score(fv);
            if (maxNormalRes == null || res.score() > maxNormalRes.score()) {
                maxNormalRes = res;
                maxNormalFv = fv;
            }
        }

        // 2. Inject legitimate 2% large payouts (₹75,000 to ₹2,50,000) from established business senders
        t += 400;
        // Seed prior normal business payouts so sender_amount_ratio is realistic
        for (int b = 0; b < 5; b++) {
            String biz = "BIZ_SENDER_" + b;
            extractor.extractAndInsert(new TransferEdge(
                    biz, "VENDOR_INIT_" + b, banks[b], banks[b], 95_000.0, t - 300 + b));
        }

        RiskScoreResult maxLegitPayoutRes = null;
        FeatureVector maxLegitPayoutFv = null;
        double[] legitAmounts = {85_000.0, 120_000.0, 175_000.0, 210_000.0, 245_000.0};
        for (int i = 0; i < legitAmounts.length; i++) {
            String biz = "BIZ_SENDER_" + i;
            String vendor = "VENDOR_DEST_" + i;
            FeatureVector fv = extractor.extractAndInsert(
                    new TransferEdge(biz, vendor, banks[i], banks[(i + 1) % banks.length], legitAmounts[i], t + i * 5));
            RiskScoreResult res = scorer.score(fv);
            if (maxLegitPayoutRes == null || res.score() > maxLegitPayoutRes.score()) {
                maxLegitPayoutRes = res;
                maxLegitPayoutFv = fv;
            }
        }

        // 3. Inject ₹1,00,000 smurfing/layering burst (10 x ₹10,000 fan-in -> rapid cross-bank fan-out)
        t += 100;
        RiskScoreResult maxSmurf1LRes = runSmurfingBurst(extractor, "SMURF_1L", 10, 10_000.0, banks, t);

        // 4. Inject ₹5,00,000 smurfing/layering burst (15 x ₹33,333 fan-in -> rapid cross-bank fan-out)
        t += 100;
        RiskScoreResult maxSmurf5LRes = runSmurfingBurst(extractor, "SMURF_5L", 15, 33_333.33, banks, t);

        // Print diagnostic summary table before assertions so all 4 scenarios are always visible
        System.out.println("\n=== End-to-End Scoring Diagnostic Summary ===");
        printDiagnostic("Normal Baseline (max)", maxNormalRes, maxNormalFv);
        printDiagnostic("Legit 2% Payout (max ₹75k-2.5L)", maxLegitPayoutRes, maxLegitPayoutFv);
        printDiagnostic("₹1,00,000 Smurfing Burst (max)", maxSmurf1LRes, lastSmurfFv1L);
        printDiagnostic("₹5,00,000 Smurfing Burst (max)", maxSmurf5LRes, lastSmurfFv5L);
        System.out.flush();

        assertTrue(maxNormalRes.score() < 0.85f,
                "Normal baseline crossed FREEZE threshold: " + maxNormalRes.score());
        assertTrue(maxLegitPayoutRes.score() < 0.85f,
                "Legitimate 2% payout crossed FREEZE threshold: " + maxLegitPayoutRes.score());
        assertTrue(maxSmurf1LRes.score() >= 0.85f,
                "₹1L smurfing burst failed to reach FREEZE (>=0.85): " + maxSmurf1LRes.score());
        assertEquals(RiskDecision.FREEZE, maxSmurf1LRes.decision());
        assertFalse(maxSmurf1LRes.topContributors().isEmpty());

        assertTrue(maxSmurf5LRes.score() >= 0.85f,
                "₹5L smurfing burst failed to reach FREEZE (>=0.85): " + maxSmurf5LRes.score());
        assertEquals(RiskDecision.FREEZE, maxSmurf5LRes.decision());
        assertFalse(maxSmurf5LRes.topContributors().isEmpty());
    }

    private FeatureVector lastSmurfFv1L;
    private FeatureVector lastSmurfFv5L;

    private RiskScoreResult runSmurfingBurst(
            TemporalGraphExtractor extractor,
            String tag,
            int chunks,
            double chunkAmt,
            String[] banks,
            long startEpoch) {

        String mule = tag + "_MULE";
        String muleBank = banks[0];
        RiskScoreResult bestRes = null;
        FeatureVector bestFv = null;

        // Fan-in chunks from multiple banks into mule
        for (int i = 0; i < chunks; i++) {
            String src = tag + "_SRC_" + i;
            String srcBank = banks[(i + 1) % banks.length];
            FeatureVector fv = extractor.extractAndInsert(
                    new TransferEdge(src, mule, srcBank, muleBank, chunkAmt, startEpoch + i));
            RiskScoreResult res = scorer.score(fv);
            if (bestRes == null || res.score() > bestRes.score()) {
                bestRes = res;
                bestFv = fv;
            }
        }

        // Rapid pass-through fan-out from mule across multiple banks
        for (int j = 0; j < 4; j++) {
            String dst = tag + "_COLLECTOR_" + j;
            String dstBank = banks[(j + 1) % banks.length];
            double outAmt = (chunks * chunkAmt) / 4.0;
            FeatureVector fv = extractor.extractAndInsert(
                    new TransferEdge(mule, dst, muleBank, dstBank, outAmt, startEpoch + chunks + j));
            RiskScoreResult res = scorer.score(fv);
            if (res.score() > bestRes.score()) {
                bestRes = res;
                bestFv = fv;
            }
        }

        if ("SMURF_1L".equals(tag)) {
            lastSmurfFv1L = bestFv;
        } else {
            lastSmurfFv5L = bestFv;
        }
        return bestRes;
    }

    private static void printDiagnostic(String label, RiskScoreResult res, FeatureVector fv) {
        System.out.printf(Locale.US, "%n[%s] score=%.4f, decision=%s%n", label, res.score(), res.decision());
        if (fv != null) {
            StringBuilder sb = new StringBuilder("  Features: ");
            for (int i = 0; i < FeatureVector.FEATURE_COUNT; i++) {
                if (i > 0) sb.append(", ");
                sb.append(FeatureVector.FEATURE_NAMES[i]).append("=")
                        .append(String.format(Locale.US, "%.3f", fv.get(i)));
            }
            System.out.println(sb);
        }
        if (!res.topContributors().isEmpty()) {
            System.out.print("  Top 3 TreeSHAP: ");
            List<FeatureContribution> top3 = res.topContributors().stream().limit(3).toList();
            for (int i = 0; i < top3.size(); i++) {
                FeatureContribution c = top3.get(i);
                if (i > 0) System.out.print(" | ");
                System.out.printf(Locale.US, "%s(shap=%.4f, val=%.2f)",
                        c.featureName(), c.shapValue(), c.featureValue());
            }
            System.out.println();
        } else {
            System.out.println("  Top 3 TreeSHAP: (none - below watch threshold)");
        }
    }

    private static double sampleRssMb(long pid) throws Exception {
        System.gc();
        Thread.sleep(50L);
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            Process proc = new ProcessBuilder(
                    "powershell", "-NoProfile", "-Command",
                    "(Get-Process -Id " + pid + ").WorkingSet64")
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                String lastNonBlank = null;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        lastNonBlank = trimmed;
                    }
                }
                int exitCode = proc.waitFor();
                if (exitCode != 0 || lastNonBlank == null) {
                    throw new IllegalStateException(
                            "Failed to read WorkingSet64 for pid " + pid + ", exitCode=" + exitCode);
                }
                double bytes = Double.parseDouble(lastNonBlank);
                return bytes / (1024.0 * 1024.0);
            }
        }
        if (os.contains("linux")) {
            Path procStatus = Path.of("/proc/self/status");
            if (Files.isReadable(procStatus)) {
                for (String line : Files.readAllLines(procStatus, StandardCharsets.UTF_8)) {
                    if (line.startsWith("VmRSS:")) {
                        String digits = line.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            return Long.parseLong(digits) / 1024.0;
                        }
                    }
                }
            }
        }
        return sampleRssMbViaPs(pid);
    }

    private static double sampleRssMbViaPs(long pid) throws Exception {
        Process proc = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(pid))
                .redirectErrorStream(true)
                .start();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            int exitCode = proc.waitFor();
            if (exitCode != 0 || line == null || line.isBlank()) {
                throw new IllegalStateException("Failed to read RSS via ps for pid " + pid + ", exitCode=" + exitCode);
            }
            long kb = Long.parseLong(line.trim());
            return kb / 1024.0;
        }
    }
}
