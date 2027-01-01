# Fidelis app (production code)

This is the production Gradle build. Phase 0 spikes stay in `android/`, `windows/`, `acquisition/` and `spotify/`; nothing here depends on them.

| Module | Kind | What it does |
|---|---|---|
| `dsp` | Kotlin/JVM | The DSP path (never called bit-perfect): RBJ biquads in 64-bit float, AutoEQ `ParametricEQ.txt` import, preamp, a Kaiser-windowed polyphase resampler, TPDF dither, clipping and peak meters. `DspStore` keeps settings per output device; no entry means bit-perfect. |
| `codec-flac` | Kotlin/JVM | Own FLAC decoder (RFC 9639): 4–24 bit, up to 8 ch, any rate. CRC-8/CRC-16 on every frame; STREAMINFO MD5 check after a full decode proves the decode is bit-exact. Seeking uses the SEEKTABLE or bisection. Pictures and Vorbis comments. |
| `audio-api` | Kotlin/JVM | Output model shared by Android and Windows: `OutputPlanner` (choose BIT_PERFECT / BIT_PERFECT_PADDED / DSP / SHARED), `OutputAssessor` (verification level + reasons from evidence), audio_flinger and USB descriptor parsers. |
| `core-playback` | Kotlin/JVM | `PlaybackEngine`: one engine thread and a command queue. Gapless when the format matches; drain and reopen when it changes; seek, repeat, skip broken files, re-plan the device on plug/unplug. `PcmPacker` places integer samples MSB-aligned with zero padding. |
| `library` | Kotlin/JVM | The library database (SQLDelight, SQLite): Recording → MasteringVariant → AudioFile, releases, playlists, history, downloads + import journal, and a trigger-fed change log for sync. Incremental scanner, confidence-based identity matcher (MBID > ISRC > name + duration; live/remix/acoustic never merge into studio), verification (frame CRCs + MD5, padded-bit detection, SHA-256), duplicate detection, symlink-escape protection. `FlacTagWriter` retags atomically after verifying the copy. |
| `design` | Kotlin/JVM (no UI toolkit) | The Fidelis Design System, shared by both apps: semantic colour roles, typography, shapes, spacing, elevation, borders and effect flags for 12 styles in light and dark (8 per platform); accents from album art, the theme or a custom colour, corrected for readability; `ThemeValidator` (WCAG contrast on composited colours, incl. translucent surfaces over gradients and a blurred cover); versioned preferences. It imports no Compose, Android, AWT, JNA or audio code (a test enforces it). |
| `update` | Kotlin/JVM | In-app updates: newest release above the installed version on GitHub Releases, the right file for this install, SHA-256 verified before anything is installed. |
| `stream` | Kotlin/JVM | The streaming core: plays songs while they download, from a crash-safe, size-limited cache. Nothing enters the library unless it is saved. |
| `analysis` | Kotlin/JVM | Music analysis for the DJ: tempo, key, energy and loudness. |
| `dj` | Kotlin/JVM | The optional DJ: listening signals, taste, recommender and sessions. Needs no language model. |
| `dj-model` | Kotlin/JVM | The DJ's optional language model: catalogue, download, constrained output, and the client of `native/model-host`, which runs in its own process. |
| `netsource` | Kotlin/JVM | Network sources: Subsonic (original files only), WebDAV/HTTP and SMB. |
| `cast` | Kotlin/JVM | DLNA/UPnP casting: SSDP discovery and availability, queue advance, renderer volume. |
| `hub-api` | Kotlin/JVM | Hub API v1 wire types (shared by phone, desktop and hub). |
| `soulseek` | Kotlin/JVM (Android-safe) | Built-in Soulseek client (no slskd), from the Nicotine+ protocol documentation: login, direct and indirect (PierceFirewall) peer connections so devices behind NAT work, search, folder listings, resumable downloads, sharing with 2 upload slots and a switchable gate, distributed search as a leaf. A fake server in its test fixtures drives end-to-end tests. |
| `acquisition` | Kotlin/JVM | The acquisition engine: MusicBrainz identity, the built-in client (`NativeNetwork`) or slskd (`SlskdNetwork`), two-stage ranking, durable state machine with retries, full-decode verification, verify-then-promote imports through an `ImportSink`, with a journal and crash recovery. `Acquirer` adds album cards for search results, album downloads (folder listing, cover embedded) and the share index. |
| `spotify` | Kotlin/JVM | Spotify, within `docs/spotify-policy-review.md`. PKCE login (no client secret), Connect control over the Web API, live search capped at the dev-mode limit, `SessionArbiter` (local and Spotify never overlap; each start waits for the other side to *confirm* it stopped), in-memory TTL caches only. Android adds an App Remote backend when `android-app/fetch-spotify-sdk.sh` has fetched the SDK. |
| `hub-client` | Kotlin/JVM (Android-safe) | The phone's side of the hub:<br>• Pairing from a `fidelis-pair:` link, with a certificate-pinned `HttpsURLConnection` and fallback across LAN and Tailscale addresses.<br>• Cursor-based sync into an atomically replaced mirror. A 410 response falls back to the snapshot.<br>• `HubStreamSource`: Range-backed random access for the decoder.<br>• `OfflineStore`: resumable downloads, promoted only after size, SHA-256 and FLAC MD5 checks; pinned copies are kept, unpinned ones are evicted least recently used first.<br>• `PlaybackResolver`: device copy, then hub stream (if the network policy allows), then a user-confirmed Spotify suggestion, then unavailable. |
| `hub-control` | Kotlin/JVM | Client of the hub's local control pipe (named pipe on Windows, Unix socket elsewhere): status, library snapshot, file resolution, playback status reports. |
| `hub-server` | Kotlin/JVM (Windows service) | The hub: Ktor HTTPS API (pairing, scoped tokens, Range audio, sync feed, downloads, SSE), SQLite sole writer, backups, ACL'd control pipe. See [hub-server/README.md](hub-server/README.md). |
| `desktop-core` | Kotlin/JVM (Windows, no window) | The Windows player's engine side: `PlaybackEngine` over `WasapiSink`, a JNA binding to the Rust WASAPI exclusive-mode engine (`windows/fidelis-audio`), the library, Soulseek and BitTorrent, streaming, the DJ and its model, Spotify, the updater. `CoreMain` runs it headless for the Windows app (`windows/Fidelis.WinUI`, WinUI 3), which starts it and drives it over its standard input and output (`bridge/UiBridge`: calls, topics, one JSON message per line; every message has a fixture in `windows/bridge-fixtures` that the C# contract tests read). |
| `android-app` | Android | The player (replaces Poweramp). Bit-perfect USB output via `setPreferredMixerAttributes` with `MIXER_BEHAVIOR_BIT_PERFECT`, foreground media service, media session, focus (pauses, never ducks), Fidelis' own library index over the FLACs MediaStore lists, Soulseek search and downloads on the phone itself. UI: album-art led, opening on Now Playing (accent from the cover, hi-fi readout with the bit-perfect verdict); bottom bar Now Playing / Library / Search / Downloads on phones, side rail on wide screens; 8 themes in light and dark (Settings → Appearance). |

