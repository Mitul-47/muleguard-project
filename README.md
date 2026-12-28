# MuleGuard

**MuleGuard** catches money mules mid-flight—spotting rapid cross-bank UPI/IMPS hopping inside the first 30 minutes before thieves can cash out, without exposing raw identities.

---

## What It Actually Is

Scammers rarely let stolen money sit still. They split a balance, hop it across banks, and try to outrun single-bank fraud checks. Each bank usually sees only its own corner of the ledger; MuleGuard watches the relay across banks as it happens, flags suspicious chains (`WATCH`), escalates repeat offenders, and freezes high-confidence hops (`FREEZE`).

---

## How It Works

1. **Tokenized Hop Stream:** Ingests transfers with tokenized accounts inside a 30-minute sliding window.
2. **Graph & Timing Features (`TemporalGraphExtractor`):** Tracks outbound relay speed, how much of an incoming balance gets pushed outward, dormancy before a first hop, sizing relative to the window, and how many banks are touched.
3. **Scoring & Receipts (`mule_xgb.json` + TreeSHAP):** Scores each edge and attaches the actual feature pushes behind the decision.
4. **Policy & Freeze Ledger:** Uses `BigDecimal` math in PostgreSQL to hold `FREEZE` amounts (`>= 0.85`), escalate repeat `WATCH` hits (`>= 0.60`), and avoid inventing numbers for unheld rows.
5. **Command Center UI:** Shows the live queue, a visual case inspector, and a landscape breakdown without padding the screen with fake metrics.

---

## Highlights & Numbers (v2 Baseline)

- **Sub-millisecond hot path:** 50K soak ran in `19.4s` with `p50 = 0.31 ms`, `p95 = 0.39 ms`, `p99 = 0.54 ms`, and `0.00 MB` RSS growth.
- **Smurfing & payouts:** Scored `₹1L` (`0.9990`) and `₹5L` (`0.9987`) bursts as `FREEZE`, while leaving normal baselines (`0.4108`) and legitimate 2% large payouts (`0.0001`) alone.
- **Adversarial recall vs. quiet background:** Across 6 in-window attack scenarios (`846` edges vs. `65,316` benign), hit `94.4%` `WATCH` recall (`88.1%` precision) and `78.6%` `FREEZE` recall (`93.4%` precision). On `65,000` background benign edges, false positives stayed at `0.0108%` (`WATCH`) and `0.0046%` (`FREEZE`).
- **Held-out split (`27,702` benign, `344` mules):** `0.0036%` benign FPR at both thresholds and `0.9786` PR-AUC.
- **Out-of-domain sanity check:** `0.0000%` false freezes across `731,794` electronic benign rows in `SAML-D.csv` (slow bank-wire data, not 30-minute instant-pay hops).

Full tables and scenario breakdowns live in the benchmarks doc.

# MuleGuard Architecture

MuleGuard is a Java 21 / Spring Boot modular monolith paired with a React + Cytoscape.js dashboard that scores cross-bank UPI/IMPS transfers in real time to catch mule-hopping before cash-out.
![System architecture](docs/assets/system-architecture.png)

## Core Pipeline

- **Simulator & Banks (`bank/`, `simulator/`):** `BankLedgerService` maintains `N` isolated virtual banks with `ACTIVE` auto-refill and outbound freeze enforcement. `BackgroundTrafficGenerator` produces 100+ TPS using a 65/25/8/2 INR distribution, while `RedTeamAttackService` injects bursts (smurfing, rings, dormant mules, drips).
- **Privacy Bridge (`privacy/`):** `HmacTokenizer` deterministically hashes `bankId:accountId` via HMAC-SHA256 using a `.env` salt, emitting `TokenizedTransferEvent` records with zero PII.
- **Sliding-Window Graph (`graph/`):** A pure-Java `TemporalGraphExtractor` maintains a 30-minute FIFO window under a `ReentrantLock`, extracting 13 scale-invariant graph and timing features strictly before edge insertion.
- **Dual ML Scoring (`ml/`, `bank/`):** `MuleRiskScorer` runs `inplace_predict` on `mule_xgb.json` for every transfer and computes lazy TreeSHAP reasons only at `>= 0.60`, alongside `SingleBankBaselineScorer` for per-bank comparison.
- **Decision & Kill-Switch (`switchcore/`):** `InterceptionOrchestrator` routes `WATCH` (`>= 0.60`, with repeat-hit escalation) and `FREEZE` (`>= 0.85`), calling back into `BankLedgerService` to halt subsequent hops mid-flight.


## Persistence & Delivery

- **PostgreSQL (Alert-Only):** Only flagged/frozen cases are persisted as `FrozenCaseEntity` rows with exact `BigDecimal` INR tracking; normal background traffic is not written row-by-row.
- **WebSockets & REST:** Streams 100% of alerts on `/topic/alerts`, throttled normal edges on `/topic/transfers`, and rolled-up metrics on `/topic/metrics`, backed by `GET /api/cases` and `GET /api/cases/{id}`.
- **Command Center (`frontend/`):** Renders incremental batched Cytoscape clusters, queue search/filters, a visual Case Inspector, and a landscape `FREEZE` vs. `WATCH` breakdown.

**Read `docs/local-e2e.md` to run locally.**