<#
.SYNOPSIS
Installs the Windows installer silently, runs fukuii from it, and uninstalls it again.

.DESCRIPTION
It changes the machine (Program Files\Fukuii, the machine PATH, the Start menu), so it is for CI runners and throwaway
machines. Run it elevated.

.EXAMPLE
packaging/windows/test.ps1 -Msi out/fukuii-0.16.0-windows-x64.msi -Version 0.16.0
#>
param(
  [Parameter(Mandatory)][string]$Msi,
  [Parameter(Mandatory)][string]$Version
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$msiPath = (Resolve-Path $Msi).Path
$install = Join-Path $env:ProgramFiles 'Fukuii'
$shortcut = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\Fukuii.lnk'
$logDir = Join-Path ([IO.Path]::GetTempPath()) 'fukuii-msi-test'
New-Item -ItemType Directory -Force $logDir | Out-Null

function Invoke-Msiexec([string]$verb, [string]$name) {
  $log = Join-Path $logDir "$name.log"
  $p = Start-Process msiexec.exe -ArgumentList "$verb `"$msiPath`" /qn /norestart /l*v `"$log`"" -Wait -PassThru
  if ($p.ExitCode -ne 0) {
    Get-Content $log -Tail 80
    throw "msiexec $verb exited $($p.ExitCode)"
  }
}
function Get-MachinePath { @([Environment]::GetEnvironmentVariable('Path', 'Machine') -split ';' | Where-Object { $_ }) }
function Get-Installed {
  Get-ItemProperty 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*' |
    Where-Object { $_.PSObject.Properties['DisplayName'] -and $_.DisplayName -eq 'Fukuii' }
}

if (Test-Path $install) { throw "$install exists already; this test wants a machine without fukuii" }

Invoke-Msiexec '/i' 'install'

foreach ($f in 'fukuii.cmd', 'bin\fukuii.bat', 'conf\app.conf', 'conf\application.ini', 'runtime\bin\java.exe', 'LICENSE') {
  if (-not (Test-Path (Join-Path $install $f))) { throw "$f was not installed" }
}
if (-not (Get-ChildItem (Join-Path $install 'lib') -Filter '*.jar')) { throw 'lib\ holds no jars' }
if (Select-String -Path (Join-Path $install 'conf\application.ini') -Pattern '^-J-XX:HeapDumpPath=' -Quiet) {
  throw 'conf\application.ini still names a heap-dump path'
}
if (Test-Path (Join-Path $install 'bin\fukuii')) { throw 'the POSIX launcher was installed' }
$entry = @(Get-Installed)
if ($entry.Count -ne 1) { throw "expected one Fukuii entry in Installed apps, found $($entry.Count)" }
if ($entry[0].DisplayVersion -ne $Version) { throw "installed version is $($entry[0].DisplayVersion), not $Version" }
if (-not (Get-MachinePath | Where-Object { $_.TrimEnd('\') -eq $install })) { throw "$install is not on the machine PATH" }
if (-not (Test-Path $shortcut)) { throw 'no Start menu entry' }

# Run it the way a new terminal does: the PATH as the machine now has it, and a JAVA_HOME that is not Java 25
# (the runner's Java 17 when it has one), which fukuii.cmd must ignore in favour of the bundled runtime.
$env:Path = [Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + [Environment]::GetEnvironmentVariable('Path', 'User')
$env:JAVA_HOME = if ($env:JAVA_HOME_17_X64) { $env:JAVA_HOME_17_X64 } else { 'C:\no-such-java' }
Remove-Item Env:FUKUII_JAVA_HOME -ErrorAction SilentlyContinue
"JAVA_HOME=$env:JAVA_HOME"
$found = (Get-Command fukuii).Source
if ($found -ne (Join-Path $install 'fukuii.cmd')) { throw "fukuii on the PATH is $found" }

Push-Location $env:TEMP
try {
  $help = @(fukuii cli --help)
  if ($LASTEXITCODE -ne 0) { throw "fukuii cli --help exited $LASTEXITCODE" }
  $help | Select-Object -First 5

  # -XshowSettings prints the JVM's properties on stderr; java.home says which runtime started.
  $ErrorActionPreference = 'Continue'
  $settings = (fukuii '-J-XshowSettings:properties' cli --help 2>&1 | Out-String)
  $ErrorActionPreference = 'Stop'
  $javaHome = [regex]::Match($settings, 'java\.home = (.+)').Groups[1].Value.Trim()
  "java.home = $javaHome"
  if ($javaHome -ne (Join-Path $install 'runtime')) { throw 'fukuii did not start on the bundled runtime' }

  # The chain registry is read from conf\ under Program Files, a path with a space in it.
  $chains = (fukuii chains list | Out-String)
  if ($LASTEXITCODE -ne 0) { throw "fukuii chains list exited $LASTEXITCODE" }
  if ($chains -notmatch '\bmordor\b') { throw 'fukuii chains list does not name mordor' }
} finally {
  Pop-Location
}

Invoke-Msiexec '/x' 'uninstall'

if (Test-Path $install) { Get-ChildItem -Recurse $install | Select-Object -First 20 FullName; throw "$install survived the uninstall" }
if (@(Get-Installed).Count -ne 0) { throw 'Fukuii is still listed in Installed apps' }
if (Get-MachinePath | Where-Object { $_.TrimEnd('\') -eq $install }) { throw "$install is still on the machine PATH" }
if (Test-Path $shortcut) { throw 'the Start menu entry survived the uninstall' }

"PASS: $(Split-Path -Leaf $msiPath) installs, runs on its own Java runtime and uninstalls"
