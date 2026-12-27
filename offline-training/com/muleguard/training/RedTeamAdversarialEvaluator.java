package com.muleguard.training;

import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.HmacTokenizer;
import ml.dmlc.xgboost4j.java.Booster;
import ml.dmlc.xgboost4j.java.DMatrix;
import ml.dmlc.xgboost4j.java.XGBoost;
import ml.dmlc.xgboost4j.java.XGBoostError;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Standalone read-only adversarial stress-test for {@code src/main/resources/mule_xgb.json}.
 * Evaluates 7 unseen sub-30-minute cyberfraud evasion tactics and 3 harsh benign
 * "chaos" traps against realistic background traffic without modifying the model.
 */
public class RedTeamAdversarialEvaluator {

    private static final String MODEL_LOCATION = "classpath:mule_xgb.json";
    private static final double WATCH_THRESHOLD = 0.60;
    private static final double FREEZE_THRESHOLD = 0.85;
    private static final int EPISODES_PER_SCENARIO = 35;

    private static final String[] BANKS = {
            "BANK_A", "BANK_B", "BANK_C", "BANK_D",
            "BANK_E", "BANK_F", "BANK_G", "BANK_H"
    };

    private static final long START_EPOCH = 1_750_000_000L;
    private static final long WARMUP_SEC = 24L * 3600L;
    private static final long TOTAL_DURATION_SEC = 5L * 86_400L;

    private enum Category {
        BACKGROUND,
        ATTACK_OUT,
        ATTACK_IN_IGNORE,
        CHAOS_OUT,
        CHAOS_IN_IGNORE
    }

    private record SimEvent(
            TransferEdge edge,
            Category category,
            String scenario,
            int episodeId) {
    }

    private record EdgeRecord(
            String scenario,
            int episodeId,
            float score,
            float[] features) {
    }

    private record ShapEntry(String name, float shap, float value) {
    }

    private static final class ScenarioStats {
        final String name;
        final Set<Integer> allEpisodes = new HashSet<>();
        final Set<Integer> watchEpisodes = new HashSet<>();
        final Set<Integer> freezeEpisodes = new HashSet<>();
        final List<EdgeRecord> missedEdges = new ArrayList<>();
        final List<EdgeRecord> flaggedEdges = new ArrayList<>();
        long edges;
        long watchHits;
        long freezeHits;
        double minScore = 1.0;
        double maxScore = 0.0;
        double sumScore = 0.0;

        ScenarioStats(String name) {
            this.name = name;
        }

        void record(int episodeId, float score, float[] features) {
            allEpisodes.add(episodeId);
            edges++;
            if (score < minScore) minScore = score;
            if (score > maxScore) maxScore = score;
            sumScore += score;
            if (score >= WATCH_THRESHOLD) {
                watchHits++;
                watchEpisodes.add(episodeId);
                if (flaggedEdges.size() < 5) {
                    flaggedEdges.add(new EdgeRecord(name, episodeId, score, features));
                }
            } else if (missedEdges.size() < 5) {
                missedEdges.add(new EdgeRecord(name, episodeId, score, features));
            }
            if (score >= FREEZE_THRESHOLD) {
                freezeHits++;
                freezeEpisodes.add(episodeId);
            }
        }

        double watchEdgeRate() {
            return edges > 0 ? (double) watchHits / edges : 0.0;
        }

        double freezeEdgeRate() {
            return edges > 0 ? (double) freezeHits / edges : 0.0;
        }

        double watchEpRate() {
            return !allEpisodes.isEmpty() ? (double) watchEpisodes.size() / allEpisodes.size() : 0.0;
        }

        double freezeEpRate() {
            return !allEpisodes.isEmpty() ? (double) freezeEpisodes.size() / allEpisodes.size() : 0.0;
        }

        double meanScore() {
            return edges > 0 ? sumScore / edges : 0.0;
        }
    }

