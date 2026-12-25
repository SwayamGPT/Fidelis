# Gate 6: the streaming release: acceptance report

**Scope** (specification "Delivery", step 7): labels and UI in both apps, hostile inputs and
exhaustion, the soak, and **real-device measurements**.

| | |
|---|---|
| Branch | `feature/streaming` |
| Date | 2026-12-24 |
| Status | **Not passed yet.** The code, tests and soak tool are done and pass on Linux. The gate needs (1) the 2–4 hour soak on CI, (2) measurements on the phone and the PC, (3) the Android process-kill check, and (4) screenshots. Items 2–4 need the user's devices. R2 does not start before this gate passes. |

## What was built
- **Both apps:** one `StreamingHub` (cache, providers, resource manager); Play beside Download for Soulseek
  tracks and albums, torrent files (Add sheet) and Internet Archive results (original lossless files, in
  track order, from `/metadata/<id>`); a Now Playing strip with source, state and integrity label, seconds
  buffered ahead, Retry and Save to library; Settings → Downloads: stream cache size (1–20 GB) and Clear.
- **Android media session:** BUFFERING and RETRY_REQUIRED map to `STATE_BUFFERING`; SOURCE_UNAVAILABLE to
  `STATE_ERROR`.
- **Save to library (Soulseek):** the cached prefix is staged as the download's `.part` (temp file, fsync,
  rename); the download resumes after it; the normal import runs. A library download now replaces a stream
  of the same file, and re-asks the sender while it still finishes that stream's upload.

## Results (Linux, local; CI runs the same suites on Linux and Windows)
| Test | Measured | Threshold | Result |
|---|---|---|---|
| StreamLabelsTest (3): label for every source × state; Soulseek never "verified" | all pairs | exact text | pass |
| HostileInputTest: WAV/RF64/BW64 chunk size 0xFFFFFFFF | decided from the first 100 bytes: whole file needed | no endless wait | pass |
| HostileInputTest: FLAC metadata length past the end; AIFF/DFF sizes; negative DSF offset | bounded; never reads outside the file | no wait, no crash | pass |
| (the four above, run against the previous `HeaderProbe`) | **4 of 7 fail** | — | the fix is needed |
| HostileInputTest: 256 reads from 64 threads on a fragmented file (50 % missing, out of order) | 0 wrong bytes, 0.2 s | exact | pass |
| HostileInputTest: a source dripping 8 KB/s | Stalled per read, never Unavailable; file exact | exact | pass |
| HostileInputTest: a read far past the end | Eof in < 1 s | no hang | pass |
| SoulseekStreamTest: Save to library after a partial stream | download resumed at byte ≥ 1 245 184 (the cached prefix); file exact. **Without the staging: resumed at 0** (proven) | nothing fetched twice | pass |
| StreamingHubTest (2): Archive item through the hub: label "Complete · integrity checked (matches the Archive's listed MD5)", whole-file prefix exact, Clear frees it; a partial stream offers only its contiguous prefix | exact | exact | pass |
| ArchiveFilesTest (2): only original lossless files, MD5 checked for form, lengths parsed, track order, no path escapes | — | — | pass |
| **Soak, 5 minutes local** (SoakTest, `-Dfidelis.soak.minutes=5`) | 130 rounds, 885 seeks, 349 track changes, 65 057 924 frames checked; no stale audio; cache bounded; heap 21.4 MB → 21.4 MB | no deadlock, no stale frame, cache ≤ quota + ring allowance, heap growth ≤ 1.5× + 32 MB | pass |
| Full suites, twice: stream 65, torrent 53, acquisition 60, soulseek 13, core-playback 38, codec-flac 61, desktop 37 (1 skipped); Android compile + lint | 0 failures | 0 | pass |

**One intermittent failure: explained and fixed.** In one full parallel run,
`StreamingPlaybackTest.a_source_lost_mid_track_waits_for_retry_and_never_skips` failed: after Retry the engine
reported `ArrayIndexOutOfBoundsException: Index 0 out of bounds for length 0` and paused. The diagnostics added
for it caught the same error later on Windows CI after seeks, with its stack trace: `CancellationToken.cancel()`
copied its callbacks with `toList()` (size, then `get(0)`), and a read unregistering in between emptied the list.
Fixed by iterating the list's own snapshot and claiming each callback by removing it (also stops a callback
running twice). `CancellationTokenTest` fails on the old code (round 124 of 2000) and passes on the new.

**A second bug found by Windows CI: crossfade lost audio when a track buffered.** On entering BUFFERING the
engine reset the crossfader: during a fade that threw away the half-mixed buffer (the incoming track's start
too), and outside a fade it threw away the 300 ms the crossfader holds back, so a stall mid-song cut 300 ms.
Now the fade is abandoned as C7 says (its mixed part plays, only the outgoing remainder is dropped) and nothing
is dropped outside a fade. `CrossfadeTest` (exact frame accounting) and
`an_abandoned_crossfade_loses_no_audio` (the old engine is ~4 100 frames short; the new one exact) cover it.

