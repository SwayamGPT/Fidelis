# Lossless Hub

A local-first music platform for Android 14+ and Windows. Your own FLAC library plays bit-perfect through a USB DAC. Spotify is an optional remote-controlled fallback. A separate, user-started acquisition workflow (slskd) fills the library.

The architecture is frozen. Current stage: **Phase 0, technical validation**. Spikes live apart from production code, so experiments never become accidental architecture.

```
android/                    Phase 0 Android spike (Gradle project)
  core-diag/                pure-Kotlin parsers + pass/fail verdict logic (JVM unit tests)
  audio-diagnostics/        diagnostics APK: DAC detection, direct AudioTrack bit-perfect tests, Media3 spike
  tools/                    phase0-capture.ps1 / .sh: adb helper that installs, grants DUMP, captures evidence
reports/
  phase-0-test-plan.md      procedures + pass conditions for every Phase 0 test
  phase-0-results.md        results table (filled from returned evidence)
  hardware-matrix.md        phones / DACs / PCs tested
windows/ acquisition/ spotify/   later Phase 0 spikes (not built yet)
```

## Build the diagnostics APK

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
4. Run buttons 1–4 in "LH Audio Diagnostics".
5. Send back the `phase0-capture-*` folder.