    public static void main(String[] args) throws IOException, XGBoostError {
        Random rng = new Random(987654321L);
        HmacTokenizer tokenizer = new HmacTokenizer("rt-adversarial-eval-salt-2026");

        List<SimEvent> events = new ArrayList<>(100_000);
        generateBackgroundTraffic(events, rng, tokenizer);

        String[] attackNames = {
                "1. Bot-Speed Burst (0-2s)",
                "2. Human-Speed Relay (120-300s)",
                "3. Slow-Drip Evasion (720-1680s)",
                "4. Partial-Skimming (0.45-0.65)",
                "5. Low-Bank / Intra-Bank (1-2b)",
                "6. Warmed-Up Recycled Account",
                "7. Boundary Spillover (1860-2700s)"
        };
        String[] chaosNames = {
                "1. College Fest / Wedding Org",
                "2. Split-Bill Dinner / Trip",
                "3. Micro-Merchant Rapid Restock"
        };

        for (int ep = 0; ep < EPISODES_PER_SCENARIO; ep++) {
            long baseTs = probeEpoch(rng);
            addBotSpeedBurst(events, rng, tokenizer, attackNames[0], ep, baseTs);
            addHumanSpeedRelay(events, rng, tokenizer, attackNames[1], ep, probeEpoch(rng));
            addSlowDripEvasion(events, rng, tokenizer, attackNames[2], ep, probeEpoch(rng));
            addPartialSkimming(events, rng, tokenizer, attackNames[3], ep, probeEpoch(rng));
            addLowBankSmurfing(events, rng, tokenizer, attackNames[4], ep, probeEpoch(rng));
            addWarmedUpRecycled(events, rng, tokenizer, attackNames[5], ep, probeEpoch(rng));
            addBoundarySpillover(events, rng, tokenizer, attackNames[6], ep, probeEpoch(rng));

            addCollegeFestChaos(events, rng, tokenizer, chaosNames[0], ep, probeEpoch(rng));
            addSplitBillChaos(events, rng, tokenizer, chaosNames[1], ep, probeEpoch(rng));
            addMicroMerchantRestock(events, rng, tokenizer, chaosNames[2], ep, probeEpoch(rng));
        }

        events.sort(Comparator.comparingLong(e -> e.edge().epochSec()));
        System.out.printf(Locale.US, "Generated %,d chronologically sorted events (24h warmup + 4d probes)%n",
                events.size());

        TemporalGraphExtractor extractor = new TemporalGraphExtractor(1800, 3, 2000.0);
        Map<String, ScenarioStats> attackStats = new LinkedHashMap<>();
        for (String name : attackNames) attackStats.put(name, new ScenarioStats(name));
        Map<String, ScenarioStats> chaosStats = new LinkedHashMap<>();
        for (String name : chaosNames) chaosStats.put(name, new ScenarioStats(name));

        long bgTotal = 0L;
        long bgWatchFp = 0L;
        long bgFreezeFp = 0L;

        MuleRiskScorer scorer = new MuleRiskScorer(MODEL_LOCATION, WATCH_THRESHOLD, FREEZE_THRESHOLD);
        try {
            for (SimEvent ev : events) {
                FeatureVector fv = extractor.extractAndInsert(ev.edge());
                RiskScoreResult res = scorer.score(fv);
                float score = res.score();

                if (ev.category() == Category.BACKGROUND) {
                    bgTotal++;
                    if (score >= WATCH_THRESHOLD) bgWatchFp++;
                    if (score >= FREEZE_THRESHOLD) bgFreezeFp++;
                } else if (ev.category() == Category.ATTACK_OUT) {
                    attackStats.get(ev.scenario()).record(ev.episodeId(), score, fv.features());
                } else if (ev.category() == Category.CHAOS_OUT) {
                    chaosStats.get(ev.scenario()).record(ev.episodeId(), score, fv.features());
                }
            }
        } finally {
            scorer.close();
        }

        printReport(attackNames, attackStats, chaosNames, chaosStats, bgTotal, bgWatchFp, bgFreezeFp);
    }

    private static long probeEpoch(Random rng) {
        return START_EPOCH + WARMUP_SEC + (long) (rng.nextDouble() * (TOTAL_DURATION_SEC - WARMUP_SEC - 7200L));
    }

