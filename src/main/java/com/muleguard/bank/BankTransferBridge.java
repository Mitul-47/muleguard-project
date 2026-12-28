package com.muleguard.bank;

import com.muleguard.bank.BankLedgerService.ExecutedTransfer;
import com.muleguard.ml.RiskDecision;
import com.muleguard.privacy.HmacTokenizer;
import com.muleguard.privacy.TokenizedTransferEvent;
import com.muleguard.switchcore.InterceptionOrchestrator;
import com.muleguard.switchcore.InterceptionOrchestrator.InterceptionOutcome;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Privacy-preserving bridge inside {@code com.muleguard.bank} that tokenizes
 * executed transfers via {@link HmacTokenizer} before forwarding
 * {@link TokenizedTransferEvent}s to {@link InterceptionOrchestrator}, and
 * applies {@code FREEZE} directives back to {@link BankLedgerService}.
 */
@Service
public class BankTransferBridge {

    private record AccountRef(String bankId, String accountId) {
    }

    private static final int MAX_TOKEN_DIRECTORY_SIZE = 100_000;

    private final BankLedgerService ledgerService;
    private final HmacTokenizer tokenizer;
    private final InterceptionOrchestrator orchestrator;
    private final Map<String, AccountRef> tokenDirectory = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, AccountRef> eldest) {
                    return size() > MAX_TOKEN_DIRECTORY_SIZE;
                }
            });

    public BankTransferBridge(
            BankLedgerService ledgerService,
            HmacTokenizer tokenizer,
            InterceptionOrchestrator orchestrator) {
        this.ledgerService = ledgerService;
        this.tokenizer = tokenizer;
        this.orchestrator = orchestrator;
    }

    @PostConstruct
    public void registerListener() {
        ledgerService.setTransferListener(this::onTransferExecuted);
    }

    private void onTransferExecuted(ExecutedTransfer tx) {
        String fromToken = tokenizer.tokenize(tx.fromBank(), tx.fromAccountId());
        String toToken = tokenizer.tokenize(tx.toBank(), tx.toAccountId());

        tokenDirectory.putIfAbsent(fromToken, new AccountRef(tx.fromBank(), tx.fromAccountId()));
        tokenDirectory.putIfAbsent(toToken, new AccountRef(tx.toBank(), tx.toAccountId()));

        TokenizedTransferEvent event = new TokenizedTransferEvent(
                tx.eventId(),
                fromToken,
                toToken,
                tx.fromBank(),
                tx.toBank(),
                tx.amountInr(),
                tx.rail(),
                tx.epochSec());

        InterceptionOutcome outcome = orchestrator.processEvent(event);
        if (outcome.policyDecision().decision() == RiskDecision.FREEZE) {
            AccountRef ref = tokenDirectory.get(fromToken);
            if (ref != null) {
                ledgerService.freezeAccount(ref.bankId(), ref.accountId());
            }
        }
    }
}
