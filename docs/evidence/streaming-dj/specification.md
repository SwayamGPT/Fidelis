# Fidelis: streaming and the optional offline DJ — specification (revision 6, baseline)

**Working method:** one gate at a time. Each gate ends with its evidence report and a stop for the
user's review; the next gate starts only when the user says so. The R1 public interfaces
(`StreamProvider`, `StreamHandle`, `ProgressiveSource`, `ReadContext`, `ReadResult`, `CloseMode`) are
**frozen once gate 1 passes**. Later gates extend implementations, not contracts.

**How to read it:** sections 1–15 say what each part does. **Part C (contracts)** gives the exact
rules, numbers and formulas they rely on; a section points to its contract as "(Cn)". The two never
disagree; if a difference is found, it is a bug in the document and is fixed before code is written.
**Scope is frozen:** no new features are added before R1 ships.

## Context
The user wants:
1. **Streaming:** play songs straight from Soulseek, BitTorrent and the Internet Archive without adding
   them to the library. They play from a size-limited cache, like Spotify. Nothing enters the library
   unless the user saves it.
2. **An offline DJ:** something like Spotify's DJ, running on the device. It learns from listening
   history and from each song's metadata and musical measures, builds sessions, explains each pick and
   suggests new songs. It is **optional and off by default**, and works fully without a language model.
3. **An optional small language model**, downloaded on first use. It handles plain-language requests,
   intros, and new-song ideas, offline and online; each kind can be switched off.

Both apps (Android and Windows).

This revision (6) is a single reconciled specification. It replaces revisions 1–5 and contains no
amendment layer. It takes in three rounds of engineering review.

**Guarantees that come first, above every new feature:**
- the existing audio engine, bit-perfect playback, gapless playback and output behaviour;
- library integrity (verify → tag → promote);
- reliability.

Streaming adds one engine state (BUFFERING). The DJ only chooses songs; the model only proposes
constraints and text.

**Existing pieces reused:**
- `netsource/.../Http.kt` (HTTP Range reads, with detection of servers that ignore Range) and
  `BlockCache.kt`;
- the `ByteSource` decoders (`codec-flac/.../ChannelSource`, WAV and AIFF);
- `core-playback/.../pipeline/DecodeAhead`;
- `PlaybackEngine.insertNext`/`append`;
- `Library.scanLoudness` (the background-job pattern) and the loudness data;
- `PcmVerify`; Canonical PCM v1 (`docs/canonical-pcm.md`: the sample rate is part of the identity,
  container padding is stripped, lossless only);
- the `soulseek` testFixtures network;
- the torrent `FidelisStorage`, memory ledger, network policy and `ArchiveSource`.

**Releases:** three, each merged to `main` and published on its own, with no shared deadline:
- **R1:** streaming;
- **R2:** analysis and the deterministic DJ (works with no model ever downloaded);
- **R3:** the optional model.

Each release is built on its own branch (`feature/streaming`, `feature/dj`, `feature/dj-model`), with
the usual commit conventions.

---

# R1: streaming

## 1. Interfaces (`acquisition/stream/`)
- **`StreamProvider`:** implemented by `SoulseekStreamProvider`, `TorrentStreamProvider` and
  `ArchiveStreamProvider`.
  - `open(ref, sourceGeneration) → StreamHandle`.
  - Every read carries a `ReadContext(sourceGeneration, readGeneration, cancellation)` (C1).
  - `StreamHandle`: `source(): ProgressiveSource`, `status(): StreamStatus`, `aim(offset, seekEpoch)`,
    `cancelTransfer()`, `close()`.
- **`StreamController`** (one per app) owns:
  - provider choice and the handle lifecycle;
  - the cache and its leases;
  - `sourceGeneration` and `seekEpoch`.
  - The player only sees a `ByteSource`.

**Generations and who owns them:**
| Generation | Owner | Changes when | Effect |
|---|---|---|---|
| `sourceGeneration` | StreamController | the track or source changes | cancels reads **and** the transfer; the entry's lease is released |
| `readGeneration` | playback pipeline (decode-ahead) | a decode request is abandoned (seek, flush) | wakes and drops blocked reads; **the transfer continues** |
| `seekEpoch` | StreamController → provider | each seek | the provider re-aims its fetch window; older aims are ignored |

**Rules:**
- A read from an old `readGeneration` never delivers bytes to the decoder.
- Network blocks that arrive for an old read or aim are still **valid and committed to the cache**:
  only their delivery is dropped, not the data.
- Cancelling a read (`readGeneration`) and cancelling a transfer (`cancelTransfer`) are separate
  operations. A seek does only the first.

## 2. `ProgressiveSource : ByteSource`: the contract
- **Readers:** one writer (the provider) and several readers (decoder, verifier, importer) share a
  block bitmap under one lock. A reader only ever sees committed ranges.
- **Waiting depends on progress:**
  - a read keeps waiting while bytes for the source keep arriving;
  - no progress for 15 s (configurable) → `Stalled`;
  - a source that has gone → `SourceUnavailable` at once;
  - cancellation wakes the read at once;
  - absolute cap: 120 s **per read call**, never per transfer or song (exact semantics in C2).
- **Failure kinds:**
  - `SourceUnavailable` (network or peer gone; the server changed the resource);
  - `Stalled`;
  - `IntegrityFailure` (bad piece, md5 or size mismatch, local block CRC failing after re-fetch);
  - decoder errors stay audio errors.
  - A network failure is never shown as a damaged file.
- **End of file:** only at the **known final size** with every byte present. A short read on an
  incomplete file is never EOF.
- **Status:** buffered ranges in bytes **and in seconds of audio** (from bitrate or frame index),
  download rate, and stability (the variance of block arrival times).

## 3. Cache: original bytes and content identity are separate
- **Source cache:** the **original bytes** of each remote file, keyed by `source_key`:
  - Soulseek: user + path + size + metadata (bitrate, length);
  - torrent: info-hash + file index;
  - Archive: identifier + file name + size + md5.
  - Each entry has a cache format version. Two different sources are **never** merged, even when
    their audio is the same, so the original format, tags and metadata are always available for import.
- **Content identity:** `content_key` = the Canonical PCM v1 hash.
  - Computed only for complete, fully decoded **lossless** entries (lossy files have encoder delay and
    padding).
  - Used only to notice "you already have this" and as one form of `analysis_key`.
  - Never used to drop source bytes.
