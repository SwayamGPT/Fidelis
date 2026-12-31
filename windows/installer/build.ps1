<#
  Builds the Fidelis for Windows installer: fidelis-player-windows-<version>.msi.

  -Version      release name (0.0.14, 0.0.14-rc1); the MSI takes the numeric part
  -CoreInstall  the core from `gradlew :desktop-core:installDist` (bin, lib)
  -Native       fidelis_audio.dll, fidelis_torrent.dll, fidelis-model-host.exe and their THIRD-PARTY-NOTICES-*.txt
  -Stage        an empty folder to assemble the installed tree in
  -Out          the .msi to write
#>
param(
    [Parameter(Mandatory)][string]$Version,
    [Parameter(Mandatory)][string]$CoreInstall,
    [Parameter(Mandatory)][string]$Native,
    [Parameter(Mandatory)][string]$Stage,
    [Parameter(Mandatory)][string]$Out
)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$repo = Resolve-Path "$here\..\.."
$numeric = ($Version -split '-')[0]
if ($numeric -notmatch '^\d+\.\d+\.\d+$') { throw "version $Version has no numeric MAJOR.MINOR.BUILD" }

if (Test-Path $Stage) { Remove-Item -Recurse -Force $Stage }
New-Item -ItemType Directory -Force $Stage | Out-Null

# 1. The WinUI app (self-contained .NET and Windows App SDK).
dotnet publish "$repo\windows\Fidelis.WinUI" -c Release -r win-x64 -p:Platform=x64 "-p:Version=$numeric" -o $Stage
if ($LASTEXITCODE -ne 0) { throw "dotnet publish failed" }

# 2. The core, its native parts and notices.
Copy-Item -Recurse $CoreInstall "$Stage\core"
New-Item -ItemType Directory -Force "$Stage\core\native" | Out-Null
Copy-Item "$Native\*" "$Stage\core\native\"
foreach ($f in 'fidelis_audio.dll', 'fidelis_torrent.dll', 'fidelis-model-host.exe') {
    if (-not (Test-Path "$Stage\core\native\$f")) { throw "missing $f in $Native" }
}
Copy-Item "$here\THIRD-PARTY-NOTICES-windows-app.txt" $Stage

# 3. A Java runtime for the core (jlink): the modules the jars use, plus those loaded by name at run time.
$jars = (Get-ChildItem "$Stage\core\lib\*.jar").FullName
$found = (& jdeps --ignore-missing-deps --print-module-deps --multi-release 17 @jars 2>$null)
$modules = @('java.base', 'java.desktop', 'java.logging', 'java.management', 'java.naming', 'java.net.http', 'java.prefs', 'java.sql',
    'java.xml', 'java.security.jgss', 'jdk.crypto.ec', 'jdk.crypto.cryptoki', 'jdk.unsupported', 'jdk.charsets', 'jdk.localedata', 'jdk.zipfs', 'jdk.httpserver')
if ($LASTEXITCODE -eq 0 -and $found) { $modules += ($found -split ',') }
$modules = ($modules | Where-Object { $_ } | Sort-Object -Unique) -join ','
Write-Host "jlink modules: $modules"
& jlink --add-modules $modules --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output "$Stage\core\runtime"
if ($LASTEXITCODE -ne 0) { throw "jlink failed" }

# 4. The MSI.
& wix build "$here\Fidelis.wxs" -arch x64 -d "Version=$numeric" -d "SourceDir=$Stage" -d "Icon=$repo\windows\Fidelis.WinUI\Assets\fidelis.ico" `
    -sice ICE38 -sice ICE64 -sice ICE91 -o $Out
if ($LASTEXITCODE -ne 0) { throw "wix build failed" }
Get-Item $Out | Format-List Name, Length