## Audio honesty
The badge says `BIT-PERFECT` only when the evidence reaches `FRAMEWORK_CONFIRMED` (audio_flinger shows a bit-perfect output thread at the source's rate and format on the USB device) with no problem found. Reading audio_flinger needs the DUMP permission, granted once from a computer:

```bash
adb shell pm grant com.fidelis.player android.permission.DUMP        # release build
adb shell pm grant com.fidelis.player.debug android.permission.DUMP  # debug build
```

Without it the badge shows the requested mode and `requested only`, which is never a pass.

Bit-perfect output bypasses Android's volume. Set the level on the DAC, or start low.

On Windows the badge says `BIT-PERFECT · WASAPI exclusive` when the engine reports an exclusive stream running in exactly the planned format (`FRAMEWORK_CONFIRMED`: Windows applies no mixer, volume or resampling to an exclusive stream). The simulated `null` device is always shown as `Simulated output`. Exclusive mode applies no volume either.

**Windows' own audio processing** is bypassed as far as Windows allows, and the player shows what was granted (Signal path → **Windows**):
- **Exclusive mode** skips the Windows audio engine (audiodg): its mixer, volume, resampler and the enhancement APOs (SFX/MFX/EFX, such as loudness equalization or spatial effects). This holds whatever the settings under *Sound → Properties → Enhancements* say.
- **Raw mode:** the stream also asks for raw mode (`AUDCLNT_STREAMOPTIONS_RAW`, category Media). It asks the endpoint to skip all processing except its always-on processing. If the endpoint refuses, playback stays exclusive (never shared), and the signal path says that processing inside the driver cannot be ruled out. USB DACs on Windows' class driver (`usbaudio2.sys`) do no processing of their own.
- **Active effects:** on Windows 11, the player also asks Windows which effects are active on the stream. If Windows reports any, the bit-perfect badge is withdrawn (`NOT bit-perfect`). On older Windows this check is shown as not reported, never as passed.

### Windows player
```powershell
# Development run (after `cargo build --release` in windows/fidelis-audio and windows/fidelis-torrent):
./gradlew :desktop-core:installDist
dotnet build ..\windows\Fidelis.WinUI -c Debug -p:Platform=x64
$env:FIDELIS_CORE = "$PWD\desktop-core\build\install\fidelis-core\bin\fidelis-core.bat"
$env:FIDELIS_CORE_ARGS = "--folder|D:\Music"                 # core options, separated by |
..\windows\Fidelis.WinUI\bin\x64\Debug\net8.0-windows10.0.19041.0\win-x64\Fidelis.exe
# Core options: --folder <dir>, --device <id> ("null" = simulated), --no-hub, --play
```
Releases attach `fidelis-player-windows-<version>.msi` (per-user, built by `windows/installer/build.ps1`): the
WinUI app, the core with its own Java runtime, the engine, BitTorrent and model-host binaries, and every notice.
It keeps the old installer's upgrade code, so it upgrades an installed Fidelis in place.

## Direct USB (experimental, phones without bit-perfect mode)

Some phones (many OnePlus/OPPO/Realme) offer no Android bit-perfect USB mode, so audio goes
through Android's mixer. Fidelis is building a transport that drives a USB DAC itself over usbfs,
on the USB permission Android grants (no root). It is being built in gated stages, and this
release has only the first three:

- **P0 probe** (Sound → *Test direct USB*): opens the DAC, claims its interfaces, selects a
  streaming alt setting, sets the rate and reads it back, then submits and reaps two isochronous
  URBs of silence and one feedback URB. It always cleans up (pending URBs are discarded, alt 0 is
  set, the interfaces are released) so Android gets the DAC back. Each stage reports its result,
  errno and timing. URB completion only shows that the host controller finished the transfer.
- **P1 capabilities**: a defensive UAC1/UAC2 descriptor parser (clock sources and selectors,
  validity, high-bandwidth endpoints, feedback endpoints, feature units), a capability model, and
  a chooser that never resamples or truncates.
- **P2 report** (Sound → *Copy USB DAC report*): identity, descriptor fingerprint, capabilities,
  the chooser's decisions, volume capability and the raw descriptors. *Hide serial number and USB
  path* is on by default.

The probe passed on the Headphone Zone × ddHiFi DAC (OnePlus CPH2805, Android 16): UAC2, high
speed, synchronous endpoint, 16/24/32-bit at 44.1–384 kHz (no 88.2/176.4).

- **Playback** (Sound → *Direct USB* switch, off by default): a native stream (preallocated
  isochronous URBs, a lock-free ring buffer of 50–300 ms, its own high-priority thread) sends the
  file's exact samples at its exact rate. Rates the DAC lacks are refused, never resampled: those
  tracks play through Android's mixer.
- **Volume**: Android's volume does not apply while Fidelis holds the DAC. The DAC's hardware
  volume is set to a low starting level (−30 dB by default, then your last level) and read back
  before any audio is sent; the volume keys move it. If the DAC has no controllable volume,
  direct USB is not used.
- **Handing back**: 15 s after pausing (or on switching off, on a mixer-only track, or on unplug)
  the DAC returns to Android with its original volume, so other apps (Spotify) can use it.
- **Clocking**: synchronous/adaptive DACs get nominal packet sizes; asynchronous DACs are
  followed through their explicit feedback endpoint (validated, averaged, outliers rejected,
  bounded) or implicit feedback (frame counts of a capture endpoint). Lost feedback keeps the
  last validated value, withdraws the claim, re-arms the endpoint after 2 s, and fails cleanly if
  it never returns. An asynchronous DAC with no feedback at all is refused.
- **Errors**: a stalled endpoint or a burst of transfer errors puts the stream in a recovering
  state (halt cleared, the cancelled audio re-sent in order); a second failure within 2 s, a
  revoked permission or a stream another app broke is restarted once, then playback continues
  through Android's mixer at the same position. Unplugging pauses.
- **Software volume**: a DAC with no controllable volume gets dithered (TPDF) digital
  attenuation, shown as "software volume (DSP active)"; at 0 dB it is bit-exact.
- **Bluetooth**: connecting Bluetooth headphones hands the DAC back and playback continues there.
- **Position**: completed transfers plus the part of the oldest in-flight transfer already on
  the wire, minus one packet for the DAC's input FIFO: an estimate, never exact.
- **Buffer**: if the stream underruns, the buffer is raised one step for the next stream
  (Android rarely gives apps real-time priority; the priority obtained is in the report).
- **Formats**: any channel count the DAC offers; mono is duplicated onto stereo-only DACs;
  multichannel is never downmixed. 32-bit/384 kHz is covered by the simulated-device tests.
- **DSD (DSF and DFF, uncompressed; DST is refused)**: scanned into the library at their own
  rate ("DSD64 · 2.8224 MHz", ID3/DIIN tags, embedded covers). Played as **DoP** (DSD over PCM,
  unaltered) only when the output carries the DoP format bit-exactly (direct USB with a hardware
  volume, or Android's bit-perfect mixer); otherwise **converted to 24-bit PCM** (two-stage FIR in
  64-bit float, passband to 30 kHz, SACD 0 dB at −6 dBFS, TPDF dither) at the highest
  44.1 kHz-family rate the output takes exactly, shown as processed in the signal path. DoP never
  goes through a mixer, DSP or software volume (that would be loud noise). The ddHiFi DAC has no
  176.4/352.8 kHz, so DSD plays there as converted 24-bit/44.1 kHz PCM over direct USB.
- **Report**: *Copy USB DAC report* works during playback and adds live stream statistics;
  *Test direct USB* also runs the streaming engine for 150 ms of silence.
- **Tests**: the stream loop runs on the host against a simulated device (exactness, explicit
  and implicit feedback, loss and re-arm, stalls, repeated stalls, disconnect, flush, position).
- **Status**: "Direct USB · experimental" with the facts behind it (format, DAC rate read-back,
  transport errors, session integrity). "BIT-PERFECT · DIRECT USB VERIFIED" appears only on a DAC
  profile confirmed by listening tests; none is confirmed yet. An underrun withdraws the claim
  until the next track or seek. Native
code is in `android-app/src/main/cpp`, and its host tests run with
`cmake -S android-app/src/main/cpp/test -B build/usb && cmake --build build/usb && ctest --test-dir build/usb`.

## Playback report and verification (Core Pipeline v1)

Every playback segment produces a report (Settings → Advanced → *Copy playback report*, text or JSON, on the
phone and on Windows): the source and what its decoder guarantees, every transformation, what
the output actually granted, the transport counters, and checks at separate scopes:

1. file integrity (FLAC MD5 after a complete decode; DSD has no checksum),
2. decoded PCM (frame CRCs; deterministic decoder),
3. PCM entering the output backend: the decoded samples equal the samples recovered by
   reversing the formatter's packing (CRC32C over sample values), so lossless repacking such as
   24-in-32 passes and any real change fails,
4a. bytes the output submitted equal the bytes handed to it (CRC32C),
4b. transfer completion (direct USB: every URB and isochronous packet completed),
4c. DAC reception: never verifiable in software, always stated.

One rule turns checks into the claim: bit-perfect needs no lossy transformation and a verified
scope 3; the scope reached is stated ("verified to USB transfer completion" for direct USB;
"exclusive · unverified beyond the backend" for WASAPI exclusive; the Android mixer is always
"processed"). Evidence states are Verified / Supported / Assumed / Unsupported / Unknown / Failed.
Golden SHA-256 fixtures pin the decoder output in CI.

## DSP / AutoEQ (Phase 8)
- **Where:** the **Sound** page on Windows (processing only; output and buffer settings are in Settings), **Sound** on Android. Settings belong to the output device: a USB DAC by product name on Android, the WASAPI endpoint on Windows. Any device without settings plays bit-perfect.
- **Presets:** import AutoEQ's `ParametricEQ.txt` (Equalizer APO syntax). Lines the parser does not understand are reported, not skipped silently. Each filter can be switched off, and the preamp can be adjusted. The pane warns when the filters' largest boost exceeds the preamp's cut.
- **Processing:** decoded integers → 64-bit float → preamp → PEQ → optional resampler.
  - **Android:** float32 output through Android's mixer. That is why DSP turns bit-perfect mode off.
  - **Windows:** exclusive mode, integer output: 24-in-32 first, then 24, 32 and 16 bits. TPDF dither is applied below 32 bits. With DSP on, and only then, Fidelis may resample to a rate the device accepts. The bit-perfect path still never resamples.
- **Honesty:** the badge says `DSP`. The signal path, opened from **Signal path** on Windows or from the badge on Android, lists the source, decoder MD5, DSP chain, headroom (peak and clipped samples), output format, verification evidence and underruns. A stage that was not checked is shown as unchecked, never as passed.
- **Gapless:** consecutive tracks with the same plan share one renderer, so filter state continues across track boundaries. Seeking resets the filters and the resampler.

## Build and test

Requirements: JDK 17+, Android SDK (platform 36, build-tools 36) in `local.properties`, and the `flac` command (the decoder tests encode reference files with it).

```bash
cd app
./gradlew test                              # decoder, output model, engine, library
./gradlew :android-app:assembleDebug        # → android-app/build/outputs/apk/debug/android-app-debug.apk
```

CI (`.github/workflows/app.yml`) runs the same on every push and attaches a signed `fidelis-<version>.apk` to the GitHub Release on `v*` tags.

## Spotify (optional)
Setup is automatic apart from two one-time steps that only you can do:
1. **Client ID:** add a GitHub repository variable `SPOTIFY_CLIENT_ID` (a secret of that name also works; the Release run's summary says whether it was found) (Settings → Secrets and variables → Actions → **Variables**). CI builds it into the phone and Windows apps, so they show **Connect Spotify** with nothing to paste. It's a variable, not a secret: Fidelis logs in with PKCE and never uses the client secret. Leave the secret out of the apps and the repo.
2. **Spotify dashboard** (developer.spotify.com → your app → Settings → Edit; Spotify has no API for this):
   - Add the Redirect URIs `fidelis-player://spotify-auth` (phone) and `http://127.0.0.1:48219/callback` (Windows, fixed port).
   - For controlling the Spotify app on the phone, add the Android package `com.fidelis.player` and its SHA-1. Every release's notes include the SHA-1, and so does the phone's Spotify screen.
   - Development mode allows 5 users, each listed under Users Management. The account needs Premium.

Both Spotify screens show these values with copy buttons and turn errors such as "Invalid redirect URI" into the exact entry to add. Fidelis stores only the OAuth token: `%APPDATA%\Fidelis\spotify-token.json` on Windows, app-private storage on Android. Disconnect deletes it.

## Formats, verification and identity
- **Formats:** FLAC, WAV (RIFF, RF64, BW64; PCM 8–32-bit, extensible, multichannel up to 32) and AIFF/AIFC (`NONE`, `sowt`) play, tag, verify and share like FLAC; DSD (DSF/DFF) as before. Float WAV and compressed AIFC are recognised and refused. 8-bit sources play in a 16-bit container, losslessly.
- **What "verified" means, exactly** (the same words everywhere):
  - FLAC: "Complete decode and embedded checksums passed" (frame CRCs and STREAMINFO MD5), or "…frame CRCs passed; no stream MD5".
  - WAV/AIFF: "Complete decode and structural checks passed; no embedded checksum available".
  - Damaged (truncated, malformed, a checksum mismatch): playable up to the damage, never merged, never imported by acquisition.
- **Same audio, different container:** a FLAC, a WAV and an AIFF of the same samples share one Canonical PCM identity (`docs/canonical-pcm.md`) and form one mastering variant; the duplicates view lists them.
- **Upgrading an existing library:** schema v4 opens at once; fingerprints are filled in by background verification ("verification pending" until then). Duplicate rows from older versions are marked, never deleted.

## Downloads: format preference and sharing (Settings → Downloads)
- **Format order** (FLAC, WAV, AIFF by default), applied per track: a higher quality tier always wins; within a tier, the first format in your order. **Lossy as a last resort** is off; **minimum quality** filters by valid bits. Nothing is transcoded; the downloaded file is checked against the claim.
- **Sharing on Soulseek:** on/off, formats, only verified files (default), upload slots and a total speed limit. On the phone it follows Wi-Fi and battery. Library availability, Soulseek sharing and torrent seeding are separate switches.

## BitTorrent (experimental, off by default)
- Turn it on in **Settings → BitTorrent (experimental)**; a one-time notice says that downloading and seeding show your IP address to every peer, and to download only what you have the right to.
- **Add:** paste a magnet, open a `.torrent`, or search:
  - **the Internet Archive** (built in, on by default, can be switched off): audio on archive.org through its documented public API: live recordings (`etree`, much of it FLAC), netlabels, Creative Commons, public domain and more. A result shows its licence when the item states one (many do not, and they are not hidden); each item's official `.torrent` is used, and the Add sheet ticks the best format by your order (FLAC first);
  - your own **Torznab** indexers (Jackett, Prowlarr…; keys sealed with DPAPI or the Android Keystore; plain HTTP to a remote indexer needs confirmation).
    **Import from Prowlarr** (Settings → BitTorrent): give the address of a Prowlarr you run and its API key
    (Prowlarr → Settings → General); Fidelis adds its enabled torrent indexers that carry music, all with that key,
    and keeps the ones already added. Links Prowlarr answers with a magnet are added by that magnet. From the phone,
    use your computer's address on the same Wi-Fi (`http://192.168.x.x:9696`, plain HTTP is fine at home), or reach
    it over a VPN such as Tailscale rather than exposing Prowlarr to the internet. Fidelis holds no indexer of its own.
  Results are music only: video, programs and archives are never shown or selectable. There are no built-in scrapers for torrent sites.
- **Each picked track** is its own download with the same verify → tag → import journal; the album folder's artwork becomes the cover.
- **Ownership:** the torrent payload is never modified; seeding always reads it, never your library copy. Removing a torrent is allowed once its tracks are imported and seeding has stopped; deleting the download is a separate choice.
- **Engine:** librqbit (pinned, vendored with small marked patches) in `windows/fidelis-torrent`, behind a C ABI (JNA on Windows, JNI on Android arm64). Every file is created relative to a private directory handle; paths are validated before anything is written; a network policy refuses loopback, link-local and (unless "Allow LAN peers") private addresses for every tracker and peer. See `windows/fidelis-torrent/SPIKE.md`.
- **Android:** transfers run in a user-initiated data transfer job with its notification; seeding happens only while Fidelis is open or that job runs. "Paused by Android" continues by itself; a stop from the Task Manager waits for your Resume.
- **Windows:** the Torrents page (Discover); seeding continues in the background while the player runs.

## Soulseek on the phone and the Windows player
Both apps have their own Soulseek client: no PC, no slskd, no hub.
- **Sign in:** under **Search**. A new username and password create the account on first sign-in, and Soulseek cannot reset passwords. The password is kept in the Android Keystore (AES-GCM) or sealed with Windows DPAPI.
- **Search:** results are grouped into album cards. Each card shows format (e.g. "FLAC 24/96"), size, track count, the source (free slot or queue, speed) and a 0–100 score. "Lossless only" is on by default. Open a card for **Download album** or single tracks.
- **Downloads:** each file is fully decoded (frame CRCs and STREAMINFO MD5) and must match its advertised size before it's imported:
  - Cover art: the sharer's folder cover (cover/folder/front, also in Scans/Artwork subfolders) is requested first but never holds up the tracks. An import waits up to 5 minutes for it, then falls back to the Cover Art Archive (via MusicBrainz), then imports without art. Search results and the Downloads list show covers looked up the same way, cached on the device.
  - Names come from MusicBrainz when it matches, else from the file's own tags.
  - Imports land in `Music/Fidelis` (phone, via MediaStore) or the music folder (Windows; the opened folder, else `~/Music/Fidelis`).
  - A rejected file is never imported, and the reason is shown.
- **Phone rules:**
  - Sharing is on only on Wi-Fi (2 upload slots) and pauses below 20% battery unless charging.
  - On mobile data the app asks before downloading, showing the size; "Wait for Wi-Fi" queues it.
  - Downloads continue with the screen off (a foreground service with a progress notification).
- **Windows:** the music folder is shared with 2 upload slots. `FIDELIS_SLSK_SERVER=host:port` points the player at another server; `./gradlew :desktop-core:demoSoulseek` starts a stand-in network for UI tests.
- **Honesty:** a passed MD5 check proves a file is intact, genuine FLAC. It does not prove the uploader didn't make it from an MP3. Only acquire music you have the right to.

## Testing on your phone without Android Studio
1. Install Google's standalone **SDK Platform-Tools** (a zip with `adb`). Turn on Developer options and **Wireless debugging** on the phone, on the same Wi-Fi as the computer.
2. Pair and connect:
   - `adb pair <ip:port>` with the code from "Pair device with pairing code", once.
   - `adb connect <ip:port>`, using the port shown on the Wireless debugging screen.
3. Install the player with `adb install -r fidelis-<version>.apk`.
4. Plug in the DAC and play a 24/96 file. Check two things:
   - **The app:** Now Playing's readout should show a green bit-perfect badge and MD5 ✓.
   - **Android itself:** run `adb shell dumpsys media.audio_flinger`. The USB output thread should show the file's sample rate, a 24- or 32-bit HAL format and `AUDIO_OUTPUT_FLAG_BIT_PERFECT`.
5. Optional: `adb shell pm grant com.fidelis.player android.permission.DUMP` lets the app confirm this itself.

## Phone ↔ hub (Phase 7)
- **Pair:** paste the link from `fidelis-hub pair` under **Hub** in the app.
- **Sync:**
  - Runs when the Hub screen opens or on **Sync**.
  - The change log decides whether anything changed since the committed cursor. The catalog is then re-read as one consistent document.
  - If the hub has pruned past the phone's cursor, sync takes the snapshot.
- **Play:** resolved when the engine opens each track, in this order:
  1. a verified copy on the phone;
  2. a stream from the hub (not on metered networks unless allowed);
  3. if you enabled it, a prompt to search Spotify (never spliced into the local queue);
  4. otherwise unavailable, with the reason.
- **Get FLACs through the hub (optional):** under **Hub**, ask the hub for a recording by artist and title. The hub runs the acquisition with slskd. Not needed any more: both apps search Soulseek themselves (below).
- **Keep on phone:** downloads an album's best files and pins them. Unpinned copies may be evicted. With no hub reachable, the phone still plays everything kept on it.

## Windows output (P8)

- **WASAPI exclusive** (default): the device is opened in exactly the negotiated format. Formats
  are first asked of the driver (IsFormatSupported, no open), integer before float, 24-in-32
  checked separately from packed 24. The claim: exclusive access and the submitted format are
  verified; processing in the driver or device after WASAPI is not.
- **WASAPI shared** is only used if you allow it (DSP pane) and the device refuses exclusive mode.
  It is reported as processed ("system mixer: Windows shared mode, converted to …").
- **Hot-plug:** Windows device notifications. Removing or disabling the open device pauses
  playback; when following the Windows default device, a default change pauses too. Nothing is
  rerouted. Press play to continue.
- **Device buffer** setting (driver default, or 3 to 50 ms), the device position from IAudioClock,
  and the Windows endpoint volume (read only: exclusive streams bypass it) are in the report.
- **One instance:** a second Fidelis is refused, because two players would compete for the exclusive device.
- **ASIO:** not shipped. See `docs/windows-asio.md`.

## Authenticity inspector (P6)

Every download and every library file gets one full-decode inspection (`library/inspect`). Each
property is reported separately, with its evidence and a confidence level: Confirmed, Strong
evidence, Weak evidence, Unknown.

- **Integrity:** frame CRCs, MD5 and declared length. Confirmed pass or fail.
- **Bit depth:** padded low bits are an exact finding (e.g. 16-bit audio in a 24-bit file).
- **Bandwidth:** wideband, or band-limited at X kHz. On its own this never means "fake".
- **Upscaled** (88.2 kHz and up): content ending at an old Nyquist frequency, a flat empty
  floor above it, and mirror images. Two indicators are needed for Strong.
- **Lossy history:** an encoder-style shelf, plus a transform-codec signature. When the file is
  re-analysed with a 576- or 1024-sample lapped transform at the codec's alignment, dropped bands
  come back empty. Two indicators are needed for Strong. A high-bitrate encode can leave no
  trace, so the result reads "Not detected", never "clean".

**Calibration** is checked in CI (InspectorTest): 30 genuine masters, all of which pass. They
include band-limited 16 and 20 kHz masters, dithered 16-bit, noisy 24-bit and 96 kHz files, and
none reaches Strong. The lapped-transform corpus is detected 4/4. The test codec is not MP3 or
AAC, so real-world detection rates are not claimed.

**Acquisition** rejects only confirmed damage by default. Stricter policies (reject Strong lossy,
Strong upscaled, or both) are in `EngineConfig.inspectPolicy`. Downloads and library rows show
the result as a label. Now Playing → ⋮ → Inspect this file (or "Inspect this file" in the DSP
pane on Windows) shows the full report and the spectrum.

## Loudness and lyrics (P7)

- **EBU R128 / BS.1770-4** (`dsp/Loudness.kt`): K-weighting designed for any sample rate,
  gating, integrated loudness, loudness range (Tech 3342), true peak (4× oversampled) and sample
  peak. Checked in CI against the EBU Tech 3341 cases 1–5, the Tech 3342 LRA cases, and an
  inter-sample-peak signal.
- Measured once per file in the background. On Android the results are stored in the library
  catalogue (schema v3); on Windows they go in `~/.fidelis/loudness.tsv`.
- **Normalisation:** off, track or album, to -18 LUFS and never above -1 dBTP. It is applied
  only while processing is on. A bit-perfect path bypasses it, and the playback report says so
  ("loudness normalisation: bypassed").
- **Lyrics:** taken from embedded tags (LYRICS, SYNCEDLYRICS, UNSYNCEDLYRICS), then a `.lrc` file
  next to the audio file, then LRCLIB (optional, off by default, cached). The LRC parser supports
  several time tags per line, `[offset:]` and enhanced word timing.
- **Synced lyrics view** (both apps): loaded automatically; a card under the player shows the
  previous, current and next line, and a tap opens the full view. The current line sits in the upper
  third, lit and larger; sung lines dim; words light up one by one when the file has word timings;
  dots fill during instrumental breaks; tap a line to jump there (scrolling by hand pauses
  following for 3 s). A frame clock between position reports keeps the highlight on time. With
  no lyrics found and online lookup off, the card offers "Find lyrics online (LRCLIB)".

## Network sources (P9)

The `netsource` module fetches the **original file** and plays it with Fidelis' own engine, so
the FLAC CRCs and MD5 are checked exactly as for a local file.

- **Subsonic / OpenSubsonic / Navidrome:** browses by artist and album, and uses only the
  `download` endpoint (never `stream`, which may transcode). Token authentication is used, so the
  password itself is never sent.
- **WebDAV / HTTP:** PROPFIND listings and HTTP Range reads.
- **SMB2/3:** via smbj (Apache-2.0).
- **Reliability:** files are read through a block cache (256 KiB blocks, each stored with its
  SHA-256; a damaged block is discarded and fetched again). An interrupted transfer resumes at the
  block where it stopped, with bounded retries and backoff. When credentials expire, Fidelis logs
  in again once, and SMB reconnects after a network change.
- **Security:** a self-signed server certificate is pinned by its SHA-256 fingerprint after you
  confirm it. Passwords are kept in the Android Keystore or sealed with Windows DPAPI, never
  in the source list.
- **Tests:** local servers with fault injection (dropped bodies, slow responses, 401s and
  rotated credentials, truncation), WebDAV and Subsonic fakes, an HTTPS pin check, and cache
  corruption.
- **UI:** Now Playing → ⋮ → Network sources (Android), and the Network page (Windows).

## Casting (P10)

The `cast` module sends music to DLNA/UPnP renderers (streamers, network players). The other
device becomes the playback engine.

- **Discovery:** SSDP M-SEARCH for MediaRenderer devices, then each device's description for its
  AVTransport, RenderingControl and ConnectionManager services.
- **Negotiation** from the renderer's `GetProtocolInfo` sink list:
  1. the original FLAC if the renderer accepts it;
  2. otherwise bit-exact LPCM: WAV with the decoded samples unchanged, or L16 for 16-bit files;
  3. otherwise the cast is refused, with the reason.

  Nothing is resampled, reduced in bit depth or encoded lossily.
- **Serving:** a small HTTP/1.1 server with byte ranges that runs on Android and Windows alike.
  It records which bytes were delivered, so the status reads "Cast · Original FLAC delivered"
  only once every byte has gone out. Delivery is verified; what the renderer does afterwards
  (its DSP, its DAC) is not.
- **Control and recovery:** the position is polled every second. After a network outage, or a
  renderer that lost the media (e.g. it rebooted), Fidelis sets the media again and seeks to the
  last position.
- **Tests:** a fake renderer covers SSDP, description, SOAP, range fetches, outages and a reboot,
  plus a byte-exact FLAC delivery, a bit-exact WAV and PCM seeking.
- **UI:** Now Playing → ⋮ → Cast to a streamer (Android), and "Cast to a streamer" on the Windows
  Now Playing page.

## Certification, release gate and licences

- **Certify this device** (Settings → Advanced, Android; Settings → Advanced → *Certify this output device* on Windows): while you play through Direct USB, Fidelis records
  only what it observes. Formats verified to USB transfer completion, hardware volume read back,
  a hot unplug that paused playback, and 30 verified minutes become Verified; the descriptors
  alone give Supported. A failure is never overwritten by a later pass. It produces a
  `docs/hardware/<identity>.yaml` draft to send.
- **Hardware results:** `docs/hardware/` and `docs/hardware-matrix.md`. The ddHiFi DAC is the
  first row: Direct USB music verified bit-perfect (24-bit / 96 kHz FLAC, to USB transfer
  completion) on the owner's OnePlus, 2026-12-22.
- **Audio tests** (CI, `audio-tests.yml`): the JVM audio suite; the native cores under
  ASan/UBSan and ThreadSanitizer; a zero-allocation check of the real-time paths; the licence
  audit.
- **Release gate:** `docs/release-checklist.md`. The Release workflow writes the gate results
  for the commit it tags to the run summary.
- **Licences:** `docs/licenses.md` and `scripts/licence-audit.sh`: every dependency and its
  licence is listed.

## Updates

Both apps check this project's GitHub Releases once a day (Settings → Updates on both; "Check
now" there, or the update bar at the top). Nothing installs on its own:

- **Android:** the APK is downloaded, checked against its published SHA-256, and handed to
  Android's package installer. You confirm the install, and Android accepts only an APK signed
  with the same key as the installed app (a debug-signed install updates from the `-debug.apk`).
- **Windows:** the MSI is downloaded and checked the same way, then Windows Installer upgrades
  the installed app in place (the upgrade code stays the same) and Fidelis closes.
- **Test versions:** 0.x and `-suffix` versions are pre-releases. "Include test versions" is on
  by default while every release is 0.x.

## Themes and layout

Both apps render the same design system (`design`), each in its own way (Material 3 on Android,
a Windows-style layout on Windows). Theme state is UI only: changing it never touches the
playback service or the engine, never restarts anything, and never interrupts USB audio
(tested: 500 rapid theme changes during gapless playback leave the stream bit-exact).

| Android (Settings → Appearance) | Windows (Settings → Appearance) |
|---|---|
| **Fidelis** (default): the original near-black / warm white | **Fidelis** (default) |
| **Material You**: wallpaper colours, re-applied when the wallpaper changes | **Fluent**: Mica-like layers, your Windows accent colour, Segoe UI Variable* |
| **Minimal**: neutral, compact | **Windows**: professional dark grey or light grey |
| **AMOLED**: true black or pure white | **AMOLED**: true black or pure white |
| **Glass**: frosted panels over the blurred cover | **Glass**: translucent panels, floating rail |
| **Soft**: neumorphic, one tone | **Modern Media**: artwork-led, huge cover, big type |
| **Brutalist**: monospace, square, thick outlines | **Minimal**: clean, tight |
| **Vibrant**: rich gradients, made for artwork | **Neon**: navy, cyan and magenta, glow on active items only |

\* On Windows the app's default look is Windows 11's own (Mica, Fluent controls); the Fidelis styles are a
Settings option and colour the WinUI controls from the same design tokens.

- **Light and dark:** every theme has both. *Follow system* uses the phone's dark mode, or the
  Windows *apps* setting (read from the registry; if unreadable, dark).
- **Accent:** from the album art (default; computed once per track), the theme's own (Material
  You's wallpaper colour, Fluent's Windows accent), or a custom colour (swatches and a hue
  slider). Accents are adjusted when needed so text stays readable (WCAG 4.5:1 for text, 3:1
  for controls); Settings says when that happened.
- **Accessibility:** *Reduce motion* makes colour changes instant (Android also follows the
  system animation setting). *Reduce transparency* gives solid panels and no blurred cover
  (also automatic on low-RAM phones). The gallery previews use fixed sample content, so they do
  not change with the playing song.
- **Preferences** are stored per device (Android and Windows are separate) and survive updates.
  The old *Pure black* switch becomes AMOLED dark.

**Layout**
- **Android:** compact phones get the bottom bar; wider screens (≥ 600 dp) a side rail, and Now
  Playing puts the artwork beside the details. Library: sections (Albums, Artists, Tracks,
  Playlists) as one segmented control, adaptive album grid, placeholders while indexing.
  Settings: grouped cards (Appearance, Playback, Downloads, Updates, Advanced).
- **Windows:** rail grouped into Listen, Discover and Tools, Settings pinned at the bottom
  (tooltips on every item). Now Playing stacks below 1000 dp and splits artwork and details
  above, with a maximum content width on large monitors. The window remembers its size,
  position and maximised state.
- **Windows shortcuts:** Space play/pause · Ctrl+→ / Ctrl+← next/previous · Ctrl+F search ·
  Ctrl+L library · Ctrl+, settings. There is no volume key: Fidelis leaves volume to the device
  so the signal stays bit-perfect.

**Checks:** `:design:test` validates all 32 platform/style/mode combinations with hostile
accents; the Windows UI smoke test takes screenshots in both looks on every push. An Android screenshot test exists (Paparazzi,
opt-in with `-Pscreenshots`), but Paparazzi 1.3 cannot render with this toolchain (AGP 8.13,
compileSdk 36), so CI does not run it; the Android palettes are covered by the contrast tests.

## Reliability on busy phones and PCs

- **Dropouts under load:** the engine and decode threads get urgent-audio priority from the
  start, and an Android performance hint session (ADPF) lets the system raise CPU speed before
  decoding runs late. Direct USB keeps up to 16 transfers (128 ms) in flight for buffers of
  200 ms and more, and decoding stays 16 blocks ahead. Buffers of 400 and 500 ms are available.
  The playback report shows underruns, the decode speed and whether the CPU hint is on.
- **Memory:** cover images are cached by size (at most an eighth of the heap, 48 MB), and every
  image cache is released when Android asks for memory, so playback is the last thing it takes.
- **Silent closes:** on the next start Fidelis reads Android's record of why it last stopped (low
  memory, crash, native crash, not responding, stopped by the system or battery manager) and says
  so. Details, memory at the time and traces: Settings → Advanced → Recent closes (Copy).
  Settings → Playback → *Keep playing when the phone is busy* asks Android to exempt Fidelis from
  battery restrictions.
