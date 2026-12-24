# Fidelis: architecture (frozen)

> Your music. Your fidelity. Your library.

A local-first music platform for Android 14+ and Windows.

**Product rule:** the library belongs to the user. Spotify, Soulseek and the DAC are all replaceable, and none of them owns identities, history or organization.

## Hard constraints
- No third-party app can decode Spotify audio. Reverse engineering its DRM is ruled out. The web player and embeds are lossy.
- So **owned FLAC** plays through our own bit-perfect engine. Tracks you don't own yet play in Spotify, remote-controlled from our app. A separate, user-started acquisition workflow adds FLACs over time.
- TIDAL and Qobuz aren't properly available in India, which is why Spotify is the one optional subscription.

## Frozen decisions
1. Local-first and provider-independent. **Only local FLAC enters the audio engine.**
2. The Windows **hub service owns the authoritative SQLite database**, and nothing else writes to it.
3. Bit-perfect status comes with **explicit verification levels** and is never assumed.
4. **Acquisition** is independent and user-initiated, separate from the Spotify provider.
5. **Rust owns real-time audio** on Windows; Kotlin is only the control plane.
6. **Content hash** (transfer integrity) is separate from **recording identity**.
7. **Sync** uses a versioned change log with tombstones. The cursor is a committed version, never a timestamp.
8. **Spotify and local playback** are mutually exclusive sessions. They never overlap, and a playing track is never swapped mid-play.
9. **Spotify is optional**. Providers expose `StreamingCapabilities`.

## Topology
```
┌ Windows background service (Session 0, runs with no user logged in) ┐   ┌ Interactive session ┐
│ Ktor Hub API · auth/pairing · Library indexer · Download worker      │◄─►│ Compose Desktop UI  │
│ SQLite (sole writer) · Music storage · slskd (optional, localhost)   │pipe│ Rust WASAPI engine │
└──────────────────────────────▲──────────────────────────────────────┘   └─────────────────────┘
                               │ HTTPS over LAN/Tailscale, scoped device tokens, SSE
                        Android 14+ app: bit-perfect USB engine, Spotify App Remote, offline storage
```
**Revision (Dec 2026): Soulseek runs on each device.** The phone and the Windows player each have
a built-in Soulseek client (`app/soulseek`) and run acquisition themselves; neither needs the hub
or slskd. The hub and slskd remain an optional route. Sharing and data rules:
- **Phone:** the library is shared on unmetered Wi-Fi only, with 2 upload slots, and paused below 20% battery unless charging. On mobile data, downloads ask first (showing the size) and otherwise wait for Wi-Fi.
- **Windows player:** the music folder is shared with 2 upload slots.
- **Passwords:** stored in the Android Keystore (AES-GCM) on the phone and with Windows DPAPI on the PC.
- **Service ↔ desktop:** an ACL-restricted Named Pipe with `GetHubStatus`, `GetLibrarySnapshot`, `GetDownloadQueue`, `GetPlaybackDeviceStatus` and `RegisterDesktopSession`.
- The service runs under a dedicated account with explicit storage paths, and never touches audio devices.

## Modules (Kotlin Multiplatform)
| Module | Responsibility |
|---|---|
| `core/domain` | Artist, Recording, MasteringVariant, Release, ReleaseTrack, Playlist, Queue |
| `core/playback` | Playback state machine, `PlaybackResolver`, `PlaybackPolicy` |
| `core/identity` | Confidence-based matcher: `IdentityMatch(recordingId, confidence, evidence[], manuallyConfirmed)`, where each piece of evidence records its type, value and source |
| `core/library` | Indexing, duplicate detection, `AudioVerification` |
| `provider/spotify` | OAuth PKCE, browsing, App Remote / Connect control behind `StreamingProvider`, with Spotify attribution |
| `provider/local`, `provider/soulseek` | File provider; built-in Soulseek client (`app/soulseek`), slskd REST client as an optional route |
| `data/database` | SQLDelight: artists, recordings, mastering_variants, releases, release_tracks, track_identifiers, audio_files, playlists, playlist_entries, downloads, import_journal, playback_history, library_changes, device_sync |
| `data/sync` | Change-log client, Range resume, SHA-256 check, verify-then-promote |
| `audio/api` | `AudioEngine`, `AudioFormatNegotiator`, `AudioOutputStatus{mode, verificationLevel, sourceFormat, outputFormat, device, reason}` |
| `audio/android`, `audio/windows` | Platform backends |
| `design` (`app/design`) | Design system: semantic colour roles, typography, shapes, effects, 12 themes x light/dark, contrast validation, theme preferences. Pure Kotlin; each app renders it (Material 3 on Android, Compose Desktop on Windows). Never depends on playback. |
| `stream` (`app/stream`) | Streaming core (R1, gate 1): `ProgressiveSource`, read and source generations, cancellation, the crash-safe stream cache (journal + index, two pools, leases, rings), `StreamController`. Providers (Soulseek, BitTorrent, Internet Archive) plug in through `StreamProvider`. Pure Kotlin. |
| `hub/server`, `ui/compose`, `androidApp`, `desktopApp` | Hub service, shared UI, app shells |

