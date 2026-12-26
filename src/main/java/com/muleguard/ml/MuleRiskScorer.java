package com.muleguard.ml;

import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import jakarta.annotation.PreDestroy;
import ml.dmlc.xgboost4j.java.Booster;
import ml.dmlc.xgboost4j.java.DMatrix;
import ml.dmlc.xgboost4j.java.XGBoost;
import ml.dmlc.xgboost4j.java.XGBoostError;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Embedded XGBoost4J real-time risk scorer.
 * <p>
 * Hot path uses lock-free {@code inplace_predict} with zero {@code DMatrix}
 * allocation; TreeSHAP ({@code predictContrib}) is invoked lazily only when
 * {@code score >= watchThreshold}.
 */
@Service
public class MuleRiskScorer {

    private static final int TOP_CONTRIBUTORS_LIMIT = 5;

    private final Booster booster;
    private final double watchThreshold;
    private final double freezeThreshold;
    private final Object contribLock = new Object();

    @Autowired
    public MuleRiskScorer(MuleGuardProperties properties, ResourceLoader resourceLoader) {
        this(
                properties.getMl().getModelLocation(),
                properties.getMl().getWatchThreshold(),
                properties.getMl().getFreezeThreshold(),
                resourceLoader);
    }

    public MuleRiskScorer(String modelLocation, double watchThreshold, double freezeThreshold) {
        this(modelLocation, watchThreshold, freezeThreshold, new DefaultResourceLoader());
    }

    private MuleRiskScorer(
            String modelLocation,
            double watchThreshold,
            double freezeThreshold,
            ResourceLoader resourceLoader) {

        if (!(watchThreshold > 0.0 && watchThreshold < freezeThreshold && freezeThreshold < 1.0)) {
            throw new IllegalArgumentException(
                    "Invalid thresholds: require 0.0 < watchThreshold (" + watchThreshold
                            + ") < freezeThreshold (" + freezeThreshold + ") < 1.0");
        }
        if (modelLocation == null || modelLocation.isBlank()) {
            throw new IllegalArgumentException("modelLocation must not be blank");
        }

        this.watchThreshold = watchThreshold;
        this.freezeThreshold = freezeThreshold;
        this.booster = loadBooster(modelLocation, resourceLoader);
    }

    private static Booster loadBooster(String modelLocation, ResourceLoader resourceLoader) {
        Resource resource = resourceLoader.getResource(modelLocation);
        if (!resource.exists()) {
            throw new IllegalStateException("XGBoost model resource not found: " + modelLocation);
        }
        try (InputStream is = resource.getInputStream()) {
            return XGBoost.loadModel(is);
        } catch (IOException | XGBoostError e) {
            throw new IllegalStateException("Failed to load XGBoost model from " + modelLocation, e);
        }
    }

    @PreDestroy
    public void close() {
        booster.dispose();
    }

    public boolean isInitialized() {
        return booster != null;
    }

    public double getWatchThreshold() {
        return watchThreshold;
    }

    public double getFreezeThreshold() {
        return freezeThreshold;
    }

    public RiskScoreResult score(FeatureVector featureVector) {
        if (featureVector == null) {
            throw new IllegalArgumentException("featureVector must not be null");
        }
        return score(featureVector.features());
    }

    public RiskScoreResult score(float[] features) {
        if (features == null || features.length != FeatureVector.FEATURE_COUNT) {
            int len = (features == null) ? -1 : features.length;
            throw new IllegalArgumentException(
                    "Expected " + FeatureVector.FEATURE_COUNT + " features, got " + len);
        }

        float probability;
        try {
            float[][] preds = booster.inplace_predict(features, 1, FeatureVector.FEATURE_COUNT, Float.NaN);
            probability = preds[0][0];
        } catch (XGBoostError e) {
            throw new IllegalStateException("XGBoost inplace_predict failed", e);
        }

        RiskDecision decision = mapDecision(probability);
        if (decision == RiskDecision.ALLOW) {
            return new RiskScoreResult(probability, RiskDecision.ALLOW, List.of());
        }

        List<FeatureContribution> topContributors = computeTopContributors(features);
        return new RiskScoreResult(probability, decision, topContributors);
    }

    private RiskDecision mapDecision(float score) {
        if (score >= freezeThreshold) {
            return RiskDecision.FREEZE;
        }
        if (score >= watchThreshold) {
            return RiskDecision.WATCH;
        }
        return RiskDecision.ALLOW;
    }

    private List<FeatureContribution> computeTopContributors(float[] features) {
        DMatrix dMatrix = null;
        try {
            dMatrix = new DMatrix(features, 1, FeatureVector.FEATURE_COUNT, Float.NaN);
            float[][] contribMatrix;
            synchronized (contribLock) {
                contribMatrix = booster.predictContrib(dMatrix, 0);
            }
            float[] shapRow = contribMatrix[0];

            List<FeatureContribution> all = new ArrayList<>(FeatureVector.FEATURE_COUNT);
            boolean hasPositive = false;
            // Drop trailing bias/base value at index 13; map 0..12 to canonical feature names
            for (int i = 0; i < FeatureVector.FEATURE_COUNT; i++) {
                float shapVal = shapRow[i];
                if (shapVal > 0.0f) {
                    hasPositive = true;
                }
                all.add(new FeatureContribution(FeatureVector.FEATURE_NAMES[i], shapVal, features[i]));
            }

            if (hasPositive) {
                return all.stream()
                        .filter(c -> c.shapValue() > 0.0f)
                        .sorted(Comparator.comparingDouble(FeatureContribution::shapValue).reversed())
                        .limit(TOP_CONTRIBUTORS_LIMIT)
                        .toList();
            }

            return all.stream()
                    .sorted(Comparator.comparingDouble((FeatureContribution c) -> Math.abs(c.shapValue())).reversed())
                    .limit(TOP_CONTRIBUTORS_LIMIT)
                    .toList();
        } catch (XGBoostError e) {
            throw new IllegalStateException("XGBoost predictContrib failed", e);
        } finally {
            if (dMatrix != null) {
                dMatrix.dispose();
            }
        }
    }
}
