param(
    [string]$Server = "http://127.0.0.1:8088",
    [string]$Token = "",
    [string]$Mt5Exe = "",
    [string]$Mt5DataDir = "",
    [string[]]$WorkerDirs = @(),
    [int]$MaxWorkers = 0,
    [string]$WatchDir = ""
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$agentPy = Join-Path $scriptDir "mt5_tester_agent.py"

# Normalize comma-separated or array -WorkerDirs
$normalizedWorkerDirs = @()
foreach ($raw in $WorkerDirs) {
    foreach ($part in ($raw -split ',')) {
        $trimmed = $part.Trim()
        if ($trimmed) { $normalizedWorkerDirs += $trimmed }
    }
}

# When -WorkerDirs is specified without explicit primary paths, pin primary to slot[0]
# so auto-detection never falls back to a standard/live MT5 installation.
if ($normalizedWorkerDirs.Count -gt 0) {
    if (-not $Mt5DataDir) { $Mt5DataDir = $normalizedWorkerDirs[0] }
    if (-not $Mt5Exe) { $Mt5Exe = Join-Path $normalizedWorkerDirs[0] "terminal64.exe" }
    if ($MaxWorkers -le 0) { $MaxWorkers = $normalizedWorkerDirs.Count }
}
if ($MaxWorkers -le 0) { $MaxWorkers = 1 }

function Find-RealWindowsPython {
    foreach ($candidate in @("py", "python3", "python")) {
        $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -notlike "*WindowsApps*") {
            return $candidate
        }
    }
    return $null
}

$commonArgs = @("--server", $Server, "--max-workers", "$MaxWorkers")
if ($Token) { $commonArgs += @("--token", $Token) }
if ($Mt5Exe) { $commonArgs += @("--mt5-exe", $Mt5Exe) }
if ($Mt5DataDir) { $commonArgs += @("--mt5-data-dir", $Mt5DataDir) }
foreach ($wd in $normalizedWorkerDirs) { $commonArgs += @("--worker-dirs", $wd) }
if ($WatchDir) { $commonArgs += @("--watch-dir", $WatchDir) }

$winPy = Find-RealWindowsPython
if ($winPy) {
    $pyArgs = @()
    if ($winPy -eq "py") { $pyArgs += "-3" }
    $pyArgs += @($agentPy) + $commonArgs

    Write-Host "Starting Windows MT5 Strategy Tester Agent ($winPy, maxWorkers=$MaxWorkers) -> $Server" -ForegroundColor Cyan
    & $winPy @pyArgs
} else {
    # Fallback cleanly to WSL2 Python 3 with Windows Interop (can invoke Windows terminal64.exe directly)
    $wslAgentPy = (& wsl -e wslpath -u $agentPy).Trim()
    $wslArgs = @("python3", $wslAgentPy) + $commonArgs

    Write-Host "Native Windows Python not found; starting MT5 Agent via WSL2 Python 3 (Windows Interop, maxWorkers=$MaxWorkers) -> $Server" -ForegroundColor Cyan
    & wsl -e @wslArgs
}