JVM-only libraries stay in platform source sets.

## Data model
**Recording → MasteringVariant → AudioFile:**
- A **Recording** is the performance. Live, acoustic and alternate mixes count as different recordings or mixes.
- A **MasteringVariant** is the original master or a remaster.
- An **AudioFile** is one encoding of that variant. Rate and bit depth are file properties only.

A ReleaseTrack links to a variant only when the evidence is strong enough; otherwise it stays marked as unresolved.

**Three identities, kept distinct** (format-agnostic since schema v4):
- **Recording:** which musical recording this is (metadata match links only here).
- **Mastering:** which exact PCM content: `pcm_sha256 + pcm_format` (Canonical PCM v1, [`canonical-pcm.md`](canonical-pcm.md)). Files join one mastering variant only when both are VERIFIED and the canonical header and digest are equal, so a FLAC, a WAV and an AIFF of the same samples are one variant; a damaged, pending or DSD file never merges. `pcm_header` is authoritative; `pcm_format` is a derived index.
- **File:** `file_sha256` of the final, tagged file (unique in the library; a byte-identical import is linked, not stored twice).

**Codec registry:** `AudioFormats` (codec-flac) lists every codec with its extensions, MIME types, lossless flag and decoder; scanning, MediaStore selection, acquisition and the UI read it instead of hard-coded `.flac`. FLAC, WAV (RIFF/RF64/BW64), AIFF/AIFC and DSD are decoded; float WAV is recognised and refused.

**Verification states:** VERIFIED, DAMAGED, PENDING (not yet checked or a transient error, retried), NOT_APPLICABLE (DSD for PCM identity). The wording is one string set (`VerificationWording`); WAV/AIFF never show a bare "Verified": "Complete decode and structural checks passed; no embedded checksum available". Verification is not authenticity: the inspector's result is a *source assessment*.

AudioFile also stores `file_size`, `modified_at`, `scan_state`, `last_verified_at`, `audio_fingerprint` (similarity evidence only) and `metadata_source`.

## Playback resolution
The resolver returns one of:
- `Local(recordingId, fileId, DEVICE_STORAGE | HUB_STREAM)`
- `Streaming(provider, id)`
- `Unavailable(reason)`

It picks the first that applies:
1. A valid device copy.
2. A valid hub copy, if the policy allows it (for example, no hub streaming over cellular).
3. Spotify, if allowed.
4. Unavailable.

Notes:
- Pinning controls how long a file is kept, never which copy is chosen.
- "Valid" means the file exists, its size matches and its integrity metadata matches.
- A newly acquired FLAC takes effect on the next play request.

## Audio
**Android pipeline:** decoder → integer PCM → `AudioFormatNegotiator` → USB output.
- The negotiator picks an exact `MIXER_BEHAVIOR_BIT_PERFECT` configuration. It compares rate, encoding, channel count and channel mask, and the AudioTrack uses the **same AudioFormat**.
- It checks that playback is routed to the USB DAC and observes the stream independently.
- 24-bit audio in a 32-bit container is reported as 24-bit.

**Verification levels:**

| Level | Meaning |
|---|---|
| `REQUESTED_ONLY` | Never a pass |
| `FRAMEWORK_CONFIRMED` | An audio_flinger BIT_PERFECT thread is running |
| `DEVICE_CONFIRMED` | The DAC side reports the expected rate |
| `END_TO_END_VERIFIED` | Measured with a loopback; out of MVP scope |

**DSP path:** a separate pipeline: 64-bit float PEQ (AutoEQ, preamp, custom filters) → resampler. It is labelled `DSP`, and the preset is picked per output device.

**Windows:**
- A Kotlin decoder worker fills bounded native buffers and hands them to a Rust DLL (C ABI, JNA).
- Rust owns device enumeration, the WASAPI exclusive stream, format negotiation, the event-driven render thread, the ring buffer and underrun detection.
- The render thread never allocates, blocks or calls into the JVM.
- **PCM buffer contract:** each buffer carries `{buffer_id, generation_id, sample_format, sample_rate, channels, frame_count, capacity_bytes, state}`. The pool is fixed and aligned, with backpressure.
- A buffer is never reused until Rust returns it. Seeking, stopping or changing tracks bumps `generation_id`, so stale PCM is dropped. Decoder workers can be cancelled.

