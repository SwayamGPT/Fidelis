# Gate 7: analysis (schema v5 and `:analysis`): acceptance report

**Scope** (spec "Delivery", step 8; §9–§11, C10). Built on `feature/dj`, before gate 6 passed on the user's
devices (the goal was to implement the whole plan; gate 6's device checks are still open). R2 is not merged
or released until gate 6 passes.

| | |
|---|---|
| Branch | `feature/dj` (from `feature/streaming`) |
| Date | 2026-12-24 |
| Status | **Not passed yet.** Code and tests pass on Linux. Energy calibration v1 is now computed from a licensed 78-track set and frozen. Open: analysis time on the phone. |

## What was built
- **Schema v5** (`4.sqm`): listening signals on `playback_history` (ended, chosen_by, context, seeks, replay,
  local hour, duration); `recordings.genre` (from the GENRE tag); `audio_features`, `audio_feature_windows`
  (checkpoints), `track_analysis` (queue and file → `analysis_key`), history roll-ups, `taste_profile`,
  `dj_sessions`, `dj_session_tracks`. The migration now runs in **one transaction** (SQLDelight's, which binds
  one connection: raw BEGIN/COMMIT did not on JDBC, found by the test below).
- **`:analysis`** (pure Kotlin, no decoder or Android dependency):
  - analysis PCM exactly as C10: float64 `v/2^(bits−1)`, mean downmix, LFE dropped for 5.1/7.1, phase check
    (|L|,|R| mid for onsets and energy, L for chroma), clipping runs and near-full-scale on the integers;
  - the resampler: Kaiser β 8.6, 64 taps per phase, cutoff 0.45, polyphase with integer phase stepping, one
    float32 rounding; coefficients pinned by SHA-256 per rate pair (`resampler-v1.sha256`). Streaming form for
    phones (two passes per window, no whole-window arrays at the source rate);
  - BPM (flux → autocorrelation → shortest strong period; octave settled by the accent pattern; sub-frame
    refinement from multiples; confidence score; unknown below 0.2), key (tuning, harmonic part by a 5-frame
    median, chroma, Krumhansl–Kessler, unknown below threshold), energy features and calibration-driven energy,
    brightness, beat strength, edges; window checkpoints and resume.
- **Library job** (`LibraryAnalysis`): queue, `pcm:`/`bytes:` keys (unverified lossless files are verified
  first, through the library's own verifier), copies analysed once, resume per window, version re-queue,
  clear. **App scheduling** (DJ on, Android idle or charging) is wired with the DJ settings in gate 8.
- **Reference** `tools/analysis-ref/make_vectors.py` (NumPy, written from the spec) and its vectors.
- **Calibration tool** `:library:calibrateEnergy` and `calibration-set.md` (rules and procedure).

## Results (Linux)
| Test | Measured | Threshold | Result |
|---|---|---|---|
| ReferenceVectorTest: 7 vectors (sines, chirp, phase-inverted, 5.1 with loud LFE, 16/24/32-bit, clipped, mono) | downmix and phase/clipping decisions identical; resamplers within 1e-6 | 1e-12 / 1e-6 | pass |
| Resampler coefficient tables pinned (28 rate pairs) | identical | identical | pass |
| Streaming resampler = whole array (4 rate pairs, odd chunk sizes) | bit-identical | identical | pass |
| BPM: clicks 60, 72, 85, 90, 100, 110, 120, 128, 135, 140, 150, 160, 174, 180, 190 | all within ±1, right octave | ±1 | pass |
| BPM: rock with eighth hats at 96/120/140 | quarter tempo ±1.5 (96 was 192 before the accent threshold was fixed) | quarter | pass |
| BPM harder fixtures: half-time 140, DnB 174, 3/4 at 90, 6/8, 5/4 at 110, live jitter, sparse percussion, ambient | **by confidence band: ≥ 0.6: 6/6 right; unknown: 2/2 (sparse kick, ambient pad)** | confident ⇒ right | pass |
| BPM: silence and steady noise | unknown | unknown | pass |
| BPM: tempo change 100→130 | confidence lower than a steady track | lower | pass |
| BPM: 35 s percussion-free intro, then 124 | 124 ±1.5 | — | pass |
| Long silence (45 s) | window skipped; tempo from the rest | — | pass |
| Key: C, G, D major; A, E minor; F major, each at 0 and ±30 cents | all right; tuning within 12 cents | right key | pass |
| Key: chromatic scale, noise, silence, **drums alone (90/120/174)** | unknown | unknown | pass (drums gave F♯ minor before the harmonic separation) |
| Energy order: quiet pad < groove < dense DnB | strictly increasing | ordered | pass |
| Energy variation: quiet intro with a big drop vs steady | > 3× and > 10 points | — | pass |
| Clipping lowers energy confidence; clean masters unaffected | lower | — | pass |
| Edges: 4 s silence, drums to a last beat at 115.5 s | lead 4000 ms; activity ≤ 4.1 s; first beat ±120 ms; last beat ±120 ms; trail 3.8–4.6 s | as listed | pass |
| Resume: interrupted after 2 windows | 1 window analysed on resume; identical result | no rework | pass |
| 44.1 kHz stereo vs 11 kHz mono of the same signal | same key; BPM within 0.5 | — | pass |
| Migration v4 → v5: history kept, new columns unknown, DJ tables empty; **interrupted migration** | rolled back: still v4, no new columns, history intact | readable v4 | pass |
| Library job: 3 files (one a copy): 2 analyses, the copy linked; GENRE reaches the DJ view | as listed | — | pass |
| Library job: interrupted after its first window, resumed; a new version makes old features unknown and re-queues | as listed | — | pass |
| Clear analysis: no results, windows or queue rows left | 0 rows | 0 | pass |
| **Time per track:** 4 min, 44.1 kHz stereo FLAC, including PCM verification for its key | **2.63 s** (Linux, JVM) | < 60 s | pass |
| Determinism: golden values (Linux) | — | Windows: CI | pending |

## Energy calibration v1 (frozen 2026-12-25)
Built and run in CI (*Energy calibration*, run 51711275610): 78 tracks analysed of 79 selected; 34 CC0, 23 public
domain, 22 CC BY; ten genres; manifest `calibration-manifest.txt`. Constants (p5 → p95):

| Feature | p5 | p95 | Weight |
|---|---|---|---|
| Short-term loudness (LUFS) | −31.05 | −10.50 | 0.30 |
| Spectral flux | 0.0439 | 0.381 | 0.20 |
| Onset density (/s) | 2.57 | 8.46 | 0.20 |
| Low-frequency share | 0.0022 | 0.801 | 0.15 |
| Loudness range (LU, inverted) | 1.03 | 17.44 | 0.15 |

The golden fixture energies moved with the new constants (e.g. rock 69.9 → 61.4, drum and bass 85.5 → 79.3);
their order and every BPM and key are unchanged. The golden file was regenerated with the frozen calibration;
CI checks it on Linux and Windows.

## Not done yet (gate 7 does not pass without these)
| Item | Why | How |
|---|---|---|
| Windows determinism | CI | `Music analysis on Windows` step in App |
| Analysis time on the phone | the user's device | measured from the app once gate 8 schedules it |
| BPM confidence calibration on a labelled real-music set | the confidence is a score, not a probability, until then (C10) | with the same licensed set |
