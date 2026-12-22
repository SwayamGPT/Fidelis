# Fidelis

[![App](https://github.com/SwayamGPT/Fidelis/actions/workflows/app.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/app.yml)
[![Android](https://github.com/SwayamGPT/Fidelis/actions/workflows/android.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/android.yml)
[![Acquisition](https://github.com/SwayamGPT/Fidelis/actions/workflows/acquisition.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/acquisition.yml)
[![Spotify Connect](https://github.com/SwayamGPT/Fidelis/actions/workflows/spotify.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/spotify.yml)
[![Windows audio engine](https://github.com/SwayamGPT/Fidelis/actions/workflows/windows.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/windows.yml)

**Your music. Your fidelity. Your library.**

A local-first music platform for Android 14+ and Windows. Your own FLAC library plays bit-perfect through a USB DAC. Spotify is an optional remote-controlled fallback. A separate, user-started acquisition workflow (slskd) fills the library.

The architecture is frozen; see [`docs/architecture.md`](docs/architecture.md). Production code lives in [`app/`](app/README.md); Phase 0 spikes live apart from it, so experiments never become accidental architecture. Phases 0–8 are implemented in software: the Android and Windows players, the library, the hub, acquisition, Spotify, phone ↔ hub sync and DSP/AutoEQ are in `app/`. Hardware runs (DAC, phone, PC, slskd, a Spotify account) are still pending.

```
.github/workflows/app.yml       CI: production build (tests, lint, player APK); signed player APK on v* tags
.github/workflows/android.yml   CI: tests + lint + debug APK on every push; signed GitHub Release on v* tags
.github/workflows/windows.yml   CI: Rust engine tests/clippy, C ABI smoke, JNA tests on Linux + Windows, spike zip
.github/workflows/acquisition.yml   CI: slskd spike tests (ranking, journal, C1 against a fake slskd)
.github/workflows/spotify.yml   CI: Spotify Connect spike tests (PKCE, Web API, D2 against a fake Spotify)
docs/
  architecture.md           frozen architecture spec
  spotify-policy-review.md  D3: what Fidelis may do with Spotify (quoted, dated)
  releasing.md              signing secrets, cutting a release, verifying downloads
app/                        production Gradle build (see app/README.md)
  codec-flac/               own FLAC decoder with MD5-verified bit-exact output
  audio-api/                output planning + verification model (shared Android/Windows)
  core-playback/            playback engine: gapless, format changes, seek, device re-plan
  library/                  library DB (SQLDelight), scanner, identity matching, verification
  hub-api/, hub-server/     the Windows hub service: HTTPS API, pairing, sync, control pipe
  hub-client/               phone side of the hub: pinned HTTPS, sync, offline copies, resolver
  hub-control/              control-pipe client (desktop app, CLI)
  spotify/                  Spotify provider: PKCE, Connect control, search, session arbiter (policy-gated)
  desktop-app/              the Windows player (Compose Desktop, WASAPI exclusive via the Rust engine)
  android-app/              the Android player (bit-perfect USB output)
android/                    Phase 0 Android spike (Gradle project)
  core-diag/                pure-Kotlin parsers + pass/fail verdict logic (JVM unit tests)
  audio-diagnostics/        diagnostics APK: DAC detection, direct AudioTrack bit-perfect tests, Media3 spike
  spotify-remote/           D1 Spotify App Remote spike APK (SDK fetched by fetch-sdk.sh)
  tools/                    phase0-capture.ps1 / .sh: adb helper that installs, grants DUMP, captures evidence
reports/
  phase-0-test-plan.md      procedures + pass conditions for every Phase 0 test
  phase-0-results.md        results table (filled from returned evidence)
  hardware-matrix.md        phones / DACs / PCs tested
windows/                    Phase 0 Windows spike (see windows/README.md)
  fidelis-audio/            Rust WASAPI-exclusive engine + PCM buffer contract, C ABI 2 (fidelis_audio.dll; used by app/desktop-app)
  jna-spike/                Kotlin/JVM control plane over JNA: FLAC decode, B1-B5 tests, CLI
acquisition/                Phase 0 slskd spike (see acquisition/README.md)
  slskd-spike/              slskd REST client, two-stage ranking, import journal, C1 test CLI
spotify/                    Phase 0 Spotify spikes (see spotify/README.md)
  connect-spike/            D2: OAuth PKCE + Web API Connect control, session handoff, CLI
```

## Get the APK

Download the latest signed build from the repository's **Releases** page, or a debug build from any CI run's artifacts. See [`docs/releasing.md`](docs/releasing.md) to verify it.

## Build the diagnostics APK yourself

Requirements: JDK 17+ and the Android SDK (platform 36, build-tools 36). Point `android/local.properties` at the SDK (`sdk.dir=...`).

```bash
cd android
./gradlew :core-diag:test                 # parser + verdict unit tests
./gradlew :audio-diagnostics:assembleDebug
# → audio-diagnostics/build/outputs/apk/debug/audio-diagnostics-debug.apk
```

## Run it

See `reports/phase-0-test-plan.md` §A. In short:
1. Pair the phone for wireless adb, since the DAC occupies the USB port.
2. Plug in the DAC. Turn its volume down or take the IEMs out.
3. Run `android/tools/phase0-capture.ps1 -Apk <apk>` on the PC.
4. Run buttons 1–4 in "Fidelis Diagnostics".
5. Send back the `phase0-capture-*` folder.

## Licence

Copyright (c) 2026 Swayam Gupta. All rights reserved. Fidelis is **not open source**: the code
may not be copied, reused or redistributed. Contributions are welcome under the terms in
[LICENSE](LICENSE) and [CONTRIBUTING.md](CONTRIBUTING.md).
