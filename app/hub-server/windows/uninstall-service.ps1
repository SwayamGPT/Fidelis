<#
.SYNOPSIS
  Removes the Fidelis hub service, its firewall rule and program files. Keeps the data directory
  (library database, backups, TLS identity) unless -RemoveData is given. Never touches music files.
#>
param(
    [string]$InstallDir = "$env:ProgramFiles\Fidelis Hub",
    [string]$DataDir = "$env:ProgramData\Fidelis\hub",
    [switch]$RemoveData
)
$ErrorActionPreference = "Stop"
$ServiceId = "FidelisHub"
if (Get-Service $ServiceId -ErrorAction SilentlyContinue) {
    Stop-Service $ServiceId -Force -ErrorAction SilentlyContinue
    & (Join-Path $InstallDir "fidelis-hub-service.exe") uninstall | Write-Host
}
Get-NetFirewallRule -DisplayName "Fidelis hub (HTTPS *" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Remove-Item -Recurse -Force $InstallDir -ErrorAction SilentlyContinue
if ($RemoveData) { Remove-Item -Recurse -Force $DataDir -ErrorAction SilentlyContinue; Write-Host "Data removed." }
else { Write-Host "Kept $DataDir (library database, backups, TLS identity). Re-installing keeps paired devices." }
