# MuleGuard Real-Time Instant-Payment Benchmarks

## Serving Model: Indian Instant-Payment (UPI / IMPS / NEFT / RTGS)

### Training Setup (`TrainInstantPayModel`)
- **Dataset:** 137,149 chronological transfers across 8 banks over 14 simulated days, streamed in strict timestamp order through `TemporalGraphExtractor(1800, 3, 2000.0)` with a 60/20/20 chronological split (`train=82,224`, `val=27,465`, `test=27,460`).
- **Traffic Mix:** ~82% Normal Users, ~10% Busy Merchants / Group Collectors (including 4–15 incoming `₹1,500–₹25,000` bursts within 30m), ~4.5% Payroll/Business Disbursements, ~2% Legitimate Large Payouts (`₹50,000–₹3,00,000`), Casual P2P Re-Spenders (`15%–45%` local forwarding within 5–600s), and ~1.5% Mule Attacks across 4 randomized typologies (Smurfing, Fast Relay Chains, Burst Split, Short Cycles) with outbound-only mule labels and `₹2,000–₹25,000` smurfing/split chunks overlapping normal traffic.
- **Feature Engineering:** Outbound-only `dormancy_gap_sec` (`lastOutboundActivityEpoch` updated on `fromToken` only) so inbound fan-in transfers do not wipe out a dormant account's dormancy gap before its first outbound hop.
- **Hyperparameters:** `objective=binary:logistic`, `eval_metric=logloss`, `tree_method=hist`, `max_depth=5`, `eta=0.05`, `subsample=0.8`, `colsample_bytree=0.8`, `reg_lambda=5.0`, `min_child_weight=10.0`, `scale_pos_weight=8.00`, `NUM_ROUNDS=350`, `EARLY_STOPPING_ROUNDS=25`.

### Held-Out Test Set: Per-Group Hard-Negative FPR

| Traffic Group | Test Count | FP @ 0.60 (`WATCH`) | FPR @ 0.60 | FP @ 0.85 (`FREEZE`) | FPR @ 0.85 |
|---|---:|---:|---:|---:|---:|
| Normal Everyday Users | 22,222 | 0 | 0.0000% | 0 | 0.0000% |
| Casual P2P Re-Spenders | 441 | 0 | 0.0000% | 0 | 0.0000% |
| Busy Merchants / Collectors | 2,720 | 0 | 0.0000% | 0 | 0.0000% |
| Payroll / Business Disbursements | 1,178 | 0 | 0.0000% | 0 | 0.0000% |
| Legit Large Payouts | 533 | 0 | 0.0000% | 0 | 0.0000% |
| **Overall Benign** | **27,094** | **0** | **0.0000%** | **0** | **0.0000%** |

### Held-Out Test Set: Unseen Mule Detection

| Tier | Threshold | PR-AUC | Precision | Recall | FPR | TP / FP / FN |
|---|---:|---:|---:|---:|---:|---|
| `WATCH` | 0.60 | 0.9931 | 1.0000 | 0.8884 | 0.0000% | 199 / 0 / 25 |
| `FREEZE` | 0.85 | 0.9931 | 1.0000 | 0.8393 | 0.0000% | 188 / 0 / 36 |

### TreeSHAP Top Positive Contributors (Held-Out Mule Test Edges)
- `SMURF_OUT` (`0.9990`): `forward_ratio (+6.2813)`, `pass_through_sec (+2.3759)`, `distinct_banks (+1.5579)`
- `RELAY_HOP` (`0.9985`): `forward_ratio (+5.5310)`, `pass_through_sec (+2.4578)`, `log_amount_to_window_median (+1.7324)`
- `BURST_SPLIT_OUT` (`0.9992`): `forward_ratio (+6.3331)`, `pass_through_sec (+2.4720)`, `distinct_banks (+1.5874)`
- `CYCLE_CLOSE` (`0.9985`): `forward_ratio (+5.5312)`, `pass_through_sec (+2.4644)`, `log_amount_to_window_median (+1.7311)`

### 50K Soak Test & End-to-End Serving Verification (`MuleRiskScorerSoakAndE2ETest`)
- **50,000 Hot-Path Calls (`inplace_predict`):** `totalElapsedMs=19832`, `p50=0.3337 ms`, `p95=0.4134 ms`, `p99=0.7503 ms` (`< 10.0 ms` target)
- **Memory Footprint (Windows `WorkingSet64`):** `rssCheckpointsMB=[123.0, 81.4, 82.6, 82.8, 83.1, 83.2]` (`growth=0.00 MB`)
- **E2E Scenario Verification:**
  - Normal Baseline (max): `0.5007` (`ALLOW`)
  - Legitimate 2% Large Payouts (`₹75,000–₹2,50,000`): `0.0001` (`ALLOW`)
  - `₹1,00,000` Smurfing Burst (max): `0.9952` (`FREEZE`) — `forward_ratio (+5.6671)`, `distinct_banks (+1.4529)`, `log_amount_to_window_median (+1.3403)`
  - `₹5,00,000` Smurfing Burst (max): `0.9954` (`FREEZE`) — `forward_ratio (+5.6647)`, `distinct_banks (+1.4590)`, `log_amount_to_window_median (+1.3622)`
