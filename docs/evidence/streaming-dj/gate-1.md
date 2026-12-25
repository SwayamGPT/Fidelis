# Gate 1: streaming core: acceptance report

**Scope** (specification §1–3, C1–C5; no real providers): the contracts, `ProgressiveSource`,
generations and cancellation, the crash-safe stream cache, leases and pools, rings, the two close modes,
the fake streaming network and the lifecycle stress test.

| | |
|---|---|
| Branch | `feature/streaming` |
| Commits | `e8de15d` (core), `edfd3e1` (ring completion contract), `eefc687` (ring commit race) |
| Code | `app/stream` (new module `:stream`) |
| Date | 2026-12-24 |
| Status | **Passed on Linux, Windows and the Android emulator** (the phone itself: gate 6) |

## Results

**"×10" = the gate run** (`-Dfidelis.stress.iterations=3000`). CI runs the default (300) on every push.

| Test | Result | Platform | Commit | Measured | Threshold |
|---|---|---|---|---|---|
| ProgressiveSourceTest (16 tests) | pass | Linux ×10; Windows CI | eefc687 | 16/16 | all pass |
| · cancel wakes a blocked read | pass | Linux, Windows | eefc687 | woke < 200 ms, 0 bytes copied | < 200 ms, nothing copied |
| · cancel in the race window (hook between disk read and copy) | pass | Linux, Windows | eefc687 | `Cancelled`, 0 bytes copied | `Cancelled` |
| · ring slot reused in the race window | pass | Linux, Windows | eefc687 | no wrong bytes delivered | none |
| · deadline is per read, not per song | pass | Linux, Windows | eefc687 | stream lasted > 1 s with a 0.5 s deadline | no failure |
| · 3 stalls → RETRY_REQUIRED, not SOURCE_UNAVAILABLE | pass | Linux, Windows | eefc687 | state RETRY_REQUIRED | as specified |
| CacheAccountingTest (10 tests) | pass | Linux ×10; Windows CI | eefc687 | 10/10, invariants checked after each step | all pass |
| · reserved area for current/next only; ring; refusal | pass | Linux, Windows | eefc687 | pools as specified; ring window reported (≈ 0.25 s ahead, not "60 s") | as C5 |
| · KEEP_TRANSFER hand-over under cache pressure | pass | Linux, Windows | eefc687 | entry survived; completed; bytes exact | no lease gap |
| · a ring block written while the window moved | pass | Linux, Windows | eefc687 | not marked present; slot reads exact | as C1/C5 |
| DurabilityTest: random crashes at every step (FaultyFs) | pass | Linux ×10 | eefc687 | 3 000 runs × 3 crash modes, 0 corrupt, 0 durable blocks lost | 0 / 0 |
| DurabilityTest: concurrent append, checkpoint and compaction with crashes | pass | Linux ×10 | eefc687 | 600 runs × 3 modes, 0 lost | 0 |
| DurabilityTest: fsyncs scale with checkpoints | pass | Linux, Windows | eefc687 | 37 fsyncs for 64 blocks (16 checkpoints × 2, plus the completion index) | ≤ 40, and fewer than blocks |
| DurabilityTest: disk full | pass | Linux, Windows | eefc687 | partial, "Cache full", never complete, recovers clean | as C4 |
| DurabilityTest: cache format change | pass | Linux, Windows | eefc687 | old entries offered, then deleted | as C4 |
| DurabilityTest: real process kill (SIGKILL, ext4) | pass | Linux ×10 | eefc687 | 100 kills, 0 flushed blocks lost, 0 wrong blocks | 0 / 0 |
| DurabilityTest: real process kill (`TerminateProcess`, NTFS) | pass | Windows CI | eefc687 | 10 kills, 0 lost, 0 wrong | 0 / 0 |
| LifecycleStressTest | pass | Linux ×10 (11 runs); Windows CI | eefc687 | 30 000 ops/run, ≈ 8 000 reads (≈ 1 500 cancelled); 0 stale or uncommitted bytes, 0 partial copies, 0 leased evictions, 0 writes after close, 0 hangs; recovery exact | 0 everywhere |

## The tests can fail
Each suite was checked against deliberately broken code; the broken version had to fail:

