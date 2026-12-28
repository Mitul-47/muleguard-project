package com.muleguard.bank;

import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.TokenizedTransferEvent;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-bank isolated baseline scorer using a dynamic {@code Map<String, TemporalGraphExtractor>}
 * keyed by {@code bankId} (zero hardcoded bank counts or enums).
 * <p>
 * Demonstrates why single-bank visibility misses cross-bank mule layering chains.
 */
@Service
public class SingleBankBaselineScorer {

    private final MuleRiskScorer scorer;
    private final MuleGuardProperties properties;
    private final Map<String, TemporalGraphExtractor> bankExtractors = new ConcurrentHashMap<>();

    public SingleBankBaselineScorer(MuleRiskScorer scorer, MuleGuardProperties properties) {
        this.scorer = scorer;
        this.properties = properties;
    }

    /**
     * Scores an event strictly within the sender bank's isolated local graph view.
     */
    public RiskScoreResult scoreLocalView(TokenizedTransferEvent event) {
        TemporalGraphExtractor extractor = bankExtractors.computeIfAbsent(
                event.fromBank(),
                b -> new TemporalGraphExtractor(
                        properties.getGraph().getWindowSeconds(),
                        properties.getGraph().getMaxCycleDepth(),
                        properties.getGraph().getDefaultMedianInr()));

        FeatureVector fv = extractor.extractAndInsert(new TransferEdge(
                event.fromToken(),
                event.toToken(),
                event.fromBank(),
                event.toBank(),
                event.amountInr(),
                event.epochSec()));
        return scorer.score(fv);
    }

    public Set<String> getTrackedBankIds() {
        return bankExtractors.keySet();
    }
}
