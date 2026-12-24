# Gate 2: engine integration: acceptance report

**Scope** (specification §4, C6, C7):
- the engine's streaming states (BUFFERING, RETRY_REQUIRED, SOURCE_UNAVAILABLE);
- streaming queue items (`StreamItem`) and the header probe (C9);
- adaptive buffering and its trace validation;
- the `ResourceManager`;
- next-track pre-buffering, crossfade with streams, and local-playback regression.

| | |
|---|---|
| Branch | `feature/streaming` |
| Code | `app/core-playback` (engine), `app/stream` (`StreamItem`, `AdaptiveBuffer`, `ResourceManager`, `HeaderProbe`) |
| Date | 2026-12-24 |
| Status | **Passed on Linux; Windows on CI.** Android: compile and lint only (playback on a phone is gate 6) |

## Results ("×10" = the gate run; CI runs the default on every push)

| Test | Result | Platform | Measured | Threshold |
|---|---|---|---|---|
| a slow stream buffers and plays every sample exactly | pass | Linux | BUFFERING seen; output equals the PCM byte for byte | exact |
| repeated seeks never play stale audio (12 seeks, index-coded PCM) | pass | Linux | every output run starts at a requested seek target | no stale frame |
| a source lost mid-track waits for Retry, never skips | pass | Linux | SOURCE_UNAVAILABLE; resumed within 100 ms of audio; no "cancelled" error reported | as C7 |
| a stalled peer shows RETRY_REQUIRED, then resumes by itself | pass | Linux | RETRY_REQUIRED shown; output exact | as C2/C7 |
| next track pre-buffers and follows gaplessly | pass | Linux | b's transfer started while a played; output a+b exact, one sink open | gapless, exact |
| an unavailable next track is skipped with a notice | pass | Linux | error for track 1, output a+c exact | as C7 |
| commands stay responsive while waiting for a header | pass | Linux | pause answered < 300 ms | < 300 ms |
| pause, and seek while paused | pass | Linux | stays PAUSED, resumes at the new position | as C7 |
| crossfade between two streams | pass | Linux | both tracks, no errors, output shortened by the fade | as C7 |
| header probe (WAV, FLAC with a 1 MiB picture, AIFF, unknown) | pass | Linux | only the bytes decoding needs | C9 |
| ResourceManager (weights 3:1, 300/100 turns, degraded limit, 10 s recovery, optional work) | pass | Linux | as specified | C6 §4, C7 |
| adaptive buffer (formula, units, no NaN, stalls expire after 2 min) | pass | Linux | as specified | C6 |
| gate-1 suites again (stress ×10: 30 000 ops; 3 000 crash runs × 3 modes; 100 SIGKILLs) | pass | Linux | 0 failures | 0 |
| local playback regression: `:core-playback` (38), `:desktop-app` (37) | pass | Linux; Windows CI | unchanged | all pass |
| Android compile + lint | pass | Linux | no lint errors | clean |

## Trace validation (C6)
The spec required validating the buffer target against bursty traces before gate 2 passes. It did not
survive validation unchanged.

```
on/off bursts (5–20 s)                   start-up   1.6 s, rebuffer  0.00 %, 0 rebuffers, avg 1.63× ok
mobile handovers (0 for 2–8 s)           start-up   1.2 s, rebuffer  0.00 %, 0 rebuffers, avg 3.66× ok
slow-start ramp (0.2× → 3× over 20 s)    start-up   7.1 s, rebuffer  0.00 %, 0 rebuffers, avg 2.95× ok
steady 1.1×                              start-up   4.5 s, rebuffer  0.00 %, 0 rebuffers, avg 1.10× ok
torrent jitter (0–4× per 100 ms)         start-up   2.3 s, rebuffer  0.00 %, 0 rebuffers, avg 2.02× ok

seeks + 4–8 s outages at 2×                      chosen: 0 rebuffers, 0.00 %, seek wait 4.3 s · fixed 5 s: 0, 0.00 %, 4.3 s · full formula: 0, 0.00 %, 4.3 s
seeks + 4–8 s outages at 3×                      chosen: 0 rebuffers, 0.00 %, seek wait 2.4 s · fixed 5 s: 0, 0.00 %, 2.4 s · full formula: 0, 0.00 %, 2.4 s
seeks + 6–10 s outages at 2.5× (flaky)           chosen: 0 rebuffers, 0.00 %, seek wait 4.0 s · fixed 5 s: 0, 0.00 %, 4.0 s · full formula: 0, 0.00 %, 4.0 s
seeks + 6–10 s outages at 3.5× (flaky)           chosen: 0 rebuffers, 0.00 %, seek wait 2.4 s · fixed 5 s: 0, 0.00 %, 2.4 s · full formula: 0, 0.00 %, 2.4 s
seeks + 8–15 s outages at 1.8× (rebuffer-prone)  chosen: 3 rebuffers, 5.59 %, seek wait 7.7 s · fixed 5 s: 4, 4.26 %, 6.4 s · full formula: 3, 13.48 %, 7.7 s
```

