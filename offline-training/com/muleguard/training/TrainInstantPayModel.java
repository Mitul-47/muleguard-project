package com.muleguard.training;

import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import ml.dmlc.xgboost4j.java.Booster;
import ml.dmlc.xgboost4j.java.DMatrix;
import ml.dmlc.xgboost4j.java.XGBoost;
import ml.dmlc.xgboost4j.java.XGBoostError;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Standalone Indian instant-payment (UPI / IMPS / NEFT / RTGS) XGBoost trainer.
 * <p>
 * Simulates a 14-day chronological multi-bank timeline (~135,000 transfers)
 * with realistic hard negatives and 4 randomized mule typologies, feeds every
 * transfer in strict timestamp order through {@link TemporalGraphExtractor},
 * trains an XGBoost4J model on a 60/20/20 chronological split, prints all
 * verification gates, and exports {@code src/main/resources/mule_xgb.json}.
 */
public class TrainInstantPayModel {

    private static final String MODEL_OUTPUT_PATH = "src/main/resources/mule_xgb.json";

    private static final int BANK_COUNT = 8;
    private static final String[] BANKS = {
            "BANK_A", "BANK_B", "BANK_C", "BANK_D",
            "BANK_E", "BANK_F", "BANK_G", "BANK_H"
    };

    private static final long TIMELINE_START_EPOCH = 1_700_000_000L;
    private static final long TIMELINE_DAYS = 14L;
    private static final long TIMELINE_DURATION_SEC = TIMELINE_DAYS * 86_400L;
    private static final long TRAIN_END_EPOCH = TIMELINE_START_EPOCH + (long) (0.60 * TIMELINE_DURATION_SEC);
    private static final long VAL_END_EPOCH = TIMELINE_START_EPOCH + (long) (0.80 * TIMELINE_DURATION_SEC);

    private static final int NUM_ROUNDS = 350;
    private static final int EARLY_STOPPING_ROUNDS = 25;
    private static final double WATCH_THRESHOLD = 0.60;
    private static final double FREEZE_THRESHOLD = 0.85;

    private enum TrafficGroup {
        NORMAL_USER("Normal Everyday Users"),
        CASUAL_RESPENDER("Casual P2P Re-Spenders"),
        BUSY_MERCHANT("Busy Merchants / Collectors"),
        PAYROLL_DISBURSEMENT("Payroll / Business Disbursements"),
        LEGIT_LARGE_PAYOUT("Legit Large Payouts"),
        MULE_ATTACK("Mule Attacks");

        final String displayName;

        TrafficGroup(String displayName) {
            this.displayName = displayName;
        }
    }

    private record SimEvent(
            TransferEdge edge,
            int label,
            TrafficGroup group,
            String typology) {
    }

    private record ScoredSample(
            float[] features,
            int label,
            TrafficGroup group,
            String typology) {
    }

    private record ShapEntry(String name, float shap, float value) {
    }

    public static void main(String[] args) throws XGBoostError, IOException {
        Random rng = new Random(20261227L);

        // 1. Generate chronological multi-bank simulation (~135,000 events)
        List<SimEvent> events = generateTimelineEvents(rng);
        events.sort(Comparator.comparingLong(e -> e.edge().epochSec()));
        System.out.printf(Locale.US, "Generated %,d chronological events across %d banks (%d days)%n",
                events.size(), BANK_COUNT, TIMELINE_DAYS);

        // 2. Stream through real TemporalGraphExtractor in strict timestamp order
        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);

        List<ScoredSample> trainSamples = new ArrayList<>();
        List<ScoredSample> valSamples = new ArrayList<>();
        List<ScoredSample> testSamples = new ArrayList<>();

        for (SimEvent ev : events) {
            FeatureVector fv = extractor.extractAndInsert(ev.edge());
            ScoredSample sample = new ScoredSample(fv.features(), ev.label(), ev.group(), ev.typology());
            long ts = ev.edge().epochSec();
            if (ts < TRAIN_END_EPOCH) {
                trainSamples.add(sample);
            } else if (ts < VAL_END_EPOCH) {
                valSamples.add(sample);
            } else {
                testSamples.add(sample);
            }
        }

        printSplitStats("train", trainSamples);
        printSplitStats("val", valSamples);
        printSplitStats("test", testSamples);

