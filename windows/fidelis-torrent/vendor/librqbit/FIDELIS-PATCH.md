# Fidelis patch to librqbit 9.1.0

This is librqbit 9.1.0 (Apache-2.0, https://github.com/ikatson/rqbit) with one minimal change, marked
`FIDELIS PATCH` in the source:

- `src/peer_info_reader/mod.rs`: the size a peer may announce for magnet metadata is read from
  `MAX_METADATA_SIZE` (librqbit's default 32 MiB; Fidelis sets its 8 MiB budget) and is checked before
  the buffer is allocated; the raw, SHA-1-verified info bytes are passed to `METADATA_VALIDATOR`
  before librqbit decodes them.
- `src/lib.rs`: re-exports those two items.

Nothing else is modified. The original licence is in LICENSE.
