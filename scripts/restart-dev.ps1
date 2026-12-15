<#
.SYNOPSIS
    One-click Build + Compile + Restart + Health-Check + WSL2 Keepalive script for Market Alpharsix Web.

.EXAMPLE
    .\scripts\restart-dev.ps1                  # Full build (Java 25 + Vue 3) + restart + keep WSL2 awake
    .\scripts\restart-dev.ps1 -NoBuild         # Fast restart without rebuilding images
    .\scripts\restart-dev.ps1 -BackendOnly     # Rebuild Java backend only + restart
    .\scripts\restart-dev.ps1 -FrontendOnly    # Rebuild Vue frontend only + restart
    .\scripts\restart-dev.ps1 -NoKeepAlive     # Restart & verify, then return to prompt
    .\scripts\restart-dev.ps1 -Proxy ""        # Direct internet (disable proxy)
#>
[CmdletBinding()]
param(
    [switch]$NoBuild,
    [switch]$BackendOnly,
    [switch]$FrontendOnly,
    [switch]$NoKeepAlive,
    [switch]$NoDb,
    [string]$Proxy = "http://127.0.0.1:7897",
    [string]$WslDistro = "Ubuntu-24.04",
    [int]$Tail = 20
)

$ErrorActionPreference = "Stop"

$ProjectWin = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if (-not (Test-Path -LiteralPath (Join-Path $ProjectWin "docker-compose.yml")) -or
    -not (Test-Path -LiteralPath (Join-Path $ProjectWin "scripts/restart-dev.sh"))) {
    throw "AlphaRsiX workspace not found"
}
$Drive = $ProjectWin.Substring(0, 1).ToLowerInvariant()
$Rest = $ProjectWin.Substring(2).Replace("\", "/")
$ProjectWsl = "/mnt/$Drive$Rest"

$ShArgs = @("--proxy", $Proxy, "--tail", "$Tail")
if ($NoBuild) {
    $ShArgs += "--no-build"
} elseif ($BackendOnly) {
    $ShArgs += "--backend-only"
} elseif ($FrontendOnly) {
    $ShArgs += "--frontend-only"
}
if ($NoKeepAlive) {
    $ShArgs += "--no-keepalive"
}
if ($NoDb) {
    $ShArgs += "--no-db"
}

$ArgString = ($ShArgs | ForEach-Object { "'$($_ -replace "'", "'\''")'" }) -join " "
$BashCmd = "cd '$ProjectWsl' && sed -i 's/\r$//' scripts/restart-dev.sh && chmod +x scripts/restart-dev.sh && exec bash scripts/restart-dev.sh $ArgString"

Write-Host "[WSL2:$WslDistro] Launching scripts/restart-dev.sh in $ProjectWsl ..." -ForegroundColor Cyan
& wsl.exe -d $WslDistro -e bash -c $BashCmd
exit $LASTEXITCODE
