package com.muleguard.training;

import com.muleguard.graph.FeatureVector;
import ml.dmlc.xgboost4j.java.Booster;
import ml.dmlc.xgboost4j.java.DMatrix;
import ml.dmlc.xgboost4j.java.XGBoost;
import ml.dmlc.xgboost4j.java.XGBoostError;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Trains Federated and Single-Bank XGBoost4J models from LibSVM splits,
 * sweeps validation thresholds (0.50..0.95), evaluates test PR-AUC / F1 / FPR
 * against a static amount rule, exports
 * {@code src/main/resources/mule_xgb.json},
 * and writes the full benchmark report to {@code docs/benchmarks.md}.
 */
public class TrainAndEvaluateModel {

    // --- Tunable Hyperparameters ---
    public static final int MAX_DEPTH = 6;
    public static final double ETA = 0.08;
    public static final int NUM_ROUNDS = 400;
    public static final int EARLY_STOPPING_ROUNDS = 30;
    public static final double MIN_CHILD_WEIGHT = 5.0;
    public static final double SUBSAMPLE = 0.85;
    public static final double COLSAMPLE = 0.85;
    public static final double STATIC_RULE_LOG_MEDIAN_THRESHOLD = 3.0;

    private static final String MODEL_OUTPUT_PATH = "src/main/resources/mule_xgb.json";
    private static final String BENCHMARKS_OUTPUT_PATH = "docs/benchmarks.md";

    private record EvalMetrics(
            double threshold,
            double prAuc,
            double precision,
            double recall,
            double f1,
            double fpr,
            long tp,
            long fp,
            long fn,
            long tn) {
    }

