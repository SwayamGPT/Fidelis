<p align="center"><img src="docs/assets/fidelis-icon.png" width="128" alt="Fidelis icon"></p>

# Fidelis

[![App](https://github.com/SwayamGPT/Fidelis/actions/workflows/app.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/app.yml)
[![Android](https://github.com/SwayamGPT/Fidelis/actions/workflows/android.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/android.yml)
[![Acquisition](https://github.com/SwayamGPT/Fidelis/actions/workflows/acquisition.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/acquisition.yml)
[![Spotify Connect](https://github.com/SwayamGPT/Fidelis/actions/workflows/spotify.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/spotify.yml)
[![Windows audio engine](https://github.com/SwayamGPT/Fidelis/actions/workflows/windows.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/windows.yml)
[![Torrent engine](https://github.com/SwayamGPT/Fidelis/actions/workflows/torrent.yml/badge.svg)](https://github.com/SwayamGPT/Fidelis/actions/workflows/torrent.yml)

**Your music. Your fidelity. Your library.**

A local-first music platform for Android 14+ and Windows. Your own lossless library (FLAC, WAV, AIFF) plays bit-perfect through a USB DAC. Spotify is an optional remote-controlled fallback. A user-started acquisition workflow fills the library: the built-in Soulseek client and, as an experimental option that is off by default, BitTorrent (magnets, `.torrent` files and your own Torznab indexers). Every acquired file is decoded in full and verified before it reaches the library, whatever its source.

The architecture is frozen; see [`docs/architecture.md`](docs/architecture.md). Production code lives in [`app/`](app/README.md); Phase 0 spikes live apart from it, so experiments never become accidental architecture. Phases 0–8 and P0–P10 are implemented in software: the Android and Windows players, the library, the hub, the built-in Soulseek client, Spotify, phone ↔ hub sync, DSP/AutoEQ, Direct USB, the authenticity inspector, loudness and lyrics, network sources, DLNA casting and in-app updates are in `app/`.

**Streaming and the DJ:** songs from Soulseek, BitTorrent and the Internet Archive can also be played without adding them to the library, from a size-limited cache (1–20 GB). An optional DJ, off by default, builds sessions from your library and listening history on the device itself. It works without a language model; a small one can be downloaded for plain-language requests, intros and new-song ideas. Both features are built and tested in CI and on an Android emulator, but their checks on real devices are still open; see [`docs/evidence/streaming-dj/`](docs/evidence/streaming-dj/specification.md).

**Hardware status:** on the owner's OnePlus (Android 16, no bit-perfect mixer), Direct USB plays a 24-bit / 96 kHz FLAC to the Headphone Zone × DDHiFi DAC **bit-perfect, verified to USB transfer completion** (2026-12-22). Other rates, the full certification run, Windows hardware, slskd and a Spotify account are still pending; see [`docs/hardware-matrix.md`](docs/hardware-matrix.md).

**Look and feel:** both apps share one design system (`app/design`): 8 themes on Android (Fidelis, Material You, Minimal, AMOLED, Glass, Soft, Brutalist, Vibrant) and 8 on Windows (Fidelis, Fluent, Windows, AMOLED, Glass, Modern Media, Minimal, Neon), each in light and dark, with Follow system, an accent from the album art, the theme or your own colour, and reduce motion / transparency. Fidelis (the original look) is the default. See [Themes](app/README.md#themes-and-layout).

```
.github/workflows/app.yml       CI: production build (tests, lint, player APK); signed player APK on v* tags
.github/workflows/android.yml   CI: tests + lint + debug APK on every push; signed GitHub Release on v* tags
.github/workflows/windows.yml   CI: Rust engine tests/clippy, C ABI smoke, JNA tests on Linux + Windows, spike zip
.github/workflows/torrent.yml   CI: BitTorrent engine (Linux, native Windows MSVC, Android arm64), Kotlin provider over JNA
.github/workflows/acquisition.yml   CI: slskd spike tests (ranking, journal, C1 against a fake slskd)
.github/workflows/spotify.yml   CI: Spotify Connect spike tests (PKCE, Web API, D2 against a fake Spotify)
.github/workflows/dj-model.yml  CI: the DJ's language-model host, built and tested with real models
.github/workflows/android-emulator.yml   CI: streaming, torrent and DJ-model tests on an Android emulator
docs/
  architecture.md           frozen architecture spec
  canonical-pcm.md          Canonical PCM v1: the audio identity shared by FLAC, WAV and AIFF (with test vectors)
  evidence/streaming-dj/    streaming and DJ: specification, one report per gate, screenshots
  release-evidence/         per-release hardware evidence (template; nothing passes without evidence)
  spotify-policy-review.md  D3: what Fidelis may do with Spotify (quoted, dated)
  releasing.md              signing secrets, cutting a release, verifying downloads, in-app updates
  release-checklist.md      the release gate (CI and person checks)
  hardware-matrix.md        devices tested, with evidence; profiles in docs/hardware/
  licenses.md               every dependency and its licence (scripts/licence-audit.sh, scripts/cargo-licence-audit.py)
  windows-asio.md           why Windows output is WASAPI exclusive, not ASIO
app/                        production Gradle build (see app/README.md)
  codec-flac/               own FLAC, WAV (RIFF/RF64/BW64) and AIFF/AIFC decoders, the format registry, Canonical PCM (+ DSF/DFF, DoP)
  audio-api/                output planning + verification model (shared Android/Windows)
  core-playback/            playback engine: gapless, crossfade, format changes, seek, device re-plan
  dsp/                      EQ/AutoEQ, resampler, dither, true-peak limiter (never called bit-perfect)
  library/                  library DB (SQLDelight), scanner, identity matching, verification, playlists
  soulseek/, acquisition/   built-in Soulseek client; verified, journalled, format-aware acquisition engine (provider API)
  torrent/                  BitTorrent provider (experimental): engine binding (JNA/JNI), transfer groups, Torznab discovery
  stream/                   streaming core: progressive sources and the crash-safe stream cache
  analysis/                 music analysis for the DJ: tempo, key, energy, loudness (pure Kotlin)
  dj/                       the DJ: listening signals, taste, recommender, sessions (no model needed)
  dj-model/                 the optional language model: catalogue, download, constrained output, host client
  netsource/                Subsonic, WebDAV/HTTP and SMB sources (original files only)
  cast/                     DLNA/UPnP casting with queue, volume and availability
  design/                   design system: tokens, 12 themes x light/dark, contrast checks (pure Kotlin)
  update/                   in-app updates from GitHub Releases (SHA-256 verified)
  hub-api/, hub-server/     the Windows hub service: HTTPS API, pairing, sync, control pipe
  hub-client/               phone side of the hub: pinned HTTPS, sync, offline copies, resolver
  hub-control/              control-pipe client (desktop app, CLI)
  spotify/                  Spotify provider: PKCE, Connect control, search, session arbiter (policy-gated)
  desktop-core/             the Windows player's engine side, without a window (player, library, downloads, DJ, Spotify), driven by the WinUI app
  android-app/              the Android player (bit-perfect mixer, Direct USB, AAudio exclusive)
native/model-host/          C++ host for the DJ's language model (llama.cpp), run as its own process
tools/                      helpers that make analysis test data and pin the DJ models
CONTRIBUTING.md             how to contribute (see LICENSE: proprietary, contributions welcome)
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
  fidelis-audio/            Rust WASAPI-exclusive engine + PCM buffer contract, C ABI 4 (fidelis_audio.dll; used by app/desktop-core)
  fidelis-torrent/          Rust BitTorrent engine: pinned, vendored librqbit behind a C ABI; Fidelis-owned storage, path rules, network policy (SPIKE.md)
  jna-spike/                Kotlin/JVM control plane over JNA: FLAC decode, B1-B5 tests, CLI
  Fidelis.WinUI/            the Windows app (WinUI 3, C#): pages, Mica, Windows media controls; starts the core
  Fidelis.Core/             the app's typed bridge to the core (JSON lines), with contract tests (Fidelis.Core.Tests)
  Fidelis.WinUI.SmokeTest/  drives the installed app on CI (FlaUI): plays, downloads from a stand-in Soulseek, every page
  installer/                the MSI (WiX v5): app, core with its own Java runtime, native parts, notices
  bridge-fixtures/          the bridge's messages as the Kotlin tests write them, read by the C# contract tests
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
