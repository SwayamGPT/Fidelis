#!/usr/bin/env bash
# Downloads the Spotify App Remote SDK (Apache-2.0, not published to Maven Central) and checks
# its SHA-256. The App Remote backend is compiled into the player only once this file is present.
set -euo pipefail
cd "$(dirname "$0")"
VERSION="0.8.0"
TAG="v0.8.0-appremote_v2.1.0-auth"
SHA256="b5a6dd880eaf01f63a871cba9ef7af77c341f8a94ffc8fdf2e9021f9a9d4c198"
OUT="libs/spotify-app-remote-release-${VERSION}.aar"
URL="https://github.com/spotify/android-sdk/releases/download/${TAG}/spotify-app-remote-release-${VERSION}.aar"
mkdir -p libs
if [ ! -f "$OUT" ] || ! echo "${SHA256}  ${OUT}" | sha256sum -c --status; then
  curl -fsSL --retry 4 -o "${OUT}.part" "$URL"
  echo "${SHA256}  ${OUT}.part" | sha256sum -c --quiet
  mv "${OUT}.part" "$OUT"
fi
echo "OK ${OUT}"
