package com.muleguard.ml;

/**
 * Per-feature TreeSHAP contribution for a {@link RiskDecision#WATCH} or
 * {@link RiskDecision#FREEZE} alert.
 */
public record FeatureContribution(
        String featureName,
        float shapValue,
        float featureValue) {
}
