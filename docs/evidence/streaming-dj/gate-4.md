# Gate 4: BitTorrent streaming: acceptance report

**Scope** (specification §6 BitTorrent, C5, C8): the Rust stream ABI over librqbit's `FileStream`;
reads with ids, cancellation, close and removal; group lifecycle and the crash manifest; verified-range
status; the Kotlin bindings (JNA, JNI); direct (owned-payload) sources in the stream cache; and
`TorrentStreamProvider`.

| | |
|---|---|
| Branch | `feature/streaming` |
| Code | `windows/fidelis-torrent/src/stream.rs`, `engine.rs`, `ffi.rs`, `jni.rs`, `include/fidelis_torrent.h`; two marked patches in `vendor/librqbit` (see its `FIDELIS-PATCH.md`); `app/torrent` (`TorrentEngine` stream calls, `stream/TorrentStreamProvider.kt`, `TorrentFiles.summary`); `app/stream` (`DirectStreamProvider`, direct records and handles) |
| Date | 2026-12-24 |
| Status | **Passed on Linux** (real loopback transfers; Kotlin end to end through JNA). Windows: CI. **Android:** the JNI shim is type-checked on Linux; the arm64 cross-build runs on CI; on-device streaming is gate 6 |

## Results
| Test | Result | Measured | Threshold |
|---|---|---|---|
| a stream reads exact bytes while pieces arrive; verified-range status | pass | first piece in < 3 s at 150 KB/s while the file was still arriving; whole file exact; `have` = [[0, len]], finished; EOF only at the end | exact, as C8 |
| a seek gets its pieces first without starving the playhead | pass | bytes at 560 KB in < 4 s (≈ 5.6 s in order at 100 KB/s), then the start still arrives | as §6 |
| cancel and close end a stalled read at once | pass | cancel_read < 2 s, nothing copied; close during a 60 s read returned < 2 s; the closed id is refused; a reused slot gets a new generation | as C8 |
| removal during a read is controlled; deleted after the last stream | pass | a blocked read → Removed; Removing while 2 streams are open; no new opens; payload kept until the last close, then Removed and deleted | as C8 |
| a crash mid-removal leaves nothing behind | pass | at restart: the group being removed and a stray `g-s-` directory deleted; the active stream group and a library group untouched | as C8 |
| a corrupt piece is never delivered; a good peer heals it | pass | a seeder with one corrupted byte: its piece's read only times out (nothing copied); after a good peer joins, the piece reads correctly | as C8 |
| a v2-only torrent is refused clearly | pass | `FT_E_BAD_TORRENT` | see below |
| Kotlin end to end (JNA → Rust → librqbit, seeder in another process) | pass | 700 KB file exact through the stream cache; COMPLETE with "integrity checked (BitTorrent v1 piece hashes)"; `ImportNow`; import through the engine's owned read handle exact; nothing in the Kotlin block cache; removal through the engine deletes the group | C5, C8 |
| all Rust tests (spike 18, stream 7, unit 2), single-threaded (the network policy is process-global) | pass | 0 failures | all pass |
| Kotlin suites: torrent 39, stream 53, acquisition 59, soulseek 13, core-playback 38, codec-flac 61, desktop 37 | pass | 0 failures | all pass |
| Android compile + lint; JNI shim type-check (Linux) | pass | clean | clean |

## Deviations from the specification (recorded in it)
1. **One engine session per process.** The engine refuses a second session, so stream groups can't
   live in a separate stream session under the stream cache. They live in the main session as
   `g-s-<info hash>`. The manifest (`stream-groups.json`) and the start-up clean-up cover only `s-`
   groups; library groups are never touched (tested).
2. **BitTorrent v2 and hybrid torrents.** librqbit 9.1 verifies v1 piece hashes only:
   - **v2-only** torrents are refused (tested): nothing streams unchecked;
   - **hybrid** torrents are verified by their v1 pieces; no hybrid fixture was built in this gate.
3. **IntegrityFailure after repeated hash failures.** librqbit retries failed pieces itself and does
   not report the failures, so the stream shows RETRY_REQUIRED (no verified progress), not "damaged".
   Corrupt bytes are never delivered (tested).
4. **Seek priority** comes from librqbit's `FileStream`, which prioritises pieces from each read
   position. `aim()` only records the epoch for torrents.

## Not verified yet
- Android: streaming on the phone (gate 6); the arm64 build runs on CI.
- Windows: the Rust stream tests and the Kotlin JNA test run on the torrent workflow's Windows job (CI).
