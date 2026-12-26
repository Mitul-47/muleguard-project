package com.muleguard.ml;

import java.util.List;

/**
 * Real-time risk scoring output containing the predicted probability,
 * two-tier decision, and lazy TreeSHAP top contributors (empty on {@code ALLOW}).
 */
public record RiskScoreResult(
        float score,
        RiskDecision decision,
        List<FeatureContribution> topContributors) {
}
