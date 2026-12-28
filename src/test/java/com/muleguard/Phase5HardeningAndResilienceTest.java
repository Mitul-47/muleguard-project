package com.muleguard;

import com.muleguard.bank.BankLedgerService;
import com.muleguard.bank.BankTransferBridge;
import com.muleguard.bank.SingleBankBaselineScorer;
import com.muleguard.config.MuleGuardProperties;
import com.muleguard.ml.FeatureContribution;
import com.muleguard.ml.MuleRiskScorer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.ml.RiskScoreResult;
import com.muleguard.privacy.HmacTokenizer;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.simulator.BackgroundTrafficGenerator;
import com.muleguard.simulator.RedTeamAttackService;
import com.muleguard.simulator.RedTeamAttackService.AttackType;
import com.muleguard.switchcore.ApiKeyAuthFilter;
import com.muleguard.switchcore.DecisionPolicyService;
import com.muleguard.switchcore.DecisionPolicyService.PolicyDecision;
import com.muleguard.switchcore.FrozenCaseRepository;
import com.muleguard.switchcore.InterceptionOrchestrator;
import com.muleguard.switchcore.InterceptionOrchestrator.InterceptionOutcome;
import com.muleguard.switchcore.ScoreRestController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Phase5HardeningAndResilienceTest {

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
    void duplicateEventIdReturnsCachedIdempotentOutcomeWithoutDoubleCountingOrSaving() {
        MuleGuardProperties props = new MuleGuardProperties();
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        FrozenCaseRepository repo = Mockito.mock(FrozenCaseRepository.class);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, repo, null);

        // Seed rapid fan-in + outbound hop that triggers FREEZE
        long t = 1_750_000_000L;
        String mule = "tok_idem_mule";
        for (int i = 0; i < 6; i++) {
            orchestrator.processEvent(new TokenizedTransferEvent(
                    "IDEM-IN-" + i, "tok_src_" + i, mule,
                    "BANK_" + (char) ('B' + i), "BANK_A", 15_000.0, "UPI", t + i));
        }

        TokenizedTransferEvent outEvent = new TokenizedTransferEvent(
                "IDEM-OUT-1", mule, "tok_collector",
                "BANK_A", "BANK_B", 45_000.0, "IMPS", t + 8);

        InterceptionOutcome first = orchestrator.processEvent(outEvent);
        long scoredAfterFirst = orchestrator.snapshotMetrics().totalScored();
        double interceptedAfterFirst = orchestrator.snapshotMetrics().amountInterceptedInr();

        InterceptionOutcome replay = orchestrator.processEvent(outEvent);

        assertFalse(first.idempotentReplay());
        assertTrue(replay.idempotentReplay());
        assertEquals(first.caseId(), replay.caseId());
        assertEquals(first.policyDecision().decision(), replay.policyDecision().decision());
        assertEquals(first.policyDecision().score(), replay.policyDecision().score());
        assertEquals(scoredAfterFirst, orchestrator.snapshotMetrics().totalScored());
        assertEquals(interceptedAfterFirst, orchestrator.snapshotMetrics().amountInterceptedInr());
        verify(repo, times(first.policyDecision().decision() == RiskDecision.ALLOW ? 0 : 1)).save(any());
    }

    @Test
    void persistenceFailureDoesNotCrashInlineScoring() {
        MuleGuardProperties props = new MuleGuardProperties();
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        FrozenCaseRepository repo = Mockito.mock(FrozenCaseRepository.class);
        when(repo.save(any())).thenThrow(new DataAccessResourceFailureException("Simulated Postgres outage"));

        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, repo, null);

        long t = 1_750_000_000L;
        String mule = "tok_db_fail_mule";
        for (int i = 0; i < 6; i++) {
            orchestrator.processEvent(new TokenizedTransferEvent(
                    "DBF-IN-" + i, "tok_src_" + i, mule,
                    "BANK_" + (char) ('B' + i), "BANK_A", 20_000.0, "UPI", t + i));
        }

        InterceptionOutcome outcome = orchestrator.processEvent(new TokenizedTransferEvent(
                "DBF-OUT-1", mule, "tok_collector",
                "BANK_A", "BANK_B", 50_000.0, "IMPS", t + 8));

        assertEquals(RiskDecision.FREEZE, outcome.policyDecision().decision());
        assertTrue(orchestrator.getPersistenceFailures() >= 1L);
    }

    @Test
    void singleBankBaselineScorerBoundsTrackedBanks() {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getSwitchcore().setMaxTrackedSingleBanks(8);
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);

        for (int i = 0; i < 20; i++) {
            singleBank.scoreLocalView(new TokenizedTransferEvent(
                    "SB-" + i, "tok_u", "tok_v", "BANK_DYN_" + i, "BANK_Z", 500.0, "UPI", 1_750_000_000L + i));
        }
        assertEquals(8, singleBank.getTrackedBankIds().size());
    }

    @Test
    void apiKeyFilterGuardsV1ScoreWhenEnabled() throws Exception {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getSecurity().setRequireApiKey(true);
        props.getSecurity().setApiKey("secret-phase5-key");

        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, null, null);
        ScoreRestController controller = new ScoreRestController(orchestrator, scorer);

        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(props, new MockEnvironment());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(filter)
                .build();

        String payload = """
                {
                  "eventId": "TX-AUTH-1",
                  "fromToken": "tok_a",
                  "toToken": "tok_b",
                  "fromBank": "BANK_A",
                  "toBank": "BANK_B",
                  "amountInr": 1200.0,
                  "epochSec": 1750000000
                }
                """;

        // Health remains accessible without key
        mvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk());

        // Missing or wrong key -> 401
        mvc.perform(post("/api/v1/score")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        mvc.perform(post("/api/v1/score")
                        .header(ApiKeyAuthFilter.HEADER_NAME, "wrong-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized());

        // Valid key -> 200
        mvc.perform(post("/api/v1/score")
                        .header(ApiKeyAuthFilter.HEADER_NAME, "secret-phase5-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventId").value("TX-AUTH-1"));
    }

    @Test
    void idleBackgroundTrafficProducesZeroFreezesWhileRedTeamTriggersFreeze() {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getSim().setBankCount(6);
        props.getSim().setAccountsPerBank(200);
        props.getSim().setBackgroundPassThroughCooldownSeconds(1800L);

        BankLedgerService ledger = new BankLedgerService(props);
        HmacTokenizer tokenizer = new HmacTokenizer("idle-vs-attack-salt-2026");
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);
        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, null, null);
        BankTransferBridge bridge = new BankTransferBridge(ledger, tokenizer, orchestrator);
        bridge.registerListener();

        BackgroundTrafficGenerator generator = new BackgroundTrafficGenerator(ledger, props);
        for (int i = 0; i < 400; i++) {
            generator.emitSingleBackgroundTransfer();
        }
        assertEquals(0L, orchestrator.snapshotMetrics().totalFreeze(),
                "Idle background traffic should not trigger FREEZE alerts");

        RedTeamAttackService attacks = new RedTeamAttackService(ledger);
        attacks.triggerAttack(AttackType.SMURFING, java.math.BigDecimal.valueOf(500_000L), "BANK_A");
        assertTrue(orchestrator.snapshotMetrics().totalFreeze() >= 1L,
                "Explicit Red-Team SMURFING attack must trigger FREEZE");
        assertTrue(orchestrator.snapshotMetrics().amountInterceptedInr() > 0.0,
                "Smurfing FREEZE must record non-zero amountInterceptedInr");
    }

    @Test
    void repeatedWatchHitsEscalateToFreezeWithReasonCode() {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getPolicy().setRepeatedWatchEscalationCount(2);
        props.getPolicy().setRepeatedWatchWindowSeconds(1800L);
        DecisionPolicyService policy = new DecisionPolicyService(props);

        RiskScoreResult watchResult = new RiskScoreResult(
                0.72f, RiskDecision.WATCH,
                java.util.List.of(new FeatureContribution("forward_ratio", 3.1f, 0.22f)));
        com.muleguard.graph.FeatureVector fv = new com.muleguard.graph.FeatureVector(
                new float[com.muleguard.graph.FeatureVector.FEATURE_COUNT]);

        TokenizedTransferEvent hop1 = new TokenizedTransferEvent(
                "RW-1", "tok_repeat_mule", "tok_dst_1", "BANK_A", "BANK_B", 20_000.0, "IMPS", 1_750_000_000L);
        TokenizedTransferEvent hop2 = new TokenizedTransferEvent(
                "RW-2", "tok_repeat_mule", "tok_dst_2", "BANK_A", "BANK_C", 22_000.0, "IMPS", 1_750_000_010L);

        PolicyDecision d1 = policy.evaluate(hop1, fv, watchResult);
        assertEquals(RiskDecision.WATCH, d1.decision());
        assertFalse(d1.reasonCodes().contains("ESCALATED_REPEATED_WATCH"));

        PolicyDecision d2 = policy.evaluate(hop2, fv, watchResult);
        assertEquals(RiskDecision.FREEZE, d2.decision());
        assertTrue(d2.reasonCodes().contains("ESCALATED_REPEATED_WATCH"));
    }

    @Test
    void smurfingSplitsAreJitteredAndSumExactlyToFiveLakhs() {
        java.math.BigDecimal target = java.math.BigDecimal.valueOf(500_000L).setScale(2, java.math.RoundingMode.HALF_UP);
        java.util.List<java.math.BigDecimal> legs = RedTeamAttackService.splitWithJitter(
                target, 15, 0.20, java.util.concurrent.ThreadLocalRandom.current());

        assertEquals(15, legs.size());
        java.math.BigDecimal sum = legs.stream().reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
        assertEquals(0, target.compareTo(sum), "Jittered legs must sum exactly to 5,00,000.00");
        long distinctCount = legs.stream().distinct().count();
        assertTrue(distinctCount > 1, "Jittered legs must not all be identical");
    }

    @Test
    void fiveLakhSmurfingFreezesMultipleDistinctTokensAcrossMultipleBanksWithExactRounding() {
        MuleGuardProperties props = new MuleGuardProperties();
        props.getSim().setBankCount(6);
        props.getSim().setAccountsPerBank(200);

        BankLedgerService ledger = new BankLedgerService(props);
        HmacTokenizer tokenizer = new HmacTokenizer("multi-token-freeze-salt-2026");
        SingleBankBaselineScorer singleBank = new SingleBankBaselineScorer(scorer, props);
        DecisionPolicyService policy = new DecisionPolicyService(props);

        java.util.List<com.muleguard.switchcore.FrozenCaseEntity> savedCases = new java.util.ArrayList<>();
        FrozenCaseRepository repo = Mockito.mock(FrozenCaseRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            com.muleguard.switchcore.FrozenCaseEntity e = inv.getArgument(0);
            savedCases.add(e);
            return e;
        });

        InterceptionOrchestrator orchestrator = new InterceptionOrchestrator(
                props, scorer, singleBank, policy, repo, null);
        BankTransferBridge bridge = new BankTransferBridge(ledger, tokenizer, orchestrator);
        bridge.registerListener();

        RedTeamAttackService attacks = new RedTeamAttackService(ledger);
        attacks.triggerAttack(AttackType.SMURFING, java.math.BigDecimal.valueOf(500_000L), "BANK_A");

        java.util.Set<String> frozenTokens = new java.util.HashSet<>();
        java.util.Set<String> frozenBanks = new java.util.HashSet<>();
        for (com.muleguard.switchcore.FrozenCaseEntity c : savedCases) {
            if ("FREEZE".equals(c.getDecision())) {
                frozenTokens.add(c.getFrozenToken());
                frozenBanks.add(c.getBankId());
            }
        }

        assertTrue(frozenTokens.size() >= 2,
                "Expected >= 2 distinct frozen tokens in ₹5L smurfing burst, got " + frozenTokens.size());
        assertTrue(frozenBanks.size() >= 2,
                "Expected >= 2 distinct banks in ₹5L smurfing burst, got " + frozenBanks.size());
        assertTrue(orchestrator.snapshotMetrics().amountInterceptedInr() >= 50_000.0,
                "Expected meaningful intercepted amount (>= ₹50,000), got "
                        + orchestrator.snapshotMetrics().amountInterceptedInr());
        // Verify exact 2-decimal BigDecimal rounding (no IEEE-754 drift)
        java.math.BigDecimal bd = java.math.BigDecimal.valueOf(orchestrator.snapshotMetrics().amountInterceptedInr());
        assertTrue(bd.scale() <= 2, "Expected <= 2 decimal places, got scale=" + bd.scale());
    }
}
