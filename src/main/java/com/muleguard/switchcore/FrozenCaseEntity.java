package com.muleguard.switchcore;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Lean PostgreSQL audit entity persisted ONLY for {@code WATCH} and {@code FREEZE}
 * cases (never row-by-row for normal background transfers).
 */
@Entity
@Table(name = "frozen_cases")
public class FrozenCaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String caseId;

    @Column(nullable = false, length = 64)
    private String eventId;

    @Column(nullable = false, length = 128)
    private String frozenToken;

    @Column(nullable = false, length = 32)
    private String bankId;

    @Column(nullable = false, length = 32)
    private String destinationBank = "—";

    @Column(nullable = false, length = 16)
    private String rail = "IMPS";

    @Column(nullable = false)
    private boolean seedLeg = false;

    @Column(nullable = false)
    private float riskScore;

    @Column(nullable = false, length = 16)
    private String decision;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String reasonCodesJson;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String topReasonsJson;

    @Column(nullable = false)
    private double transferAmountInr = 0.0;

    @Column(nullable = false)
    private double amountInterceptedInr;

    @Column(nullable = false)
    private Instant createdAt;

    protected FrozenCaseEntity() {
    }

    public FrozenCaseEntity(
            String caseId,
            String eventId,
            String frozenToken,
            String bankId,
            float riskScore,
            String decision,
            String reasonCodesJson,
            String topReasonsJson,
            double amountInterceptedInr,
            Instant createdAt) {
        this(caseId, eventId, frozenToken, bankId, "—", "IMPS", false,
                riskScore, decision, reasonCodesJson, topReasonsJson, amountInterceptedInr, amountInterceptedInr, createdAt);
    }

    public FrozenCaseEntity(
            String caseId,
            String eventId,
            String frozenToken,
            String bankId,
            String destinationBank,
            String rail,
            boolean seedLeg,
            float riskScore,
            String decision,
            String reasonCodesJson,
            String topReasonsJson,
            double transferAmountInr,
            double amountInterceptedInr,
            Instant createdAt) {
        this.caseId = caseId;
        this.eventId = eventId;
        this.frozenToken = frozenToken;
        this.bankId = bankId;
        this.destinationBank = (destinationBank != null && !destinationBank.isBlank()) ? destinationBank : "—";
        this.rail = (rail != null && !rail.isBlank()) ? rail : "IMPS";
        this.seedLeg = seedLeg;
        this.riskScore = riskScore;
        this.decision = decision;
        this.reasonCodesJson = reasonCodesJson;
        this.topReasonsJson = topReasonsJson;
        this.transferAmountInr = transferAmountInr;
        this.amountInterceptedInr = amountInterceptedInr;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public String getCaseId() {
        return caseId;
    }

    public String getEventId() {
        return eventId;
    }

    public String getFrozenToken() {
        return frozenToken;
    }

    public String getBankId() {
        return bankId;
    }

    public String getDestinationBank() {
        return destinationBank;
    }

    public String getRail() {
        return rail;
    }

    public boolean isSeedLeg() {
        return seedLeg;
    }

    public float getRiskScore() {
        return riskScore;
    }

    public String getDecision() {
        return decision;
    }

    public String getReasonCodesJson() {
        return reasonCodesJson;
    }

    public String getTopReasonsJson() {
        return topReasonsJson;
    }

    public double getTransferAmountInr() {
        return transferAmountInr;
    }

    public double getAmountInterceptedInr() {
        return amountInterceptedInr;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
