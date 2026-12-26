# MuleGuard Offline Model Benchmarks (IBM AML HI-Small)

## Hyperparameters
- `MAX_DEPTH=6`, `ETA=0.080`, `NUM_ROUNDS=400`, `EARLY_STOPPING_ROUNDS=30`, `MIN_CHILD_WEIGHT=5.0`, `SUBSAMPLE=0.85`, `COLSAMPLE=0.85`

## Test Set Comparison (`test.svm`)

| Model | Threshold | PR-AUC | Precision | Recall | F1 | FPR |
|---|---:|---:|---:|---:|---:|---:|
| Federated XGBoost | 0.60 | 0.0278 | 0.1261 | 0.0420 | 0.0630 | 0.0003 |
| Federated XGBoost (FREEZE) | 0.85 | 0.0278 | 0.5417 | 0.0130 | 0.0254 | 0.0000 |
| Single-Bank XGBoost | 0.50 | 0.0135 | 0.0014 | 0.0390 | 0.0026 | 0.0320 |
| Static Amount Rule | 3.00 | 0.0021 | 0.0015 | 0.1698 | 0.0030 | 0.1251 |

## Validation Threshold Sweep (`val.svm`, Best F1 @ 0.60)

| Threshold | Precision | Recall | F1 | FPR |
|---:|---:|---:|---:|---:|
| 0.50 | 0.0910 | 0.0794 | 0.0848 | 0.0009 |
| 0.55 | 0.1580 | 0.0704 | 0.0974 | 0.0004 |
| 0.60 | 0.2655 | 0.0603 | 0.0983 | 0.0002 |
| 0.65 | 0.3857 | 0.0543 | 0.0952 | 0.0001 |
| 0.70 | 0.4940 | 0.0412 | 0.0761 | 0.0000 |
| 0.75 | 0.5965 | 0.0342 | 0.0646 | 0.0000 |
| 0.80 | 0.6739 | 0.0312 | 0.0596 | 0.0000 |
| 0.85 | 0.9643 | 0.0271 | 0.0528 | 0.0000 |
| 0.90 | 1.0000 | 0.0090 | 0.0179 | 0.0000 |
| 0.95 | 0.0000 | 0.0000 | 0.0000 | 0.0000 |

## Feature Importance (Gain)

| Rank | Feature | Gain |
|---:|---|---:|
| 1 | `u_out_count` | 690.7033 |
| 2 | `dormancy_gap_sec` | 401.6474 |
| 3 | `log_amount_to_window_median` | 381.4745 |
| 4 | `u_unique_receivers` | 339.8650 |
| 5 | `v_in_count` | 228.9701 |
| 6 | `sender_amount_ratio` | 192.2264 |
| 7 | `distinct_banks` | 162.6466 |
| 8 | `forward_ratio` | 82.0778 |
| 9 | `u_in_count` | 81.4944 |
| 10 | `pass_through_sec` | 76.1212 |
| 11 | `u_unique_senders` | 71.2091 |
| 12 | `has_short_cycle` | 65.4203 |
| 13 | `is_cross_bank` | 47.9784 |
