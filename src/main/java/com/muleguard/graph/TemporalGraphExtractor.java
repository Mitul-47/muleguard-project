package com.muleguard.graph;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-Java sliding-window temporal graph and 13-feature extractor.
 * <p>
 * Intentionally carries ZERO Spring annotations so {@code offline-training/}
 * can import and execute the exact same feature extraction logic.
 */
public class TemporalGraphExtractor {

    private static final int RING_BUFFER_CAPACITY = 2048;
    private static final int MIN_WARMUP_SAMPLES = 100;
    private static final int MEDIAN_REFRESH_INTERVAL = 250;
    private static final int MAX_BFS_EXPANDED_NODES = 200;
    private static final long MAX_DORMANCY_SEC = 10L * 86_400L;

    private static final class SenderStat {
        long count;
        double sum;
    }

    private final int windowSeconds;
    private final int maxCycleDepth;
    private final double defaultMedian;
    private final ReentrantLock lock = new ReentrantLock();

    private final Deque<TransferEdge> globalQueue = new ArrayDeque<>();
    private final Map<String, Deque<TransferEdge>> outEdges = new HashMap<>();
    private final Map<String, Deque<TransferEdge>> inEdges = new HashMap<>();
    private final Map<String, Long> lastActivityEpoch = new HashMap<>();
    private final Map<String, SenderStat> senderStats = new HashMap<>();

    private final double[] amountRing = new double[RING_BUFFER_CAPACITY];
    private int ringWritePos = 0;
    private int ringCount = 0;
    private long edgesSinceMedianRefresh = 0L;
    private double cachedMedian;

    public TemporalGraphExtractor() {
        this(1800, 3, 2000.0);
    }

