# Windows equivalent of fetch-sdk.sh.
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$Version = "0.8.0"
$Tag = "v0.8.0-appremote_v2.1.0-auth"
$Sha256 = "b5a6dd880eaf01f63a871cba9ef7af77c341f8a94ffc8fdf2e9021f9a9d4c198"
$Out = "libs/spotify-app-remote-release-$Version.aar"
New-Item -ItemType Directory -Force libs | Out-Null
if (-not (Test-Path $Out) -or (Get-FileHash $Out -Algorithm SHA256).Hash.ToLower() -ne $Sha256) {
    Invoke-WebRequest "https://github.com/spotify/android-sdk/releases/download/$Tag/spotify-app-remote-release-$Version.aar" -OutFile "$Out.part"
    if ((Get-FileHash "$Out.part" -Algorithm SHA256).Hash.ToLower() -ne $Sha256) { throw "SHA-256 mismatch" }
    Move-Item -Force "$Out.part" $Out
}
Write-Output "OK $Out"
