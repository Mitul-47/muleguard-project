package com.muleguard.ml;

/**
 * Two-tier risk decision produced by {@link MuleRiskScorer}.
 */
public enum RiskDecision {
    ALLOW,
    WATCH,
    FREEZE
}
