package com.muleguard;

import com.muleguard.bank.SingleBankBaselineScorer;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.graph.FeatureVector;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.switchcore.CaseQueryRestController;
import com.muleguard.switchcore.DecisionPolicyService;
import com.muleguard.switchcore.DecisionPolicyService.PolicyDecision;
import com.muleguard.switchcore.FrozenCaseEntity;
import com.muleguard.switchcore.FrozenCaseRepository;
import com.muleguard.switchcore.InterceptionOrchestrator;
import com.muleguard.switchcore.ScoreRestController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Phase4PolicyAndApiTest {

    private MuleRiskScorer scorer;

    @BeforeEach
    void setUp() {
        scorer = new MuleRiskScorer("classpath:mule_xgb.json", 0.60, 0.85);
    }

    @AfterEach
    void tearDown() {
        if (scorer != null) {
            scorer.close();
        }
    }

    @Test
    void policyServiceAppliesAllowlistMinVolumeAndRapidCollectorOverrides() {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getPolicy().setAllowlistedPayees(List.of("tok_allowlisted_payee"));
        props.getPolicy().setAutoFreezeMinWindowVolumeInr(50_000.0);
        props.getPolicy().setRapidCollectorInCountThreshold(20);
        props.getPolicy().setRapidCollectorMaxOutCount(4);

        DecisionPolicyService policy = new DecisionPolicyService(props);
        List<FeatureContribution> contribs = List.of(new FeatureContribution("forward_ratio", 4.5f, 0.25f));
        RiskScoreResult highRisk = new RiskScoreResult(0.94f, RiskDecision.FREEZE, contribs);

        float[] raw = new float[FeatureVector.FEATURE_COUNT];
        raw[FeatureVector.IDX_FORWARD_RATIO] = 0.25f;
        raw[FeatureVector.IDX_PASS_THROUGH_SEC] = 15.0f;
        raw[FeatureVector.IDX_DISTINCT_BANKS] = 4.0f;
        raw[FeatureVector.IDX_U_IN_COUNT] = 22.0f;
        raw[FeatureVector.IDX_U_OUT_COUNT] = 2.0f;
        FeatureVector fv = new FeatureVector(raw);

        TokenizedTransferEvent allowlistedEv = new TokenizedTransferEvent(
                "TX-OVR-1", "tok_sender", "tok_allowlisted_payee",
                "BANK_A", "BANK_B", 100_000.0, "UPI", 1_750_000_000L);
        PolicyDecision allowlistRes = policy.evaluate(allowlistedEv, fv, highRisk);
        assertEquals(RiskDecision.WATCH, allowlistRes.decision());
        assertTrue(allowlistRes.overridden());
        assertTrue(allowlistRes.reasonCodes().contains("ALLOWLISTED_PAYEE"));
        assertTrue(allowlistRes.reasonCodes().contains("HIGH_FORWARD_RATIO"));
        assertTrue(allowlistRes.reasonCodes().contains("RAPID_PASS_THROUGH"));
        assertTrue(allowlistRes.reasonCodes().contains("MULTI_BANK_FAN_OUT"));

        TokenizedTransferEvent lowVolEv = new TokenizedTransferEvent(
                "TX-OVR-2", "tok_sender", "tok_other",
                "BANK_A", "BANK_B", 10_000.0, "UPI", 1_750_000_000L);
        PolicyDecision minVolRes = policy.evaluate(lowVolEv, new FeatureVector(new float[FeatureVector.FEATURE_COUNT]), highRisk);
        assertEquals(RiskDecision.WATCH, minVolRes.decision());
        assertTrue(minVolRes.overridden());
        assertTrue(minVolRes.reasonCodes().contains("BELOW_MIN_AUTO_FREEZE_VOLUME"));

        TokenizedTransferEvent collectorEv = new TokenizedTransferEvent(
                "TX-OVR-3", "tok_sender", "tok_other",
                "BANK_A", "BANK_B", 100_000.0, "UPI", 1_750_000_000L);
        PolicyDecision collectorRes = policy.evaluate(collectorEv, fv, highRisk);
        assertEquals(RiskDecision.WATCH, collectorRes.decision());
        assertTrue(collectorRes.overridden());
        assertTrue(collectorRes.reasonCodes().contains("RAPID_COLLECTOR_STEP_DOWN"));
    }

    @Test
    void policyServiceAllowsNormalScoresWithoutOverride() {
        MuleGuardProperties props = new MuleGuardProperties();
        DecisionPolicyService policy = new DecisionPolicyService(props);
        RiskScoreResult lowRisk = new RiskScoreResult(0.08f, RiskDecision.ALLOW, List.of());
        FeatureVector fv = new FeatureVector(new float[FeatureVector.FEATURE_COUNT]);
        TokenizedTransferEvent ev = new TokenizedTransferEvent(
                "TX-NORM-1", "tok_a", "tok_b", "BANK_A", "BANK_A", 1200.0, "UPI", 1_750_000_000L);

        PolicyDecision result = policy.evaluate(ev, fv, lowRisk);
        assertEquals(RiskDecision.ALLOW, result.decision());
        assertFalse(result.overridden());
        assertEquals(List.of("SCORE_BELOW_WATCH_THRESHOLD"), result.reasonCodes());
    }

    @Test
    void scoreApiValidatesDtoAndReturnsDecisionContract() throws Exception {
        MuleGuardProperties props = new MuleGuardProperties();
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        FrozenCaseRepository repo = Mockito.mock(FrozenCaseRepository.class);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(repo.findTop100ByDecisionOrderByCreatedAtDescIdDesc("FREEZE")).thenReturn(List.of(
                new FrozenCaseEntity("CASE-1", "TX-1", "tok_1", "BANK_A", 0.95f, "FREEZE",
                        "[\"SCORE_ABOVE_FREEZE_THRESHOLD\"]", "[]", 25000.0, Instant.now())));
        when(repo.findByCaseId("CASE-1")).thenReturn(Optional.of(
                new FrozenCaseEntity("CASE-1", "TX-1", "tok_1", "BANK_A", 0.95f, "FREEZE",
                        "[\"SCORE_ABOVE_FREEZE_THRESHOLD\"]", "[]", 25000.0, Instant.now())));

        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, repo, null);
        ScoreRestController scoreController = new ScoreRestController(orchestrator, scorer);
        CaseQueryRestController caseController = new CaseQueryRestController(repo);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(scoreController, caseController).build();

        // Invalid DTO (blank fromToken, negative amount) -> 400
        mvc.perform(post("/api/v1/score")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "TX-BAD",
                                  "fromToken": "",
                                  "toToken": "tok_b",
                                  "fromBank": "BANK_A",
                                  "toBank": "BANK_B",
                                  "amountInr": -50.0
                                }
                                """))
                .andExpect(status().isBadRequest());

        // Valid tokenized event -> 200 with full contract
        mvc.perform(post("/api/v1/score")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "TX-VALID-1",
                                  "fromToken": "8f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a6",
                                  "toToken": "3c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a6789",
                                  "fromBank": "BANK_A",
                                  "toBank": "BANK_B",
                                  "amountInr": 1500.0,
                                  "rail": "UPI",
                                  "epochSec": 1750000000
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventId").value("TX-VALID-1"))
                .andExpect(jsonPath("$.decision").value("ALLOW"))
                .andExpect(jsonPath("$.tier").value("ALLOW"))
                .andExpect(jsonPath("$.reasonCodes[0]").value("SCORE_BELOW_WATCH_THRESHOLD"))
                .andExpect(jsonPath("$.overridden").value(false));

        mvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.scorerReady").value(true));

        mvc.perform(get("/api/v1/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalScored").value(1));

        mvc.perform(get("/api/cases").param("decision", "FREEZE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].caseId").value("CASE-1"));

        mvc.perform(get("/api/cases/CASE-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("FREEZE"));
    }
}
