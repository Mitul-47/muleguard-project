package com.muleguard.bank;

import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import com.muleguard.graph.TemporalGraphExtractor;
import com.muleguard.graph.TransferEdge;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.TokenizedTransferEvent;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Per-bank isolated baseline scorer using a bounded LRU {@code Map<String, TemporalGraphExtractor>}
 * keyed by {@code bankId} (zero hardcoded bank counts or enums).
 */
@Service
public class SingleBankBaselineScorer {

    private final MuleRiskScorer scorer;
    private final MuleGuardProperties properties;
    private final Map<String, TemporalGraphExtractor> bankExtractors;

    public SingleBankBaselineScorer(MuleRiskScorer scorer, MuleGuardProperties properties) {
        this.scorer = scorer;
        this.properties = properties;
        int maxBanks = Math.max(8, properties.getSwitchcore().getMaxTrackedSingleBanks());
        this.bankExtractors = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, TemporalGraphExtractor> eldest) {
                return size() > maxBanks;
            }
        });
    }

    /**
     * Scores an event strictly within the sender bank's isolated local graph view.
     */
    public RiskScoreResult scoreLocalView(TokenizedTransferEvent event) {
        TemporalGraphExtractor extractor;
        synchronized (bankExtractors) {
            extractor = bankExtractors.get(event.fromBank());
            if (extractor == null) {
                extractor = new TemporalGraphExtractor(
                        properties.getGraph().getWindowSeconds(),
                        properties.getGraph().getMaxCycleDepth(),
                        properties.getGraph().getDefaultMedianInr());
                bankExtractors.put(event.fromBank(), extractor);
            }
        }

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
        synchronized (bankExtractors) {
            return new LinkedHashSet<>(bankExtractors.keySet());
        }
    }
}