    public static void main(String[] args) throws XGBoostError, IOException {
        Path dataDir = Path.of(args.length > 0 ? args[0] : "data");

        DMatrix dTrain = null;
        DMatrix dVal = null;
        DMatrix dTest = null;
        DMatrix dSbTrain = null;
        DMatrix dSbVal = null;
        DMatrix dSbTest = null;

        try {
            dTrain = new DMatrix(dataDir.resolve("train.svm") + "?format=libsvm");
            dVal = new DMatrix(dataDir.resolve("val.svm") + "?format=libsvm");
            dTest = new DMatrix(dataDir.resolve("test.svm") + "?format=libsvm");

            dSbTrain = new DMatrix(dataDir.resolve("sb_train.svm") + "?format=libsvm");
            dSbVal = new DMatrix(dataDir.resolve("sb_val.svm") + "?format=libsvm");
            dSbTest = new DMatrix(dataDir.resolve("sb_test.svm") + "?format=libsvm");

            System.out.println("=== Training Federated XGBoost Model ===");
            Booster fedBooster = trainModel(dTrain, dVal);

            System.out.println("=== Training Single-Bank Baseline XGBoost Model ===");
            Booster sbBooster = trainModel(dSbTrain, dSbVal);

            // Threshold sweep on val.svm (0.50 to 0.95 in 0.05 steps)
            float[] valLabels = dVal.getLabel();
            float[] valPreds = flatten(fedBooster.predict(dVal));
            List<EvalMetrics> valSweep = new ArrayList<>();
            EvalMetrics bestVal = null;

            System.out.println("\n=== Validation Threshold Sweep (val.svm) ===");
            System.out.printf("%-10s %-10s %-10s %-10s %-10s%n",
                    "Threshold", "Precision", "Recall", "F1", "FPR");
            for (int step = 50; step <= 95; step += 5) {
                double th = step / 100.0;
                EvalMetrics m = computeMetrics(valLabels, valPreds, th, -1.0);
                valSweep.add(m);
                System.out.printf(Locale.US, "%-10.2f %-10.4f %-10.4f %-10.4f %-10.4f%n",
                        m.threshold(), m.precision(), m.recall(), m.f1(), m.fpr());
                if (bestVal == null || m.f1() > bestVal.f1()) {
                    bestVal = m;
                }
            }

            // Evaluate on test.svm
            float[] testLabels = dTest.getLabel();
            float[] fedTestPreds = flatten(fedBooster.predict(dTest));
            double fedPrAuc = computePrAuc(testLabels, fedTestPreds);
            EvalMetrics fedTest = computeMetrics(testLabels, fedTestPreds, bestVal.threshold(), fedPrAuc);
            EvalMetrics fedFreezeTest = computeMetrics(testLabels, fedTestPreds, 0.85, fedPrAuc);

            // Single-Bank baseline on sb_test.svm
            float[] sbValLabels = dSbVal.getLabel();
            float[] sbValPreds = flatten(sbBooster.predict(dSbVal));
            double sbBestTh = findBestThreshold(sbValLabels, sbValPreds);
            float[] sbTestLabels = dSbTest.getLabel();
            float[] sbTestPreds = flatten(sbBooster.predict(dSbTest));
            double sbPrAuc = computePrAuc(sbTestLabels, sbTestPreds);
            EvalMetrics sbTest = computeMetrics(sbTestLabels, sbTestPreds, sbBestTh, sbPrAuc);

            // Static amount rule baseline on test.svm
            float[] staticScores = extractFeatureColumnFromLibSvm(
                    dataDir.resolve("test.svm"), FeatureVector.IDX_LOG_AMOUNT_TO_WINDOW_MEDIAN);
            double staticPrAuc = computePrAuc(testLabels, staticScores);
            EvalMetrics staticTest = computeMetrics(
                    testLabels, staticScores, STATIC_RULE_LOG_MEDIAN_THRESHOLD, staticPrAuc);

            System.out.println("\n=== Test Set Comparison (test.svm) ===");
            System.out.printf("%-28s %-10s %-10s %-10s %-10s %-10s %-10s%n",
                    "Model", "Threshold", "PR-AUC", "Precision", "Recall", "F1", "FPR");
            printTestRow("Federated XGBoost", fedTest);
            printTestRow("Federated XGBoost (FREEZE)", fedFreezeTest);
            printTestRow("Single-Bank XGBoost", sbTest);
            printTestRow("Static Amount Rule", staticTest);

            // Feature importance (gain)
            Map<String, Double> gainMap = fedBooster.getScore("", "gain");
            List<Map.Entry<String, Double>> rankedImportance = rankFeatureImportance(gainMap);

            System.out.println("\n=== Feature Importance (Gain) ===");
            for (Map.Entry<String, Double> entry : rankedImportance) {
                System.out.printf(Locale.US, "  %-30s %.4f%n", entry.getKey(), entry.getValue());
            }

            // Export model
            Path modelPath = Path.of(MODEL_OUTPUT_PATH);
            Files.createDirectories(modelPath.getParent());
            fedBooster.saveModel(modelPath.toString());
            System.out.println("\nExported Federated model to " + modelPath);

            // Write docs/benchmarks.md
            writeBenchmarksMarkdown(
                    Path.of(BENCHMARKS_OUTPUT_PATH),
                    valSweep,
                    bestVal.threshold(),
                    fedTest,
                    fedFreezeTest,
                    sbTest,
                    staticTest,
                    rankedImportance);
            System.out.println("Wrote benchmark report to " + BENCHMARKS_OUTPUT_PATH);
        } finally {
            disposeQuietly(dTrain);
            disposeQuietly(dVal);
            disposeQuietly(dTest);
            disposeQuietly(dSbTrain);
            disposeQuietly(dSbVal);
            disposeQuietly(dSbTest);
        }
    }