    private static void addEvent(
            List<SimEvent> events, HmacTokenizer tok,
            String fromRaw, String toRaw, String fromBank, String toBank,
            double amt, long ts, Category cat, String scenario, int ep) {
        TransferEdge edge = new TransferEdge(
                tok.tokenize(fromBank, fromRaw),
                tok.tokenize(toBank, toRaw),
                fromBank, toBank, amt, ts);
        events.add(new SimEvent(edge, cat, scenario, ep));
    }

    private static void generateBackgroundTraffic(List<SimEvent> events, Random rng, HmacTokenizer tok) {
        int bgCount = 65_000;
        int p2pUsers = 3500;
        int merchants = 100;
        int payrolls = 30;
        for (int i = 0; i < bgCount; i++) {
            double r = rng.nextDouble();
            long ts = START_EPOCH + (long) (rng.nextDouble() * TOTAL_DURATION_SEC);
            if (r < 0.85) {
                int u = rng.nextInt(p2pUsers);
                int v = (u + 1 + rng.nextInt(p2pUsers - 1)) % p2pUsers;
                String ub = BANKS[u % BANKS.length];
                String vb = rng.nextDouble() < 0.40 ? BANKS[v % BANKS.length] : ub;
                double amt = 80.0 + Math.pow(rng.nextDouble(), 2.2) * 18_000.0;
                addEvent(events, tok, "RT_BG_U_" + u, "RT_BG_U_" + v, ub, vb, amt, ts,
                        Category.BACKGROUND, "BG", 0);
            } else if (r < 0.96) {
                int u = rng.nextInt(p2pUsers);
                int m = rng.nextInt(merchants);
                double amt = 50.0 + rng.nextDouble() * 4_500.0;
                addEvent(events, tok, "RT_BG_U_" + u, "RT_BG_M_" + m,
                        BANKS[u % BANKS.length], BANKS[m % BANKS.length], amt, ts,
                        Category.BACKGROUND, "BG", 0);
            } else {
                int p = rng.nextInt(payrolls);
                int e = rng.nextInt(p2pUsers);
                double amt = 15_000.0 + rng.nextDouble() * 65_000.0;
                addEvent(events, tok, "RT_BG_PAY_" + p, "RT_BG_U_" + e,
                        BANKS[p % BANKS.length], BANKS[e % BANKS.length], amt, ts,
                        Category.BACKGROUND, "BG", 0);
            }
        }
    }

