param(
    [string]$Server = "http://127.0.0.1:8088",
    [string]$Token = "",
    [string]$Mt5Exe = "",
    [string]$Mt5DataDir = "",
    [string]$WatchDir = ""
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$agentPy = Join-Path $scriptDir "mt5_tester_agent.py"

function Find-RealWindowsPython {
    foreach ($candidate in @("py", "python3", "python")) {
        $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -notlike "*WindowsApps*") {
            return $candidate
        }
    }
    return $null
}

$winPy = Find-RealWindowsPython
if ($winPy) {
    $pyArgs = @()
    if ($winPy -eq "py") { $pyArgs += "-3" }
    $pyArgs += @($agentPy, "--server", $Server)
    if ($Token) { $pyArgs += @("--token", $Token) }
    if ($Mt5Exe) { $pyArgs += @("--mt5-exe", $Mt5Exe) }
    if ($Mt5DataDir) { $pyArgs += @("--mt5-data-dir", $Mt5DataDir) }
    if ($WatchDir) { $pyArgs += @("--watch-dir", $WatchDir) }

    Write-Host "Starting Windows MT5 Strategy Tester Agent ($winPy) -> $Server" -ForegroundColor Cyan
    & $winPy @pyArgs
} else {
    # Fallback cleanly to WSL2 Python 3 with Windows Interop (can invoke Windows terminal64.exe directly)
    $wslAgentPy = (& wsl -e wslpath -u $agentPy).Trim()
    $wslArgs = @("python3", $wslAgentPy, "--server", $Server)
    if ($Token) { $wslArgs += @("--token", $Token) }
    if ($Mt5Exe) { $wslArgs += @("--mt5-exe", $Mt5Exe) }
    if ($Mt5DataDir) { $wslArgs += @("--mt5-data-dir", $Mt5DataDir) }
    if ($WatchDir) { $wslArgs += @("--watch-dir", $WatchDir) }

    Write-Host "Native Windows Python not found; starting MT5 Agent via WSL2 Python 3 (Windows Interop) -> $Server" -ForegroundColor Cyan
    & wsl -e @wslArgs
}
