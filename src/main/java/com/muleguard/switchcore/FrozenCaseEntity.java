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

    @Column(nullable = false)
    private float riskScore;

    @Column(nullable = false, length = 16)
    private String decision;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String reasonCodesJson;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String topReasonsJson;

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
        this.caseId = caseId;
        this.eventId = eventId;
        this.frozenToken = frozenToken;
        this.bankId = bankId;
        this.riskScore = riskScore;
        this.decision = decision;
        this.reasonCodesJson = reasonCodesJson;
        this.topReasonsJson = topReasonsJson;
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

    public double getAmountInterceptedInr() {
        return amountInterceptedInr;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
