param(
    [string]$BaseUrl = "http://localhost:8080",
    [string]$ApiKey = $env:MULEGUARD_API_KEY
)

$ErrorActionPreference = "Stop"
$headers = @{ "Content-Type" = "application/json" }
if ($ApiKey) {
    $headers["X-API-Key"] = $ApiKey
}

Write-Host "[1/4] Checking GET $BaseUrl/api/v1/health ..."
$health = Invoke-RestMethod -Uri "$BaseUrl/api/v1/health" -Method Get
if ($health.status -ne "UP") {
    throw "Unexpected health status: $($health.status)"
}
Write-Host "  OK: status=$($health.status), activeWindowEdges=$($health.activeWindowEdges)"

$eventId = "SMOKE-" + [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$body = @{
    eventId = $eventId
    fromToken = "8f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a68f2a9c10b3e4f5a6"
    toToken = "3c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a67893c9b1d2e4f5a6789"
    fromBank = "BANK_A"
    toBank = "BANK_B"
    amountInr = 1500.0
    rail = "UPI"
} | ConvertTo-Json

Write-Host "[2/4] Scoring event $eventId + idempotent retry ..."
$res1 = Invoke-RestMethod -Uri "$BaseUrl/api/v1/score" -Method Post -Headers $headers -Body $body
$res2 = Invoke-RestMethod -Uri "$BaseUrl/api/v1/score" -Method Post -Headers $headers -Body $body
if ($res1.decision -ne $res2.decision -or $res1.score -ne $res2.score) {
    throw "Idempotent retry mismatch!"
}
Write-Host "  OK: decision=$($res1.decision), score=$($res1.score)"

Write-Host "[3/4] Querying GET $BaseUrl/api/cases ..."
$cases = Invoke-RestMethod -Uri "$BaseUrl/api/cases" -Method Get
Write-Host "  OK: returned $($cases.Count) persisted cases"

Write-Host "[4/4] Checking STOMP/SockJS endpoint $BaseUrl/ws/info ..."
$wsInfo = Invoke-RestMethod -Uri "$BaseUrl/ws/info" -Method Get
Write-Host "  OK: websocket=$($wsInfo.websocket)"

Write-Host "`nAll E2E smoke checks passed!"