- **`analysis_key`** (the key for R2's analysis, defined for **every** complete file):
  - lossless: `pcm:<content_key>` (FLAC, WAV and AIFF copies share analysis);
  - lossy: `bytes:<SHA-256 of the file's bytes>` (stable across renames and moves; identical copies
    share it).
- **Reuse rules:**
  - A Soulseek entry is reused only if size and metadata still match.
  - An Archive entry is reused only if the listed size and md5 still match.
  - When a reused Soulseek source completes again with a different `content_key` from the one
    recorded, the entry is discarded.
- **Durability:**
  - Every block carries a CRC32C; a block failing its check is fetched again.
  - **Batched checkpoints, not an fsync per block** (flash wear and throughput):
    - block data and journal records (block number + CRC) are appended in batches;
    - a **checkpoint** every 4 MB or 5 s, whichever comes first: one data fsync, then one journal
      fsync;
    - the **index** is rewritten (temp → fsync → rename → directory fsync) only on stream close,
      completion, eviction, and at most every 60 s.
    - Recovery replays the journal over the last index and drops torn records. A block not in a synced
      record is treated as missing, and a replayed block whose CRC fails is dropped.
    - At most one checkpoint interval of data is lost after a crash, never corrupted.
- **Admission and eviction:**
  - Quota 2 GB by default (Settings: 1–20 GB). A **reserved area** (default 25 %, at least 512 MB) can
    only be used by leased active streams.
  - Eviction: never a leased entry (playing, verifying, importing). Then complete unused entries, then
    inactive partial ones, by last access.
  - **When everything is leased and the cache is full:**
    - new prefetch and background admission stop;
    - Soulseek and Archive streams continue as a **bounded ring buffer** (60 s ahead + 30 s behind, in
      a small preallocated disk window; it isn't kept afterwards);
    - the UI says "Cache full: this song won't be kept. Increase the cache or clear it".
    - **Save to library** in ring mode starts a normal, separate background download to the downloads
      area (not the cache), which fetches the whole file.
    - **Seeking back** more than 30 s re-aims the transfer at that offset (Soulseek restarts, Archive
      uses Range, or sequential mode restarts from 0).
    - **BitTorrent has no ring mode** (librqbit's pieces live on disk). A new torrent stream that can't
      be admitted doesn't start: "Cache full: free space or increase the cache to stream this torrent".
      A torrent stream already playing keeps its allocated space.
  - Playback never waits on cache space.
  - Torrent stream groups are evicted **through the Rust engine**: stop seeding → close streams →
    remove the group → delete. Kotlin never deletes files Rust has open.
- **Save to library:**
  - A complete entry goes to the normal import as a completed transfer, with its **own original
    bytes** and no second download.
  - A partial entry becomes a normal download task that resumes from its cached blocks **from the
    same `source_key` only**. Its cache lease is held until the import finishes.
    - If that source has gone, the user is offered another source as a **fresh, separate download**.
    - Cached ranges are **never combined across sources** (Soulseek has no per-block identity; C3).
  - A lost network or a killed process resumes from the journal.

## 4. Engine buffering and the `ResourceManager`
- **`BUFFERING`** (data not here yet) and **`SOURCE_UNAVAILABLE`** (Retry offered) are separate
  states. The output pauses cleanly and no underrun is counted as a fault.
- **Adaptive buffering:**
  - start at ≥ 5 s of audio;
  - the target grows with instability (up to 30 s) and shrinks after a sustained good rate;
  - bounded by a memory budget; the same policy applies after a seek.
- **`ResourceManager`** (one per app) extends the existing memory ledger and watchdog.
  - **CPU and memory** (separate from network):
    - audio and decode-ahead get reserved shares;
    - streaming I/O is normal priority;
    - analysis and the model use spare capacity only, and are suspended when playback stability drops
      (watchdog, low memory, thermal pressure).
  - **Network: reactive throttling, not link percentages** (the real capacity of Wi-Fi or mobile is
    unknown):
    - **Active streams are never throttled** by Fidelis. With two at once, the one with less audio
      buffered gets the higher priority (Soulseek connection order, torrent piece priority).
    - **Background traffic** (torrent seeding and downloads, Soulseek library downloads and uploads)
      runs at its configured limits while every active stream is healthy (buffer ≥ target, stable).
    - When **any** active stream drops below its buffer target or becomes unstable, background traffic
      is rate-limited down to `backgroundTrafficDegradedLimit` (default 64 KB/s down and 32 KB/s up: an
      application limit, not a network guarantee; the OS and network decide what actually flows), so peers and
      seeding stay alive). It ramps back up after 10 s of healthy buffers.
    - Torrent limits go through librqbit's rate limiters; Soulseek through its existing transfer
      limiter.
    - If a stream still can't keep up with background traffic at the floor, the UI shows BUFFERING
      honestly. Nothing is promised that the network can't deliver.

## 5. Fake streaming network (built before any real provider)
- `FakeStreamProvider` (testFixtures), which simulates:
  - delays, variable rates, stalls and disconnects;
  - missing, out-of-order and corrupt blocks;
  - a resource that changes mid-stream;
  - cancellation and seeks during buffering.
- Every real provider is also run through it, as well as its own fakes.

## 6. Providers
- **Soulseek:**
  - a normal transfer into the cache (the same protocol, slots and queue);
  - seeking ahead restarts the transfer at that offset (gaps are tracked);
  - a queued sender shows "Waiting for the sender (#n)";
  - a peer that goes away → `SourceUnavailable` and Retry. Other peers' copies are offered as separate
    sources (new entries, never mixed in).
  - **Restart cost:** restarting at a new offset can lose the upload slot and put Fidelis back in the
    peer's queue.
    - Seeks inside already-fetched data never restart.
    - A seek ahead first waits up to the current download's estimated arrival (if it will arrive within
      ~10 s); only then does it restart.
    - The UI warns when a restart re-queues ("Seeking here may put you back in the sender's queue").
  - **Save to library after a seek:** the transfer fetches every missing range, including the
    0..offset prefix, before the import.

**Remote seeking (all providers):**
- The decoder needs the container header first. Before the first sample, the stream fetches the
  header region (FLAC metadata blocks, WAV/AIFF chunks up to the data start) and, for WAV/AIFF/RF64,
  any trailing chunk that sizes require.
- **FLAC without a SEEKTABLE:** remote seeks use an estimate from the average bitrate, then a short
  local frame sync scan. No binary search over the network.
- `aim()` calls are **debounced** (latest seek wins after 150 ms) so scrubbing doesn't thrash peer or
  HTTP connections.
- "Buffered seconds" for a file without a seek table is an estimate, labelled ≈.
- **BitTorrent (Rust `windows/fidelis-torrent`, JNI/JNA):**
  - **ABI:** `ft_stream_open/read(offset, len, timeout_ms)/cancel_read/cancel_transfer/close/status`.
    Stream ids are owned by the session, and all calls are thread-safe.
    - `cancel_read` wakes a blocked read.
    - `close` **first calls `cancel_read` on every pending read**, then waits for them to return
      (bounded by a short join, not the 120 s read cap); no use-after-free.
    - Pause, remove or eviction ends reads with a defined error.
  - **Scheduling:** a moving window after the playhead first; a seek gets an urgent window while the
    old window keeps a low share; background pieces fill idle capacity.
  - **Integrity by the torrent's own scheme:** v1 SHA-1 pieces, v2 SHA-256 Merkle trees, hybrid both.
    If librqbit can't verify v2, v2-only torrents are labelled "Integrity not checked". A piece that
    fails its hash is re-fetched; a repeated failure → `IntegrityFailure`.
  - **Seeding:** a stream group seeds only while leased or cached, and only if seeding is on. Library
    downloads are unaffected.
- **Internet Archive (`ArchiveStreamProvider`):** the item's original file over HTTP, reusing
  `netsource/Http.kt`.
  - **Range honoured** (206 with a valid `Content-Range`) → random access.
  - **Range ignored** (200), or an invalid or missing `Content-Range` → **sequential mode**. Seeking
    ahead waits for the download to reach it; the UI shows "This server doesn't allow seeking ahead".
  - **The resource changed** (ETag or Last-Modified differs, size or md5 mismatch) →
    `SourceUnavailable`, and the entry is discarded.
  - **Connection dropped** → resume with Range from the last committed block, or sequential mode
    again.
  - **Integrity:** the md5 in the item's metadata ("Matches the Archive's listed checksum").

## 7. Labels and rules
| Label | Meaning |
|---|---|
| Streaming | data is arriving |
| Pieces verified so far | torrent: every piece received so far matches its hash |
| Complete · integrity checked | torrent: every piece verified (v1/v2/hybrid); Archive: md5 matches |
| Complete · decode checked · source not verified | Soulseek: fully decoded with no errors (`PcmVerify`); no source-level check exists |
| Integrity not checked | no trustworthy check (e.g. v2-only without v2 support) |
| Damaged | a hash, md5 or decode failed |
- Soulseek is never labelled "verified". The playback report names the source as streamed.
- Mobile data and the IP notice follow the downloads rules. What each service can see is listed
  exactly in C14.

## 8. UI (both apps)
- **Play** next to Download: Soulseek tracks and albums, torrent files, Archive results.
- **Now Playing:** a source chip, a buffer bar distinct from the playhead, Save to library, and Retry
  when the source is unavailable.
- **Stream info:** an expandable section with rate, buffered seconds, cache state, integrity label and
  Range mode.
- **Settings → Downloads:** cache size, reserved share, clear cache.

---

# R2: analysis and the deterministic DJ (no model needed)

## 9. Listening signals (schema v5)
- `playback_history` gains:
  - `ended`: COMPLETED_NATURAL, SKIPPED, SOUGHT_AWAY, STOPPED_BY_USER, INTERRUPTED (unplugged, focus,
    call), ERROR;
  - `chosen_by`: USER, QUEUE, SHUFFLE, DJ;
  - `context`, `seeks`, `replay`, local hour.
- Only user actions count as feedback; INTERRUPTED and ERROR never do.
- **Retention:** raw events are kept 2 years by default (6 months–forever). Older events are rolled up
  into the taste profile, then pruned; a size check runs weekly.

## 10. Data ownership
| Table | Contents | Rebuildable |
|---|---|---|
| `playback_history` | events (source of truth) | — |
| `audio_features`, `audio_feature_windows` | analysis keyed by `analysis_key` (lossless: `pcm:<content_key>`; lossy: `bytes:<sha256>`), with a `track_analysis` table mapping library tracks to it | yes, by re-analysis |
| `taste_profile` | derived | yes, from history |
| `dj_sessions`, `dj_session_tracks` | picks, reasons and feedback | disposable |
- Migration v4→v5 runs in one transaction. Tests cover the v4 fixture and an interrupted migration
  (the database stays a readable v4).

## 11. Music analysis (`:analysis`, pure Kotlin)
- **Input:** Canonical PCM through a decoder interface (no dependency on a playback decoder
  implementation), mono, 11.025 kHz.
  - **Window plan:** start, middle and end (30 s each) in R2; the plan can be extended to structural
    windows later.
  - Silent windows are skipped.
- **BPM:**
  - spectral flux → autocorrelation/tempogram → candidates with confidences;
  - half/double tempo settled by rhythmic evidence, not a fixed prior;
  - stores `bpm`, `bpm_confidence`, `bpm_alt`; low confidence → unknown.
- **Key:** window-level chroma and Krumhansl–Schmuckler → `key`, `mode`, `key_confidence`, and whether
  the windows agree. Ambiguous → **unknown**, never a forced Camelot code.
- **Energy:**
  - each feature is normalised by fixed percentile ranges: short-term loudness, loudness range,
    spectral flux, onset density, low-frequency energy;
  - fixed weights → 0–100 with a confidence; clipping is flagged and lowers the confidence;
  - stored **per window and per track**, plus a variation figure (a quiet intro with a big drop differs
    from steady energy);
  - the individual features are stored too.
  - The calibration set is built only from tracks whose licences allow redistribution and commercial
    use (e.g. CC BY / CC0 / public domain), documented in the licence audit.
- **Also stored:** brightness (spectral centroid, separate from energy), beat strength, and edges
  (leading silence, first sustained activity, first and last stable beat, trailing silence), each with a
  confidence.
- **No vocal detection** in this version (see 13).
- **Determinism:** integer or fixed-point where possible; Linux and Windows agree within documented
  tolerances (BPM ±0.05, energy ±0.5). The **same key** is required only when `key_confidence` is above
  the decision threshold by a margin. Near-ties may differ between platforms, and both are then stored
  as unknown.
- **Scheduling:** background, resumable per file with no duplicate work; on Android only when idle or
  charging; under the `ResourceManager`.

## 12. Recommender (two stages)
1. **Candidates:** taste (layered: long-term, recent, session, time of day, each with its own decay),
   novelty ("not played for a while" is separate from "never played"), time-of-day fit → a shortlist.
2. **Transitions:** BPM steps or half/double, Camelot, the energy curve, using **window** energy (one
   song's end to the next one's start). Unknown values are neutral; no compatibility is claimed for
   them.
3. **Diversity and fatigue:**
   - repeating the same artist is a **weighted penalty**, waived in artist, album or live sessions;
   - album and favourite caps; consecutive segments must differ; fatigue.
- **Starting weights:** taste 30, transitions 30, novelty 15, time 15, variety 10. Transition weight
  relaxes when the pool is small.
- **Reasons** are kept for every pick. A reason is never claimed from unknown features (no "fits the
  key" for an unknown key).
- **Cold start** (no history, nothing analysed):
  - a discovery session from metadata (artists, albums, genres, year, recently added), spread across
    the library;
  - analysis is queued with priority for the session's candidates;
  - the session improves with each play. Useful from the first minute.
- **Controls:** Familiar↔Exploratory, Relaxed↔Energetic, Smooth↔Varied; they only change weights.
- A track that disappears mid-session is skipped and the segment is refilled.
- Picks play through the normal queue; bit-perfect playback and verification are untouched.

## 13. DJ UI and privacy (both apps)
- **DJ screen:** start a session; a segment card with the reason for each track; skip segment; the
  three controls; session history with feedback.
- **Settings → DJ:** on/off (off by default); analysis (run now / only when charging); history
  retention.
- **Separate deletion:**
  - **Forget listening history** clears history, the taste profile and DJ sessions;
  - clear DJ sessions;
  - clear analysis.

---

# R3: the optional model

## 14. Runtime and model
- **Runtime:** llama.cpp (MIT) at a **pinned commit**, built in CI for Android arm64 (NDK/JNI) and
  Windows x86_64 (JNA). Low-priority thread under the `ResourceManager`.
- **Model:** Qwen3 instruct models, GGUF Q4_K_M, in three tiers (all Apache-2.0):
  | Tier | Model | File | Offered on |
  |---|---|---|---|
  | Small | Qwen3 0.6B | ~0.4–0.5 GB | every phone with ≥ 3 GB RAM (the default below 6 GB) |
  | Medium | Qwen3 1.7B | ~1 GB | ≥ 6 GB RAM (the default from 6 GB, and on Windows) |
  | Large | Qwen3 4B | ~2.5–2.8 GB | ≥ 12 GB RAM phones and Windows PCs; opt-in only |
  - **Fallback:** Qwen2.5 0.5B/1.5B Instruct (Apache-2.0) if a Qwen3 build doesn't load with the
    pinned llama.cpp.
  - **Optional:** Qwen2.5 3B (~1.8–2.1 GB, ≥ 8 GB RAM, opt-in). Its Qwen Research licence allows
    non-commercial use only. Fidelis is a non-commercial project, so it is allowed, with three
    conditions:
    - its licence text and required attribution are shown at download and in the licence screen;
    - the licence audit records it as **non-commercial only**, so it must be removed if Fidelis ever
      becomes commercial;
    - the exact licence text is checked at the pinned revision before R3 ships.
    - Qwen3 4B remains the recommended large tier; 2.5 3B is the alternative for 8–12 GB phones.
  - Qwen3's "thinking" mode is switched off (`/no_think`, and the grammar allows no reasoning text):
    requests need short, constrained answers.
  - The RAM column only decides what is **offered**. Admission still uses the C12 memory formula and a
    real load test, and the user can always choose a smaller tier.
  - Pinned: **repository, revision, file name, size and SHA-256**.
  - Verified before loading; an unexpected format, size or GGUF header is rejected.
- **Model choice:** free memory (weights + KV cache + buffers + headroom), the device class, and a
  benchmark (time to first token, total latency, peak memory, battery and temperature). The user can
  always pick the smaller model. If it doesn't fit at load time → no model, cleanly.
- **Download:**
  - disk-space check first, then a resumable download to a temp file;
  - verified, then an atomic rename; a working model is never replaced by an incomplete one;
  - model and runtime versions recorded with a compatibility check; licence shown; Wi-Fi by default.

## 15. The model's jobs and their limits
- **Isolation:** the model produces exactly three kinds of output, each with its own schema (C13):
  (a) `RequestConstraints`, (b) `DisplayText`, (c) `DiscoverySuggestions`.
  - It has no access to files, the network, playback, the library or SQL.
  - Its output is data, and the deterministic recommender has the only say over songs.
  - Display text is plain text (no markup or links are run) and limited in length.
- **Requests:**
  - grammar-forced JSON; a strict schema (known fields only: bpm, energy, brightness, key, mode, mood
    words mapped to those; numeric bounds); a timeout;
  - then a **feasibility check** against the library: impossible or empty requests are relaxed in a
    fixed order (BPM → energy → brightness), and the user is told ("Not enough tracks above 190 BPM:
    showing the closest");
  - a request about vocals: "Can't filter by vocals yet";
  - on failure: an ordinary DJ session.
- **Intros:** written only from the recommender's facts and reasons.
  - Optional offline text-to-speech, **only between tracks, and only on shared or mixed outputs**.
  - On bit-perfect, exclusive or direct-USB outputs the intro is text, and the UI says why ("Spoken
    intros are off while Fidelis has exclusive use of your DAC").
- **New-song ideas:**
  - **Offline:** "Suggested · not checked".
  - **Online** (a separate switch, with the disclosure "sends artist/title searches to Soulseek and the
    Internet Archive"). Each idea is shown at the stage it reached: suggested → found in search →
    source available.
    - **Play** appears only when a stream can really open; **Download** only when a download is
      possible.
    - **Search budget:** at most 5 online searches per request or session refresh. They run one at a
      time, at least 5 s apart (Soulseek) and within the Archive's polite rate, and are de-duplicated
      against recent searches. Ideas beyond the budget stay "not checked".
- **Settings → DJ model:** download, size, remove; offline ideas, online ideas, spoken intros; "remove
  model data".

---

# Part C: contracts (exact rules)

## C1. Reads, generations, leases
```kotlin
class ReadContext(val sourceGeneration: Long, val readGeneration: Long, val cancellation: CancellationToken)
sealed interface ReadResult { class Bytes(val n: Int); object Eof; object Cancelled; object Stalled;
    class Unavailable(val why: String); class Integrity(val why: String) }
fun ProgressiveSource.read(offset: Long, buf: ByteArray, off: Int, len: Int, ctx: ReadContext): ReadResult
```
- The plain `ByteSource.read` used by decoders is a thin adapter. It reads with the pipeline's current
  context, and turns `Cancelled` into the pipeline's existing abort path.
- **`ReadResult.Bytes.n` is always ≥ 1.** A zero-length request returns `Bytes(0)` at once, and is
  the only case that does. A read never returns `Bytes(0)` to mean "nothing yet".
- **Delivery check and the moment a read counts as delivered:** the entry has one lock. The current
  `sourceGeneration` and `readGeneration`, and every cancel, change **only under that lock**.
  - A read copies bytes into `buf` while holding the lock, after checking that **both**
    `ctx.sourceGeneration` and `ctx.readGeneration` are current and the token isn't cancelled.
  - So whichever takes the lock first wins:
    - a read that copied before a generation change is delivered (it happened before the cancel);
    - a cancel that came first makes the read return `Cancelled` with nothing copied.
- **Second boundary:** the playback pipeline tags each decoded chunk with its `readGeneration`, and
  the output thread drops chunks whose generation isn't current before they reach the sink. The
  source protects the bytes; the pipeline protects the audio output. The two checks are independent.
- **Lock order and deadlock rules (strict):**
  - order: `StreamController` lock → journal coordinator → entry lock. A thread never takes a lock
    earlier in that order while holding a later one. The entry lock is innermost, held only for
    memory operations, and the coordinator (which does I/O) is never taken while it is held.
  - Under the entry lock, only: generation checks, bitmap updates, and a bounded `memcpy` (≤ 256 KB).
    **Never** I/O, provider calls, JNI calls, callbacks or logging that can block.
  - Cancel = (take the entry lock, bump the generation or set the token, `signalAll`, release), and
    **then** run any registered callbacks on the caller's thread, outside every lock.
  - Callbacks must not block and must not take the controller lock synchronously; they post work to
    the controller's single-threaded executor.
  - Every lock wait in debug and test builds has a 5 s watchdog that fails the test with a dump of
    every thread's locks.
- **`CancellationToken`:** one **scope per `readGeneration`**, plus a child token per read for
  cancelling a single read.
  - Thread-safe, idempotent (cancelling twice is harmless), and it holds callbacks.
  - Cancelling signals the entry's condition variable, so waiting reads wake at once with no polling.
  - A race between cancel and delivery is settled by the lock rule above.
- **Aim check:** `aim(offset, seekEpoch)` is ignored when `seekEpoch` is lower than the last one
  applied.
- **Writer binding:** a provider writer holds a `WriterTicket(entry, sourceGeneration)`.
  - `commitBlock` checks the ticket under the entry lock.
  - A ticket of an old source generation, or for a revoked lease, is refused, and its bytes are
    discarded.
  - Entries are per `source_key`, so an old source can never write into another source's entry.
- **`close(mode: CloseMode)`**, with two modes:
  - **`CANCEL_TRANSFER`:**
    1. cancel all reads;
    2. `cancelTransfer`;
    3. **join** the writer (no in-flight `commitBlock`);
    4. a final checkpoint (C4);
    5. release the lease.
  - **`KEEP_TRANSFER`** (Save to library, continuing in the background):
    1. cancel all reads;
    2. the controller moves the writer to a **`TransferOwner`** (the background download service). It
       takes its own lease on the entry and a new `WriterTicket` before the handle's lease is dropped,
       so there's no gap;
    3. the handle is unusable from then on.
    - The `TransferOwner` releases its lease only when the transfer completes (after import) or is
      cancelled, through the same join and checkpoint sequence.
    - A detached writer never depends on a closed handle.
  - Eviction only ever sees entries with no lease.

## C2. Waiting and deadlines (per read call)
- `progressTimeout` = 15 s. It is reset whenever bytes inside the requested range arrive, or the
  provider's committed frontier moves towards it.
- `readDeadline` = 120 s, counted from the start of **this** read call. Neither limit ever applies to a
  transfer or a song.
- On either limit the read returns `Stalled`. The engine stays in BUFFERING and reads again.
- The stall counter belongs to the **source** and is reset by any committed progress for that source,
  so seeks don't add up failures from unrelated positions.
- After 3 stalls with no progress, the controller enters **RETRY_REQUIRED**: automatic retries are
  used up, and the UI says "This source is very slow or not responding · Retry". The transfer keeps
  going in the background, so a late delivery still helps.
- **SOURCE_UNAVAILABLE** is used **only** when the provider knows the resource has gone (peer offline,
  file removed, HTTP 404/410, torrent removed). A timeout is never shown as a source that has gone.

## C3. Source identity and transfer attempts
- `source_key` is fixed at open. A `transfer_attempt(id, source_key, offset, started_at, ended_why)`
  row is kept per attempt (seek restarts, reconnects, retries); attempts never create new entries.
- **Before accepting bytes,** every attempt compares what the source reports now (size, metadata,
  ETag/Last-Modified, the torrent's info-hash) with the entry.
  - On a mismatch, that attempt is refused and the entry is marked invalid.
  - The entry is never mixed with other bytes.
- Ranges are never combined across `source_key`s. A completed `content_key` doesn't authenticate
  blocks.
- **A known limit, documented in the app and the docs:** for Soulseek, the same `source_key` is a
  **best-effort** identity, not a guarantee. A peer can replace a file with a different one of the
  same size and metadata.
  - Fidelis accepts that risk for resuming across reconnects and restarts of the same
    peer/path/size/metadata, for streaming efficiency.
  - So Soulseek files are **never** shown as source-verified, only "decode checked · source not
    verified".
  - A partial Soulseek entry whose resumed file then fails to decode, or whose PCM frame count
    disagrees with the header, is discarded entirely and downloaded again from the start.

## C4. Cache durability, compaction, disk full, format changes
- **Files per entry:**
  - `data`: **physically reserved** at admission for the known final size, with `fallocate` (mode 0)
    on Android/Linux, and `SetFileInformationByHandle(FileAllocationInfo)` on NTFS, which reserves
    clusters without exposing old disk contents. It is not a sparse file.
    - Where physical reservation isn't available, admission checks free space ≥ the remaining size +
      256 MB, and a mid-stream ENOSPC follows the disk-full rule.
    - Ring files are always physically reserved before the ring starts.
  - `journal.<seq>` segments (records: block number, CRC32C, record CRC);
  - `index` (bitmap, final size, metadata, last journal sequence `S`, CRC).
- **Checkpoint** (every 4 MB or 5 s): `fsync(data)`, then `fsync(journal)`.
- **Compaction and index update** (on close, completion, eviction, at most every 60 s):
  1. write `index.tmp` with all committed blocks up to sequence `S`;
  2. `fsync`, then atomic replace;
  3. directory sync where the platform has one;
  4. start `journal.<S+1>`;
  5. delete segments ≤ S **only after** step 3.
  - Recovery: load `index` (or the previous one if `index.tmp` was torn), replay segments > S, and drop
    torn records.
  - Crash tests cover every one of these steps.
- **One journal coordinator per entry** (a single thread or mutex) assigns strictly increasing record
  sequence numbers and does all appends, checkpoints and compactions.
  - A compaction takes its snapshot boundary `S` and switches appends to `journal.<S+1>` **atomically**
    under the coordinator. Records ≤ S are in the snapshot, records > S in the new segment, and none
    are lost.
  - Segments ≤ S are deleted only after the new index is durable, and never while recovery is reading
    them.
  - A dedicated test runs concurrent appends, checkpoints and compactions with crash injection.
- **Why the order is safe:** each journal record carries the block's CRC32C. After a crash, a record
  whose data block doesn't match its CRC (data not yet on disk) is dropped and the block is treated as
  missing. So data and journal can be on disk in any order without exposing wrong bytes.
- **How it is verified (not assumed):** a `FaultyFs` test layer under the cache keeps unsynced writes
  in memory and, at a random point, drops some or all of them, reorders them, or tears the last write.
  - Thousands of random runs on JVM; then the same suite on **real file systems**:
    - Android instrumented tests (emulator in CI on ext4/f2fs images, and the user's phone);
    - Windows CI on NTFS, with process kills (`TerminateProcess`) at random points.
  - The invariant checked after each recovery: every block marked present matches its CRC; complete
    entries pass their source check; nothing is lost beyond the last checkpoint.
- **Completion** needs: a full bitmap + the known final size + a durable index with `complete=1`, plus
  the source's own rule:

| Provider | Completion requirement | Label |
|---|---|---|
| BitTorrent | all bytes + every piece verified (v1/v2/hybrid) | integrity checked |
| BitTorrent v2-only without v2 support | all bytes | integrity not checked |
| Archive with an md5 listed | all bytes + matching md5 | integrity checked |
| Archive without an md5 | all bytes + consistent size, ETag and Last-Modified | unverified |
| Soulseek | all bytes + known size + a full decode check | decode checked · source not verified |
- A missing checksum never blocks a save; the file is simply labelled unverified. Nothing else can
  mark an entry complete.
- **Disk full** during a write or checkpoint:
  - the entry stays at its last durable state, marked partial;
  - the stream continues in ring mode, or says "Cache full";
  - it is **never** marked complete.
- **Cache format version change:** old entries are invalidated and deleted at start-up (the cache is
  disposable). Exceptions:
  - an entry held by an unfinished import is first **moved as-is to the downloads area** as an
    ordinary partial download (the old cache reader isn't kept);
  - the download service resumes it, or starts it again, by the normal download rules;
  - the library is never touched.
- **Platforms:**
  - **Android** app-private storage (ext4/f2fs): `fsync`, `rename`, directory `fsync`.
  - **Windows NTFS:** `FlushFileBuffers`, `MoveFileExW(REPLACE_EXISTING|WRITE_THROUGH)`; there is no
    directory sync, and this is documented as the Windows guarantee.
  - Open files are never deleted under another handle: Windows sharing modes are respected, and
    deletion goes through the lease/Rust path.
  - The cache is never placed on removable or SAF storage.

## C5. Storage accounting
- **One stream-cache quota** (default 2 GB). Its **reserved area** is `max(25 % of the quota, 512 MB)`,
  **inside** the quota.
  - Ordinary admission (prefetch, replays, Save-to-library verification and import leases) can use
    only the unreserved part.
  - Only the **current and next playing streams** may use the reserved area.
- **Accounting (exact):**
  - Two counters, `used_unreserved` and `used_reserved`, change only under the controller lock.
  - Each entry belongs to exactly **one pool**, chosen at admission, and is charged its full physical
    reservation (C4) at admission, not as bytes arrive.
  - Admission for a current or next stream: unreserved pool if it fits after eviction; else the
    reserved pool if it fits after evicting unleased entries in that pool; else ring mode (C5) or
    refusal.
  - Admission for anything else: unreserved pool only (after eviction), else refused.
  - When a reserved-pool entry stops being current or next, it **moves** to the unreserved pool if
    that pool has room (evicting unleased entries there). Otherwise it stays, and becomes the **first
    eviction candidate** once its lease is released.
  - Invariant (asserted in tests): `used_unreserved ≤ quota − reserved` and
    `used_unreserved + used_reserved ≤ quota`, and each entry is counted exactly once.
- **Ring allowance:** a separate fixed 128 MB total (at most 2 rings of 64 MB). Before a ring starts,
  free disk is checked to be ≥ the allowance + 256 MB; otherwise the stream doesn't start, with a
  message.
- **Ring size:** `B_ring = min(B_required, 64 MB)`, where `B_required` = 90 s × bitrate (bits/s) ÷ 8.
  - Ahead and behind keep a 2:1 ratio. When capped, the **actual window** (e.g. "≈ 34 s ahead ·
    17 s back") is computed from the bitrate and shown in Stream info. The 60/30 s figure is never
    claimed when it doesn't fit.
- Ring files are deleted at process start (orphans) and on close.
- **Library downloads** (including Save to library from ring mode) use the existing downloads rules
  and their own free-space check, never the stream quota.
- **Torrent stream groups:** **librqbit owns the physical bytes**. Changed at gate 4: the engine allows one
  session per process, so stream groups live in the main session as `g-s-<info-hash>/` (the `s-` prefix);
  the crash manifest (`stream-groups.json`) and the start-up clean-up cover only those groups, never
  library downloads. There is no second copy in the Kotlin block cache. The
  `StreamCache` counts their size from Rust's status, and deletes only by asking Rust (C8).

## C6. Adaptive buffering
- **Measures**, over the last 30 s in 1 s bins:
  - `cv` = the coefficient of variation of the arrival rate;
  - `stalls` = the number of `Stalled` results in the last 2 minutes;
  - `margin` = arrival rate ÷ audio bitrate.
- **Target (seconds of audio), as changed at gate 2 with trace evidence:**
  `target = min(5 + 5·(stalls + rebuffers in the last 2 minutes), 30)`, for starting, after a seek
  and for resuming after a rebuffer.
  - Why: downloading continues while a song plays, so on any link averaging over 1× the buffer keeps
    growing, and the target only matters when playback must wait.
  - On every trace, the instability terms of the original formula
    (`clamp(5 + 20·min(1, cv) + 5·stalls + (margin < 1.5 ? 5 : 0), 5, 30)`) never prevented a rebuffer,
    but lengthened every wait:
    - after seeks, 13.6 s against 4.3 s;
    - after rebuffers, 13.5 % of the time spent rebuffering against 5.6 %.
  - The full formula is kept as a diagnostic (`AdaptiveBuffer.computed`); the comparison is a test.
  - The audio the engine already holds (decoded and queued, plus the sink's buffer) counts as buffered:
    the source measures from the decoder's read position, which runs ahead of what is heard.
  - "Three stalls" is also measured in time: no bytes for 3 × the progress timeout means
    RETRY_REQUIRED, even when no read is waiting (e.g. before playback starts).
- **Validation against bursty networks:** the constants above are a starting point, not a fact.
  - Before gate 2 passes, they are tested in the fake network against recorded and synthetic traces:
    on/off bursts (Soulseek peers that send in 5–20 s bursts), mobile handovers (0 KB/s for 2–8 s),
    slow-start ramps, a steady low rate at 1.1× the bitrate, and a torrent swarm with jitter.
  - Thresholds per trace: start-up ≤ 10 s, rebuffer ratio ≤ 1 %, and no more than 1 rebuffer per
    10 minutes where the average rate ≥ 1.5× the bitrate.
  - Constants may only change with trace evidence recorded in the gate report.
- **No data, or a mean rate of 0:** `cv` is taken as 1 (maximum instability) and `margin` as 0, so
  `target` = 30 s. No NaN or infinity is ever computed (division guarded).
- **Buffered means ahead of the playhead:** `buffered_s` = audio seconds from the **current playhead**
  to the first missing byte. Bytes elsewhere in the file don't count.
  - After a seek this restarts from the new position.
  - The same figure feeds the headroom in C7.
- **In bytes:** `bytes = target_s × bitrate_bits_per_s ÷ 8` (units are typed in code: `Seconds`,
  `BitsPerSecond`, `Bytes`).
  - The bitrate is the file's average (size ÷ duration). When unknown, the format's maximum is
    assumed (PCM rate × channels × bits; for FLAC that is the uncompressed rate).
  - Bounded to 256 KB–64 MB.
- **This is the network/cache buffer.** The decoder's in-memory buffer (decode-ahead) is unchanged
  and accounted separately in the memory ledger.

## C7. Playback states and several streams
```
OPENING → BUFFERING ⇄ PLAYING → COMPLETED
BUFFERING → SOURCE_UNAVAILABLE --Retry--> OPENING
any → INTEGRITY_FAILURE (this item; Skip offered)
PAUSED is separate: user pause, loss of audio focus, a removed output (the existing OutputUnavailable)
a seek: PLAYING → BUFFERING when the target isn't buffered
a track replaced: a new sourceGeneration → OPENING
```
- BUFFERING is never a decoder error and never triggers the "skip unplayable" path.

**Interactions (each one has a test):**
| Situation | Result |
|---|---|
| Pause during BUFFERING | PAUSED; buffering keeps going; resume → PLAYING if `headroom ≥ 1`, else BUFFERING |
| Seek while PAUSED | position moves; state stays PAUSED; buffering re-aims at the new position |
| Seek during BUFFERING | the old read is cancelled (`readGeneration`); BUFFERING at the new position |
| Next track's buffer still low at the transition | gapless: wait in BUFFERING at the boundary (silence, no partial audio); crossfade: the fade starts only once the next track has ≥ its target, otherwise the current track plays out normally and the next one starts after buffering |
| Current track buffers during a crossfade | the crossfade is abandoned: the outgoing track is dropped and the incoming one continues (or buffers). Never two tracks stalling together |
| Seek during a crossfade | the crossfade is cancelled; the seek applies to the incoming track; the outgoing stream's lease is released |
| User skips while the next track is pre-buffering | the pre-buffered stream becomes current (no new open); the old current is closed with `CANCEL_TRANSFER` |
| Audio focus lost during BUFFERING | PAUSED (existing rule); the transfer continues within the background limits |
| Output removed | the existing OutputUnavailable pause; streams keep their leases for up to 10 minutes, then close with `CANCEL_TRANSFER` |
| Track replaced during SOURCE_UNAVAILABLE or RETRY_REQUIRED | a new `sourceGeneration`; the old handle is closed |
- **Current and next track:** both may hold leases. The next track pre-buffers once the current one
  is healthy, at the lower of the two stream priorities.
- **Crossfade** uses both streams.
- **A next track that is unavailable** is skipped at the transition with a notice; the current track
  is unaffected.
- **A source change on the next track** invalidates only the next track's decoder.
- **Stream priority:**
  - `headroom = buffered_s / target_s`; requests are given out by weighted round-robin (Soulseek
    connection reads, torrent piece requests, HTTP reads);
  - the lowest-headroom stream has weight 3, the others weight 1, so no stream gets less than 1/4 of
    the turns and none is starved;
  - background traffic gets what's left, within its limits (section 4).

## C8. BitTorrent stream ABI and states
- **Piece states:** Missing → Requested → Receiving → Verifying → **Committed**. Only Committed bytes
  are readable.
- `ft_stream_read(stream, read_id, offset, len, timeout_ms)`. Concurrent reads are allowed.
  - `ft_stream_cancel_read(stream, read_id)` cancels one read; `ft_stream_cancel_reads(stream)`
    cancels all of them.
  - `close` = cancel all reads, then join (bounded), then free.
- **Removal** (user, eviction) during download, verification, a blocked read or seeding ends every
  read with `FT_E_REMOVED`, then deletes the group.
  - A group referenced by two streams is deleted only when both have closed.
  - A race test covers each case.
- **Group lifecycle in Rust** (one `Mutex<GroupTable>` per session):
  - states: `Active → Removing → Removed`.
  - Each group has a reference count: open streams + seeding task + pending reads.
  - `ft_group_remove` moves a group to `Removing` under the mutex. New opens and reads on it are then
    refused (`FT_E_REMOVED`), pending reads are woken, and seeding stops.
  - The files are deleted by a single cleanup task **only when the count reaches 0**.
  - Removal is asynchronous: Kotlin gets a completion event and never deletes anything itself.
  - Stream ids are generation-tagged (`id = slot | gen << 32`), so a stale id after reuse is refused,
    not mistaken for a new stream.
  - **Crash recovery:** Rust keeps a manifest (`groups.json`, written atomically) in the stream-cache
    root. At session start, groups not in the manifest, or marked `Removing`, are deleted before any
    open.
  - Verified with loom-style model tests (the `loom` crate) for the table and reference counts, plus
    stress runs on Linux, Windows and Android (arm64 under the emulator).

## C9. HTTP (Archive) responses
| Response | Action |
|---|---|
| 206 with `Content-Range` start = the requested offset and total = the known size | accept |
| 206 with the wrong start or total | reject; the source is treated as changed |
| 200 to a Range request | sequential mode; the body is written **from byte 0**, never at the requested offset |
| 416 | check size and ETag again (HEAD/metadata): if they changed, invalidate; else clamp the range and retry once |
| ETag or Last-Modified changed | invalidate the source |
| Connection drops mid-block | the partial block is discarded (never committed); retry from the block start |
| 206 whose `Content-Length` ≠ the requested length (where the end is inside the file) | reject the response; retry once, then treat the source as changed |
| any non-identity `Content-Encoding` | reject; every request sends `Accept-Encoding: identity`, so HTTP offsets are always original file offsets |
- **Sequential mode, reconnects:** a reconnect without Range support restarts the body at byte 0.
  - Bytes up to the committed frontier are **read and compared** against the stored block CRCs as
    they arrive again, not written. One mismatch → the source changed (invalidate).
  - New bytes are committed only as **whole blocks**. A partial block at a disconnect is discarded.
  - Each reconnect first tries a Range request again; if the server honours it, the stream switches
    back to random access.
  - After 5 reconnects with no new committed block: RETRY_REQUIRED.
- **Headers before playback:** only what decoding needs: FLAC metadata blocks up to the first frame;
  WAV/RF64/AIFF chunks up to the audio data start, plus the `ds64` chunk for RF64 sizes. Trailing
  metadata (e.g. tags after the data) is fetched later in the background and never delays playback.

## C10. Analysis: versions, keys, calibration
- **Identity:**
  - Canonical PCM v1 (`docs/canonical-pcm.md`) is already exact: the rate, channel count, valid bits
    and layout are part of the identity, container padding is removed by fixed rules, channels are
    never reordered, and there are test vectors.
  - So a **16-bit FLAC and a 24-bit WAV of the same recording have different keys**. Only identical
    PCM merges, never different masterings or resolutions.
  - **Analysis PCM** is a separate, deterministic conversion and is **never hashed**.
- **Analysis PCM (exact):**
  - samples are converted to `float64` by `v / 2^(bits−1)`;
  - **downmix:** mono = mean of all channels in stored order. Stereo: (L+R)/2. With a known layout,
    LFE is dropped and the rest averaged. Coefficients are fixed and no normalisation is applied.
  - **Phase check:** when the L/R correlation over a window is below −0.5 (phase-inverted material),
    the feature uses the **mid of |L| and |R| envelopes** for onset and energy, and **L alone** for
    chroma. The window is flagged `phase_anomaly`.
  - **Resampling:** a fixed windowed-sinc low-pass (Kaiser β = 8.6, 64 taps per phase, cutoff 0.45 of
    the target rate), polyphase, with coefficients precomputed from a checked-in table. Integer phase
    stepping; output rounded to `float32` once.
  - Same code and table on every platform, so Linux and Windows agree.
  - **Rates per feature:** BPM, onsets and key use **11.025 kHz**. **Brightness** (spectral centroid)
    and the low-frequency/flux energy features use **22.05 kHz**, so the centroid covers up to
    11 kHz.
- **Independent test vectors:**
  - Canonical PCM v1 already has vectors from an independent implementation (`CanonicalPcmTest`).
  - The analysis conversion gets its own: a separate reference script (`tools/analysis-ref/`, Python
    + NumPy, used only to make vectors, never shipped) produces the expected outputs for downmix,
    phase handling and both resamplers, from checked-in input PCM (sines, chirps, phase-inverted
    stereo, 5.1, 16/24/32-bit).
  - Kotlin must match within 1e-6 (float32) on Linux and Windows. The BPM and key fixtures are run
    through the reference too, so a regression in conversion is told apart from one in the detectors.
- **Clipping**, two separate measures:
  - `near_full_scale` = the share of samples with |x| ≥ −0.1 dBFS (information only; loud masters
    aren't penalised);
  - `clipping` = runs of ≥ 3 consecutive samples at exactly the format's maximum or minimum value
    (true saturation), as a share of the duration. Only `clipping` lowers the confidence.
- **Versions:** each result stores `analysis_version`, `energy_calibration_version`, `analysis_key`
  and the completed windows.
  - A version change queues re-analysis at low priority.
  - Until then, features from another calibration version are treated as **unknown** for scoring
    (never compared with new ones).
- **Window checkpoints:** each window's result is saved when it finishes, so an interrupted track
  resumes at the next window. Finalisation (the track-level values) is a separate step.
- **Energy (calibration v1):**
  - `s_i = clamp((x_i − p5_i) / (p95_i − p5_i), 0, 1)` per feature;
  - `energy = 100 · Σ wᵢsᵢ / Σ wᵢ` over **available** features only.
  - Weights v1: short-term loudness 0.30, spectral flux 0.20, onset density 0.20, low-frequency energy
    0.15, loudness range 0.15 (used as `1 − s`: more dynamic → less sustained energy).
  - `energy_confidence` = (Σ weights available ÷ Σ weights) × (1 − 0.5·min(1, clipping/0.5 %)) ×
    coverage (the share of the planned windows that were analysed and not silent) × (0.8 if any window
    has a `phase_anomaly`, else 1).
  - **Variation between windows is not uncertainty:** it is stored separately as `energy_variation`
    (the spread of window energies) and is never part of the confidence.
  - The p5/p95 constants are produced by a checked-in, reproducible script from the documented
    calibration set (CC BY / CC0 / public domain only). They are frozen in
    `analysis/energy-calibration-v1.json` **before gate 7 passes**; no scoring code exists before
    then.
- **BPM confidence** is a score, not a probability, until it is calibrated on a labelled fixture set.
  The gate reports accuracy per confidence band.
- **Key:**
  - tuning is estimated first (±50 cents, stored as `tuning_cents`) and chroma bins are shifted by it;
  - per-window confidence and cross-window agreement;
  - unknown below the threshold.

## C11. DJ scoring and feedback
- `Score(t) = Σ wᵢ·sᵢ(t) / Σ wᵢ − P(t)`, with every `sᵢ` in [0, 1].
- A component whose inputs are unknown is **left out of both sums**; it is never scored 0.
- **Components:**
  - **taste** = cosine similarity of the track to the layered taste vector (artist, album, genre and
    feature centroid);
  - **novelty** = `1 − e^(−days_since_played/60)` (never played: 0.7);
  - **time** (smoothed): there are six 4-hour bands.
    - `p_track = (plays_in_band + α·p_global) / (plays_total + α)` with α = 5, where `p_global` is the
      user's overall share of listening in that band.
    - The same for the artist (`p_artist`).
    - `s_time = 0.5 + (p − p_global)` clamped to [0, 1], using the track's value when it has ≥ 5 plays,
      else the artist's when it has ≥ 10, else the component is **unknown** (left out).
  - **transition** = the mean of the known parts:
    - **BPM:** `d = min over k ∈ {−1, 0, 1} of |log₂(B₁ / (2^k·B₂))|`, then
      `s_bpm = max(0, 1 − d / log₂(1.08))` (exact, half and double tempo score 1; 8 % off scores 0);
    - **Camelot** (n = 1–12, letter A = minor, B = major):
      - same code → 1.0;
      - ±1 on the wheel, same letter → 0.9;
      - same number, other letter (relative major/minor) → 0.9;
      - ±2 same letter, or ±1 with the other letter → 0.6;
      - anything else → 0.2;
      - an unknown key on either side leaves this part out;
    - **energy:** `max(0, 1 − |Δ|/50)` between the outgoing track's last window and the incoming
      track's first window;
  - **variety** = 1 − similarity to the last 3 picks.
- **Favourites and explicit choices** feed the taste model, not the final score directly:
  - a favourite adds a **non-decaying** +2.0 to that track's affinity and +0.5 to its artist and album;
    unfavouriting removes exactly that;
  - a USER choice adds +0.5 to the track's affinity, decaying like the recent layer (a 30-day
    half-life).
  - Track affinity enters **taste** as `s_taste = 0.6·cosine + 0.4·sigmoid(affinity_track / 3)`.
  - The repetition penalties still apply to favourites, except the album penalty in album sessions.
- **Penalty** `P(t)` = fatigue (`0.1 ×` plays in the last 7 days, cap 0.5) + same artist as the last
  pick (0.3, waived in artist, album and live sessions) + album repeat within 10 tracks (0.2).
  `Score` is clamped to [0, 1] after the penalty.
- **How taste builds up (bounded):**
  - `affinity_track = Σ feedback_weight × decay(age)`. Decay is a half-life of 30 days (recent layer)
    and 365 days (long-term layer). The two layers are mixed as `0.6·recent + 0.4·long-term`, but by
    `0.3/0.7` when the user has < 50 plays in the last 30 days.
  - Artist, album and genre affinities are the sum of their tracks' affinities ÷ √(number of tracks),
    so large discographies don't dominate.
  - Every affinity goes through `sigmoid(x / 3)`, and the taste vector is L2-normalised, so all
    inputs stay in [0, 1] whatever the history length.
- **Calibration (local, offline):** a deterministic replay harness on the device's own history (never
  uploaded) and on synthetic histories.
  - For each past session start, it scores the library as of then and measures how highly the next
    track the user actually chose was ranked (hit rate at 10, mean reciprocal rank).
  - Weights may be tuned only within documented bounds (each starting weight ±50 %), only with
    replay evidence in the gate report, and only as a new `dj_weights_version`.
  - Synthetic-history tests pin the expected ranking for known patterns.
- **Ties** are broken by `SHA-256(session_id ‖ track_id)`: repeatable within a session, different
  between sessions.

**Feedback weights:**
| Outcome | Weight |
|---|---|
| COMPLETED_NATURAL | +1.0 |
| replayed | +1.5 |
| favourite | +2.0 |
| SKIPPED in the first 30 s or 25 % | −1.0 |
| SKIPPED later (after 75 %) | −0.2 |
| SOUGHT_AWAY then completed | +0.5 |
| SOUGHT_AWAY then skipped | −0.5 |
| STOPPED_BY_USER | 0 |
| INTERRUPTED, ERROR | none (not recorded as feedback) |
- `chosen_by` is a separate dimension: a USER choice adds +0.5 interest; QUEUE, SHUFFLE and DJ choices
  add nothing by themselves.

## C12. Model memory, download, TTS
- **Admission:** `M_required = M_weights + M_KV(context 2048) + M_runtime + M_headroom(512 MB on
  Android, 1 GB on Windows)`.
  - It is compared with available memory (`ActivityManager.MemoryInfo.availMem`, or Windows
    `ullAvailPhys`).
  - Then a **real load test** in a child or isolated context. A failed load (allocation failure or an
    out-of-memory signal) → no model, and it is remembered for that model and runtime version.
- **Download:**
  - artifact pinned by repository, **immutable revision**, file name, size and SHA-256;
  - disk space is checked **before every start and every resume**;
  - the final length and the SHA-256 are verified before the atomic rename;
  - orphaned temp files are deleted at start-up;
  - a model incompatible with a new runtime is marked "needs update", is offered for re-download, and
    is never loaded.
- **Removing the model** also deletes temp files, partial downloads and any KV or prompt cache.
- **Process isolation:** model loading and inference run in a **separate process**: an Android
  `:dj_model` service process, and a child process on Windows, talking over a small typed IPC (binder
  or a pipe with length-prefixed JSON).
  - A crash, out-of-memory or kill there never takes down playback. The app sees "model unavailable"
    and restarts the process at most once a session.
  - Unloading = ending the process, so its memory is fully reclaimed.
- **TTS (offline only):**
  - **Android:** the system `TextToSpeech`. Only voices where `Voice.isNetworkConnectionRequired()`
    is false and the `KEY_FEATURE_NETWORK_SYNTHESIS` feature is absent are allowed. Every request sets
    `KEY_FEATURE_EMBEDDED_SYNTHESIS`.
  - **Windows:** `Windows.Media.SpeechSynthesis` with installed local voices only.
    *Changed at gate 9:* System.Speech (SAPI) with installed voices only, run in a separate PowerShell process with
    the text on stdin. SAPI has no network voices, so the guarantee (offline voices only, never a network fallback) holds.
  - If no offline voice exists, spoken intros are **unavailable** with that reason. There is never a
    fallback to a network voice.
  - The intro is synthesised **to a buffer during the previous track**.
  - If it isn't ready at the transition, it is **skipped**: the next track is never delayed, and
    gapless playback is never broken.

## C13. Model output schemas (all untrusted)
- `RequestConstraints {bpm_min?, bpm_max?, energy_min?, energy_max?, brightness?, key?, mode?}`:
  numeric bounds are checked.
- **Constraint handling:**
  - `key` and `mode` are **hard** constraints. If no track matches, the user is told ("No tracks in
    D minor in your library") and offered an ordinary session; it never starts silently.
  - Numeric constraints relax in fixed steps, up to 4 rounds, until ≥ 8 candidates exist:
    - **BPM** range widened by 5 % of its centre on each side per round;
    - then **energy** widened by 10 points per side per round;
    - then **brightness** widened by 0.1 of its normalised range per side per round.
  - Every relaxation is reported to the user with the final values used.
  - **Exact order:**
    1. Apply the hard filters (key, mode) → pool H. If H is empty → the message, stop.
    2. Apply the numeric constraints inside H. Relaxation only ever widens numeric ranges and never
       touches key or mode.
    3. After 4 rounds: with ≥ 1 candidate, play those (fewer than 8 is allowed) with "Only N tracks
       match"; with 0, "Nothing matches even with wider ranges" and an offer of an ordinary session
       limited to H.
    4. The same request on the same library always gives the same rounds and the same result.
- `DisplayText {text ≤ 280 chars}`: plain text only.
- `DiscoverySuggestions {items ≤ 10: {artist ≤ 100, title? ≤ 150, reason? ≤ 140}}`. A suggestion
  never claims that a song exists or is available; only real searches set the stages.
- **Parser rules:**
  - duplicate keys, nesting deeper than 3, unknown fields, NaN, Infinity and numbers out of range are
    rejected;
  - control characters other than the newline are rejected; text is NFC-normalised;
  - at most 256 generated tokens; strings are never run, interpreted or put into SQL, file paths or
    URLs (searches use them as a quoted query parameter only).

## C14. Privacy: who sees what
| Service | Sees | When |
|---|---|---|
| Soulseek server and peers | your username and IP address; the file you request; peers see your shares, uploads and downloads | streaming, downloading, sharing, online DJ ideas (searches) |
| BitTorrent peers and trackers | your IP address and the torrents you join (the info-hash) | streaming, downloading, seeding |
| Internet Archive | your IP address, your searches and the files you fetch | Archive search, streaming, downloads, online DJ ideas |
| no one | listening history, taste, analysis, DJ sessions, the model | they never leave the device |
- **Listening history** has its own switch (Settings → Privacy, on by default as today), independent
  of the DJ. With it off, nothing new is recorded, and the DJ works from metadata only (cold-start
  mode).
- **Changing the retention** prunes at once: older events are rolled up (per-track plays, completions,
  skips and last-played; per-artist totals), then deleted.
- **Forget listening history** deletes events, roll-ups, the taste profile and DJ sessions, and
  cancels pending DJ jobs; analysis is kept, since it isn't history. Fidelis exports never include
  history unless the user includes it.
- Deletion tests check the **database files and the filesystem** (including WAL/journal files after a
  checkpoint and `VACUUM`), not the UI.

## C15. Platform verification (guarantees are tested, not assumed)
- A guarantee in Part C holds on a platform **only after its tests have passed on that platform**.
  Until then the gate report says "not verified on X" and the feature stays off there.
- **Android:** instrumented tests on a CI emulator (arm64 and x86_64 images) and on the user's phone,
  covering:
  - cache durability with real kills (`am kill`, `kill -9`, process death during I/O);
  - lock and cancellation stress;
  - the Rust group lifecycle through JNI;
  - `fallocate` behaviour on f2fs/ext4;
  - the `:dj_model` process isolation.
- **Windows:** CI runs on NTFS with:
  - `TerminateProcess` at random points;
  - sharing-mode and open-file deletion cases;
  - `MoveFileExW` replacement;
  - `FileAllocationInfo` reservation;
  - the Rust lifecycle through JNA;
  - the model child process.
- **Linux/JVM:** model checking and `FaultyFs` at scale; fast, but never counted as evidence for
  Android or Windows.
- Each gate report lists, for every C-guarantee the gate touches, the platforms where it was verified.

---

# Delivery (one commit per gated step)

**Gates.** Nine, in order; a gate must pass before the next starts. Each produces an **acceptance
report** in `docs/evidence/streaming-dj/gate-N.md`: test name, result, platform, commit, measured value,
threshold, and failure evidence where a test failed. A green CI badge alone doesn't pass a gate.
- **Gate 1, streaming core** (no real providers): steps 1 and 3 below, plus the lifecycle stress test.
- **Gate 2, engine integration:** step 2, plus next-track pre-buffering and gapless tests.
- **Gate 3, Soulseek:** step 4. **Gate 4, BitTorrent:** step 5. **Gate 5, Archive:** step 6.
- **Gate 6, the streaming release:** step 7, hostile-input and disk-full tests, the soak, and **real
  device measurements**. R2 doesn't start before gate 6 passes on the phone and the PC.
- **Gate 7, analysis:** step 8. **Gate 8, the deterministic DJ:** steps 9–10.
  **Gate 9, the optional model:** steps 11–13.

**Lifecycle stress test** (gate 1, and again at gates 3–5 against each provider's fake): thousands of
random operations: open, read, seek, cancel_read, receive_block, commit_block, verify,
save_to_library, evict, close, remove_torrent. It asserts:
- no stale bytes ever reach the decoder;
- no uncommitted bytes are ever exposed;
- no leased entry is evicted;
- no writer uses released storage;
- no older seek overrides a newer one;
- no deadlock (watchdog), no duplicate import, and recovery state is never corrupt;
- **a cancel racing a delivery:** each read is either delivered whole or `Cancelled` with nothing
  copied, never partly;
- **the output boundary:** a chunk from an old `readGeneration` never reaches the sink (checked at
  the sink tap);
- **a `KEEP_TRANSFER` close:** the writer continues under its `TransferOwner` with no lease gap;
  eviction is attempted during the hand-over;
- concurrent appends, checkpoints and compactions with crash injection (C4);
- stall counting by source (seeks don't add up; RETRY_REQUIRED ≠ SOURCE_UNAVAILABLE);
- zero-rate and no-sample buffering inputs produce no NaN; headroom is measured from the playhead after
  a seek;
- a capped ring reports its actual window.

**Hostile inputs and exhaustion** (gate 6):
- huge or malformed container metadata, invalid FLAC metadata lengths;
- WAV chunk-size overflow, malformed RF64 sizes;
- extremely fragmented files, too many concurrent readers;
- torrents with many tiny pieces, repeated reconnects;
- a server that drips bytes;
- the disk quota exhausted, memory pressure during buffering.

**Further tests:**
- **Next-track and gapless** (gate 2): the next track pre-buffers without disturbing the current one;
  crossfade with two streams; an unavailable next track; a source change on the next track.
- **Analysis** (gate 7):
  - BPM fixtures also cover 3/4 and 6/8, half/double-time, drum and bass, live tempo drift, long
    silence, sparse percussion and unusual subdivisions;
  - key fixtures detuned by ±30 cents;
  - window-level resume.
- **DJ** (gate 8): cold start on 10,000 tracks with duplicate albums, missing genres and years,
  compilations ("Various Artists"), one dominant artist and incomplete tags. Candidate generation must
  not need the whole library analysed.
- **Model** (gate 9): the C13 parser rules (each rejection case); resume with too little disk; a load
  failure remembered; TTS not ready → skipped with no delay.

## R1: streaming
1. **Interfaces, `ProgressiveSource`, cache:**
   - property-based tests (random reads, writes, seeks, cancels, evictions, concurrent readers): no
     bytes outside committed ranges; no stale generation ever delivers;
   - blocks arriving after a cancelled read are committed;
   - EOF only at full size; progress-aware waiting;
   - kill at each durability step, and torn writes (lose at most one checkpoint, never corrupt);
   - an I/O count test: fsyncs scale with checkpoints, not blocks;
   - all entries leased → ring-buffer mode, no deadlock; Save to library in ring mode starts a
     separate download; seeking back beyond the ring re-aims; a torrent stream is refused cleanly;
   - lossy files get `bytes:` analysis keys, lossless get `pcm:`;
   - **same PCM in different containers keeps both sources' bytes**;
   - changed remote metadata → no stale reuse.
2. **Engine and `ResourceManager`:**
   - gap-free once buffered; repeated seeks give no stale audio and no deadlock;
   - **audio regression:** bit-perfect, sample rate, channels, device changes, gapless and local
     playback unchanged;
   - two simultaneous streams: the one with less buffered gets priority;
   - background traffic drops to its floor when a stream is under target and recovers afterwards; it is
     never fully stopped.
3. **The fake network matrix** passes against the controller.
4. **Soulseek:**
   - throttled or vanishing peer, seek-ahead restart (and waiting instead when the data is near);
   - queued sender, and the re-queue warning;
   - Save to library after a seek fetches the prefix; peer lost during Save to library → the download
     resumes;
   - scrubbing makes one restart (debounce);
   - a FLAC without a SEEKTABLE seeks with no network binary search.
5. **BitTorrent:**
   - the local seeder plays while pieces arrive; seek priority without starving the playhead;
   - cancel and close during a stalled read (close returns quickly);
   - torrent removed during playback fails in a controlled way;
   - v1, v2 and hybrid fixtures; corrupt piece → re-fetch, then `IntegrityFailure`;
   - eviction through Rust; existing path, network and memory tests still pass.
6. **Archive:** Range honoured, Range ignored (sequential mode), invalid `Content-Range`, resource
   changed mid-stream, dropped connection; md5 check.
7. **Labels and UI:**
   - the label for each source/state is tested;
   - screenshots;
   - cache filled during playback (playback survives);
   - **Android process killed during an active stream** → the cache is consistent and resumes on the
     next play.

## R2: analysis and the DJ
8. **Schema v5 and `:analysis`:**
   - migration, including the interrupted case;
   - BPM: clicks 60–190 within ±1 with the right octave; syncopated, ambient (low or unknown),
     tempo-change and percussion-free intro fixtures;
   - key: right on tones and chords, unknown on ambiguous input;
   - energy ordering, window energy and variation; edges;
   - Linux/Windows tolerances; resumes without rework.
9. **Recommender:**
   - interruptions aren't negative; skips demote, favourites promote; a binge doesn't erase long-term
     taste; fatigue;
   - **zero history (cold start) on 10,000 tracks**; 10-track and single-artist libraries; all
     BPM/key unknown (no false reasons); mostly fatigued;
   - diversity as weights with session exceptions; missing tracks refilled.
10. **DJ UI and privacy:** forget clears all derived data (tested); everything works with no model
    present.

## R3: the model
11. **Natives and model:**
    - natives in CI; a tiny GGUF test model gives schema-valid JSON;
    - pinned artifact; bad hash, size or header rejected; interrupted download resumes;
    - a working model is never replaced; over the memory budget → no model.
12. **Requests and safety:**
    - unknown fields and out-of-range values rejected; feasibility relaxation with a message;
    - **malicious or malformed model output** (injection text, markup, huge output, invalid JSON) is
      contained and can't act;
    - timeout fallback; vocal request message.
13. **Ideas, intros, docs:**
    - online ideas only show stages actually reached (fake search); nothing is sent with the switch
      off;
    - the search budget and spacing are respected, even with 50 hallucinated ideas;
    - TTS refused on exclusive outputs with the explanation;
    - licence audit (llama.cpp MIT, Qwen3 and the Qwen2.5 fallback, Apache-2.0, with their notices; calibration set licences);
    - README/architecture, release checklist and evidence rows.

## Verification
- `./gradlew test :android-app:lintDebug :android-app:assembleDebug`, `cargo test` on Linux and
  Windows, and CI green at every step.
- A **2–4 hour soak** on CI per release: mixed streaming (fake network) and local playback with seeks,
  track changes, evictions and two streams. It must show no deadlock, no stale audio, a bounded cache
  and steady memory.
- **On the user's phone and PC** (recorded only from real results, p50 and p95):
  - **R1:** start time and buffering, seeking, network loss and Retry, cache replay, Save to library,
    for each of the three sources;
  - **R2:** analysis time per track, a cold-start session, sessions with their reasons;
  - **R3:** model download (including an interrupted one), time to first token, latency, memory,
    battery and temperature over an hour.
