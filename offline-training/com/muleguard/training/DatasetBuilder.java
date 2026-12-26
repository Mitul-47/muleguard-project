package com.muleguard.training;

import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Streams {@code data/cleaned_sorted.csv} in strict chronological order through
 * {@link TemporalGraphExtractor} to generate 60/20/20 LibSVM splits for both
 * Federated ({@code train.svm}, {@code val.svm}, {@code test.svm}) and
 * Single-Bank baseline ({@code sb_train.svm}, {@code sb_val.svm}, {@code sb_test.svm}).
 */
public class DatasetBuilder {

    private static final String DEFAULT_INPUT = "data/cleaned_sorted.csv";
    private static final int WINDOW_SECONDS = 1800;
    private static final int MAX_CYCLE_DEPTH = 3;
    private static final double DEFAULT_MEDIAN_INR = 2000.0;

    private static final class SplitStats {
        long pos = 0L;
        long neg = 0L;

        void record(int label) {
            if (label == 1) {
                pos++;
            } else {
                neg++;
            }
        }
    }

    public static void main(String[] args) throws IOException {
        Path inputPath = Path.of(args.length > 0 ? args[0] : DEFAULT_INPUT);
        if (!Files.exists(inputPath)) {
            throw new IllegalStateException("Cleaned CSV not found: " + inputPath.toAbsolutePath());
        }

        long totalRows = countDataLines(inputPath);
        long trainEnd = (long) (totalRows * 0.60);
        long valEnd = (long) (totalRows * 0.80);
        System.out.printf("Total rows=%d -> Train=[0,%d), Val=[%d,%d), Test=[%d,%d)%n",
                totalRows, trainEnd, trainEnd, valEnd, valEnd, totalRows);

        TemporalGraphExtractor federatedExtractor =
                new TemporalGraphExtractor(WINDOW_SECONDS, MAX_CYCLE_DEPTH, DEFAULT_MEDIAN_INR);
        Map<String, TemporalGraphExtractor> singleBankExtractors = new HashMap<>();

        Path dataDir = inputPath.getParent() != null ? inputPath.getParent() : Path.of("data");
        Files.createDirectories(dataDir);

        SplitStats fedTrain = new SplitStats();
        SplitStats fedVal = new SplitStats();
        SplitStats fedTest = new SplitStats();
        SplitStats sbTrain = new SplitStats();
        SplitStats sbVal = new SplitStats();
        SplitStats sbTest = new SplitStats();

        try (BufferedReader reader = Files.newBufferedReader(inputPath, StandardCharsets.UTF_8);
             BufferedWriter wTrain = Files.newBufferedWriter(dataDir.resolve("train.svm"), StandardCharsets.UTF_8);
             BufferedWriter wVal = Files.newBufferedWriter(dataDir.resolve("val.svm"), StandardCharsets.UTF_8);
             BufferedWriter wTest = Files.newBufferedWriter(dataDir.resolve("test.svm"), StandardCharsets.UTF_8);
             BufferedWriter wSbTrain = Files.newBufferedWriter(dataDir.resolve("sb_train.svm"), StandardCharsets.UTF_8);
             BufferedWriter wSbVal = Files.newBufferedWriter(dataDir.resolve("sb_val.svm"), StandardCharsets.UTF_8);
             BufferedWriter wSbTest = Files.newBufferedWriter(dataDir.resolve("sb_test.svm"), StandardCharsets.UTF_8)) {

            reader.readLine(); // skip header
            long idx = 0L;
            String line;
            while ((line = reader.readLine()) != null) {
                String[] cols = line.split(",", -1);
                if (cols.length < 7) {
                    continue;
                }
                long epochSec = Long.parseLong(cols[0]);
                String fromBank = cols[1];
                String fromAccount = cols[2];
                String toBank = cols[3];
                String toAccount = cols[4];
                double amountInr = Double.parseDouble(cols[5]);
                int label = Integer.parseInt(cols[6]);

                TransferEdge edge = new TransferEdge(fromAccount, toAccount, fromBank, toBank, amountInr, epochSec);

                // 1. Federated feature extraction
                FeatureVector fedFeatures = federatedExtractor.extractAndInsert(edge);

                // 2. Single-Bank baseline extraction (each bank sees only its own edges)
                TemporalGraphExtractor fromExtractor = singleBankExtractors.computeIfAbsent(
                        fromBank, b -> new TemporalGraphExtractor(WINDOW_SECONDS, MAX_CYCLE_DEPTH, DEFAULT_MEDIAN_INR));
                FeatureVector sbFeatures = fromExtractor.extractAndInsert(edge);
                if (!toBank.equals(fromBank)) {
                    TemporalGraphExtractor toExtractor = singleBankExtractors.computeIfAbsent(
                            toBank, b -> new TemporalGraphExtractor(WINDOW_SECONDS, MAX_CYCLE_DEPTH, DEFAULT_MEDIAN_INR));
                    toExtractor.extractAndInsert(edge);
                }

                if (idx < trainEnd) {
                    writeLibSvmLine(wTrain, label, fedFeatures);
                    writeLibSvmLine(wSbTrain, label, sbFeatures);
                    fedTrain.record(label);
                    sbTrain.record(label);
                } else if (idx < valEnd) {
                    writeLibSvmLine(wVal, label, fedFeatures);
                    writeLibSvmLine(wSbVal, label, sbFeatures);
                    fedVal.record(label);
                    sbVal.record(label);
                } else {
                    writeLibSvmLine(wTest, label, fedFeatures);
                    writeLibSvmLine(wSbTest, label, sbFeatures);
                    fedTest.record(label);
                    sbTest.record(label);
                }

                idx++;
                if (idx % 500_000 == 0) {
                    System.out.println("Processed " + idx + " / " + totalRows + " rows...");
                }
            }
        }

        System.out.println("=== Class Distribution ===");
        printStats("Federated train.svm", fedTrain);
        printStats("Federated val.svm", fedVal);
        printStats("Federated test.svm", fedTest);
        printStats("Single-Bank sb_train.svm", sbTrain);
        printStats("Single-Bank sb_val.svm", sbVal);
        printStats("Single-Bank sb_test.svm", sbTest);
    }

    private static long countDataLines(Path path) throws IOException {
        long count = 0L;
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            reader.readLine(); // header
            while (reader.readLine() != null) {
                count++;
            }
        }
        return count;
    }

    private static void writeLibSvmLine(BufferedWriter writer, int label, FeatureVector fv) throws IOException {
        StringBuilder sb = new StringBuilder(128);
        sb.append(label);
        float[] f = fv.features();
        for (int i = 0; i < f.length; i++) {
            sb.append(' ').append(i).append(':').append(String.format(Locale.US, "%.6f", f[i]));
        }
        sb.append('\n');
        writer.write(sb.toString());
    }

    private static void printStats(String name, SplitStats stats) {
        long total = stats.pos + stats.neg;
        double posRate = total > 0 ? (100.0 * stats.pos / total) : 0.0;
        System.out.printf("  %-24s total=%d, pos=%d, neg=%d (%.4f%% pos)%n",
                name, total, stats.pos, stats.neg, posRate);
    }
}
