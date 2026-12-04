<#
.SYNOPSIS
  Installs the Fidelis hub as a Windows service (runs in Session 0, with nobody logged in).

.DESCRIPTION
  - Copies this distribution to -InstallDir.
  - Downloads WinSW v2.12.0 (service wrapper) and verifies its pinned SHA-256.
  - Runs the service as the virtual account "NT SERVICE\FidelisHub" (no password, no logon rights elsewhere).
  - Data dir (databases, TLS key, backups) is ACL'd to SYSTEM, Administrators and the service only.
  - The service gets Modify on the music folder (imports land there in Phase 4).
  - The control pipe admits SYSTEM, Administrators and the user running this script (the desktop app user).
  - Opens the HTTPS port on the Private firewall profile only.
  - Auto-restart on failure; automatic (delayed) start.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File install-service.ps1 -MusicDir "D:\Music"
#>
param(
    [Parameter(Mandatory = $true)][string]$MusicDir,
    [int]$Port = 8443,
    [string]$Name = "Fidelis hub",
    [string]$InstallDir = "$env:ProgramFiles\Fidelis Hub",
    [string]$DataDir = "$env:ProgramData\Fidelis\hub"
)
$ErrorActionPreference = "Stop"

$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw "Run this from an elevated (Administrator) PowerShell." }
if (-not (Test-Path $MusicDir -PathType Container)) { throw "Music folder not found: $MusicDir" }

$ServiceId = "FidelisHub"
$Account = "NT SERVICE\$ServiceId"
$WinswUrl = "https://github.com/winsw/winsw/releases/download/v2.12.0/WinSW-x64.exe"
$WinswSha256 = "05b82d46ad331cc16bdc00de5c6332c1ef818df8ceefcd49c726553209b3a0da"
$dist = Split-Path -Parent $PSScriptRoot   # the extracted fidelis-hub folder (bin, lib, runtime, windows)

if (Get-Service $ServiceId -ErrorAction SilentlyContinue) {
    Write-Host "Stopping the existing service for upgrade..."
    Stop-Service $ServiceId -Force -ErrorAction SilentlyContinue
}

Write-Host "Installing files to $InstallDir"
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
foreach ($d in "bin", "lib", "runtime", "windows") {
    if (Test-Path (Join-Path $dist $d)) {
        Remove-Item -Recurse -Force (Join-Path $InstallDir $d) -ErrorAction SilentlyContinue
        Copy-Item -Recurse (Join-Path $dist $d) (Join-Path $InstallDir $d)
    }
}

$wrapper = Join-Path $InstallDir "fidelis-hub-service.exe"
if (-not (Test-Path $wrapper) -or (Get-FileHash $wrapper -Algorithm SHA256).Hash -ne $WinswSha256.ToUpper()) {
    Write-Host "Downloading WinSW..."
    Invoke-WebRequest -Uri $WinswUrl -OutFile "$wrapper.download" -UseBasicParsing
    $h = (Get-FileHash "$wrapper.download" -Algorithm SHA256).Hash
    if ($h -ne $WinswSha256.ToUpper()) { Remove-Item "$wrapper.download"; throw "WinSW hash mismatch: $h" }
    Move-Item -Force "$wrapper.download" $wrapper
}

$javaHome = if (Test-Path (Join-Path $InstallDir "runtime\bin\java.exe")) { Join-Path $InstallDir "runtime" } elseif ($env:JAVA_HOME) { $env:JAVA_HOME } else { throw "No bundled runtime and JAVA_HOME is not set (Java 17+ required)." }

@"
<service>
  <id>$ServiceId</id>
  <name>Fidelis hub</name>
  <description>Fidelis library hub: HTTPS API for paired devices, library indexer, acquisition worker. Never touches audio devices.</description>
  <executable>%BASE%\bin\fidelis-hub.bat</executable>
  <arguments>run</arguments>
  <env name="JAVA_HOME" value="$javaHome"/>
  <env name="FIDELIS_HUB_DATA" value="$DataDir"/>
  <startmode>Automatic</startmode>
  <delayedAutoStart>true</delayedAutoStart>
  <onfailure action="restart" delay="10 sec"/>
  <onfailure action="restart" delay="30 sec"/>
  <onfailure action="restart" delay="2 min"/>
  <resetfailure>1 hour</resetfailure>
  <stoptimeout>15 sec</stoptimeout>
  <logpath>$DataDir\logs</logpath>
  <log mode="roll-by-size"><sizeThreshold>10240</sizeThreshold><keepFiles>8</keepFiles></log>
</service>
"@ | Set-Content -Encoding UTF8 (Join-Path $InstallDir "fidelis-hub-service.xml")

if (-not (Get-Service $ServiceId -ErrorAction SilentlyContinue)) {
    & $wrapper install | Write-Host
}
# Virtual service account: its own SID, no password, no interactive logon.
& sc.exe config $ServiceId obj= "$Account" | Write-Host

Write-Host "Securing $DataDir"
New-Item -ItemType Directory -Force -Path $DataDir, (Join-Path $DataDir "logs") | Out-Null
& icacls $DataDir /inheritance:r /grant:r "*S-1-5-18:(OI)(CI)F" "*S-1-5-32-544:(OI)(CI)F" "${Account}:(OI)(CI)M" | Out-Null
& icacls $MusicDir /grant "${Account}:(OI)(CI)M" | Out-Null

$userSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$props = Join-Path $DataDir "hub.properties"
@"
name=$Name
music.dir=$($MusicDir -replace '\\', '/')
port=$Port
pipe.user.sid=$userSid
"@ | Set-Content -Encoding ASCII $props

$rule = "Fidelis hub (HTTPS $Port)"
Get-NetFirewallRule -DisplayName $rule -ErrorAction SilentlyContinue | Remove-NetFirewallRule
New-NetFirewallRule -DisplayName $rule -Direction Inbound -Protocol TCP -LocalPort $Port -Action Allow -Profile Private | Out-Null

Start-Service $ServiceId
Start-Sleep -Seconds 5
Write-Host ""
Write-Host "Installed. Status:" (Get-Service $ServiceId).Status
Write-Host "Pair a phone:  & '$InstallDir\bin\fidelis-hub.bat' pair"
Write-Host "Logs:          $DataDir\logs"
