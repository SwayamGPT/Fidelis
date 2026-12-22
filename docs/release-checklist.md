# Release certification checklist

Release → version checks each item on the commit being tagged and writes the results to the run
summary. Hardware items are filled from `docs/hardware/`; they never come from CI.

| # | Gate | Evidence | Checked by |
|---|---|---|---|
| 1 | Unit and integration tests pass | App workflow (JVM tests, desktop, hub) | CI |
| 2 | Android builds on both ABIs (arm64-v8a, armeabi-v7a) | Android + App workflows (NDK libraries in the APK) | CI |
| 3 | Windows release build | Windows audio engine workflow (MSVC DLL), App (MSI) | CI |
| 4 | No allocation in real-time paths | audio-tests: `rt_alloc` (wrapped malloc/calloc/realloc) | CI |
| 5 | Sanitizers clean | audio-tests: ASan/UBSan stream test, ThreadSanitizer ring and stream tests | CI |
| 6 | No unexpected route changes | Lifecycle and policy tests; desktop hot-plug pause test; vanished-output test | CI |
| 7 | No unexplained underruns | ±500 ppm drift over 30 simulated minutes; gapless and seek stress tests | CI |
| 8 | Format negotiation | Negotiator tests (Android, WASAPI probe, cast negotiation) | CI |
| 9 | Claims match evidence | `ClaimsTest`: every backend × check state × processing combination | CI |
| 10 | DSP and loudness measurements | `DspMeasurementTest`, `LoudnessTest` (EBU Tech 3341/3342) | CI |
| 11 | Authenticity calibration | `InspectorTest`: 0 Strong on the genuine corpus | CI |
| 12 | Hardware results documented | `docs/hardware/*.yaml` and `docs/hardware-matrix.md` updated for this release | person |
| 13 | Licence audit | `scripts/licence-audit.sh` (no Mornye code; every dependency listed) | CI |
