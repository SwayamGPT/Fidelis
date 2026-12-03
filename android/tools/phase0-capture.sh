#!/usr/bin/env bash
# Fidelis - Phase 0 Android capture helper (macOS/Linux). Same behaviour as phase0-capture.ps1.
# Usage: ./phase0-capture.sh [path/to/apk] [minutes]
set -euo pipefail
PKG=com.fidelis.diag
APK="${1:-}"
MINUTES="${2:-20}"
OUT="phase0-capture-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

adb get-state >/dev/null
[ -n "$APK" ] && adb install -r "$APK"
adb shell pm grant "$PKG" android.permission.DUMP
adb shell getprop ro.build.fingerprint > "$OUT/fingerprint.txt"
adb shell getprop ro.product.model > "$OUT/model.txt"
adb shell 'cat /proc/asound/cards' > "$OUT/asound-cards.txt" 2>&1 || true

pull() { adb pull "/sdcard/Android/data/$PKG/files/phase0" "$OUT/app-reports" || true; echo "Done. Send '$OUT' back."; }
trap pull EXIT

echo "Capturing for $MINUTES minutes. Run tests 1-4 in 'Fidelis Diagnostics' now. Ctrl+C stops early."
end=$(( $(date +%s) + MINUTES * 60 ))
while [ "$(date +%s)" -lt "$end" ]; do
  t=$(date +%H%M%S)
  adb shell 'dumpsys media.audio_flinger' > "$OUT/flinger-$t.txt" 2>&1 || true
  # shellcheck disable=SC2016  # $f must expand on the phone, not here
  adb shell 'for f in /proc/asound/card*/stream*; do echo "== $f"; cat "$f"; done' > "$OUT/asound-$t.txt" 2>&1 || true
  sleep 3
done
