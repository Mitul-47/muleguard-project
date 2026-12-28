package com.muleguard.switchcore;

import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.switchcore.InterceptionOrchestrator.InterceptionOutcome;
import com.muleguard.switchcore.LiveGraphWebSocketPublisher.MetricsSnapshot;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Streaming scoring, health, and metrics REST API ({@code /api/v1/*}).
 * Accepts ONLY HMAC-tokenized events and never logs or echoes raw PII.
 */
@RestController
@RequestMapping("/api/v1")
public class ScoreRestController {

    public record ScoreRequest(
            @NotBlank String eventId,
            @NotBlank String fromToken,
            @NotBlank String toToken,
            @NotBlank String fromBank,
            @NotBlank String toBank,
            @Positive double amountInr,
            String rail,
            Long epochSec) {
    }

    public record ScoreResponse(
            String eventId,
            String caseId,
            RiskDecision decision,
            String tier,
            float score,
            List<String> reasonCodes,
            List<FeatureContribution> topContributors,
            boolean overridden,
            long latencyMicros) {
    }

    public record HealthResponse(
            String status,
            boolean scorerReady,
            int activeWindowEdges) {
    }

    private final InterceptionOrchestrator orchestrator;
    private final MuleRiskScorer scorer;

    public ScoreRestController(InterceptionOrchestrator orchestrator, MuleRiskScorer scorer) {
        this.orchestrator = orchestrator;
        this.scorer = scorer;
    }

    @PostMapping("/score")
    public ScoreResponse score(@Valid @RequestBody ScoreRequest request) {
        long epochSec = (request.epochSec() != null && request.epochSec() > 0L)
                ? request.epochSec()
                : Instant.now().getEpochSecond();
        String rail = (request.rail() != null && !request.rail().isBlank()) ? request.rail() : "UPI";

        TokenizedTransferEvent event = new TokenizedTransferEvent(
                request.eventId(),
                request.fromToken(),
                request.toToken(),
                request.fromBank(),
                request.toBank(),
                request.amountInr(),
                rail,
                epochSec);

        InterceptionOutcome outcome = orchestrator.processEvent(event);
        return new ScoreResponse(
                request.eventId(),
                outcome.caseId(),
                outcome.policyDecision().decision(),
                outcome.policyDecision().tier(),
                outcome.policyDecision().score(),
                outcome.policyDecision().reasonCodes(),
                outcome.policyDecision().topContributors(),
                outcome.policyDecision().overridden(),
                outcome.latencyMicros());
    }

    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse(
                scorer.isInitialized() ? "UP" : "DEGRADED",
                scorer.isInitialized(),
                orchestrator.getFederatedExtractor().getActiveEdgeCount());
    }

    @GetMapping("/metrics")
    public MetricsSnapshot metrics() {
        return orchestrator.snapshotMetrics();
    }
}
