# Release certification checklist

Release → version checks each item on the commit being tagged and writes the results to the run
summary. Hardware items are filled from `docs/hardware/`; they never come from CI.

| # | Gate | Evidence | Checked by |
|---|---|---|---|
| 1 | Unit and integration tests pass | App workflow (JVM tests, desktop, hub) | CI |
| 2 | Android builds on both ABIs (arm64-v8a, armeabi-v7a) | Android + App workflows (NDK libraries in the APK) | CI |
| 3 | Windows release build | Windows audio engine workflow (MSVC DLL), App (MSI from `windows/installer/build.ps1`) | CI |
| 3a | Windows app works as installed | Windows app workflow: bridge contract tests; the MSI installed silently on the runner; the smoke test drives the installed app (library, play with a bit-perfect badge, DJ, Soulseek search and a verified download from a stand-in network, favourites and playlists, equaliser on and off, every page and Settings section) | CI |
| 3b | Windows app on real hardware | Install the release MSI over the previous version; play to a USB DAC (exclusive, bit-perfect badge); media keys and the Windows media flyout; each page opens | person |
| 4 | No allocation in real-time paths | audio-tests: `rt_alloc` (wrapped malloc/calloc/realloc) | CI |
| 5 | Sanitizers clean | audio-tests: ASan/UBSan stream test, ThreadSanitizer ring and stream tests | CI |
| 6 | No unexpected route changes | Lifecycle and policy tests; desktop hot-plug pause test; vanished-output test | CI |
| 7 | No unexplained underruns | ±500 ppm drift over 30 simulated minutes; gapless and seek stress tests | CI |
| 8 | Format negotiation | Negotiator tests (Android, WASAPI probe, cast negotiation) | CI |
| 9 | Claims match evidence | `ClaimsTest`: every backend × check state × processing combination | CI |
| 10 | DSP and loudness measurements | `DspMeasurementTest`, `LoudnessTest` (EBU Tech 3341/3342) | CI |
| 11 | Authenticity calibration | `InspectorTest`: 0 Strong on the genuine corpus | CI |
| 12 | Hardware results documented | `docs/hardware/*.yaml` and `docs/hardware-matrix.md` updated for this release | person |
| 14 | Cross-platform determinism | Golden SHA-256 decode tests pass on Linux and Windows (App workflow, both jobs) | CI |
| 13 | Licence audit | `scripts/licence-audit.sh` (every dependency listed; no GPL headers); `scripts/cargo-licence-audit.py --check` (every shipped Rust crate's SPDX expression elected from the allow-list; notices complete; MPL-2.0 sources attached to the release) | CI |
| 16 | Codecs: WAV/AIFF decode, tags and verification | `GoldenIdentityTest` (flac/ffmpeg fixtures, identical canonical PCM across FLAC/WAV/AIFF), `ContainerStructureTest` (incl. fuzzing), `ContainerTagWriterTest` (RF64 boundaries, crash journal), `FormatsPlaybackTest` (gapless, seek, 8-bit) | CI |
| 17 | Library identity | `LibraryIdentityTest` (schema v4 migration with duplicates, merge rules, header/format authority), migration from the released v3 database | CI |
| 18 | Provider contract | `ProviderTest`, `EngineFormatsTest`, `TorrentProviderTest` (attempts, PAYLOAD_LOST, reconciliation matrix), `TorrentImportTest` (payload unchanged while seeding) | CI |
| 19 | Torrent engine | Torrent workflow: Linux, native Windows and Android builds; spike tests (paths, races, hard links, metadata hook, network policy, C ABI, memory soak); JNA transfer on Linux and Windows; release library refuses the test-only policy | CI |
| 20 | On-device evidence | `docs/release-evidence/<version>.md` filled from real checks (WAV/AIFF bit-perfect, Soulseek WAV download, `.so` loads, magnet with seeding on/off, kill/reboot/force stop) | person |
| 15 | Themes readable and isolated from audio | `:design:test` (32 combinations, WCAG contrast); Windows app screenshots in both looks (Windows app workflow); Android themes checked on a phone | CI + person |

## Notes
- Processing (DSP) runs on the engine thread that also feeds the output; decoding runs ahead on
  its own thread. A separate DSP thread was not added: processing cost is measured in every
  report and the watchdog attributes underruns to it, and splitting would reorder the taps and
  crossfade for no measured gain.
