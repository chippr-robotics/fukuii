<#
.SYNOPSIS
Builds the release's Windows installer, fukuii-<version>-windows-x64.msi.

.DESCRIPTION
The installer holds the release distribution (the contents of fukuii-<version>.zip, unchanged but for the two edits
below) and a Java 25 runtime, so a machine needs nothing else to run fukuii. It is built with WiX 5 from fukuii.wxs.

Two edits to the distribution, both because it is laid out for Linux first:
  * the POSIX launchers in bin\ are left out;
  * conf\application.ini loses its -XX:HeapDumpPath line (the Docker path /app/data/logs), so a heap dump goes to
    the folder the node was started in.

The runtime is the JRE at -JreHome, copied whole into runtime\. In CI that is the Temurin 25 JRE that
actions/setup-java installs (java-package: jre), the same runtime the Chocolatey package depends on.

.EXAMPLE
packaging/windows/build.ps1 -Zip fukuii-0.16.0.zip -Version 0.16.0 -JreHome $env:JAVA_HOME -OutDir out
#>
param(
  [Parameter(Mandatory)][string]$Zip,
  [Parameter(Mandatory)][string]$Version,
  [Parameter(Mandatory)][string]$JreHome,
  [Parameter(Mandatory)][string]$OutDir
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$WixVersion = '5.0.2'

# An MSI version is three numbers: major and minor below 256, build below 65536.
if ($Version -notmatch '^(\d+)\.(\d+)\.(\d+)$') { throw "not a release version: '$Version'" }
if ([int]$Matches[1] -gt 255 -or [int]$Matches[2] -gt 255 -or [int]$Matches[3] -gt 65535) {
  throw "'$Version' does not fit a Windows Installer version"
}

$zipPath = (Resolve-Path $Zip).Path
$jre = (Resolve-Path $JreHome).Path
New-Item -ItemType Directory -Force $OutDir | Out-Null
$out = Join-Path (Resolve-Path $OutDir).Path "fukuii-$Version-windows-x64.msi"

$work = Join-Path ([IO.Path]::GetTempPath()) "fukuii-msi-$Version"
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory $work | Out-Null
$stage = Join-Path $work 'stage'

# The distribution: fukuii-<version>\{bin,lib,conf,...} becomes the install folder.
Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $work)
$unzipped = Join-Path $work "fukuii-$Version"
if (-not (Test-Path $unzipped)) { throw "$Zip does not hold fukuii-$Version\" }
Rename-Item $unzipped 'stage'
foreach ($f in 'bin\fukuii.bat', 'lib', 'conf\app.conf', 'conf\application.ini', 'LICENSE') {
  if (-not (Test-Path (Join-Path $stage $f))) { throw "$f is missing from $Zip" }
}
Get-ChildItem (Join-Path $stage 'bin') -File | Where-Object Extension -ne '.bat' | Remove-Item
$ini = Join-Path $stage 'conf\application.ini'
$lines = @(Get-Content $ini)
$kept = @($lines | Where-Object { $_ -notmatch '^-J-XX:HeapDumpPath=' })
if ($kept.Count -ne $lines.Count - 1) { throw "expected one -J-XX:HeapDumpPath line in conf\application.ini, found $($lines.Count - $kept.Count)" }
Set-Content -Path $ini -Value $kept -Encoding utf8NoBOM

# The runtime. `release` names its version without starting it; then start the copy, to know it is whole.
if (-not (Test-Path (Join-Path $jre 'bin\java.exe'))) { throw "no bin\java.exe under $JreHome" }
$javaVersion = (Select-String -Path (Join-Path $jre 'release') -Pattern '^JAVA_VERSION="([^"]+)"').Matches[0].Groups[1].Value
if ([int]($javaVersion -split '\.')[0] -lt 25) { throw "fukuii needs Java 25 or newer; $JreHome is $javaVersion" }
$runtime = Join-Path $stage 'runtime'
Copy-Item -Recurse $jre $runtime
& (Join-Path $runtime 'bin\java.exe') -version
if ($LASTEXITCODE -ne 0) { throw "the copied runtime does not start (exit $LASTEXITCODE)" }
"Bundling Java $javaVersion from $jre"

# The licence dialog takes RTF: the distribution's LICENSE as one monospaced block.
$license = Get-Content -Raw (Join-Path $stage 'LICENSE')
$escaped = $license -replace '\\', '\\' -replace '([{}])', '\$1' -replace "`r?`n", "\par`r`n"
$rtf = Join-Path $work 'license.rtf'
Set-Content -Path $rtf -Value ('{\rtf1\ansi\deff0{\fonttbl{\f0\fmodern Consolas;}}\f0\fs16 ' + $escaped + '}') -Encoding ascii

# WiX, pinned. `dotnet tool update` installs the tool when it is missing and moves it to this version otherwise.
# WiX 6 and later come with the Open Source Maintenance Fee terms; moving to them is a decision, not a version bump.
dotnet tool update --global wix --version $WixVersion --allow-downgrade
if ($LASTEXITCODE -ne 0) { throw "could not install WiX $WixVersion" }
$wix = Join-Path $env:USERPROFILE '.dotnet\tools\wix.exe'
& $wix extension add --global "WixToolset.UI.wixext/$WixVersion"
if ($LASTEXITCODE -ne 0) { throw "could not add the WiX UI extension" }

& $wix build (Join-Path $PSScriptRoot 'fukuii.wxs') -arch x64 -ext WixToolset.UI.wixext -bindpath $PSScriptRoot `
  -d "Version=$Version" -d "StageDir=$stage" -d "LicenseRtf=$rtf" -o $out
if ($LASTEXITCODE -ne 0) { throw "wix build failed (exit $LASTEXITCODE)" }

Remove-Item -Recurse -Force $work
Get-Item $out | ForEach-Object { "built $($_.FullName) ($([math]::Round($_.Length / 1MB)) MB)" }
