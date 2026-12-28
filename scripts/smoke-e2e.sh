#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${1:-http://localhost:8080}"
API_KEY="${MULEGUARD_API_KEY:-}"

AUTH_HEADER=()
if [[ -n "$API_KEY" ]]; then
  AUTH_HEADER=(-H "X-API-Key: $API_KEY")
fi

echo "[1/4] Checking GET $BASE_URL/api/v1/health ..."
curl -fsS "$BASE_URL/api/v1/health" | grep -q '"status":"UP"'
echo "  OK: health UP"

EVENT_ID="SMOKE-$(date +%s)"
PAYLOAD=$(cat <<EOF
{
  "eventId": "$EVENT_ID",
  "fromToken": "8f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a6",
  "toToken": "3c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a6789",
  "fromBank": "BANK_A",
  "toBank": "BANK_B",
  "amountInr": 1500.0,
  "rail": "UPI"
}
EOF
)

echo "[2/4] Scoring event $EVENT_ID + idempotent retry ..."
RES1=$(curl -fsS -X POST "$BASE_URL/api/v1/score" -H "Content-Type: application/json" "${AUTH_HEADER[@]}" -d "$PAYLOAD")
RES2=$(curl -fsS -X POST "$BASE_URL/api/v1/score" -H "Content-Type: application/json" "${AUTH_HEADER[@]}" -d "$PAYLOAD")
echo "  OK: $RES1"
if [[ "$RES1" != "$RES2" ]]; then
  echo "ERROR: Idempotent retry response differed: $RES2" >&2
  exit 1
fi

echo "[3/4] Querying GET $BASE_URL/api/cases ..."
curl -fsS "$BASE_URL/api/cases" > /dev/null
echo "  OK: /api/cases reachable"

echo "[4/4] Checking STOMP/SockJS endpoint $BASE_URL/ws/info ..."
curl -fsS "$BASE_URL/ws/info" | grep -q '"websocket":true'
echo "  OK: /ws/info reachable"

echo "All E2E smoke checks passed!"
