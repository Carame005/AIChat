<#
.SYNOPSIS
  Poll llama-server health/slots and nvidia-smi into a CSV baseline.

.DESCRIPTION
  Phase 1 instrumentation helper. Does not send chat content.
  Run while the app or bench-replay.ps1 is exercising the server.

.EXAMPLE
  .\bench-monitor.ps1 -Seconds 120 -OutCsv .\logs\bench-monitor.csv
#>
param(
    [string]$BaseUrl = "http://127.0.0.1:8081",
    [string]$ApiKey = "caramel-local-key",
    [int]$Seconds = 60,
    [int]$IntervalMs = 2000,
    [string]$OutCsv = ""
)

$ErrorActionPreference = "Continue"
if (-not $OutCsv) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $OutCsv = Join-Path $PSScriptRoot "logs\bench-monitor-$stamp.csv"
}
$dir = Split-Path -Parent $OutCsv
if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }

$headers = @{ Authorization = "Bearer $ApiKey" }
"ts,health,slotsJsonLen,vramUsedMiB,gpuUtil" | Set-Content -LiteralPath $OutCsv -Encoding utf8

$deadline = (Get-Date).AddSeconds($Seconds)
Write-Host "Monitoring $BaseUrl for $Seconds s -> $OutCsv"
while ((Get-Date) -lt $deadline) {
    $ts = Get-Date -Format "o"
    $health = ""
    $slotsLen = 0
    try {
        $h = Invoke-WebRequest -Uri "$BaseUrl/health" -Headers $headers -UseBasicParsing -TimeoutSec 5
        $health = $h.StatusCode
    } catch {
        $health = "err"
    }
    try {
        $s = Invoke-WebRequest -Uri "$BaseUrl/slots" -Headers $headers -UseBasicParsing -TimeoutSec 5
        $slotsLen = $s.Content.Length
    } catch {
        $slotsLen = -1
    }
    $vram = ""
    $util = ""
    try {
        $nvsmi = & nvidia-smi --query-gpu=memory.used,utilization.gpu --format=csv,noheader,nounits 2>$null
        if ($nvsmi) {
            $parts = ($nvsmi | Select-Object -First 1) -split ","
            $vram = $parts[0].Trim()
            $util = $parts[1].Trim()
        }
    } catch {}
    "$ts,$health,$slotsLen,$vram,$util" | Add-Content -LiteralPath $OutCsv -Encoding utf8
    Start-Sleep -Milliseconds $IntervalMs
}
Write-Host "Done. CSV: $OutCsv"