**Also added for §8:** an expandable stream info (rate, buffered seconds, cache state including a ring's
real window, integrity, the provider's note such as Range mode) on both Now Playing strips, and the reserved
share (10 / 25 / 50 %, at least 512 MB) in Settings → Downloads on both apps.

**Open: an intermittent start-up stall on a Windows runner.** In one Windows run (c99a432), two playback tests
never left BUFFERING at their start within 20 s, with no error; the rerun passed, and the same code passed on
`feature/dj` minutes earlier. Unexplained: either the stream's open (creating and reserving cache files) was
very slow on that runner, or the engine waited on a condition that never came true. The tests now report,
on such a timeout, whether the stream was still opening or its full status, so the next occurrence decides it.

## CI (Linux and Windows)
- **4ba6984:** App (Linux tests and lint, Windows player including the stream suite on NTFS), Android and
  Audio tests: all **success**. **131a783:** Torrent engine (Rust engine, Kotlin provider over JNA on
  Windows, Archive streaming tests): **success**. This covers the gate-4 and gate-5 code; their own runs
  were cancelled by later pushes.
- The first gate-6 runs failed on Windows only, all in tests timed too tightly for a loaded runner; the
  product code was not changed for them:
  - the Archive fixture server answered one request at a time, so a re-aimed request waited for the old one
    (now concurrent, like a real server);
  - a 300 ms progress timeout in one test (now 1 s; the read still waits longer than that);
  - the three-stalls test counted a late block as progress (it now waits for those blocks first);
  - the seek test paused before the last seek had played (it now waits for PLAYING or ENDED, and reports the
    engine state if it ever gets stuck).

## Soak on CI (2026-12-25, run 51695061616, from `soak/r1`)
| Platform | Length | Result |
|---|---|---|
| Linux (ubuntu-latest) | 120 min (job 2 h 1 min) | **pass**: no deadlock, no stale frame, the cache within its bound, heap growth within 1.5× + 32 MB |
| Windows (windows-latest) | 120 min (job 2 h 3 min) | **pass**: the same checks |
The per-run summary (rounds, seeks, frames checked, heap) did not reach the log; later soak runs print it.

## Android emulator (C15, 2026-12-25)
`CacheProcessKillTest` on an Android 14 x86_64 emulator (`/data` is ext4): a debug-only writer process streams
into the stream cache and is killed (SIGKILL) at a random moment, 8 times. Every run: all flushed blocks kept
(0–1 050), every present block correct (30–1 098), invariants intact. **Pass.** The cache's crash safety is now
verified on Linux (FaultyFs and real kills), Windows NTFS (CI) and Android (emulator); the phone itself remains.

## More CI evidence (2026-12-25)
**The streaming core on Android.** The whole `:stream` test suite (reads, generations, cancellation, deadlines,
identity, durability with FaultyFs, accounting, the 3 000-operation lifecycle stress, streaming playback and a
short soak) now also runs as instrumented tests on the Android 14 x86_64 emulator: 72 tests, all passing.

**A real bug found there, fixed.** On Android the stress test crashed the app process: when a background
(Save to library) transfer committed its last block, the controller joined the transfer's own thread. On the JVM
this only stalled that thread for 5 s per completed background stream; on Android an interrupt during the wait
was an uncaught `InterruptedException`, which kills the process. The writer's own thread no longer joins itself;
the new JVM test failed on the old code (5 562 ms) and passes now.

**Physical reservation (C4)** was a hook no app used; both apps now reserve: Android `posix_fallocate`
(emulator ext4: not sparse, reads as zeros), Windows `FileAllocationInfo` (CI: allocation covers the file,
reads as zeros). `clearCache` used to drop the hook; it keeps it now.

**The torrent engine's stream lifecycle through JNI (C8)** on the emulator: removing a group ends a blocked read
with REMOVED in 1 ms, the group is deleted only after its last stream closes, and a stale stream id is refused.

**Archive against archive.org itself** (real redirects to storage nodes, Range and ETag), a CC BY 17 MB FLAC,
on CI (not a device): first 64 KiB in 1.2 s (Linux) / 0.9 s (Windows); a seek to the middle 1.1 s / 0.3 s; the
whole file 4.4 s / 13.9 s; complete with "integrity checked (matches the Archive's listed MD5)".

**Screenshots** (Paparazzi, the app's own texts; not from a phone): `screenshots/stream-states.png` (streaming,
buffering, retry, complete with stream info) and `screenshots/stream-sequential-light.png` (sequential mode,
cache full, light theme). They showed an empty action row and a repeated line in the strip, both fixed.

## Still to do for this gate
| Item | Who | How |
|---|---|---|
| Real-device measurements, p50 and p95: start time and buffering, seeking, network loss and Retry, cache replay, Save to library, for Soulseek, BitTorrent and the Internet Archive | the user (phone and PC) | release build of `feature/streaming`; values recorded here only from real runs |
| Android process killed during an active stream: cache consistent, resumes on next play (the emulator passes; the phone remains) | the user's phone | play a stream, `adb shell am kill com.fidelis.player` (or swipe away), play again |
| Screenshots from the phone and the PC (rendered screenshots are in `screenshots/`) | the user | — |
| Archive streaming on the phone and the PC (archive.org itself is verified from CI) | the user | play an Archive result on the phone and the PC |