- **Other apps after Fidelis:** when another player takes audio focus (Spotify, YouTube), Fidelis
  pauses and hands the USB DAC back to Android at once, and also after 15 s paused on Direct
  USB, so the other app is never silent. The next play reclaims it at the same position.
- **Windows device moved or replugged:** Windows gives a DAC a new endpoint id on another USB port
  (error `0x88890004`, device invalidated). Fidelis finds the same DAC by name, switches to it and
  says so; if it is not connected, the message says that instead of "refused this format".

## App icon

`docs/assets/fidelis-icon.png` (source artwork). Android: adaptive launcher icon
(`mipmap-anydpi-v26`, foreground + background colour + monochrome layer for themed icons) and the
notification icon `ic_stat_fidelis`. Windows: `windows/Fidelis.WinUI/Assets/fidelis.ico` (16–256 px) for the
installer, Start menu, shortcut and exe; `fidelis-icon.png` for the window, taskbar and the rail.

## Equaliser, queue, notification, widget, lock screen

- **Equaliser** (Settings → Equaliser, both apps): 10 bands (31 Hz–16 kHz, ±12 dB), presets
  (Flat, Bass boost/cut, Treble, Vocal, Warm, Bright, V-shape, Loudness), automatic preamp so
  nothing clips, saved per output device. It processes the audio, so the output is not
  bit-perfect while it is on (the switch and the playback report say so). Imported AutoEQ
  presets stay under Sound.