| Broken on purpose | Caught by |
|---|---|
| Recovery keeps blocks without checking their CRC | random crash suite (short read on unwritten data) |
| Old journal segments deleted before the new index is durable | random crash suite ("durable block lost"). The first version of the test **missed this**: it counted only compactions, not checkpoints. Fixed to track the exact checkpoint coverage (`durableBlocks()`). |
| Checkpoint without the data fsync | random and concurrent crash suites |
| No final generation check before the copy | race-window test |
| No ring slot-version check | ring race-window test. It first passed by mistake: the hook ran after the disk read, so it was moved before it. |
| No ring window re-check at commit | the new deterministic ring commit test |

## Bugs found and fixed during the gate
1. **An interrupted writer closed the cache file for everyone.** Writers are cancelled by interruption,
   and Java closes a `FileChannel` for every user when the thread using it is interrupted. File I/O now
   uses `RandomAccessFile`, serialised per handle (a test cancels writers mid-write repeatedly).
2. **A full ring window looked like a finished file** (`missingFrom` returned null for both). Seen on
   Windows CI, then reproduced locally. Contract change: `BlockWriter.finished`.
3. **Ring commit race** (found by the 10× stress run: a wrong byte reached a reader). A block written
   while the reader moved the window was still marked present, and a later block in the same slot then
   served the wrong bytes. Fixed with a window re-check at commit and a per-slot sequence lock; a
   deterministic test reproduces it.
4. **Two KEEP_TRANSFER closes on one source** would have overwritten the first background owner and
   leaked a lease. Now there is one owner per source.

## Changes to the specification at this gate
- **Lock order:** controller → journal coordinator → entry lock. The written order was impossible
  together with "no I/O under the entry lock".
- **`BlockWriter.finished`** added (bug 2).
- `StreamProvider` is `describe` + `start`. The controller builds the `StreamHandle` (spec §1 said
  `provider.open → StreamHandle`), so providers never touch the cache or its leases.
- The module is `:stream` (`app/stream`), not `acquisition/stream`. It has no dependency on the
  library, Soulseek or the database, and the providers in later gates depend on it.

## Guarantees by platform (C15)
| Guarantee | Linux/JVM | Windows (NTFS) | Android |
|---|---|---|---|
| C1 reads, generations, cancellation, lock order | verified | verified (CI suite) | verified: the whole `:stream` suite as instrumented tests on an Android 14 x86_64 emulator (gate 6) |
| C2 waiting and deadlines | verified | verified | verified (emulator, same suite) |
| C3 source identity, no mixing | verified | verified | verified (emulator, same suite) |
| C4 crash safety | verified: FaultyFs (model) + SIGKILL on ext4 | verified: `TerminateProcess` on NTFS; no directory sync on Windows (documented) | verified: FaultyFs suite + a writer process killed with SIGKILL 8 times on the emulator's ext4 (`CacheProcessKillTest`) |
| C4 physical reservation | **not available on the plain JVM**: admission uses the free-space check | verified: `SetFileInformationByHandle(FileAllocationInfo)`; Windows CI allocates 50 331 648 bytes for a 48 MiB file, and the space reads as zeros after old data was deleted | verified: `posix_fallocate` on the emulator's ext4 (50 335 744 bytes allocated for 48 MiB, not sparse, reads as zeros) |
| C5 accounting, pools, rings | verified | verified | verified (emulator, same suite) |

Android figures come from an emulator, not the user's phone (f2fs on many phones); the phone remains for gate 6.

None of the above was tested against power loss on real hardware. A SIGKILL or `TerminateProcess`
keeps the OS page cache; power loss is modelled only by `FaultyFs`.

## Frozen from here
`StreamProvider`, `StreamHandle`, `ProgressiveSource`, `ReadContext`, `ReadResult`, `CloseMode`,
`BlockWriter` (with `finished`), `Transfer`, `SourceDescription`, `SourceKey`. Later gates extend
implementations, not these.

## Not in gate 1 (by design)
The engine's BUFFERING state, adaptive buffering, the ResourceManager and next-track pre-buffering
(gate 2). Real providers (gates 3–5). UI (gate 6).
