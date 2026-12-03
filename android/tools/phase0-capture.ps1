# Lossless Hub - Phase 0 Android capture helper (Windows PowerShell)
#
# Usage (from this folder, phone connected over USB with USB debugging on):
#   .\phase0-capture.ps1 -Apk ..\..\dist\audio-diagnostics-debug.apk      # first run: installs the app
#   .\phase0-capture.ps1                                                  # later runs
#
# While this script runs (default 20 minutes) it snapshots audio_flinger and /proc/asound every
# 3 seconds, so the framework and kernel state during each test is captured even if the app
# itself cannot read them. Run the tests in the app meanwhile. At the end it pulls the app's
# reports. Send the whole output folder back.
#
# Note: while the phone's USB port is used by the DAC you need adb over Wi-Fi:
#   adb tcpip 5555   (with the phone on USB once)  then  adb connect <phone-ip>:5555
# or on Android 11+: Developer options > Wireless debugging > Pair device.

param(
    [string]$Apk = "",
    [int]$Minutes = 20,
    [string]$Adb = "adb"
)

$ErrorActionPreference = "Stop"
$pkg = "com.losslesshub.diag"
$out = "phase0-capture-" + (Get-Date -Format "yyyyMMdd-HHmmss")
New-Item -ItemType Directory -Path $out | Out-Null

& $Adb get-state | Out-Null

if ($Apk -ne "") {
    Write-Host "Installing $Apk ..."
    & $Adb install -r $Apk
}

Write-Host "Granting DUMP permission (lets the app read dumpsys itself) ..."
& $Adb shell pm grant $pkg android.permission.DUMP

& $Adb shell getprop ro.build.fingerprint | Out-File "$out\fingerprint.txt" -Encoding utf8
& $Adb shell getprop ro.product.model | Out-File "$out\model.txt" -Encoding utf8
& $Adb shell 'cat /proc/asound/cards' | Out-File "$out\asound-cards.txt" -Encoding utf8

Write-Host "Capturing for $Minutes minutes. Open 'LH Audio Diagnostics' and run tests 1-4 now. Ctrl+C stops early."
$end = (Get-Date).AddMinutes($Minutes)
try {
    while ((Get-Date) -lt $end) {
        $t = Get-Date -Format "HHmmss"
        & $Adb shell 'dumpsys media.audio_flinger' | Out-File "$out\flinger-$t.txt" -Encoding utf8
        & $Adb shell 'for f in /proc/asound/card*/stream*; do echo "== $f"; cat "$f"; done' 2>&1 |
            Out-File "$out\asound-$t.txt" -Encoding utf8
        Start-Sleep -Seconds 3
    }
}
finally {
    Write-Host "Pulling app reports ..."
    & $Adb pull "/sdcard/Android/data/$pkg/files/phase0" "$out\app-reports"
    Write-Host "Done. Send the folder '$out' (zip it) back."
}
