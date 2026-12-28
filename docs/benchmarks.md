# MuleGuard Benchmarks (v2 Baseline)

MuleGuard is a real-time, privacy-preserving cross-bank graph engine for **mid-flight cyberfraud and rapid mule-hopping interception** (UPI/IMPS) inside the first 30 minutes of automated layering.

---

## 1. Executive Snapshot

| Metric | v2 Baseline Result |
|---|---|
| **Latency & Memory (50K Soak)** | `p50 = 0.3144 ms`, `p95 = 0.3896 ms`, `p99 = 0.5368 ms`, `0.00 MB` RSS growth|
 **E2E Scenarios** | `Normal Baseline = 0.4108 (ALLOW)`, `Legit 2% Payout = 0.0001 (ALLOW)`, `₹1L Smurfing = 0.9990 (FREEZE)`, `₹5L Smurfing = 0.9987 (FREEZE)` |
| **Red-Team In-Window (Scenarios 1–6 vs. 65,316 benign)** | `WATCH (>= 0.60)`: **94.4% Recall / 88.1% Precision** · `FREEZE (>= 0.85)`: **78.6% Recall / 93.4% Precision** |
| **Background Benign FPR (`65,000` edges)** | `0.0108%` (`WATCH`, 7 FP) · `0.0046%` (`FREEZE`, 3 FP) |
| **External Out-of-Domain FPR (`SAML-D.csv`)** | `0.0000%` false alerts across `731,794` electronic benign rows (out-of-domain slow bank-wire AML stress test) |

---

## 2. Red-Team Adversarial Stress Test (v2 Breakdown)

Evaluated via [`RedTeamAdversarialEvaluator`] on `68,553` chronologically sorted events (`24h` warm-up + `4d` probes, `Random(987654321L)`).

### Adversarial Attack Table (Outbound Laundering Hops Only)

| Scenario | Ep | Edges | `WATCH` (`>= 0.60`, Edge / Ep %) | `FREEZE` (`>= 0.85`, Edge / Ep %) | Min / Mean / Max |
|---|---:|---:|---:|---:|---:|
| 1. Bot-Speed Burst (`0–2s`) | 35 | 161 | 98.1% / 100.0% | 91.3% / 100.0% | `0.0031 / 0.9437 / 0.9987` |
| 2. Human-Speed Relay (`120–300s`) | 35 | 121 | 100.0% / 100.0% | 98.3% / 100.0% | `0.8138 / 0.9907 / 0.9984` |
| 3. Slow-Drip Evasion (`720–1680s`) | 35 | 144 | 77.8% / 91.4% | 21.5% / 45.7% | `0.1560 / 0.7128 / 0.9815` |
| 4. Partial-Skimming (`0.45–0.65`) | 35 | 107 | 92.5% / 91.4% | 78.5% / 85.7% | `0.0625 / 0.8894 / 0.9995` |
| 5. Low-Bank / Intra-Bank (`1–2` banks) | 35 | 151 | 97.4% / 97.1% | 87.4% / 91.4% | `0.0947 / 0.9446 / 0.9993` |
| 6. Warmed-Up Recycled Account | 35 | 162 | 100.0% / 100.0% | 93.8% / 100.0% | `0.6214 / 0.9681 / 0.9952` |
| 7. Boundary Spillover (`1860–2700s`, Ref Only) | 35 | 124 | 0.0% / 0.0% | 0.0% / 0.0% | `0.0003 / 0.0004 / 0.0005` |

- **Overall In-Window (Scenarios 1–6, `846` attack edges vs. `65,316` benign edges):**
  - `WATCH (>= 0.60)`: **94.4% Recall** (`799 / 846`), **88.1% Precision** (`799 / 907`; `99.1%` vs. background-only).
  - `FREEZE (>= 0.85)`: **78.6% Recall** (`665 / 846`), **93.4% Precision** (`665 / 712`; `99.6%` vs. background-only).
- **Tier-1 Window Cutoff (Scenario 7):** Deliberately placed at `1860–2700s` (outside the `1800s` sliding window); scores `0.0003–0.0005`, confirming clean separation at the 30-minute boundary.

### Chaos Benign Trap Table (Outbound Payout Edges Only)

| Scenario | Ep | Edges | `WATCH` (FP / FPR / Ep FP) | `FREEZE` (FP / FPR / Ep FP) | Mean / Max |
|---|---:|---:|---:|---:|---:|
| 1. Split-Bill Dinner / Trip | 35 | 89 | `8 / 9.0% / 6` | `3 / 3.4% / 2` | `0.1736 / 0.9807` |
| 2. Micro-Merchant Rapid Restock | 35 | 87 | `0 / 0.0% / 0` | `0 / 0.0% / 0` | `0.0042 / 0.0308` |

### Background Traffic Sanity Check
- `65,000` background benign edges: `WATCH FP = 7` (`0.0108%` FPR), `FREEZE FP = 3` (`0.0046%` FPR).

---

