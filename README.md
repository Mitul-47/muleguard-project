# MuleGuard

**Real-Time Cyberfraud & Rapid Mule-Hopping Interception for Instant Payments (UPI/IMPS)**

---

## Why Inline Cyberfraud Interception?

| Approach | Detection Horizon | What Happens to Stolen Funds |
|---|---|---|
| **Reactive Complaint Queues (`1930` / CFCFRMS)** | Hours to days (post-complaint) | Fraudsters have already scattered funds across 3–6 banks and cashed out |
| **Slow Batch AML (`SAML-D`-style)** | End-of-day / multi-day | Built for multi-day wire settlement, blind to 2-second to 30-minute UPI/IMPS relays |
| **MuleGuard (Inline Switch Interception)** | **0–30 minutes (sub-ms scoring)** | **Intercepts rapid mule-hopping relays mid-flight before Hop #2 executes** |

---

## Headline Baseline (v2 + Phase 4)

- **Throughput & Latency:** `2,390.1 TPS` (`10` banks, `10,000` accounts) with **`p99 = 0.506 ms`** (`ScaleAndLatencyStressTest`)
- **50K Hot-Path ML Soak:** `p50 = 0.3365 ms`, `p95 = 0.4535 ms`, `p99 = 1.0774 ms`, `0.00 MB` RSS growth
- **Red-Team In-Window Detection:** **`94.4%` `WATCH` Recall** (`>= 0.60`) and **`93.4%` `FREEZE` Precision** (`>= 0.85`) across 6 sub-30-minute cyberfraud evasion tactics
- **External Out-of-Domain FPR Check (`SAML-D.csv`):** **`0.0000%` false alerts** across `731,794` electronic benign rows (slow bank-wire AML stress test)
- **Test Suite:** **`25 / 25` passing** (`mvn test`)

---

## Architecture Overview

1. **Zero-PII Bank Isolation (`com.muleguard.bank`, `com.muleguard.privacy`):** Raw customer names, account IDs, and balances never leave the bank boundary. Only HMAC-SHA256 `TokenizedTransferEvent`s cross into the switch.
2. **Sliding-Window Temporal Graph (`com.muleguard.graph`):** Pure-Java `TemporalGraphExtractor` computes 13 scale-invariant features (including outbound-only `dormancy_gap_sec` and outbound `distinct_banks` hop spread) over a 30-minute (`1800s`) window.
3. **Embedded XGBoost4J + Lazy TreeSHAP (`com.muleguard.ml`):** Lock-free `inplace_predict` on every transfer; `predictContrib` (TreeSHAP) runs lazily only when `score >= 0.60`.
4. **Policy, Streaming API & Operator Queue (`com.muleguard.switchcore`, `frontend/`):** `DecisionPolicyService` applies auditable overrides (`ALLOWLISTED_PAYEE`, `BELOW_MIN_AUTO_FREEZE_VOLUME`, `RAPID_COLLECTOR_STEP_DOWN`), persists only `WATCH`/`FREEZE` cases to PostgreSQL, and streams alerts to the React operator console via STOMP (`/topic/alerts`, `/topic/metrics`).

---

## Quick Start

```bash
# Run all 25 backend tests (Java 21 + Maven, no Docker required)
mvn test
```

See [`docs/benchmarks.md`](docs/benchmarks.md) for full Red-Team & soak metrics and [`docs/api-contract.md`](docs/api-contract.md) for REST & STOMP schemas.