    public TemporalGraphExtractor(int windowSeconds, int maxCycleDepth, double defaultMedian) {
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("windowSeconds must be > 0");
        }
        if (maxCycleDepth <= 0) {
            throw new IllegalArgumentException("maxCycleDepth must be > 0");
        }
        this.windowSeconds = windowSeconds;
        this.maxCycleDepth = maxCycleDepth;
        this.defaultMedian = defaultMedian;
        this.cachedMedian = defaultMedian;
    }

    /**
     * Evicts expired edges, computes all 13 universal features strictly from past state,
     * and only then inserts the edge and updates running statistics.
     */
    public FeatureVector extractAndInsert(TransferEdge edge) {
        lock.lock();
        try {
            long cutoffEpoch = edge.epochSec() - windowSeconds;
            evictExpiredUnsafe(cutoffEpoch);

            float[] f = extractFeaturesUnsafe(edge);

            insertEdgeUnsafe(edge);
            recordAmountUnsafe(edge.amount());
            updateSenderStatUnsafe(edge.fromToken(), edge.amount());
            lastActivityEpoch.put(edge.fromToken(), edge.epochSec());
            lastActivityEpoch.put(edge.toToken(), edge.epochSec());

            return new FeatureVector(f);
        } finally {
            lock.unlock();
        }
    }

    public int getActiveEdgeCount() {
        lock.lock();
        try {
            return globalQueue.size();
        } finally {
            lock.unlock();
        }
    }

    public int getOutNodeCount() {
        lock.lock();
        try {
            return outEdges.size();
        } finally {
            lock.unlock();
        }
    }

    public int getInNodeCount() {
        lock.lock();
        try {
            return inEdges.size();
        } finally {
            lock.unlock();
        }
    }

    public double getRollingMedian() {
        lock.lock();
        try {
            return (ringCount < MIN_WARMUP_SAMPLES) ? defaultMedian : cachedMedian;
        } finally {
            lock.unlock();
        }
    }

    private void evictExpiredUnsafe(long cutoffEpoch) {
        while (!globalQueue.isEmpty() && globalQueue.peekFirst().epochSec() < cutoffEpoch) {
            TransferEdge expired = globalQueue.pollFirst();
            removeFromAdjacency(outEdges, expired.fromToken(), expired);
            removeFromAdjacency(inEdges, expired.toToken(), expired);
        }
    }

    private static void removeFromAdjacency(
            Map<String, Deque<TransferEdge>> map,
            String key,
            TransferEdge edge) {
        Deque<TransferEdge> deque = map.get(key);
        if (deque == null) {
            return;
        }
        if (deque.peekFirst() == edge) {
            deque.pollFirst();
        } else {
            deque.remove(edge);
        }
        if (deque.isEmpty()) {
            map.remove(key);
        }
    }

    private float[] extractFeaturesUnsafe(TransferEdge edge) {
        String u = edge.fromToken();
        String v = edge.toToken();
        double amt = Math.max(0.0, edge.amount());

        Deque<TransferEdge> uIn = inEdges.get(u);
        Deque<TransferEdge> uOut = outEdges.get(u);
        Deque<TransferEdge> vIn = inEdges.get(v);

        int uInCount = (uIn == null) ? 0 : uIn.size();
        int uOutCount = (uOut == null) ? 0 : uOut.size();
        int vInCount = (vIn == null) ? 0 : vIn.size();

        Set<String> uniqueSenders = new HashSet<>();
        Set<String> distinctBanks = new HashSet<>();
        distinctBanks.add(edge.fromBank());
        distinctBanks.add(edge.toBank());

        double uInSum = 0.0;
        long latestInEpoch = Long.MIN_VALUE;
        if (uIn != null) {
            for (TransferEdge e : uIn) {
                uniqueSenders.add(e.fromToken());
                distinctBanks.add(e.fromBank());
                distinctBanks.add(e.toBank());
                uInSum += e.amount();
                if (e.epochSec() > latestInEpoch) {
                    latestInEpoch = e.epochSec();
                }
            }
        }

        Set<String> uniqueReceivers = new HashSet<>();
        if (uOut != null) {
            for (TransferEdge e : uOut) {
                uniqueReceivers.add(e.toToken());
                distinctBanks.add(e.fromBank());
                distinctBanks.add(e.toBank());
            }
        }

        float passThroughSec = (latestInEpoch == Long.MIN_VALUE)
                ? -1.0f
                : (float) Math.max(0L, edge.epochSec() - latestInEpoch);

        float forwardRatio = (uInSum <= 0.0)
                ? 0.0f
                : (float) Math.min(amt / uInSum, 100.0);

        float isCrossBank = edge.fromBank().equals(edge.toBank()) ? 0.0f : 1.0f;
        float hasShortCycle = hasShortCycleUnsafe(u, v) ? 1.0f : 0.0f;

        Long prevEpoch = lastActivityEpoch.get(u);
        float dormancyGapSec = (prevEpoch == null)
                ? (float) MAX_DORMANCY_SEC
                : (float) Math.min(Math.max(0L, edge.epochSec() - prevEpoch), MAX_DORMANCY_SEC);

        double median = (ringCount < MIN_WARMUP_SAMPLES) ? defaultMedian : cachedMedian;
        float logAmtToMedian = (float) (Math.log1p(amt) - Math.log1p(Math.max(0.0, median)));

        SenderStat stat = senderStats.get(u);
        float senderAmtRatio;
        if (stat == null || stat.count == 0L) {
            senderAmtRatio = 1.0f;
        } else {
            double avg = stat.sum / stat.count;
            senderAmtRatio = (float) Math.min(amt / Math.max(avg, 1.0), 100.0);
        }

        float[] f = new float[FeatureVector.FEATURE_COUNT];
        f[FeatureVector.IDX_U_IN_COUNT] = uInCount;
        f[FeatureVector.IDX_U_OUT_COUNT] = uOutCount;
        f[FeatureVector.IDX_V_IN_COUNT] = vInCount;
        f[FeatureVector.IDX_U_UNIQUE_SENDERS] = uniqueSenders.size();
        f[FeatureVector.IDX_U_UNIQUE_RECEIVERS] = uniqueReceivers.size();
        f[FeatureVector.IDX_PASS_THROUGH_SEC] = passThroughSec;
        f[FeatureVector.IDX_FORWARD_RATIO] = forwardRatio;
        f[FeatureVector.IDX_IS_CROSS_BANK] = isCrossBank;
        f[FeatureVector.IDX_DISTINCT_BANKS] = distinctBanks.size();
        f[FeatureVector.IDX_HAS_SHORT_CYCLE] = hasShortCycle;
        f[FeatureVector.IDX_DORMANCY_GAP_SEC] = dormancyGapSec;
        f[FeatureVector.IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN] = logAmtToMedian;
        f[FeatureVector.IDX_SENDER_AMOUNT_RATIO] = senderAmtRatio;
        return f;
    }

    private boolean hasShortCycleUnsafe(String u, String v) {
        if (u.equals(v)) {
            return true;
        }
        Deque<String> queue = new ArrayDeque<>();
        Map<String, Integer> depthMap = new HashMap<>();
        queue.add(v);
        depthMap.put(v, 1);

        int expanded = 0;
        while (!queue.isEmpty() && expanded < MAX_BFS_EXPANDED_NODES) {
            String curr = queue.poll();
            int depth = depthMap.get(curr);
            if (depth >= maxCycleDepth) {
                continue;
            }
            expanded++;
            Deque<TransferEdge> edges = outEdges.get(curr);
            if (edges == null) {
                continue;
            }
            for (TransferEdge nextEdge : edges) {
                String next = nextEdge.toToken();
                if (next.equals(u)) {
                    return true;
                }
                if (!depthMap.containsKey(next)) {
                    depthMap.put(next, depth + 1);
                    queue.add(next);
                }
            }
        }
        return false;
    }

    private void insertEdgeUnsafe(TransferEdge edge) {
        globalQueue.addLast(edge);
        outEdges.computeIfAbsent(edge.fromToken(), k -> new ArrayDeque<>()).addLast(edge);
        inEdges.computeIfAbsent(edge.toToken(), k -> new ArrayDeque<>()).addLast(edge);
    }

    private void recordAmountUnsafe(double amount) {
        amountRing[ringWritePos] = amount;
        ringWritePos = (ringWritePos + 1) % RING_BUFFER_CAPACITY;
        if (ringCount < RING_BUFFER_CAPACITY) {
            ringCount++;
        }
        edgesSinceMedianRefresh++;
        if (ringCount >= MIN_WARMUP_SAMPLES && edgesSinceMedianRefresh >= MEDIAN_REFRESH_INTERVAL) {
            refreshMedianUnsafe();
            edgesSinceMedianRefresh = 0L;
        }
    }

    private void refreshMedianUnsafe() {
        double[] copy = Arrays.copyOf(amountRing, ringCount);
        Arrays.sort(copy);
        int mid = ringCount / 2;
        if ((ringCount & 1) == 1) {
            cachedMedian = copy[mid];
        } else {
            cachedMedian = 0.5 * (copy[mid - 1] + copy[mid]);
        }
    }

    private void updateSenderStatUnsafe(String senderToken, double amount) {
        SenderStat stat = senderStats.computeIfAbsent(senderToken, k -> new SenderStat());
        stat.count++;
        stat.sum += amount;
    }
}