    private static Booster trainModel(DMatrix dTrain, DMatrix dVal) throws XGBoostError {
        float[] labels = dTrain.getLabel();
        long pos = 0L;
        long neg = 0L;
        for (float label : labels) {
            if (label >= 0.5f) {
                pos++;
            } else {
                neg++;
            }
        }
        double scalePosWeight = (pos > 0L) ? Math.sqrt((double) neg / pos) : 1.0;

        Map<String, Object> params = new HashMap<>();
        params.put("objective", "binary:logistic");
        params.put("eval_metric", "aucpr");
        params.put("tree_method", "hist");
        params.put("max_depth", MAX_DEPTH);
        params.put("eta", ETA);
        params.put("min_child_weight", MIN_CHILD_WEIGHT);
        params.put("subsample", SUBSAMPLE);
        params.put("colsample_bytree", COLSAMPLE);
        params.put("scale_pos_weight", scalePosWeight);
        params.put("max_delta_step", 1);
        params.put("reg_lambda", 5.0);
        params.put("nthread", Runtime.getRuntime().availableProcessors());

        Map<String, DMatrix> watches = new LinkedHashMap<>();
        watches.put("train", dTrain);
        watches.put("val", dVal);

        return XGBoost.train(dTrain, params, NUM_ROUNDS, watches, null, null, null, EARLY_STOPPING_ROUNDS);
    }

    private static double findBestThreshold(float[] labels, float[] preds) {
        double bestTh = 0.60;
        double bestF1 = -1.0;
        for (int step = 50; step <= 95; step += 5) {
            double th = step / 100.0;
            EvalMetrics m = computeMetrics(labels, preds, th, -1.0);
            if (m.f1() > bestF1) {
                bestF1 = m.f1();
                bestTh = th;
            }
        }
        return bestTh;
    }

    private static EvalMetrics computeMetrics(float[] labels, float[] preds, double threshold, double prAuc) {
        long tp = 0, fp = 0, fn = 0, tn = 0;
        for (int i = 0; i < labels.length; i++) {
            boolean actualPos = labels[i] >= 0.5f;
            boolean predPos = preds[i] >= threshold;
            if (actualPos && predPos)
                tp++;
            else if (!actualPos && predPos)
                fp++;
            else if (actualPos)
                fn++;
            else
                tn++;
        }
        double precision = (tp + fp) > 0 ? (double) tp / (tp + fp) : 0.0;
        double recall = (tp + fn) > 0 ? (double) tp / (tp + fn) : 0.0;
        double f1 = (precision + recall) > 0 ? 2.0 * precision * recall / (precision + recall) : 0.0;
        double fpr = (fp + tn) > 0 ? (double) fp / (fp + tn) : 0.0;
        return new EvalMetrics(threshold, prAuc, precision, recall, f1, fpr, tp, fp, fn, tn);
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
        double auc = 0.0;
        for (int idx : order) {
            if (labels[idx] >= 0.5f) {
                tp++;
            } else {
                fp++;
            }
            double recall = (double) tp / totalPos;
            double precision = (double) tp / (tp + fp);
            auc += (recall - prevRecall) * precision;
            prevRecall = recall;
        }
        return auc;
    }

