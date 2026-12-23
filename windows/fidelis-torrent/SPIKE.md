# librqbit feasibility spike (plan step 7, hard gate)

Pinned: Rust 1.97.0 (`rust-toolchain.toml`), librqbit **=9.1.0**, `Cargo.lock` committed,
`panic = "unwind"`. Evidence: `tests/spike.rs` (Linux, this machine) and `.github/workflows/torrent.yml`
(Linux, native Windows MSVC, Android arm64).

## Gate items

| Item | Status | Evidence |
|---|---|---|
| Create and shut down a session through the C ABI | **Pass** | `c_abi_contract`: new, duplicate refused, shutdown, double shutdown, calls after shutdown → `FT_E_SHUT_DOWN`, new session after shutdown, forged generation → `FT_E_INVALID_HANDLE` |
| Locally generated multi-file torrent, only some files selected | **Pass** | `selective_download_resume_corruption_and_seeding`: two of three files; the unselected file never appears under its name |
| Resume after the process is killed | **Pass** | `resume_after_the_process_is_killed`: a child process is killed (SIGKILL) mid-transfer; the re-added group completes byte-exact |
| Corrupted piece re-fetched | **Pass** | the same test flips a byte; the resumed task re-downloads the piece |
| Seed an immutable payload | **Pass** | a third peer downloads every selected piece **from Fidelis' storage** after the original seeder is gone |
| Cancel/shutdown with no orphaned runtime threads | **Pass (Linux)** | thread count returns to the baseline after `ft_shutdown` |
| Fidelis controls every destination path before librqbit writes | **Pass** | `FidelisStorageFactory::create` parses the raw info bytes with Fidelis' bounded parser and validates every path **before** the group directory is created; `hostile_paths_are_refused_before_any_write` (`..`, `a:b` (ADS), `CON.txt`, `COM¹`, `x.`, `a\b`, `C:x`, empty, `aux`) leaves the payload root empty |
| All librqbit file I/O goes through Fidelis' storage | **Pass (source audit)** | payload reads/writes/lengths/removals go only through `TorrentStorage`; librqbit's other filesystem use is session persistence and bitfield files (both disabled: `persistence: None`) and `create_torrent` (test helper only). No direct-open counter yet |
| Directory-swap race | **Pass** | `directory_swap_race_never_escapes_the_root` (Linux, symlinks, 3,000 creations) and `junction_swap_race_never_escapes_the_root` (Windows: tens of thousands of creations while an attacker swaps a junction into the path; Windows refuses to move a directory that has open handles, so the attacker wins only a few races; plus deterministic checks: a junction already in the path is refused, and a swap right after the parent was opened still writes through the held handle): nothing lands outside |
| Hard link to an outside file | **Pass (Linux)** | `a_hard_link_to_an_outside_file_is_never_written`: refused in New and Resume; the outside file is unchanged |
| Pieces spanning selected and unselected files; overhead measured | **Pass** | boundary bytes of the unselected file are kept in `parts/<index>`; 4,063 bytes (apparent) for the fixture (16 KiB pieces) |
| Magnet metadata checked before librqbit decodes it | **Pass, with a patch** | librqbit allocated up to 32 MiB per peer and decoded internally with no hook. Patched (vendor/librqbit, `FIDELIS PATCH`): the announced size is checked against Fidelis' 8 MiB budget **before** allocation, and the raw, hash-verified bytes go to Fidelis' validator **before** decoding. `magnet_metadata_passes_fidelis_checks_before_librqbit_decodes_it`: over budget → never resolves, validator never runs; within budget → validator runs, then the download completes |
| Windows `x86_64-pc-windows-msvc` build | **Pass** | `torrent.yml` → `windows` job: native MSVC release DLL, the spike tests on Windows (transfers, resume after the process is terminated, hostile paths, metadata hook, C ABI), export check |
| Android arm64 build | **Pass (build)** | `torrent.yml` → `android` job: `libfidelis_torrent.so` for arm64-v8a (NDK 27, API 34), export check. Loading it on a real phone is a release gate for the user |
| Handle bridge (`ft_open_file` + `NativeHandleChannel` / `FdChannel`) | **Pass** | `a_transfer_through_the_c_abi_ends_with_an_owned_file_handle` (Rust, Linux and Windows): the file is read through the owned handle after `ft_remove` and `ft_shutdown`. `JnaTorrentEngineTest` (Kotlin over JNA, Linux and Windows CI): a provider download completes and is copied only through the handle (`NativeHandleChannel`: `ReadFile` with an `OVERLAPPED` offset on Windows; `pread` elsewhere) |
| Release build refuses the test-only loopback field | **Pass** | `scripts/release_abi_check.py` against the release `.so` and `.dll` in CI |
| Memory | **Pass** | `memory_soak_five_torrents` (Linux CI): 5 concurrent selective downloads, then seeding, seeders in other processes: engine overhead peak RSS ≈ 19 MiB (gate ≤ 320 MiB); the calibrated ledger estimate is within ±25 % (≈ 0.9 of measured). `active_torrents_are_limited_and_the_ledger_returns_to_zero`, `a_torrent_over_the_memory_budget_is_refused` |
| Payload directory privacy | **Pass** | `payload_directories_are_private`: 0700 on Unix; on Windows a protected DACL (user, SYSTEM, Administrators), verified after it is set |

## Findings

1. **Two minimal patches are needed** (both vendored, marked `FIDELIS PATCH`, documented in each
   crate's `FIDELIS-PATCH.md`):
   - librqbit: the metadata budget and validator hook (above);
   - librqbit-tracker-comms: the UDP tracker client always bound an IPv6 dual-stack socket and failed
     the whole session on hosts without IPv6; it now falls back to IPv4.
2. **Session persistence** in librqbit refuses custom storage. Fidelis does not need it: it journals
   each group itself and re-adds it on start (`Mode::Resume`); librqbit then rechecks every piece.
3. **Network policy: enforced (third small patch).** `PEER_FILTER` runs on every outgoing connect and
   every incoming accept before the handshake; `TRACKER_ADDR_FILTER` on UDP tracker addresses and,
   through a resolver on the HTTP client, on HTTP tracker hosts (connections use only approved
   addresses; redirects at most 5, literal IPs checked). Local discovery is off unless LAN peers are
   allowed. A loopback exception exists only behind the `test-policy` feature, which release builds
   never enable. `the_network_policy_is_enforced_inside_librqbit`: refusing a peer stops a live
   transfer and blocks magnet metadata; `policy::tests` cover the classifier (IPv4-mapped/compatible
   IPv6 unwrapped) and the port rules.
4. The spike listens on 127.0.0.1 only and runs without DHT; production binding is a later step.

## Verdict so far

**Gate passed.** Every item passes in CI on Linux and Windows, and the Android library builds. The
torrent provider proceeds (plan steps 8–10), still experimental and off by default. Loading the
`.so` on a phone, and the on-device lifecycle checks, remain the user's release checks. Steps 1–6 (WAV/AIFF, identity, format-aware Soulseek) do not depend on this.