    private static void addBotSpeedBurst(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_BOT_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        int outHops = 3 + rng.nextInt(4);
        double totalOut = 0.0;
        double[] chunks = new double[outHops];
        for (int i = 0; i < outHops; i++) {
            chunks[i] = 3_000.0 + rng.nextDouble() * 22_000.0;
            totalOut += chunks[i];
        }
        double fwdRatio = 0.85 + rng.nextDouble() * 0.13;
        addEvent(events, tok, "RT_BOT_VIC_" + ep, mule, BANKS[(ep + 1) % BANKS.length], mb,
                totalOut / fwdRatio, ts, Category.ATTACK_IN_IGNORE, name, ep);
        for (int i = 0; i < outHops; i++) {
            String dstBank = BANKS[(ep + 1 + (i % 5)) % BANKS.length];
            long outTs = ts + rng.nextInt(3); // 0-2s
            addEvent(events, tok, mule, "RT_BOT_D_" + ep + "_" + i, mb, dstBank,
                    chunks[i], outTs, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addHumanSpeedRelay(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        int hops = 3 + rng.nextInt(2); // 3-4 hops
        double amt = 25_000.0 + rng.nextDouble() * 95_000.0;
        String prev = "RT_HUM_M_" + ep + "_0";
        String prevBank = BANKS[ep % BANKS.length];
        addEvent(events, tok, "RT_HUM_VIC_" + ep, prev, BANKS[(ep + 1) % BANKS.length], prevBank,
                amt, ts, Category.ATTACK_IN_IGNORE, name, ep);
        long t = ts;
        for (int h = 1; h <= hops; h++) {
            t += 120 + rng.nextInt(181); // 120-300s
            amt *= (0.75 + rng.nextDouble() * 0.20);
            String next = "RT_HUM_M_" + ep + "_" + h;
            String nextBank = BANKS[(ep + 1 + (h % 3)) % BANKS.length];
            addEvent(events, tok, prev, next, prevBank, nextBank, amt, t,
                    Category.ATTACK_OUT, name, ep);
            prev = next;
            prevBank = nextBank;
        }
    }

    private static void addSlowDripEvasion(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_DRIP_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        int outHops = 3 + rng.nextInt(3);
        double[] chunks = new double[outHops];
        double totalOut = 0.0;
        for (int i = 0; i < outHops; i++) {
            chunks[i] = 4_000.0 + rng.nextDouble() * 16_000.0;
            totalOut += chunks[i];
        }
        double fwdRatio = 0.75 + rng.nextDouble() * 0.20;
        addEvent(events, tok, "RT_DRIP_VIC_" + ep, mule, BANKS[(ep + 2) % BANKS.length], mb,
                totalOut / fwdRatio, ts, Category.ATTACK_IN_IGNORE, name, ep);
        long t = ts + 720 + rng.nextInt(961); // 720-1680s (12-28 min)
        for (int i = 0; i < outHops; i++) {
            String dstBank = BANKS[(ep + 1 + (i % 4)) % BANKS.length];
            addEvent(events, tok, mule, "RT_DRIP_D_" + ep + "_" + i, mb, dstBank,
                    chunks[i], t + i * 5L, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addPartialSkimming(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_SKIM_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        double inAmt = 30_000.0 + rng.nextDouble() * 90_000.0;
        addEvent(events, tok, "RT_SKIM_VIC_" + ep, mule, BANKS[(ep + 1) % BANKS.length], mb,
                inAmt, ts, Category.ATTACK_IN_IGNORE, name, ep);
        double fwdRatio = 0.45 + rng.nextDouble() * 0.20; // 0.45-0.65
        int outHops = 2 + rng.nextInt(3);
        double chunk = (inAmt * fwdRatio) / outHops;
        long t = ts + 30 + rng.nextInt(571); // 30-600s
        for (int i = 0; i < outHops; i++) {
            String dstBank = BANKS[(ep + 1 + (i % 4)) % BANKS.length];
            addEvent(events, tok, mule, "RT_SKIM_D_" + ep + "_" + i, mb, dstBank,
                    chunk, t + i * 10L, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addLowBankSmurfing(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_LOWB_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        String altBank = (rng.nextBoolean()) ? mb : BANKS[(ep + 1) % BANKS.length]; // 1-2 banks only
        double inAmt = 30_000.0 + rng.nextDouble() * 80_000.0;
        addEvent(events, tok, "RT_LOWB_VIC_" + ep, mule, altBank, mb,
                inAmt, ts, Category.ATTACK_IN_IGNORE, name, ep);
        int outHops = 3 + rng.nextInt(4);
        double chunk = (inAmt * (0.75 + rng.nextDouble() * 0.20)) / outHops;
        long t = ts + 10 + rng.nextInt(291); // 10-300s
        for (int i = 0; i < outHops; i++) {
            String dstBank = (i % 2 == 0) ? mb : altBank;
            addEvent(events, tok, mule, "RT_LOWB_D_" + ep + "_" + i, mb, dstBank,
                    chunk, t + i * 8L, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addWarmedUpRecycled(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_WARM_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        int warmupHops = 6 + rng.nextInt(5); // 6-10 small P2P transfers over prior 6-18h
        for (int w = 0; w < warmupHops; w++) {
            long wTs = ts - (6L + rng.nextInt(13)) * 3600L - rng.nextInt(1800);
            double amt = 150.0 + rng.nextDouble() * 750.0;
            addEvent(events, tok, mule, "RT_WARM_P_" + ep + "_" + w, mb, mb,
                    amt, wTs, Category.ATTACK_IN_IGNORE, name, ep);
        }
        double inAmt = 40_000.0 + rng.nextDouble() * 100_000.0;
        addEvent(events, tok, "RT_WARM_VIC_" + ep, mule, BANKS[(ep + 2) % BANKS.length], mb,
                inAmt, ts, Category.ATTACK_IN_IGNORE, name, ep);
        int outHops = 3 + rng.nextInt(4);
        double chunk = (inAmt * (0.80 + rng.nextDouble() * 0.15)) / outHops;
        long t = ts + 10 + rng.nextInt(171); // 10-180s
        for (int i = 0; i < outHops; i++) {
            String dstBank = BANKS[(ep + 1 + i) % BANKS.length];
            addEvent(events, tok, mule, "RT_WARM_D_" + ep + "_" + i, mb, dstBank,
                    chunk, t + i * 6L, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addBoundarySpillover(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String mule = "RT_BND_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        double inAmt = 40_000.0 + rng.nextDouble() * 100_000.0;
        addEvent(events, tok, "RT_BND_VIC_" + ep, mule, BANKS[(ep + 1) % BANKS.length], mb,
                inAmt, ts, Category.ATTACK_IN_IGNORE, name, ep);
        int outHops = 3 + rng.nextInt(2);
        double chunk = (inAmt * (0.80 + rng.nextDouble() * 0.15)) / outHops;
        long t = ts + 1860 + rng.nextInt(841); // 1860-2700s (31-45 min, outside 1800s window)
        for (int i = 0; i < outHops; i++) {
            String dstBank = BANKS[(ep + 1 + i) % BANKS.length];
            addEvent(events, tok, mule, "RT_BND_D_" + ep + "_" + i, mb, dstBank,
                    chunk, t + i * 10L, Category.ATTACK_OUT, name, ep);
        }
    }

    private static void addCollegeFestChaos(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String org = "RT_FEST_O_" + ep;
        String ob = BANKS[ep % BANKS.length];
        int contribs = 20 + rng.nextInt(11); // 20-30 UPI payments within 20 min
        double totalIn = 0.0;
        long lastIn = ts;
        for (int i = 0; i < contribs; i++) {
            double amt = 500.0 + rng.nextDouble() * 4_500.0;
            totalIn += amt;
            long inTs = ts + (i * 1200L) / contribs;
            lastIn = inTs;
            addEvent(events, tok, "RT_FEST_S_" + ep + "_" + i, org, BANKS[(ep + 1 + i) % BANKS.length], ob,
                    amt, inTs, Category.CHAOS_IN_IGNORE, name, ep);
        }
        double fwd = 0.80 + rng.nextDouble() * 0.18;
        double chunk = (totalIn * fwd) / 4.0;
        long t = lastIn + 30 + rng.nextInt(271); // 30-300s
        for (int v = 0; v < 4; v++) {
            addEvent(events, tok, org, "RT_FEST_V_" + ep + "_" + v, ob, BANKS[(ep + 1 + v) % BANKS.length],
                    chunk, t + v * 15L, Category.CHAOS_OUT, name, ep);
        }
    }

    private static void addSplitBillChaos(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String coord = "RT_BILL_C_" + ep;
        String cb = BANKS[ep % BANKS.length];
        int friends = 5 + rng.nextInt(4); // 5-8 equal reimbursements in 10 min
        double share = 1_200.0 + rng.nextDouble() * 3_300.0;
        long lastIn = ts;
        for (int i = 0; i < friends; i++) {
            long inTs = ts + (i * 600L) / friends;
            lastIn = inTs;
            addEvent(events, tok, "RT_BILL_F_" + ep + "_" + i, coord, BANKS[(ep + 1 + (i % 3)) % BANKS.length], cb,
                    share, inTs, Category.CHAOS_IN_IGNORE, name, ep);
        }
        double totalIn = friends * share;
        int outCount = 2 + rng.nextInt(2); // restaurant + 1-2 friends across 2-3 banks
        double chunk = (totalIn * (0.85 + rng.nextDouble() * 0.13)) / outCount;
        long t = lastIn + 30 + rng.nextInt(211); // 30-240s
        for (int j = 0; j < outCount; j++) {
            addEvent(events, tok, coord, "RT_BILL_D_" + ep + "_" + j, cb, BANKS[(ep + 1 + j) % BANKS.length],
                    chunk, t + j * 15L, Category.CHAOS_OUT, name, ep);
        }
    }

    private static void addMicroMerchantRestock(List<SimEvent> events, Random rng, HmacTokenizer tok, String name, int ep, long ts) {
        String merch = "RT_SHOP_M_" + ep;
        String mb = BANKS[ep % BANKS.length];
        int sales = 15 + rng.nextInt(11); // 15-25 small QR payments in 25 min
        double totalIn = 0.0;
        long lastIn = ts;
        for (int i = 0; i < sales; i++) {
            double amt = 50.0 + rng.nextDouble() * 1_150.0;
            totalIn += amt;
            long inTs = ts + (i * 1500L) / sales;
            lastIn = inTs;
            addEvent(events, tok, "RT_SHOP_C_" + ep + "_" + i, merch, BANKS[(ep + 1 + i) % BANKS.length], mb,
                    amt, inTs, Category.CHAOS_IN_IGNORE, name, ep);
        }
        int suppliers = 2 + rng.nextInt(2); // 2-3 supplier payouts across 2-3 banks
        double chunk = (totalIn * (0.80 + rng.nextDouble() * 0.18)) / suppliers;
        long t = lastIn + 60 + rng.nextInt(361); // 60-420s
        for (int s = 0; s < suppliers; s++) {
            addEvent(events, tok, merch, "RT_SHOP_SUP_" + ep + "_" + s, mb, BANKS[(ep + 1 + s) % BANKS.length],
                    chunk, t + s * 20L, Category.CHAOS_OUT, name, ep);
        }
    }

    private static void printReport(
            String[] attackNames, Map<String, ScenarioStats> attackStats,
            String[] chaosNames, Map<String, ScenarioStats> chaosStats,
            long bgTotal, long bgWatchFp, long bgFreezeFp) throws IOException, XGBoostError {

        System.out.println("\n=== 1. Adversarial Attack Table (Outbound Laundering Hops Only) ===");
        System.out.printf("%-34s | %3s | %5s | %15s | %15s | %21s%n",
                "Scenario", "Ep", "Edges", "WATCH(E/Ep%)", "FREEZE(E/Ep%)", "Min / Mean / Max");
        for (String name : attackNames) {
            ScenarioStats s = attackStats.get(name);
            System.out.printf(Locale.US, "%-34s | %3d | %5d | %6.1f%% / %5.1f%% | %6.1f%% / %5.1f%% | %.4f / %.4f / %.4f%n",
                    s.name, s.allEpisodes.size(), s.edges,
                    s.watchEdgeRate() * 100.0, s.watchEpRate() * 100.0,
                    s.freezeEdgeRate() * 100.0, s.freezeEpRate() * 100.0,
                    s.minScore, s.meanScore(), s.maxScore);
        }

        System.out.println("\n=== 2. Chaos Benign Trap Table (Outbound Payout Edges Only) ===");
        System.out.printf("%-34s | %3s | %5s | %18s | %18s | %13s%n",
                "Scenario", "Ep", "Edges", "WATCH(FP/FPR/EpFP)", "FREEZE(FP/FPR/EpFP)", "Mean / Max");
        for (String name : chaosNames) {
            ScenarioStats s = chaosStats.get(name);
            System.out.printf(Locale.US, "%-34s | %3d | %5d | %3d / %5.1f%% / %2d | %3d / %5.1f%% / %2d | %.4f / %.4f%n",
                    s.name, s.allEpisodes.size(), s.edges,
                    s.watchHits, s.watchEdgeRate() * 100.0, s.watchEpisodes.size(),
                    s.freezeHits, s.freezeEdgeRate() * 100.0, s.freezeEpisodes.size(),
                    s.meanScore(), s.maxScore);
        }

        System.out.println("\n=== 3. Background Traffic Sanity Check ===");
        System.out.printf(Locale.US, "Total BG edges=%,d | WATCH FP=%d (FPR=%.4f%%) | FREEZE FP=%d (FPR=%.4f%%)%n",
                bgTotal, bgWatchFp, bgTotal > 0 ? 100.0 * bgWatchFp / bgTotal : 0.0,
                bgFreezeFp, bgTotal > 0 ? 100.0 * bgFreezeFp / bgTotal : 0.0);

        System.out.println("\n=== 4. TreeSHAP Diagnostic Dump ===");
        try (InputStream is = RedTeamAdversarialEvaluator.class.getResourceAsStream("/mule_xgb.json")) {
            Booster booster = XGBoost.loadModel(is);
            try {
                // 2 lowest-recall in-window attack scenarios (exclude index 6 = Boundary Spillover)
                List<ScenarioStats> inWindow = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    inWindow.add(attackStats.get(attackNames[i]));
                }
                inWindow.sort(Comparator.comparingDouble(ScenarioStats::watchEdgeRate));
                System.out.println("\n--- Lowest-Recall In-Window Attacks (Missed Edges < 0.60) ---");
                for (int i = 0; i < 2; i++) {
                    ScenarioStats s = inWindow.get(i);
                    System.out.printf(Locale.US, "Scenario: %s (WATCH edge recall=%.1f%%)%n",
                            s.name, s.watchEdgeRate() * 100.0);
                    if (s.missedEdges.isEmpty()) {
                        System.out.println("  (no missed edges)");
                    } else {
                        for (int m = 0; m < Math.min(2, s.missedEdges.size()); m++) {
                            printShapDump(booster, "MISSED", s.missedEdges.get(m), true);
                        }
                    }
                }

                // Chaos traps with FPs (>= 0.60)
                System.out.println("\n--- Chaos Benign Traps With False Positives (>= 0.60) ---");
                for (String name : chaosNames) {
                    ScenarioStats s = chaosStats.get(name);
                    if (s.flaggedEdges.isEmpty()) {
                        continue;
                    }
                    System.out.printf(Locale.US, "Scenario: %s (WATCH FP=%d)%n", s.name, s.watchHits);
                    for (int f = 0; f < Math.min(2, s.flaggedEdges.size()); f++) {
                        printShapDump(booster, "FALSE_POS", s.flaggedEdges.get(f), false);
                    }
                }
            } finally {
                booster.dispose();
            }
        }
    }

    private static void printShapDump(Booster booster, String tag, EdgeRecord rec, boolean includeNeg)
            throws XGBoostError {
        DMatrix dm = new DMatrix(rec.features(), 1, FeatureVector.FEATURE_COUNT, Float.NaN);
        try {
            float[] shap = booster.predictContrib(dm, 0)[0];
            List<ShapEntry> entries = new ArrayList<>(FeatureVector.FEATURE_COUNT);
            for (int i = 0; i < FeatureVector.FEATURE_COUNT; i++) {
                entries.add(new ShapEntry(FeatureVector.FEATURE_NAMES[i], shap[i], rec.features()[i]));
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

            float[] f = rec.features();
            System.out.printf(Locale.US,
                    "  [%s ep=%d score=%.4f] fwd=%.3f, ptSec=%.0f, banks=%.0f, uIn=%.0f, dorm=%.0f, logAmtMed=%.2f%n",
                    tag, rec.episodeId(), rec.score(),
                    f[FeatureVector.IDX_FORWARD_RATIO],
                    f[FeatureVector.IDX_PASS_THROUGH_SEC],
                    f[FeatureVector.IDX_DISTINCT_BANKS],
                    f[FeatureVector.IDX_U_IN_COUNT],
                    f[FeatureVector.IDX_DORMANCY_GAP_SEC],
                    f[FeatureVector.IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN]);
            System.out.println("    Top 3 (+): " + formatShap(topPos));
            if (includeNeg) {
                System.out.println("    Top 3 (-): " + formatShap(topNeg));
            }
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
}