**What the traces showed, in order:**
1. **The specified formula failed the start-up threshold.** The slow-start ramp took 15.4 s to start,
   because cv and margin read the link's ramp-up as instability.
2. **The first five traces could not tell good targets from bad.** A fixed 5 s target passed them all:
   the cache keeps downloading during playback, so on any link averaging over 1× the buffer just grows.
   The target matters only when playback must wait: at a start, after a seek, after a rebuffer. Seek
   traces were added.
3. **On seek traces the full formula never prevented a rebuffer, but tripled the wait after seeks**
   (13.6 s against 4.3 s, in the run before the change).
4. **On the rebuffer-prone link,** resuming with the full formula spent 13.5 % of the time rebuffering,
   against 5.6 % for "5 s + 5 s per stall or rebuffer", with the same number of interruptions.

**The rule chosen:** `target = min(5 + 5·(stalls + rebuffers in the last 2 minutes), 30)`, for starting,
after seeks and for resuming. Against a fixed 5 s target it interrupts less (3 against 4 on the
rebuffer-prone link) for some more waiting. The full formula stays as a diagnostic. The spec's C6 is
updated, and a test asserts the comparison: never more interruptions than a fixed target, never more
rebuffering than the full formula.

**These are synthetic traces.** Real-network measurements on the phone and PC are part of gate 6.

## Bugs found and fixed during the gate
1. **Header wait:** `canOpen` waited for a fixed 256 KB; a source that failed before then counted as
   never started and was skipped. Replaced by `HeaderProbe`, which reads the container's own
   structure (C9).
2. **Retry reused a stale "unavailable" mark.** The entry kept it, so Retry failed again at once. A new
   transfer now clears it, and an entry that failed its integrity check is fetched again from scratch.
3. **Retry kept the decoder on the old, closed handle,** and the decoder hung. Retry now reopens the
   decoder on the new handle at the same position.
4. **Headroom ignored the audio the engine already holds,** so playback could wait forever with enough
   audio cached. The engine passes its held audio (decode-ahead queue + sink) to `headroom()`.
5. **RETRY_REQUIRED could not show before playback started** (no read waits once the decoder's queue
   is full). It is now also measured as no bytes for 3 × the progress timeout.
6. **A cancelled read that the engine didn't cause** was silently ignored; it now shows RETRY_REQUIRED.
7. **`queuedFrames`** was updated by two threads with `+=` on a volatile; it is now atomic.
8. **`targetBytes`** used the wrong field.

## Engine changes (local playback unaffected)
- `QueueItem.stream` (optional; null for local files) and the `StreamingSource` hook.
- New `PlayState` values: BUFFERING, RETRY_REQUIRED, SOURCE_UNAVAILABLE.
- `PlaybackEngine.retry()`.
- `DecodeAhead.queuedFrames`.
- A stream that is not ready never blocks the engine thread.
- A seek abandons reads but keeps the transfer.
- The next track is pre-buffered once the current one is healthy.
- Streams that are neither current nor next are released.
- `PlayState` switches in both apps have an `else` branch. The Android media-session mapping of the new
  states is part of the gate-6 UI.

## Not verified yet
- Android playback of streams (gate 6 instrumented tests and the phone).
- Real-network buffering (gate 6 measurements, p50 and p95).
- The `ResourceManager` limits are enforced by providers from gate 3 onwards; gate 2 tests the policy only.
