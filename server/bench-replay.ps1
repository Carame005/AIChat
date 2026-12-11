<#
.SYNOPSIS
  Synthetic chat + summary load against llama-server (no private content).

.DESCRIPTION
  Sends a growing synthetic roleplay prompt on slot 0, then a short summary
  completion on slot 1, measuring TTFT-ish latency and HTTP status.
  Use with bench-monitor.ps1 for VRAM/slots CSV.

.EXAMPLE
  .\bench-replay.ps1 -Turns 4 -Model Chaos-Unknown-12b.Q4_K_M
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8081",
    [string]$ApiKey = "caramel-local-key",
    [string]$Model = "Chaos-Unknown-12b.Q4_K_M",
    [int]$Turns = 3,
    [int]$MaxTokens = 64,
    [string]$OutCsv = ""
)

$ErrorActionPreference = "Stop"
if (-not $OutCsv) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $OutCsv = Join-Path $PSScriptRoot "logs\bench-replay-$stamp.csv"
}
$dir = Split-Path -Parent $OutCsv
if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }

$headers = @{
    Authorization = "Bearer $ApiKey"
    "Content-Type" = "application/json"
    Accept = "application/json"
}

"ts,turn,kind,slot,status,ms,charsOut,errClass" | Set-Content -LiteralPath $OutCsv -Encoding utf8

function Invoke-Complete([int]$Slot, [object[]]$Messages, [int]$MaxTok, [string]$Kind, [int]$Turn) {
    $body = @{
        model = $Model
        messages = $Messages
        stream = $false
        temperature = 0.7
        max_tokens = $MaxTok
        id_slot = $Slot
        cache_prompt = $true
    } | ConvertTo-Json -Depth 6
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $status = 0
    $chars = 0
    $errClass = ""
    try {
        $resp = Invoke-WebRequest -Uri "$BaseUrl/v1/chat/completions?autoload=true" `
            -Method POST -Headers $headers -Body $body -UseBasicParsing -TimeoutSec 600
        $status = [int]$resp.StatusCode
        $json = $resp.Content | ConvertFrom-Json
        $text = $json.choices[0].message.content
        if ($text) { $chars = $text.Length }
    } catch {
        $status = -1
        $msg = $_.Exception.Message
        if ($msg -match "503") { $errClass = "HTTP_503" }
        elseif ($msg -match "context|n_ctx|too long") { $errClass = "CONTEXT_EXCEEDED" }
        else { $errClass = "UNKNOWN" }
        Write-Warning "$Kind turn=$Turn failed: $msg"
    }
    $sw.Stop()
    $ts = Get-Date -Format "o"
    "$ts,$Turn,$Kind,$Slot,$status,$($sw.ElapsedMilliseconds),$chars,$errClass" |
        Add-Content -LiteralPath $OutCsv -Encoding utf8
}

Write-Host "Replay $Turns turns against $BaseUrl model=$Model"
$history = @(
    @{ role = "system"; content = "You are BenchBot. Stay in character. Reply briefly." }
)

for ($t = 1; $t -le $Turns; $t++) {
    $user = "Turn $t. The explorer notes landmark $t near the river and asks what happens next. " +
        ("Detail padding $t. " * 40)
    $history += @{ role = "user"; content = $user }
    Invoke-Complete -Slot 0 -Messages $history -MaxTok $MaxTokens -Kind "chat" -Turn $t

    $summaryPrompt = @"
You are a concise story memory writer.
## Location / Time / Situation
## Character Information and Traits
## Important Events and Consequences
Update sections only. No dialogue.
Previous: explorer near river.
NEW: landmark $t observed.
Updated background memory:
"@
    Invoke-Complete -Slot 1 -Messages @(@{ role = "user"; content = $summaryPrompt }) `
        -MaxTok 120 -Kind "summary" -Turn $t
}

Write-Host "Done. CSV: $OutCsv"
Write-Host "Tip: compare prompt eval lines in logs\llama-server.log (LOG_VERBOSITY=2)."