## Spotify (policy-gated)
- **Android:** App Remote SDK. **Windows:** Web API Connect controls the Spotify desktop app.
- Acquisition never consumes Spotify API data directly. The identity comes from MusicBrainz, using the visible artist and title or a manual search.
- Batch "get lossless for a whole playlist" is **dropped**: the policy review (`docs/spotify-policy-review.md`) found it conflicts with the Developer Policy and Terms.
- Spotify metadata is fetched live and cached only briefly; it is never stored in the library DB.
- Every Spotify playback surface shows cover art, metadata, attribution and a link back.
- Spotify metadata is attributed and linked back to Spotify.

## Acquisition (built-in Soulseek client; slskd optional; BitTorrent experimental)
**The provider rule:** a provider supplies bytes and transfer metadata; it never establishes audio identity, quality or library integrity. Fidelis inspects, verifies and owns the resulting file. The boundary is `AcquisitionProvider` (acquisition/provider): attempts (`TaskId#n`) journalled before a transfer starts, terminal records journalled before they are announced, `lookup` as the provider's durable answer, and `openCompleted` handing the importer a fresh, validated read *handle* (never a path). A completed record can be revoked once, by `PAYLOAD_LOST`, which leads to a new attempt. Discovery for BitTorrent is separate from the engine (`DiscoverySource`): manual magnets and `.torrent` files, the built-in Internet Archive source (its documented Advanced Search API; all audio items, licence shown when stated), and user-configured Torznab indexers. No site scrapers. Providers: Soulseek (`provider_tasks`) and BitTorrent (`windows/fidelis-torrent` via `app/torrent`: transfer groups, one task per file, the payload kept unmodified for seeding).

**Import journal** (`import_steps`, every provider): PREPARED → COPIED → VERIFIED → TAGGED → PROMOTED → DB_COMMITTED, with `transfer_sha256` (as copied) and `file_sha256` (after tagging) kept apart, `pcm_sha256` recomputed after tagging, and state-by-state recovery on start. Tag rewrites are serialised globally (one `.part` at a time); free space is reserved per volume before a selection starts.

**Format preference:** per track; quality tier first (valid bits and rate), then the user's format order (FLAC > WAV > AIFF by default), lossless only unless lossy is allowed as a last resort; never transcoded. Claims rank candidates; the actual file decides after download.

The engine talks to a `PeerNetwork`: `NativeNetwork` (the built-in client, on the phone and the Windows player) or `SlskdNetwork` (the hub). The final move goes through an `ImportSink`: a folder on the desktop and the hub, MediaStore (`Music/Fidelis`, `IS_PENDING` until complete) on the phone.

The protocol follows the Nicotine+ documentation:
- **Client version:** major version 177, which is reserved for experimental clients.
- **Reaching peers:** direct connections plus indirect ones (PierceFirewall), so phones behind carrier NAT work.
- **Downloads:** resumable `.part` files.
- **Sharing:** while sharing, the device joins the distributed search network as a leaf.

A file picked on the search screen enters the state machine at Downloading and gets the same checks.

**State machine:** Searching → CandidatesFound → AwaitingSelection / Downloading → Verifying → MetadataMatching → Importing → Available. Side exits: NotFound, Rejected, Failed → retry with backoff.

**Matching** happens in two stages:
1. Hard checks: artist, container integrity, duplicates.
2. Weighted ranking: identity 65, release 15, integrity 10, format 5, availability 5.

Studio tracks allow about ±3 s of duration difference. Live recordings, pregaps and alternate masters go to manual review.

**`AudioVerification`** stores three separate facts: `containerValid` (`flac -t`), `identityConfidence` and `suspiciousTranscode`. `sourceAuthenticity` is `UNKNOWN`, `CLAIMED_LOSSLESS` or `VERIFIED_FROM_TRUSTED_SOURCE`, and the app never says "verified lossless" without provenance.

**Imports:**
- They use a stable import ID and a deterministic destination.
- An import journal records each step: downloaded → verified → metadata → promoted → DB committed → complete.
- Startup reconciles the files and the database.

Only acquire music you have the right to.

## Streaming (R1, in progress)
Streams play from a size-limited cache and never enter the library unless saved (`app/stream`;
specification and gate reports in `docs/evidence/streaming-dj/`).
- **Original bytes stay separate from content identity.** Cache entries are keyed by the remote resource
  (`source_key`) and hold its original bytes. Two sources are never merged, and ranges are never combined
  across sources.
- **Three lifetimes:**
  - `sourceGeneration`: a track or source change, which cancels reads and the transfer;
  - `readGeneration`: a seek, which cancels reads while the transfer continues;
  - `seekEpoch`: the latest aim wins.
  - Bytes are copied to a reader only under the entry lock, after both generations and the
    cancellation token are checked.
