# Gate 5: Internet Archive streaming: acceptance report

**Scope** (specification §6 Archive, C9): `ArchiveStreamProvider` over HTTP Range, using Fidelis' safe
HTTP client (pinned DNS, manual redirects, no proxy), and the cache's re-check of blocks that arrive
again.

| | |
|---|---|
| Branch | `feature/streaming` |
| Code | `app/torrent/.../stream/ArchiveStreamProvider.kt`, `SafeHttp.open` (streamed responses), `app/stream` (re-check of cached blocks; per-source completion labels and check: `completionLabel(desc)`, `verifyComplete(content, desc)`) |
| Date | 2026-12-24 |
| Status | **Passed on Linux** (local fixture server that misbehaves on demand). Windows: CI. Android: gate 6 |

## Results: every row of the C9 table
| C9 case | Test | Result |
|---|---|---|
| 206 with the right start and total | range_honoured_streams_exactly_and_completes_md5_checked: 1.5 MB exact, COMPLETE, "integrity checked (matches the Archive's listed MD5)" | pass |
| seeking with Range | a_seek_with_range_support_jumps_to_the_offset: bytes at 1.3 MB in < 3 s (≈ 4.3 s in order at 300 KB/s) | pass |
| 200 to a Range request | a_server_ignoring_range_is_read_sequentially_from_byte_zero: the body is read from byte 0, never written at the asked offset; "This server doesn't allow seeking ahead"; complete and exact | pass |
| 206 with a wrong start or total | a_wrong_content_range_start_or_total_means_the_source_changed: SOURCE_UNAVAILABLE in both cases | pass |
| ETag changed | a_changed_etag_invalidates_the_source | pass |
| connection dropped mid-block | a_connection_dropped_mid_block_never_commits_the_partial_block: cut at 100 123 bytes; reconnected; the file exact | pass |
| non-identity Content-Encoding; 404 | compressed_responses_and_missing_files_are_refused | pass |
| 416 | a_416_is_retried_once | pass |
| MD5 listed / not listed | md5_mismatch_is_damaged_and_no_md5_is_unverified: INTEGRITY_FAILURE on a one-byte difference; "unverified (the Archive lists no checksum for this file)" without one | pass |
| sequential reconnect compares cached bytes | a_sequential_reconnect_compares_cached_bytes_and_detects_a_change: the file changed between requests → SOURCE_UNAVAILABLE. **With the re-check disabled this test fails** (proven) | pass |
| suites: torrent, stream, acquisition | 0 failures | pass |

## Found after the first commit of this gate
The first gate-5 commit went in with one intermittent failure (my commit command did not stop on it).
The cause was real: a block detected as changed marked the source unavailable, but later blocks were
still accepted, and once all were present the entry completed ("complete" outranks "unavailable").
Fixed with an **invalid** state: a source known to have changed refuses every commit, never completes,
is not cleared by Retry, and is fetched again from scratch on the next open. Providers that detect a
change call `BlockWriter.invalidate`. A deterministic cache test covers it; the Archive suite then ran
3 times clean.

## Changes outside the provider
- **The cache compares a block that arrives again** with its stored copy, and marks the source
  changed on any difference. It protects every provider (C3), not only the Archive.
- `StreamProvider.completionLabel(desc)` and `verifyComplete(content, desc)`: per-source variants with
  defaults, so the frozen signatures are unchanged.

## Not verified yet
- Against archive.org itself (real redirects, real ETags), checked on the phone and the PC in gate 6.
- On Android (gate 6).
