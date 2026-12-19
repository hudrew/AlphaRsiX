param(
    [string]$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path,
    [switch]$SkipWsl
)

$ErrorActionPreference = "Stop"

function Write-Step([string]$Message) {
    Write-Host "`n==> $Message" -ForegroundColor Cyan
}

function Test-IsAdmin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

if (-not (Test-IsAdmin)) {
    Write-Host "Requesting Administrator privileges for JDK 25, Maven, and WSL2 setup..." -ForegroundColor Yellow
    $argList = @(
        "-NoProfile",
        "-ExecutionPolicy", "Bypass",
        "-File", "`"$PSCommandPath`"",
        "-RepoRoot", "`"$RepoRoot`""
    )
    if ($SkipWsl) { $argList += "-SkipWsl" }
    Start-Process -FilePath "powershell.exe" -Verb RunAs -ArgumentList $argList
    exit 0
}

if (-not (Test-Path $RepoRoot)) {
    throw "Repository directory not found: $RepoRoot"
}

try {
# 1. Install and verify alpharsix-web
Write-Step "1/4 Installing alpharsix-web dependencies and running typecheck / test / build"
Push-Location (Join-Path $RepoRoot "alpharsix-web")
try {
    npm ci
    if ($LASTEXITCODE -ne 0) { throw "npm ci failed (exit $LASTEXITCODE)" }
    npm run typecheck
    if ($LASTEXITCODE -ne 0) { throw "npm run typecheck failed (exit $LASTEXITCODE)" }
    npm test
    if ($LASTEXITCODE -ne 0) { throw "npm test failed (exit $LASTEXITCODE)" }
    npm run build
    if ($LASTEXITCODE -ne 0) { throw "npm run build failed (exit $LASTEXITCODE)" }
    Write-Host "alpharsix-web checks passed!" -ForegroundColor Green
} finally {
    Pop-Location
}

# 2. Install Eclipse Temurin JDK 25 and Apache Maven via winget
Write-Step "2/4 Installing Eclipse Temurin JDK 25 and Apache Maven"
if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
    throw "winget not found. Please install App Installer from Microsoft Store or install JDK 25 and Maven manually."
}

winget install --id EclipseAdoptium.Temurin.25.JDK -e --accept-source-agreements --accept-package-agreements
winget install --id Apache.Maven -e --accept-source-agreements --accept-package-agreements

# Refresh PATH in current session and locate JDK 25
$machinePath = [Environment]::GetEnvironmentVariable("Path", "Machine")
$userPath = [Environment]::GetEnvironmentVariable("Path", "User")
$env:Path = "$machinePath;$userPath"

$jdk25 = Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory -Filter "jdk-25*" -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending |
    Select-Object -First 1

if ($jdk25) {
    Write-Host "Detected Temurin JDK 25: $($jdk25.FullName)" -ForegroundColor Green
    [Environment]::SetEnvironmentVariable("JAVA_HOME", $jdk25.FullName, "Machine")
    $env:JAVA_HOME = $jdk25.FullName
    $env:Path = "$($jdk25.FullName)\bin;$env:Path"
} else {
    Write-Host "Could not auto-detect jdk-25* under C:\Program Files\Eclipse Adoptium. Please check installation path." -ForegroundColor Yellow
}

# 3. Verify Java 25 and Maven backend build
Write-Step "3/4 Verifying Java 25 and alpharsix backend test suite"
java -version
if (Get-Command mvn -ErrorAction SilentlyContinue) {
    mvn -version
    Push-Location $RepoRoot
    try {
        mvn -B -ntp -f alpharsix/pom.xml verify
        if ($LASTEXITCODE -ne 0) { throw "mvn verify failed (exit $LASTEXITCODE)" }
        Write-Host "alpharsix backend verification passed!" -ForegroundColor Green
    } finally {
        Pop-Location
    }
} else {
    Write-Host "mvn not detected in current session (open a new shell to refresh PATH), then run: mvn -B -ntp -f alpharsix/pom.xml verify" -ForegroundColor Yellow
}

# 4. Install WSL2 Ubuntu 24.04
if (-not $SkipWsl) {
    Write-Step "4/4 Checking and installing WSL2 (Ubuntu-24.04)"
    $wslCheck = cmd /c "wsl -l -q 2>nul"
    if ($LASTEXITCODE -eq 0 -and ($wslCheck -join "`n") -match "Ubuntu-24\.04") {
        Write-Host "WSL2 Ubuntu-24.04 is already installed. Skipping." -ForegroundColor Green
    } else {
        wsl --install -d Ubuntu-24.04
        Write-Host "WSL2 install command finished. Reboot if prompted to complete setup." -ForegroundColor Yellow
    }
}

Write-Host "`nAll steps completed!" -ForegroundColor Green
} catch {
    Write-Host "`nERROR: $($_.Exception.Message)" -ForegroundColor Red
} finally {
    Read-Host "Press Enter to close this window"
}
