# bin\fukuii.bat on Windows (B-1293): the launcher's defaults, then JAVA_OPTS, then arguments. The real java prints its
# flags and its version (-J-version comes last: java ignores what follows it), and exits before it looks for the main class, so the launcher needs no lib folder.
# Usage: test_launcher_java_opts.ps1 -Bat <fukuii.bat> -Ini <application.ini>
param([Parameter(Mandatory)][string]$Bat, [Parameter(Mandatory)][string]$Ini)
$ErrorActionPreference = 'Stop'
$root = Join-Path ([IO.Path]::GetTempPath()) "fukuii-launcher-$PID"
New-Item -ItemType Directory "$root\bin", "$root\conf", "$root\lib" | Out-Null
Copy-Item $Bat "$root\bin\fukuii.bat"
Copy-Item $Ini "$root\conf\application.ini"
$script:failed = $false

function Get-Flags([string]$javaOpts, [string[]]$arguments) {
  $env:JAVA_OPTS = "$javaOpts -XX:+PrintFlagsFinal".Trim()
  $out = & "$root\bin\fukuii.bat" @arguments "-J-version" etc 2>&1 | ForEach-Object { "$_" }
  if (-not ($out -match 'MaxHeapSize')) { $out | Select-Object -Last 20 | Write-Host; throw 'java printed no flags' }
  $flags = @{}
  foreach ($line in $out) { if ($line -match '^\s*\S+\s+(\w+)\s+=\s+(\S*)') { $flags[$Matches[1]] = $Matches[2] } }
  $flags
}
function Test-Equal([string]$what, $actual, $expected) {
  if ("$actual" -eq "$expected") { Write-Host "ok    $what" }
  else { Write-Host "FAIL  ${what}: expected '$expected', got '$actual'"; $script:failed = $true }
}

try {
  $f = Get-Flags '' @()
  Test-Equal 'the default heap without JAVA_OPTS' $f.MaxHeapSize (3GB)
  $f = Get-Flags '-Xmx2g -Xms512m' @()
  Test-Equal 'JAVA_OPTS sets the heap' $f.MaxHeapSize (2GB)
  Test-Equal 'JAVA_OPTS sets the initial heap' $f.InitialHeapSize (512MB)
  Test-Equal 'the other defaults stay' $f.MaxDirectMemorySize (512MB)
  Test-Equal 'the JDK workaround stays' $f.ReduceAllocationMerges 'false'
  $f = Get-Flags '-Xmx2g' @('-J-Xmx1536m')
  Test-Equal 'an argument wins over JAVA_OPTS' $f.MaxHeapSize (1536MB)
  $f = Get-Flags '-Xmx512m' @()
  Test-Equal 'a heap below the default -Xms starts' $f.MaxHeapSize (512MB)
  Add-Content "$root\conf\application.ini" "-Dfukuii.test=ini"
  $f = Get-Flags '-Xmx2g' @()
  Test-Equal 'another line in application.ini changes nothing' $f.MaxHeapSize (2GB)
} finally {
  Remove-Item -Recurse -Force $root
}
if ($script:failed) { exit 1 }
exit 0