## 3. Model Training & Feature Engineering (`TrainInstantPayModel` v2)

### Key Feature Engineering Updates [`TemporalGraphExtractor`]
- **Outbound-Only `dormancy_gap_sec`:** Tracks `lastOutboundActivityEpoch` on `fromToken` only so inbound fan-in transfers (`SRC -> MULE`) do not reset a dormant mule's `864000.0s` dormancy gap before its first outbound hop.
- **Outbound-Focused `distinct_banks`:** Tracks cross-bank hop spread (`edge.fromBank()`, `edge.toBank()`, and outbound `uOut` receiver banks) rather than inflating `distinct_banks` with all inbound customer payer banks.

### Training Setup & Held-Out Chronological Test Split
- **Dataset:** `140,352` chronological transfers across 8 banks over 14 simulated days (`train = 83,976`, `val = 28,145`, `test = 28,231`), streamed through `TemporalGraphExtractor(1800, 3, 2000.0)`.
- **Hyperparameters:** `objective=binary:logistic`, `eval_metric=logloss`, `tree_method=hist`, `max_depth=5`, `eta=0.05`, `subsample=0.8`, `colsample_bytree=0.8`, `reg_lambda=6.0`, `min_child_weight=10.0`, `scale_pos_weight=7.50`, `NUM_ROUNDS=350`, `EARLY_STOPPING_ROUNDS=25`.

| Held-Out Test Group | Test Count | FP @ 0.60 | FPR @ 0.60 | FP @ 0.85 | FPR @ 0.85 |
|---|---:|---:|---:|---:|---:|
| Normal Everyday Users | 22,222 | 0 | 0.0000% | 0 | 0.0000% |
| Casual P2P Re-Spenders | 410 | 0 | 0.0000% | 0 | 0.0000% |
| Busy Merchants / Collectors | 3,216 | 1 | 0.0311% | 1 | 0.0311% |
| Payroll / Business Disbursements | 1,282 | 0 | 0.0000% | 0 | 0.0000% |
| Legit Large Payouts | 572 | 0 | 0.0000% | 0 | 0.0000% |
| **Overall Benign** | **27,702** | **1** | **0.0036%** | **1** | **0.0036%** |

- **Held-Out Mule Detection (`344` positives):** `PR-AUC = 0.9786` · `WATCH (>= 0.60)`: Precision `0.9967`, Recall `0.8750` (`301 / 344`, `FP=1, FN=43`) · `FREEZE (>= 0.85)`: Precision `0.9967`, Recall `0.8721` (`300 / 344`, `FP=1, FN=44`).
- **TreeSHAP Sanity Audit (Held-Out Mule Edges):**
  - `SMURF_OUT` (`0.9992`): `forward_ratio (+6.8764)`, `pass_through_sec (+2.0081)`, `log_amount_to_window_median (+1.4297)`
  - `RELAY_HOP` (`0.9990`): `forward_ratio (+5.4389)`, `log_amount_to_window_median (+2.7201)`, `pass_through_sec (+2.3292)`
  - `BURST_SPLIT_OUT` (`0.9995`): `forward_ratio (+7.0510)`, `pass_through_sec (+2.3112)`, `log_amount_to_window_median (+1.1913)`
  - `CYCLE_CLOSE` (`0.9989`): `forward_ratio (+5.4404)`, `log_amount_to_window_median (+2.7167)`, `pass_through_sec (+2.1980)`

---

## 4. Soak, E2E & External `SAML-D` Verification

- **50K Hot-Path Soak [`MuleRiskScorerSoakAndE2ETest`]** `totalElapsedMs = 19,434`, `p50 = 0.3144 ms`, `p95 = 0.3896 ms`, `p99 = 0.5368 ms`, `rssCheckpointsMB = [120.5, 81.5, 82.6, 82.7, 83.2, 83.5]` (`growth = 0.00 MB`).
- **E2E 4-Scenario Scores:**
  - Normal Baseline (max): `0.4108` (`ALLOW`)
  - Legitimate 2% Large Payouts (`₹75,000–₹2,50,000`): `0.0001` (`ALLOW`)
  - `₹1,00,000` Smurfing Burst (max): `0.9990` (`FREEZE`) — `forward_ratio (+6.1164)`, `log_amount_to_window_median (+2.2017)`, `pass_through_sec (+1.7147)`
  - `₹5,00,000` Smurfing Burst (max): `0.9987` (`FREEZE`) — `forward_ratio (+6.0594)`, `log_amount_to_window_median (+2.2088)`, `pass_through_sec (+1.6818)`
- **External `SAML-D.csv` Out-of-Domain False-Positive Stress Test (`EvaluateSamlD`):** Evaluates slow multi-day bank-wire AML data vs. sub-30-minute cyberfraud. On the first `1,000,000` rows (`267,646` Cash/Cheque skipped, `732,354` electronic rows scored including `731,794` benign), `BenignFPR = 0.0000%` (`0` false positives at both `0.60` and `0.85`).