- **Lock order:** controller → journal coordinator (all I/O) → entry lock (memory only).
- **Crash safety:** blocks are appended with a journal record (block CRC32C). A checkpoint makes them
  durable (every 4 MB or 5 s). A compaction writes the index atomically before older journal segments
  are deleted. Recovery keeps a block only if its data matches its record's CRC.
- **Accounting:** one quota with a reserved area that only the current and next streams may use.
  Leased entries are never evicted. Rings (bounded windows) are used when everything is leased, except
  for BitTorrent.
- File I/O uses non-interruptible `RandomAccessFile` access: writers are cancelled by interruption, and
  an interrupted thread closes a `FileChannel` for every user.

- **In the apps:** one `StreamingHub` per app (`app/torrent/.../stream/StreamingHub.kt`) holds the cache,
  the three providers and the resource manager, and turns a Soulseek file, a torrent file or an Internet
  Archive file into a queue item. Play sits next to Download in Search (Soulseek), in the torrent Add
  sheet, and on Archive results. Now Playing shows the source, its state and integrity label
  (`StreamLabels`), the seconds buffered ahead, Retry, and Save to library. Settings → Downloads has the
  cache size and Clear.
- **Save to library** for a Soulseek stream stages the cached prefix as the download's `.part`, so the
  normal download resumes after it and the normal import (verify → tag → promote) runs; a library
  download takes over from a stream of the same file.
- **Release soak:** Actions → Streaming soak (2–4 hours on Linux and Windows) before each release.

## Analysis and the DJ (R2)
- **`:analysis`** (pure Kotlin) measures tempo, key, energy, brightness, beat strength and edges from three
  30 s windows through the C10 analysis PCM (exact downmix and a pinned resampler; independent NumPy
  reference vectors in `tools/analysis-ref`). Results are keyed by content (`pcm:`/`bytes:`), checkpointed per
  window, and re-queued on a version change. `LibraryAnalysis` schedules it; the apps run it only while the DJ is on.
- **`:dj`** turns player events into listens (how each ended, who chose it), builds taste (C11), and
  recommends in two stages with reasons that are never claimed from unknown features. History stays on the
  device; retention rolls old events up; forgetting is checked on the database files.

## The optional model (R3)
- A **separate process** (`native/model-host`, llama.cpp pinned) answers length-prefixed JSON; the app's
  `:dj-model` validates every answer against one of three schemas (C13) and uses grammars so even a weak model
  produces valid JSON. The model proposes constraints and text; the DJ alone picks songs.
- Models are downloaded on first use, only when pinned (revision, file, size, SHA-256), verified before use,
  admitted by memory, and removable with all their data.

## Hub API v1
- **Library:** `GET /library`, `/tracks/{id}`, `/albums/{id}`, `/audio/{id}` (Range requests).
- **Downloads:** `POST|GET|DELETE /downloads[/{id}]`, plus `GET /downloads/events` (SSE).
- **Sync:** `GET /sync/changes?cursor=N` returns `410` when the cursor has expired; the client then falls back to `GET /sync/snapshot`.

**Security:**
- Pairing codes are short-lived and single-use.
- Device tokens are random, revocable and scoped: `library:read`, `audio:stream`, `downloads:read|create|cancel`, `sync:read`, `device:manage`.
- Failed logins are rate-limited, and SSE requires authentication.
- Paths are canonicalized and symlinks that escape the library are rejected.
- Quotas are enforced, secrets never appear in logs, and slskd (when used) listens on localhost only.

**Operations:**
- SQLite runs with WAL, foreign keys, migrations, backups, restore tests and `integrity_check`.
- Retagging writes a temp file, swaps it in atomically, then re-verifies.
- The service has auto-restart, structured logs, `/health`, graceful shutdown and disk-space monitoring.

## Acceptance criteria
- **Library independence:** the app stays fully usable with Spotify disconnected, Soulseek signed out, no internet, or the hub offline when the phone has pinned music.
- **Data integrity:** after any interruption there is no partial file marked available, no dangling record, no duplicate import, and recovery never needs manual SQLite edits.
- **Audio honesty:** `BIT-PERFECT` is shown only with evidence and its verification level. Unsupported configurations produce an explicit fallback or refusal.

## Phases
| Phase | Scope |
|---|---|
| 0 | Technical validation; see `reports/phase-0-test-plan.md` |
| 1 | Android audio engine (replaces Poweramp) |
| 2 | Library foundation |
| 3 | Windows hub service |
| 4 | Acquisition engine (replaces the Soulseek client) |
| 5 | Windows player |
| 6 | Spotify, within the policy review's limits |
| 7 | Unified resolver, sync, offline mode |
| 8 | DSP/AutoEQ, audiophile Now Playing |
