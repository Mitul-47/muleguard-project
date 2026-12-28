package com.muleguard.switchcore;

import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.TokenizedTransferEvent;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Policy &amp; Decision layer that maps {@link RiskScoreResult} and rolling-window
 * graph context into an auditable {@link PolicyDecision} ({@code ALLOW}, {@code WATCH},
 * or {@code FREEZE}) with structured {@code reasonCodes} and explicit override rules.
 */
@Service
public class DecisionPolicyService {

    public record PolicyDecision(
            RiskDecision decision,
            String tier,
            float score,
            List<String> reasonCodes,
            List<FeatureContribution> topContributors,
            boolean overridden) {
    }

    private final MuleGuardProperties properties;

    public DecisionPolicyService(MuleGuardProperties properties) {
        this.properties = properties;
    }

    public PolicyDecision evaluate(
            TokenizedTransferEvent event,
            FeatureVector features,
            RiskScoreResult mlResult) {

        double watchThreshold = properties.getMl().getWatchThreshold();
        double freezeThreshold = properties.getMl().getFreezeThreshold();
        float score = mlResult.score();

        RiskDecision decision;
        Set<String> reasons = new LinkedHashSet<>();

        if (score >= freezeThreshold) {
            decision = RiskDecision.FREEZE;
            reasons.add("SCORE_ABOVE_FREEZE_THRESHOLD");
        } else if (score >= watchThreshold) {
            decision = RiskDecision.WATCH;
            reasons.add("SCORE_ABOVE_WATCH_THRESHOLD");
        } else {
            decision = RiskDecision.ALLOW;
            reasons.add("SCORE_BELOW_WATCH_THRESHOLD");
        }

        if (decision != RiskDecision.ALLOW && features != null) {
            addGraphSignalReasons(features, reasons);
        }

        boolean overridden = false;
        MuleGuardProperties.Policy policy = properties.getPolicy();

        // Override 1: Allowlisted payee token steps down FREEZE -> WATCH, or WATCH -> ALLOW
        if (decision != RiskDecision.ALLOW
                && policy.getAllowlistedPayees() != null
                && policy.getAllowlistedPayees().contains(event.toToken())) {
            reasons.add("ALLOWLISTED_PAYEE");
            decision = (decision == RiskDecision.FREEZE) ? RiskDecision.WATCH : RiskDecision.ALLOW;
            overridden = true;
        }

        // Override 2: Minimum transaction/window volume guard for automatic FREEZE
        if (decision == RiskDecision.FREEZE
                && policy.getAutoFreezeMinWindowVolumeInr() > 0.0
                && event.amountInr() < policy.getAutoFreezeMinWindowVolumeInr()) {
            reasons.add("BELOW_MIN_AUTO_FREEZE_VOLUME");
            decision = RiskDecision.WATCH;
            overridden = true;
        }

        // Override 3: Rapid-collector step-up downgrade (high fan-in, low fan-out) FREEZE -> WATCH
        if (decision == RiskDecision.FREEZE
                && features != null
                && policy.getRapidCollectorInCountThreshold() > 0) {
            float uInCount = features.get(FeatureVector.IDX_U_IN_COUNT);
            float uOutCount = features.get(FeatureVector.IDX_U_OUT_COUNT);
            if (uInCount >= policy.getRapidCollectorInCountThreshold()
                    && uOutCount <= policy.getRapidCollectorMaxOutCount()) {
                reasons.add("RAPID_COLLECTOR_STEP_DOWN");
                decision = RiskDecision.WATCH;
                overridden = true;
            }
        }

        return new PolicyDecision(
                decision,
                decision.name(),
                score,
                new ArrayList<>(reasons),
                mlResult.topContributors(),
                overridden);
    }

    private static void addGraphSignalReasons(FeatureVector fv, Set<String> reasons) {
        if (fv.get(FeatureVector.IDX_FORWARD_RATIO) >= 0.15f) {
            reasons.add("HIGH_FORWARD_RATIO");
        }
        float ptSec = fv.get(FeatureVector.IDX_PASS_THROUGH_SEC);
        if (ptSec >= 0.0f && ptSec <= 300.0f) {
            reasons.add("RAPID_PASS_THROUGH");
        }
        if (fv.get(FeatureVector.IDX_DISTINCT_BANKS) >= 3.0f) {
            reasons.add("MULTI_BANK_FAN_OUT");
        }
        if (fv.get(FeatureVector.IDX_DORMANCY_GAP_SEC) >= 86_400.0f) {
            reasons.add("DORMANT_ACCOUNT_WAKEUP");
        }
        if (fv.get(FeatureVector.IDX_HAS_SHORT_CYCLE) >= 0.5f) {
            reasons.add("SHORT_CYCLE_DETECTED");
        }
    }
}
