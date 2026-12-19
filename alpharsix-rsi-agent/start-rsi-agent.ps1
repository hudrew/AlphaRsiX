param(
    [ValidateSet("127.0.0.1")]
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 8095
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (Get-Command uv -ErrorAction SilentlyContinue) {
    Write-Host "[α-Rsi] Starting alpharsix-rsi-agent via uv on http://$BindHost`:$Port ..." -ForegroundColor Cyan
    uv run uvicorn alpharsix_rsi.main:app --host $BindHost --port $Port
} else {
    Write-Host "[α-Rsi] uv not found, falling back to python -m uvicorn ..." -ForegroundColor Yellow
    $env:PYTHONPATH = Join-Path $PSScriptRoot "src"
    python -m uvicorn alpharsix_rsi.main:app --host $BindHost --port $Port
}
