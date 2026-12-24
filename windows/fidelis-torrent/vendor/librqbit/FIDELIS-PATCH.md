# Fidelis patch to librqbit 9.1.0

This is librqbit 9.1.0 (Apache-2.0, https://github.com/ikatson/rqbit) with one minimal change, marked
`FIDELIS PATCH` in the source:

- `src/peer_info_reader/mod.rs`: the size a peer may announce for magnet metadata is read from
  `MAX_METADATA_SIZE` (librqbit's default 32 MiB; Fidelis sets its 8 MiB budget) and is checked before
  the buffer is allocated; the raw, SHA-1-verified info bytes are passed to `METADATA_VALIDATOR`
  before librqbit decodes them.
- `src/lib.rs`: re-exports those two items.

Nothing else is modified. The original licence is in LICENSE.

## Network policy hooks (second change)

- `src/lib.rs`: `PEER_FILTER` (called for every outgoing connection in `stream_connect.rs` and every
  incoming one in `session.rs`, before any protocol bytes are read) and `PolicyResolver` (HTTP tracker
  hosts resolve only to addresses the tracker filter allows; the connection uses exactly those).
- `src/session.rs`: the HTTP client uses `PolicyResolver` and a redirect policy (at most 5, http(s)
  only, literal-IP targets checked).

## Visibility (third change)

- `src/torrent_state/live/mod.rs`: `add_peer_if_not_seen` is `pub` (was `pub(crate)`), so Fidelis can
  add a known peer; every connection still passes `PEER_FILTER`.

## Streaming (gate 4)

- `src/lib.rs`: `FileStream` is exported, so Fidelis' stream table can own a `ManagedTorrent::stream`
  (no behaviour change).
- `src/torrent_state/mod.rs`: `ManagedTorrent::file_have_ranges(file_id)` returns the byte ranges of a
  file covered by pieces that are present and hash-verified, for the stream status (read-only, uses the
  existing chunk tracker).
