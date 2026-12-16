# Run in a separate Windows Python environment. Do not configure account passwords here.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$TerminalPath,
  [Parameter(Mandatory)][string]$PythonPath,
  [Parameter(Mandatory)][string]$Venue,
  [Parameter(Mandatory)][string]$Symbol,
  [Parameter(Mandatory)][string]$BrokerSymbol,
  [Parameter(Mandatory)][string]$Start,
  [Parameter(Mandatory)][string]$End,
  [Parameter(Mandatory)][ValidateSet("US_DST_EET","EU_DST_EET","UTC")][string]$Clock,
  [Parameter(Mandatory)][string]$OutDir,
  [ValidateRange(1,4)][int]$ChunkHours=2,
  [ValidateRange(0,5000)][int]$SleepMs=300,
  [ValidateRange(1,32767)][int]$CoreMask=1,
  [switch]$Resume,
  [switch]$LaunchTerminal
)
$ErrorActionPreference='Stop'
$exe=(Get-Item -LiteralPath $TerminalPath).FullName
$py=(Get-Item -LiteralPath $PythonPath).FullName
$terminalDir=Split-Path -Parent $exe
$marker=Join-Path $terminalDir '.alpharsix-readonly-portable'
if ((Split-Path -Leaf $exe) -ine 'terminal64.exe' -or !(Test-Path -LiteralPath $marker -PathType Leaf)) {
  throw 'Use a dedicated marked portable terminal64.exe, not the live terminal.'
}
$current=[System.Diagnostics.Process]::GetCurrentProcess()
$originalMask=$current.ProcessorAffinity
$originalPriority=$current.PriorityClass
if (($originalMask.ToInt64() -band $CoreMask) -ne $CoreMask) {
  throw 'CoreMask requests a CPU outside the current process affinity.'
}
$matches=@(Get-Process -Name 'terminal64' -ErrorAction SilentlyContinue | Where-Object { $_.Path -ieq $exe })
if ($matches.Count -gt 1) { throw 'More than one matching terminal process.' }
if (!$matches -and !$LaunchTerminal) {
  throw 'Start the dedicated terminal in /portable mode first, or use -LaunchTerminal.'
}

try {
  $current.PriorityClass='BelowNormal'
  $current.ProcessorAffinity=[IntPtr]$CoreMask
  if (!$matches) {
    $terminal=Start-Process -FilePath $exe -ArgumentList '/portable' -WorkingDirectory $terminalDir -WindowStyle Hidden -PassThru
  } else {
    $terminal=$matches[0]
  }
  $terminal.PriorityClass='BelowNormal'
  $terminal.ProcessorAffinity=[IntPtr]$CoreMask
  $params=@((Join-Path $PSScriptRoot 'mt5_throttled_export.py'),
    '--terminal-path',$exe,'--venue',$Venue,'--symbol',$Symbol,'--broker-symbol',$BrokerSymbol,
    '--start',$Start,'--end',$End,'--clock',$Clock,'--out-dir',$OutDir,'--chunk-hours',$ChunkHours,'--sleep-ms',$SleepMs)
  if ($Resume) { $params+='--resume' }
  if (!$matches -and $LaunchTerminal) {
    Start-Sleep -Seconds 2
    if ($terminal.HasExited) { throw "The dedicated portable terminal exited during startup." }
    $params+="--wait-for-terminal"
  }
  & $py @params
  if ($LASTEXITCODE -ne 0) { throw "Read-only export stopped (exit $LASTEXITCODE)." }
} finally {
  $current.ProcessorAffinity=$originalMask
  $current.PriorityClass=$originalPriority
}