    private static float[] extractFeatureColumnFromLibSvm(Path svmPath, int featureIdx) throws IOException {
        List<Float> values = new ArrayList<>();
        String prefix = featureIdx + ":";
        try (BufferedReader reader = Files.newBufferedReader(svmPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(" ");
                float found = 0.0f;
                for (int i = 1; i < parts.length; i++) {
                    if (parts[i].startsWith(prefix)) {
                        found = Float.parseFloat(parts[i].substring(prefix.length()));
                        break;
                    }
                }
                values.add(found);
            }
        }
        float[] arr = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            arr[i] = values.get(i);
        }
        return arr;
    }

    private static List<Map.Entry<String, Double>> rankFeatureImportance(Map<String, Double> gainMap) {
        Map<String, Double> named = new LinkedHashMap<>();
        for (int i = 0; i < FeatureVector.FEATURE_COUNT; i++) {
            double gain = gainMap.getOrDefault("f" + i, 0.0);
            named.put(FeatureVector.FEATURE_NAMES[i], gain);
        }
        List<Map.Entry<String, Double>> list = new ArrayList<>(named.entrySet());
        list.sort(Map.Entry.<String, Double>comparingByValue(Comparator.naturalOrder()).reversed());
        return list;
    }

    private static float[] flatten(float[][] raw) {
        float[] out = new float[raw.length];
        for (int i = 0; i < raw.length; i++) {
            out[i] = raw[i][0];
        }
        return out;
    }

    private static void writeBenchmarksMarkdown(
            Path outPath,
            List<EvalMetrics> valSweep,
            double bestValTh,
            EvalMetrics fedTest,
            EvalMetrics fedFreezeTest,
            EvalMetrics sbTest,
            EvalMetrics staticTest,
            List<Map.Entry<String, Double>> rankedImportance) throws IOException {

        Files.createDirectories(outPath.getParent());
        StringBuilder md = new StringBuilder();
        md.append("# MuleGuard Offline Model Benchmarks (IBM AML HI-Small)\n\n");
        md.append("## Hyperparameters\n");
        md.append(String.format(Locale.US,
                "- `MAX_DEPTH=%d`, `ETA=%.3f`, `NUM_ROUNDS=%d`, `EARLY_STOPPING_ROUNDS=%d`, `MIN_CHILD_WEIGHT=%.1f`, `SUBSAMPLE=%.2f`, `COLSAMPLE=%.2f`%n%n",
                MAX_DEPTH, ETA, NUM_ROUNDS, EARLY_STOPPING_ROUNDS, MIN_CHILD_WEIGHT, SUBSAMPLE, COLSAMPLE));

        md.append("## Test Set Comparison (`test.svm`)\n\n");
        md.append("| Model | Threshold | PR-AUC | Precision | Recall | F1 | FPR |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|\n");
        md.append(formatRow("Federated XGBoost", fedTest));
        md.append(formatRow("Federated XGBoost (FREEZE)", fedFreezeTest));
        md.append(formatRow("Single-Bank XGBoost", sbTest));
        md.append(formatRow("Static Amount Rule", staticTest));

        md.append("\n## Validation Threshold Sweep (`val.svm`, Best F1 @ ")
                .append(String.format(Locale.US, "%.2f", bestValTh))
                .append(")\n\n");
        md.append("| Threshold | Precision | Recall | F1 | FPR |\n");
        md.append("|---:|---:|---:|---:|---:|\n");
        for (EvalMetrics m : valSweep) {
            md.append(String.format(Locale.US, "| %.2f | %.4f | %.4f | %.4f | %.4f |%n",
                    m.threshold(), m.precision(), m.recall(), m.f1(), m.fpr()));
        }

        md.append("\n## Feature Importance (Gain)\n\n");
        md.append("| Rank | Feature | Gain |\n");
        md.append("|---:|---|---:|\n");
        for (int i = 0; i < rankedImportance.size(); i++) {
            Map.Entry<String, Double> e = rankedImportance.get(i);
            md.append(String.format(Locale.US, "| %d | `%s` | %.4f |%n", i + 1, e.getKey(), e.getValue()));
        }

        Files.writeString(outPath, md.toString(), StandardCharsets.UTF_8);
    }

    private static void printTestRow(String name, EvalMetrics m) {
        System.out.printf(Locale.US, "%-28s %-10.2f %-10.4f %-10.4f %-10.4f %-10.4f %-10.4f%n",
                name, m.threshold(), m.prAuc(), m.precision(), m.recall(), m.f1(), m.fpr());
    }

    private static String formatRow(String name, EvalMetrics m) {
        return String.format(Locale.US, "| %s | %.2f | %.4f | %.4f | %.4f | %.4f | %.4f |%n",
                name, m.threshold(), m.prAuc(), m.precision(), m.recall(), m.f1(), m.fpr());
    }

    private static void disposeQuietly(DMatrix dMatrix) {
        if (dMatrix != null) {
            dMatrix.dispose();
        }
    }
}