        // 3. Build dense DMatrices with Float.NaN missing sentinel
        DMatrix dTrain = null;
        DMatrix dVal = null;
        DMatrix dTest = null;
        Booster booster = null;
        try {
            dTrain = toDMatrix(trainSamples);
            dVal = toDMatrix(valSamples);
            dTest = toDMatrix(testSamples);

            // 4. Train regularized XGBoost model with early stopping on val aucpr
            booster = trainBooster(dTrain, dVal, trainSamples);

            // 5. Evaluate on held-out test set
            float[] testPreds = flatten(booster.predict(dTest));
            printVerificationGates(booster, testSamples, testPreds);

            // 6. Export model to src/main/resources/mule_xgb.json
            Path outPath = Path.of(MODEL_OUTPUT_PATH);
            Files.createDirectories(outPath.getParent());
            booster.saveModel(outPath.toString());
            System.out.println("\nExported model to " + outPath);
        } finally {
            disposeQuietly(dTrain);
            disposeQuietly(dVal);
            disposeQuietly(dTest);
            if (booster != null) {
                booster.dispose();
            }
        }
    }

    private static List<SimEvent> generateTimelineEvents(Random rng) {
        List<SimEvent> events = new ArrayList<>(140_000);

        int normalAccounts = 4000;
        int merchantAccounts = 120;
        int payrollAccounts = 60;
        int largePayoutAccounts = 300;
        int recycledMules = 30;

        // ~82% Normal Everyday Users (~110,700 transfers)
        int normalCount = 110_700;
        for (int i = 0; i < normalCount; i++) {
            int uIdx;
            int vIdx;
            if (rng.nextDouble() < 0.08) {
                // Frequent P2P / family / roommate pairs sending multiple routine transfers
                int clusterBase = (rng.nextInt(150)) * 2;
                uIdx = clusterBase;
                vIdx = clusterBase + 1;
            } else {
                uIdx = rng.nextInt(normalAccounts);
                vIdx = (uIdx + 1 + rng.nextInt(normalAccounts - 1)) % normalAccounts;
                // Occasional dormant normal user waking up for a routine payment
                if (rng.nextDouble() < 0.03) {
                    uIdx = normalAccounts + rng.nextInt(1500);
                }
            }
            String u = "NORM_" + uIdx;
            String v = "NORM_" + vIdx;
            String uBank = BANKS[uIdx % BANK_COUNT];
            String vBank = (rng.nextDouble() < 0.45) ? BANKS[vIdx % BANK_COUNT] : uBank;
            double amt = 50.0 + Math.pow(rng.nextDouble(), 2.0) * 14_950.0;
            long ts = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * TIMELINE_DURATION_SEC);
            events.add(new SimEvent(new TransferEdge(u, v, uBank, vBank, amt, ts),
                    0, TrafficGroup.NORMAL_USER, "NORMAL"));
        }

        // ~10% Hard Negative — Busy Merchants / Group Collectors (~13,500 transfers)
        // High incoming count (including 4-15 bursty ₹1,500-₹25,000 bursts within 30m), no rapid multi-bank fan-out
        int merchantBurstEpisodes = 450;
        for (int b = 0; b < merchantBurstEpisodes; b++) {
            int mIdx = rng.nextInt(merchantAccounts);
            String merch = "MERCH_" + mIdx;
            String mBank = BANKS[mIdx % BANK_COUNT];
            long burstStart = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * (TIMELINE_DURATION_SEC - 3600));
            int customers = 4 + rng.nextInt(12); // 4-15 incoming transfers within 30 minutes
            for (int c = 0; c < customers; c++) {
                int custIdx = rng.nextInt(normalAccounts);
                String cust = "NORM_" + custIdx;
                String cBank = BANKS[custIdx % BANK_COUNT];
                double amt = 1_500.0 + rng.nextDouble() * 23_500.0;
                long ts = burstStart + c * (10L + rng.nextInt(90));
                events.add(new SimEvent(new TransferEdge(cust, merch, cBank, mBank, amt, ts),
                        0, TrafficGroup.BUSY_MERCHANT, "MERCHANT_BURST_IN"));
            }
        }
        int merchantInboundCount = 8_700;
        for (int i = 0; i < merchantInboundCount; i++) {
            int mIdx = rng.nextInt(merchantAccounts);
            int custIdx = rng.nextInt(normalAccounts);
            String cust = "NORM_" + custIdx;
            String merch = "MERCH_" + mIdx;
            String cBank = BANKS[custIdx % BANK_COUNT];
            String mBank = BANKS[mIdx % BANK_COUNT];
            double amt = 100.0 + rng.nextDouble() * 7_900.0;
            long ts = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * TIMELINE_DURATION_SEC);
            events.add(new SimEvent(new TransferEdge(cust, merch, cBank, mBank, amt, ts),
                    0, TrafficGroup.BUSY_MERCHANT, "MERCHANT_IN"));
        }
        // End-of-day merchant settlements (delayed 3-8 hours, single supplier/bank)
        for (int day = 0; day < TIMELINE_DAYS; day++) {
            for (int mIdx = 0; mIdx < merchantAccounts; mIdx++) {
                if (rng.nextDouble() < 0.30) {
                    String merch = "MERCH_" + mIdx;
                    String mBank = BANKS[mIdx % BANK_COUNT];
                    String supplier = "SUPPLIER_" + (mIdx % 25);
                    String sBank = BANKS[(mIdx + 1) % BANK_COUNT];
                    long settleTs = TIMELINE_START_EPOCH + day * 86_400L + 75_600L + rng.nextInt(7200);
                    double amt = 15_000.0 + rng.nextDouble() * 65_000.0;
                    events.add(new SimEvent(new TransferEdge(merch, supplier, mBank, sBank, amt, settleTs),
                            0, TrafficGroup.BUSY_MERCHANT, "MERCHANT_SETTLE"));
                }
            }
        }

        // Borderline Benign — Rapid Collectors & Mid-Day Restockers (~3,500 transfers)
        // Event/group collectors & micro-merchants receiving multiple small inflows and paying 2-4 recipients
        int collectorEpisodes = 140;
        for (int c = 0; c < collectorEpisodes; c++) {
            String coll = "COLLECTOR_" + c;
            String cBank = BANKS[c % BANK_COUNT];
            long startTs = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * (TIMELINE_DURATION_SEC - 3600));
            int inflows = 8 + rng.nextInt(18); // 8-25 small inflows
            double totalIn = 0.0;
            long lastIn = startTs;
            for (int k = 0; k < inflows; k++) {
                int pIdx = rng.nextInt(normalAccounts);
                double amt = 80.0 + rng.nextDouble() * 2_200.0;
                totalIn += amt;
                lastIn = startTs + (k * 1200L) / inflows;
                events.add(new SimEvent(new TransferEdge("NORM_" + pIdx, coll, BANKS[pIdx % BANK_COUNT], cBank, amt, lastIn),
                        0, TrafficGroup.BUSY_MERCHANT, "COLLECTOR_IN"));
            }
            int payouts = 2 + rng.nextInt(3); // 2-4 vendor/supplier payouts
            double chunk = (totalIn * (0.75 + rng.nextDouble() * 0.22)) / payouts;
            long outTs = lastIn + 45 + rng.nextInt(300);
            for (int p = 0; p < payouts; p++) {
                String dst = "VENDOR_COL_" + ((c * 7 + p) % 150);
                String dstBank = BANKS[(c + 1 + p) % BANK_COUNT];
                events.add(new SimEvent(new TransferEdge(coll, dst, cBank, dstBank, chunk, outTs + p * 12L),
                        0, TrafficGroup.BUSY_MERCHANT, "COLLECTOR_OUT"));
            }
        }

        // Borderline Benign — Casual P2P Re-Spenders (~2,500 transfers)
        // Receive 1-3 incoming payments and forward 15%-45% to 1-2 local recipients within 5-600s
        int casualEpisodes = 700;
        for (int e = 0; e < casualEpisodes; e++) {
            int uIdx = rng.nextInt(normalAccounts);
            String u = "NORM_" + uIdx;
            String uBank = BANKS[uIdx % BANK_COUNT];
            long t = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * (TIMELINE_DURATION_SEC - 1800));
            int inCount = 1 + rng.nextInt(3);
            double totalIn = 0.0;
            for (int k = 0; k < inCount; k++) {
                int sIdx = (uIdx + 3 + k) % normalAccounts;
                double amt = 500.0 + rng.nextDouble() * 9_500.0;
                totalIn += amt;
                t += 5 + rng.nextInt(60);
                events.add(new SimEvent(new TransferEdge("NORM_" + sIdx, u, BANKS[sIdx % BANK_COUNT], uBank, amt, t),
                        0, TrafficGroup.CASUAL_RESPENDER, "CASUAL_IN"));
            }
            int outCount = 1 + rng.nextInt(2);
            double fwdFrac = 0.15 + rng.nextDouble() * 0.30; // 15%-45%
            double totalOut = totalIn * fwdFrac;
            t += 5 + rng.nextInt(595); // 5-600s
            for (int k = 0; k < outCount; k++) {
                int rIdx = (uIdx + 11 + k) % normalAccounts;
                String rBank = (rng.nextDouble() < 0.70) ? uBank : BANKS[rIdx % BANK_COUNT];
                events.add(new SimEvent(new TransferEdge(u, "NORM_" + rIdx, uBank, rBank, totalOut / outCount, t + k * 5L),
                        0, TrafficGroup.CASUAL_RESPENDER, "CASUAL_FWD"));
            }
        }

        // ~4.5% Hard Negative — Payroll / Business Disbursements (~6,075 transfers)
        // Outgoing bursts across multiple banks with NO preceding fan-in pass-through
        int payrollBursts = 405;
        for (int b = 0; b < payrollBursts; b++) {
            int pIdx = b % payrollAccounts;
            String payer = "PAYROLL_" + pIdx;
            String pBank = BANKS[pIdx % BANK_COUNT];
            long burstStart = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * (TIMELINE_DURATION_SEC - 3600));
            int recipients = 10 + rng.nextInt(11); // 10-20 salaries/vendors
            for (int r = 0; r < recipients; r++) {
                String emp = "EMP_" + ((b * 31 + r) % 2500);
                String empBank = BANKS[rng.nextInt(BANK_COUNT)];
                double amt = 12_000.0 + rng.nextDouble() * 73_000.0;
                long ts = burstStart + r * (2L + rng.nextInt(10));
                events.add(new SimEvent(new TransferEdge(payer, emp, pBank, empBank, amt, ts),
                        0, TrafficGroup.PAYROLL_DISBURSEMENT, "PAYROLL"));
            }
        }

        // ~2% Hard Negative — Legitimate Large Payouts (~2,700 transfers)
        // Clean ₹50,000-₹3,00,000 transfers without rapid relay behavior
        int largePayoutCount = 2_700;
        for (int i = 0; i < largePayoutCount; i++) {
            int lpIdx = rng.nextInt(largePayoutAccounts);
            String sender = "BIZ_LP_" + lpIdx;
            String receiver = "VENDOR_LP_" + rng.nextInt(400);
            String sBank = BANKS[lpIdx % BANK_COUNT];
            String rBank = BANKS[rng.nextInt(BANK_COUNT)];
            double amt = 50_000.0 + rng.nextDouble() * 250_000.0;
            long ts = TIMELINE_START_EPOCH + (long) (rng.nextDouble() * TIMELINE_DURATION_SEC);
            events.add(new SimEvent(new TransferEdge(sender, receiver, sBank, rBank, amt, ts),
                    0, TrafficGroup.LEGIT_LARGE_PAYOUT, "LEGIT_LARGE"));
        }

        // ~1.5% Mule Attacks (~2,200+ transfers across 4+ randomized typologies & broadened delays/banks/skimming)
        int totalMuleEpisodes = 280;
        for (int ep = 0; ep < totalMuleEpisodes; ep++) {
            long epStart = TIMELINE_START_EPOCH + 3600 + (long) (rng.nextDouble() * (TIMELINE_DURATION_SEC - 7200));
            boolean isTestWindow = epStart >= VAL_END_EPOCH;
            boolean useRecycled = rng.nextDouble() < 0.25;
            String muleTag = useRecycled ? ("RECYCLED_MULE_" + (ep % recycledMules)) : ("DORM_MULE_" + ep);
            int typology = ep % 4;

            if (typology == 0) {
                addSmurfingEpisode(events, rng, ep, muleTag, epStart, isTestWindow);
            } else if (typology == 1) {
                addFastRelayEpisode(events, rng, ep, muleTag, epStart, isTestWindow);
            } else if (typology == 2) {
                addBurstSplitEpisode(events, rng, ep, muleTag, epStart, isTestWindow);
            } else {
                addShortCycleEpisode(events, rng, ep, muleTag, epStart, isTestWindow);
            }
        }

        return events;
    }

    private static void addSmurfingEpisode(
            List<SimEvent> events, Random rng, int ep, String mule, long startTs, boolean isTestWindow) {
        int chunks = isTestWindow ? (5 + rng.nextInt(14)) : (4 + rng.nextInt(15)); // train/val: 4-18, test: 5-18
        int outHops = isTestWindow ? (3 + rng.nextInt(5)) : (2 + rng.nextInt(5));  // test: 3-7, train/val: 2-6
        String muleBank = BANKS[ep % BANK_COUNT];

        double totalIn = 0.0;
        long t = startTs;
        for (int i = 0; i < chunks; i++) {
            String src = "SM_SRC_" + ep + "_" + i;
            String srcBank = BANKS[(ep + 1 + i) % BANK_COUNT];
            // Overlap chunk amounts with normal traffic (₹2,000-₹25,000)
            double chunkAmt = isTestWindow
                    ? (2_000.0 + rng.nextDouble() * 23_000.0)
                    : (2_000.0 + rng.nextDouble() * 20_000.0);
            totalIn += chunkAmt;
            t += 1 + rng.nextInt(15);
            // Label outbound mule hops only; receiving fan-in alone is labeled 0
            events.add(new SimEvent(new TransferEdge(src, mule, srcBank, muleBank, chunkAmt, t),
                    0, TrafficGroup.MULE_ATTACK, "SMURF_IN"));
        }

        double forwardRatio = 0.70 + rng.nextDouble() * 0.29;
        double totalOut = totalIn * forwardRatio;
        long outDelay = isTestWindow ? (rng.nextInt(4)) : (1 + rng.nextInt(240));
        t += outDelay;
        boolean lowBankMode = (ep % 5 == 0); // 20% constrained to 1-2 banks
        String altBank = BANKS[(ep + 1) % BANK_COUNT];
        for (int j = 0; j < outHops; j++) {
            String dst = "SM_DST_" + ep + "_" + j;
            String dstBank = lowBankMode ? ((j % 2 == 0) ? muleBank : altBank) : BANKS[(ep + 1 + j) % BANK_COUNT];
            double outAmt = Math.min(25_000.0, Math.max(2_000.0, totalOut / outHops));
            t += rng.nextInt(15);
            events.add(new SimEvent(new TransferEdge(mule, dst, muleBank, dstBank, outAmt, t),
                    1, TrafficGroup.MULE_ATTACK, "SMURF_OUT"));
        }
    }

    private static void addFastRelayEpisode(
            List<SimEvent> events, Random rng, int ep, String firstMule, long startTs, boolean isTestWindow) {
        int hops = isTestWindow ? (3 + rng.nextInt(2)) : (2 + rng.nextInt(3)); // 2-4 hops
        double amt = isTestWindow
                ? (75_000.0 + rng.nextDouble() * 475_000.0)
                : (60_000.0 + rng.nextDouble() * 390_000.0);
        String origin = "RELAY_ORIG_" + ep;
        String prev = firstMule;
        String prevBank = BANKS[ep % BANK_COUNT];
        long t = startTs;

        // Initial deposit (indistinguishable single inbound -> label 0)
        events.add(new SimEvent(new TransferEdge(origin, prev, BANKS[(ep + 1) % BANK_COUNT], prevBank, amt, t),
                0, TrafficGroup.MULE_ATTACK, "RELAY_INIT"));

        // Cover 0-3s bot relays, 180-1650s slower in-window relays, and 0.40-0.70 partial skimming
        boolean slowRelay = (ep % 3 == 1);
        boolean skimRelay = (ep % 3 == 2);
        for (int h = 1; h <= hops; h++) {
            long hopDelay = slowRelay
                    ? (180 + rng.nextInt(1471)) // 180-1650s slower in-window
                    : (rng.nextInt(4) + rng.nextInt(120)); // 0-123s fast/bot
            t += hopDelay;
            double decay = skimRelay ? (0.40 + rng.nextDouble() * 0.30) : (0.85 + rng.nextDouble() * 0.14);
            amt *= decay;
            String next = "RELAY_HOP_" + ep + "_" + h;
            String nextBank = BANKS[(ep + h + 1) % BANK_COUNT];
            events.add(new SimEvent(new TransferEdge(prev, next, prevBank, nextBank, amt, t),
                    1, TrafficGroup.MULE_ATTACK, "RELAY_HOP"));
            prev = next;
            prevBank = nextBank;
        }
    }

    private static void addBurstSplitEpisode(
            List<SimEvent> events, Random rng, int ep, String mule, long startTs, boolean isTestWindow) {
        int splits = isTestWindow ? (5 + rng.nextInt(8)) : (4 + rng.nextInt(7)); // 4-12 chunks
        // Overlap outbound split chunks with ₹2,000-₹25,000 normal traffic
        double chunkTarget = isTestWindow
                ? (2_500.0 + rng.nextDouble() * 22_500.0)
                : (2_000.0 + rng.nextDouble() * 20_000.0);
        double forwardFrac = (ep % 3 == 0)
                ? (0.40 + rng.nextDouble() * 0.30) // partial skimming 0.40-0.70
                : (0.75 + rng.nextDouble() * 0.24);
        double inAmt = (chunkTarget * splits) / forwardFrac;
        String src = "BS_SRC_" + ep;
        String srcBank = BANKS[(ep + 2) % BANK_COUNT];
        String muleBank = BANKS[ep % BANK_COUNT];
        long t = startTs;

        events.add(new SimEvent(new TransferEdge(src, mule, srcBank, muleBank, inAmt, t),
                0, TrafficGroup.MULE_ATTACK, "BURST_IN"));

        long delay = (ep % 4 == 0) ? (180 + rng.nextInt(1471)) : rng.nextInt(120);
        t += delay;
        boolean lowBankMode = (ep % 5 == 0);
        String altBank = BANKS[(ep + 1) % BANK_COUNT];
        for (int k = 0; k < splits; k++) {
            String dst = "BS_DST_" + ep + "_" + k;
            String dstBank = lowBankMode ? ((k % 2 == 0) ? muleBank : altBank) : BANKS[(ep + 1 + k) % BANK_COUNT];
            t += rng.nextInt(10);
            events.add(new SimEvent(new TransferEdge(mule, dst, muleBank, dstBank, chunkTarget, t),
                    1, TrafficGroup.MULE_ATTACK, "BURST_SPLIT_OUT"));
        }
    }

    private static void addShortCycleEpisode(
            List<SimEvent> events, Random rng, int ep, String nodeA, long startTs, boolean isTestWindow) {
        String nodeB = "CYC_B_" + ep;
        String nodeC = "CYC_C_" + ep;
        String bA = BANKS[ep % BANK_COUNT];
        String bB = BANKS[(ep + 1) % BANK_COUNT];
        String bC = BANKS[(ep + 2) % BANK_COUNT];

        double amt = isTestWindow
                ? (50_000.0 + rng.nextDouble() * 250_000.0)
                : (40_000.0 + rng.nextDouble() * 220_000.0);
        long t = startTs;

        // Seed A with inbound, then A -> B -> C -> A
        events.add(new SimEvent(new TransferEdge("CYC_SEED_" + ep, nodeA, bC, bA, amt * 1.05, t),
                0, TrafficGroup.MULE_ATTACK, "CYCLE_SEED"));
        t += 5 + rng.nextInt(60);
        events.add(new SimEvent(new TransferEdge(nodeA, nodeB, bA, bB, amt, t),
                1, TrafficGroup.MULE_ATTACK, "CYCLE_HOP1"));
        t += 5 + rng.nextInt(60);
        events.add(new SimEvent(new TransferEdge(nodeB, nodeC, bB, bC, amt * 0.96, t),
                1, TrafficGroup.MULE_ATTACK, "CYCLE_HOP2"));
        t += 5 + rng.nextInt(60);
        events.add(new SimEvent(new TransferEdge(nodeC, nodeA, bC, bA, amt * 0.92, t),
                1, TrafficGroup.MULE_ATTACK, "CYCLE_CLOSE"));
    }

    private static Booster trainBooster(DMatrix dTrain, DMatrix dVal, List<ScoredSample> trainSamples)
            throws XGBoostError {
        long pos = trainSamples.stream().filter(s -> s.label() == 1).count();
        long neg = trainSamples.size() - pos;
        double rawRatio = (pos > 0) ? (double) neg / pos : 1.0;
        double scalePosWeight = Math.min(7.5, Math.max(5.0, Math.sqrt(rawRatio)));

        Map<String, Object> params = new HashMap<>();
        params.put("objective", "binary:logistic");
        params.put("eval_metric", "logloss");
        params.put("tree_method", "hist");
        params.put("max_depth", 5);
        params.put("eta", 0.05);
        params.put("subsample", 0.8);
        params.put("colsample_bytree", 0.8);
        params.put("reg_lambda", 6.0);
        params.put("min_child_weight", 10.0);
        params.put("scale_pos_weight", scalePosWeight);
        params.put("nthread", Runtime.getRuntime().availableProcessors());

        System.out.printf(Locale.US, "%nTraining XGBoost (pos=%d, neg=%d, scale_pos_weight=%.2f)...%n",
                pos, neg, scalePosWeight);

        Map<String, DMatrix> watches = new LinkedHashMap<>();
        watches.put("train", dTrain);
        watches.put("val", dVal);

        return XGBoost.train(dTrain, params, NUM_ROUNDS, watches, null, null, null, EARLY_STOPPING_ROUNDS);
    }

    private static void printVerificationGates(
            Booster booster, List<ScoredSample> testSamples, float[] testPreds) throws XGBoostError {
        // Gate 1: Per-Group Hard-Negative False Freeze Rate at 0.85
        System.out.println("\n=== Gate 1: Held-Out Test Per-Group Hard-Negative FPR @ 0.85 (FREEZE) ===");
        long overallNeg = 0L;
        long overallFp = 0L;
        for (TrafficGroup grp : TrafficGroup.values()) {
            if (grp == TrafficGroup.MULE_ATTACK) {
                continue;
            }
            long grpTotal = 0L;
            long grpFpFreeze = 0L;
            long grpFpWatch = 0L;
            for (int i = 0; i < testSamples.size(); i++) {
                ScoredSample s = testSamples.get(i);
                if (s.group() == grp && s.label() == 0) {
                    grpTotal++;
                    if (testPreds[i] >= FREEZE_THRESHOLD) grpFpFreeze++;
                    if (testPreds[i] >= WATCH_THRESHOLD) grpFpWatch++;
                }
            }
            overallNeg += grpTotal;
            overallFp += grpFpFreeze;
            double fprFreeze = (grpTotal > 0) ? (double) grpFpFreeze / grpTotal : 0.0;
            double fprWatch = (grpTotal > 0) ? (double) grpFpWatch / grpTotal : 0.0;
            System.out.printf(Locale.US, "  %-34s total=%6d, FP@0.85=%4d (FPR=%.4f%%), FP@0.60=%4d (FPR=%.4f%%)%n",
                    grp.displayName, grpTotal, grpFpFreeze, fprFreeze * 100.0, grpFpWatch, fprWatch * 100.0);
        }
        double overallFpr = (overallNeg > 0) ? (double) overallFp / overallNeg : 0.0;
        System.out.printf(Locale.US, "  OVERALL BENIGN FPR @ 0.85 = %.4f%% (%d / %d)%n",
                overallFpr * 100.0, overallFp, overallNeg);

        // Gate 2: Unseen Mule Recall & Precision at 0.60 & 0.85 + PR-AUC
        float[] testLabels = new float[testSamples.size()];
        for (int i = 0; i < testSamples.size(); i++) {
            testLabels[i] = testSamples.get(i).label();
        }
        double prAuc = computePrAuc(testLabels, testPreds);

        System.out.println("\n=== Gate 2: Held-Out Test Mule Detection (Unseen Attack Shapes) ===");
        System.out.printf(Locale.US, "  PR-AUC = %.4f%n", prAuc);
        printThresholdMetrics("WATCH", WATCH_THRESHOLD, testSamples, testPreds);
        printThresholdMetrics("FREEZE", FREEZE_THRESHOLD, testSamples, testPreds);

        // Gate 3: TreeSHAP Sanity Audit on representative flagged mule edges
        System.out.println("\n=== Gate 3: TreeSHAP Sanity Audit (Flagged Mule Test Edges) ===");
        String[] targetTypologies = {"SMURF_OUT", "RELAY_HOP", "BURST_SPLIT_OUT", "CYCLE_CLOSE"};
        for (String typ : targetTypologies) {
            int bestIdx = -1;
            float bestScore = -1.0f;
            for (int i = 0; i < testSamples.size(); i++) {
                ScoredSample s = testSamples.get(i);
                if (s.label() == 1 && typ.equals(s.typology()) && testPreds[i] > bestScore) {
                    bestScore = testPreds[i];
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                printTreeShapForSample(booster, typ, testSamples.get(bestIdx).features(), bestScore);
            }
        }
    }

    private static void printThresholdMetrics(
            String tier, double threshold, List<ScoredSample> samples, float[] preds) {
        long tp = 0L, fp = 0L, fn = 0L, tn = 0L;
        for (int i = 0; i < samples.size(); i++) {
            boolean predPos = preds[i] >= threshold;
            boolean actualPos = samples.get(i).label() == 1;
            if (predPos && actualPos) tp++;
            else if (predPos) fp++;
            else if (actualPos) fn++;
            else tn++;
        }
        double precision = (tp + fp > 0) ? (double) tp / (tp + fp) : 0.0;
        double recall = (tp + fn > 0) ? (double) tp / (tp + fn) : 0.0;
        double fpr = (fp + tn > 0) ? (double) fp / (fp + tn) : 0.0;
        System.out.printf(Locale.US, "  %-6s (>= %.2f): Precision=%.4f, Recall=%.4f, FPR=%.4f%% (TP=%d, FP=%d, FN=%d)%n",
                tier, threshold, precision, recall, fpr * 100.0, tp, fp, fn);
    }

    private static void printTreeShapForSample(
            Booster booster, String label, float[] features, float score) throws XGBoostError {
        DMatrix dm = new DMatrix(features, 1, FeatureVector.FEATURE_COUNT, Float.NaN);
        try {
            float[] shap = booster.predictContrib(dm, 0)[0];
            List<ShapEntry> entries = new ArrayList<>(FeatureVector.FEATURE_COUNT);
            for (int i = 0; i < FeatureVector.FEATURE_COUNT; i++) {
                entries.add(new ShapEntry(FeatureVector.FEATURE_NAMES[i], shap[i], features[i]));
            }
            List<ShapEntry> topPos = entries.stream()
                    .filter(e -> e.shap() > 0.0f)
                    .sorted(Comparator.comparingDouble(ShapEntry::shap).reversed())
                    .limit(3)
                    .toList();
            List<ShapEntry> topNeg = entries.stream()
                    .filter(e -> e.shap() < 0.0f)
                    .sorted(Comparator.comparingDouble(ShapEntry::shap))
                    .limit(3)
                    .toList();

            System.out.printf(Locale.US, "  [%s] score=%.4f%n", label, score);
            System.out.println("    Top 3 (+): " + formatShap(topPos));
            System.out.println("    Top 3 (-): " + formatShap(topNeg));
        } finally {
            dm.dispose();
        }
    }

    private static String formatShap(List<ShapEntry> list) {
        if (list.isEmpty()) return "(none)";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            ShapEntry e = list.get(i);
            if (i > 0) sb.append(" | ");
            sb.append(String.format(Locale.US, "%s(shap=%+.4f, val=%.2f)", e.name(), e.shap(), e.value()));
        }
        return sb.toString();
    }

    private static DMatrix toDMatrix(List<ScoredSample> samples) throws XGBoostError {
        int nrow = samples.size();
        float[] flat = new float[nrow * FeatureVector.FEATURE_COUNT];
        float[] labels = new float[nrow];
        for (int i = 0; i < nrow; i++) {
            ScoredSample s = samples.get(i);
            System.arraycopy(s.features(), 0, flat, i * FeatureVector.FEATURE_COUNT, FeatureVector.FEATURE_COUNT);
            labels[i] = s.label();
        }
        DMatrix dm = new DMatrix(flat, nrow, FeatureVector.FEATURE_COUNT, Float.NaN);
        dm.setLabel(labels);
        return dm;
    }

    private static void printSplitStats(String name, List<ScoredSample> samples) {
        long pos = samples.stream().filter(s -> s.label() == 1).count();
        System.out.printf(Locale.US, "Split %-5s: total=%6d, pos=%4d (%.2f%%)%n",
                name, samples.size(), pos, (samples.isEmpty() ? 0.0 : 100.0 * pos / samples.size()));
    }

    private static float[] flatten(float[][] matrix) {
        float[] out = new float[matrix.length];
        for (int i = 0; i < matrix.length; i++) {
            out[i] = matrix[i][0];
        }
        return out;
    }

    private static double computePrAuc(float[] labels, float[] scores) {
        int n = labels.length;
        Integer[] order = new Integer[n];
        long totalPos = 0L;
        for (int i = 0; i < n; i++) {
            order[i] = i;
            if (labels[i] >= 0.5f) {
                totalPos++;
            }
        }
        if (totalPos == 0L) {
            return 0.0;
        }
        java.util.Arrays.sort(order, (a, b) -> Float.compare(scores[b], scores[a]));

        long tp = 0L;
        long fp = 0L;
        double prevRecall = 0.0;
        double ap = 0.0;
        for (int idx : order) {
            if (labels[idx] >= 0.5f) {
                tp++;
                double recall = (double) tp / totalPos;
                double precision = (double) tp / (tp + fp);
                ap += (recall - prevRecall) * precision;
                prevRecall = recall;
            } else {
                fp++;
            }
        }
        return ap;
    }

    private static void disposeQuietly(DMatrix dm) {
        if (dm != null) {
            dm.dispose();
        }
    }
}
