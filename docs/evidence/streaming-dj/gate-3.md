# Gate 3: Soulseek streaming: acceptance report

**Scope** (specification §6 Soulseek, C3, remote seeking): `SoulseekStreamProvider`, the client's
stream mode, seeking, gaps, queueing, lost peers, Save to library, and the remote FLAC seek.

| | |
|---|---|
| Branch | `feature/streaming` |
| Code | `app/soulseek` (stream mode), `app/acquisition/.../stream/SoulseekStreamProvider.kt`, `app/codec-flac` (`RemoteByteSource`, remote seek), `app/stream` (seek debounce, `TransferInfo`) |
| Date | 2026-12-24 |
| Status | **Passed on Linux** (real Soulseek clients on the fake server, over loopback TCP). Windows: CI. Android: gate 6 |

## Results
| Test | Result | Measured | Threshold |
|---|---|---|---|
| streams every byte from a throttled peer; completes "decode checked · source not verified" | pass | 3 MB WAV, bytes exact, completion decode check passed | exact |
| a seek ahead restarts at the offset; the gap is fetched afterwards | pass | data at 2.5 MB in < 8 s (≈ 12 s in order at 200 KB/s); exactly one restart; the queue warning shown; then the whole file exact, prefix included | as §6 |
| a seek into data arriving soon waits instead of restarting | pass | no restart for data ~1 s away | as §6 |
| scrubbing makes one restart | pass | 10 positions within 100 ms → 1 restart | debounce |
| a queued sender is shown as waiting | pass | "Waiting for the sender…" | as §6 |
| a peer that vanishes makes the source unavailable | pass | SOURCE_UNAVAILABLE after the retry went unanswered | as C2/C7 |
| a changed file at the sender is never mixed | pass | 0 bytes of the other version cached; SOURCE_UNAVAILABLE | C3 |
| Save to library after a seek completes in the background and resumes after a loss | pass | KEEP_TRANSFER; the peer lost mid-save; after it returned the save resumed from cached blocks (fetched less than the remainder bound), saved file exact | as §3 |
| remote FLAC seek (no seek table, VBR) | pass | the same frame and samples as the local bisection; ≤ 3 jumps | no network bisection |
| all affected suites: soulseek 13, acquisition 59, stream 53, codec-flac 61, core-playback 38, desktop 37, hub-server 10 | pass | 0 failures | all pass |
| Android compile + lint | pass | clean | clean |

## Bugs found and fixed during the gate
1. **Stale "upload failed" from the sender.** It names only a path, so after a seek it failed the new
   stream for the transfer just cancelled. Now ignored for a stream that was never offered a transfer,
   and the queue request is sent again.
2. **The sender drops a duplicate queue request while an earlier upload of the file runs,** with no
   message at all. The provider re-asks when the sender says the file is not queued, or does not answer
   within 5 s (at most 3 times). The client gained `requeue`.
3. **The early rate estimate was unreliable.** The first 64 KB arrives at once from socket buffers.
   The rate now counts as unknown during the first second, so a far seek restarts instead of waiting.
4. **A retry nobody answers stayed queued forever** (the peer had vanished). After a failure, a retry
   has 30 s to be answered.
5. **Resuming re-downloaded cached blocks** (a Soulseek transfer is contiguous). A run that reaches a
   cached stretch of 4 or more blocks stops and restarts after it.
6. **The queue status hid the restart warning.** Warnings now persist for 10 s.
7. **Seek debounce (gate 2):** `seekHint` reset the timer, so every jump aimed at once. Now the latest
   position wins after 150 ms.
8. **FLAC seek bisected over the network.** A `RemoteByteSource` now seeks with the seek table or the
   average bitrate, then walks frames forward.
9. **Gate-2 CI failure:** a test wrote a debug file to a local path. Removed.

## Known limits (documented, not hidden)
- **Soulseek identity is best-effort (C3).** A peer can replace a file with another of the same size;
  hence the "source not verified" label, and the decode check at completion.
- **Restarting at an offset may re-queue** at the sender. The UI warns, a seek waits when the data is
  near, and restarts are limited to 6 per minute.
- These tests run against Fidelis' own client as the sender. Other clients (Nicotine+, slskd) may
  answer queue requests differently: real-network checks are part of gate 6.