- **Queue:** drag the ≡ handle to reorder, tap a row to play it, the bin removes it
  (accessibility actions for move up/down and remove).
- **Notification** (Android): album art, previous / play-pause / next (also in the compact view),
  shown on the lock screen; the media session carries the art for Android's media controls.
- **Widget** (Android): album art, title, artist and controls on the home screen; tapping the art
  opens Fidelis.
- **Album art on the lock screen** (Android, Settings → Appearance, off by default): while music
  plays the lock-screen wallpaper is the cover on a blurred backdrop; 30 s after pausing (or on
  stop) Fidelis removes it and the home-screen wallpaper shows. Android does not let apps read or
  restore a separate lock-screen picture.
- **Background behaviour** (Android): the playback service stays in the foreground for 10 minutes
  after a pause, so resuming after a call or a notification is always allowed (starting it from
  the background used to crash); if Android still refuses, Fidelis pauses instead of crashing.
  While sharing on Soulseek, at most 20 network searches a second are answered, with the matching
  done on a pre-normalised index (it used to cost enough CPU for Android to stop the app).

## Saving streamed songs, liking them and adding them to playlists

A song you stream (Soulseek, BitTorrent or the Internet Archive) can be kept like in the streaming apps:
- **Save to library** (the stream strip on Now Playing) downloads it into your library;
- **♡ / Favourite** saves it and adds it to Favourites;
- **Add to playlist** (＋ on the phone, "Add to playlist…" on Windows) saves it and adds it to the playlist.

