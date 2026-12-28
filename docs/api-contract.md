# MuleGuard API & WebSocket Contract (Phase 4)

Real-time cyberfraud and rapid mule-hopping interception API. All endpoints operate strictly on **HMAC-SHA256 tokenized** account identifiers (`fromToken`, `toToken`) and `String bankId` (`BANK_A`, `BANK_B`, ...). Zero raw PII or account numbers cross the `com.muleguard.bank` boundary.

---

## 1. REST Endpoints

### `POST /api/v1/score`
Scores a single HMAC-tokenized transfer event through `TemporalGraphExtractor` → `MuleRiskScorer` → `DecisionPolicyService`.

**Request Body (`ScoreRequest`):**
```json
{
  "eventId": "TX-1042",
  "fromToken": "8f2a...64hex",
  "toToken": "3c9b...64hex",
  "fromBank": "BANK_A",
  "toBank": "BANK_B",
  "amountInr": 25000.0,
  "rail": "IMPS",
  "epochSec": 1750000000
}
```
- `eventId`, `fromToken`, `toToken`, `fromBank`, `toBank`: required (`@NotBlank`).
- `amountInr`: required (`@Positive`).
- `rail` (default `"UPI"`) and `epochSec` (default current UTC epoch seconds): optional.

**Response Body (`ScoreResponse`):**
```json
{
  "eventId": "TX-1042",
  "caseId": "CASE-1",
  "decision": "FREEZE",
  "tier": "FREEZE",
  "score": 0.9942,
  "reasonCodes": [
    "SCORE_ABOVE_FREEZE_THRESHOLD",
    "HIGH_FORWARD_RATIO",
    "RAPID_PASS_THROUGH",
    "MULTI_BANK_FAN_OUT"
  ],
  "topContributors": [
    { "featureName": "forward_ratio", "shapValue": 5.91, "featureValue": 0.25 }
  ],
  "overridden": false,
  "latencyMicros": 412
}
```

### `GET /api/v1/health`
Returns `{ "status": "UP", "scorerReady": true, "activeWindowEdges": 142 }`.

### `GET /api/v1/metrics`
Returns the latest `MetricsSnapshot`:
`{ totalScored, totalWatch, totalFreeze, amountInterceptedInr, amountLostSingleBankInr, currentTps, p99LatencyMs, activeWindowEdges, timestampEpochMs }`.

### `GET /api/cases?decision=FREEZE|WATCH` & `GET /api/cases/{caseId}`
Queries persisted `FrozenCaseEntity` audit records (top 100 ordered by `createdAt` desc).

### Simulator Controls
- `POST /api/simulator/toggle` (`{ "enabled": true|false }`)
- `POST /api/simulator/attack` (`{ "type": "SMURFING|CIRCULAR_LAYERING|DORMANT_MULE|TIME_DELAYED_DRIP", "amountInr": 500000, "sourceBank": "BANK_A" }`)
- `GET /api/config/banks` (`{ "bankCount": 6, "banks": ["BANK_A", ...] }`)

---

## 2. STOMP WebSocket Topics (`/ws`)

- **`/topic/alerts`**: 100% of `WATCH` (`>= 0.60`) and `FREEZE` (`>= 0.85`) alerts immediately (`AlertMessage`: `caseId`, `eventId`, `fromToken`, `toToken`, `fromBank`, `toBank`, `amountInr`, `rail`, `decision`, `tier`, `score`, `reasonCodes`, `topContributors`, `overridden`, `epochSec`).
- **`/topic/transfers`**: Normal `ALLOW` transfers sampled/throttled to `muleguard.ws.max-normal-edges-per-sec` (default `12/sec`).
- **`/topic/metrics`**: Rolled-up `MetricsSnapshot` every `muleguard.ws.metrics-interval-ms` (default `250 ms`).