Playlists hold library songs, so the song joins Favourites or the playlist once its download has been
verified and imported like any other download (the wish survives a restart; if the download fails you are
told). A Soulseek song reuses the bytes already streamed; an Internet Archive song is fetched through the
item's official torrent and a BitTorrent song through its own torrent, in both cases only that one file
(BitTorrent must be on). Songs already in your library are added at once.

## Autoplay (Settings → Playback, on by default)

When the queue is about to run out and repeat is off (after a single song, an album or a playlist), Fidelis
appends five more songs from **your own library** before the last one ends, so playback carries on without a
gap, and keeps topping up. It never streams or downloads anything, and it does not run inside DJ sessions, which
top themselves up.

How songs are picked (`app/dj`, `Autoplay`, shared by both apps, all on the device):
- **Similar to what was playing:** artist, album, genre and, once analysed, energy, tempo and brightness,
  measured against the last songs of the queue (the last one weighing most).
- **What you play together:** from your listening history, songs you have played to the end right after
  one another (within 30 minutes) are paired, and a skip counts against the pair. Evidence you gave
  outweighs how well two songs mix on paper.
- **Your taste**, time of day, how long since you last played a song, and a smooth tempo, key and energy
  handover (from the DJ's recommender).
- **Spacing and discovery:** no artist twice in a row, albums spaced out, no song twice in a run, nothing
  played in the last two hours while other songs remain, and every fifth song is one you have never or
  rarely played.
- **Live learning:** a song you finish moves the station toward it, so a long run evolves. Skip one in its
  first 30 seconds and the station moves away from it, spaces out that artist, and re-picks the Autoplay
  songs still ahead; two early skips in a row turn it toward your overall taste.

Autoplay songs are marked in the queue ("Autoplay · … · Because you played …") and on Now Playing, and are
recorded in the listening history as autoplay (only while history is on; with it off, Autoplay still works
from similarity). A replay test over synthetic listening history checks that Autoplay's first five songs
contain the song actually played next far more often than a random five.

## Other apps, calls and notification sounds (Android)

- **Another player starts** (Spotify, YouTube): Fidelis pauses, releases the DAC and resets it
  (a software replug, `USBDEVFS_RESET`), so Android finds it again and routes the other app's
  audio to your earphones at once. The next play in Fidelis takes the DAC back.
- **Calls** (incoming and outgoing): while the phone rings or is in a call, Fidelis pauses and
  hands the DAC back the same way, so the call can use your earphones. When the call ends it
  resumes if it was playing, 1.5 s later.
- **Notification sounds** (Settings → Playback → *When a notification sounds*): pause (default),
  lower the volume, or keep playing. Lower the volume is about 12 dB quieter until the sound ends:
  on Direct USB it turns the DAC itself down (samples untouched, still bit-perfect), on Android's
  mixer path the stream plays at a quarter level; where neither is possible it pauses. Calls and
  alarms always pause.
