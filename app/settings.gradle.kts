pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "fidelis"

// Shared Kotlin/JVM modules: used by the Android app and the Windows (Compose Desktop) app.
include(":codec-flac")    // bit-exact FLAC decoder with STREAMINFO MD5 verification
include(":audio-api")     // formats, negotiation, output status + verification levels
include(":core-playback") // queue + playback state machine (generation ids)
include(":dsp")           // 64-bit float PEQ (AutoEQ), dither, resampler: the labelled DSP path
include(":library")       // library DB (SQLDelight), indexer, identity, verification
include(":hub-api")       // hub HTTP API: DTOs + client (shared by Android and desktop)
include(":soulseek")      // built-in Soulseek client (no slskd): server, peers, search, transfers, sharing
include(":acquisition")   // acquisition engine: MusicBrainz identity, Soulseek (built-in or slskd), verify-then-promote imports
include(":torrent")         // BitTorrent provider (experimental): librqbit engine over a C ABI, transfer groups, Torznab
include(":spotify")         // Spotify provider (policy-gated): PKCE, Connect control, live search, session arbiter
include(":stream")        // streaming core: ProgressiveSource, crash-safe stream cache, generations, leases
include(":analysis")      // music analysis for the DJ (pure Kotlin): analysis PCM, BPM, key, energy, edges
include(":dj")            // the deterministic DJ: listening signals, taste, recommender, sessions (no model)
include(":dj-model")      // the optional DJ model: C13 parser and grammars, catalogue, download, admission, host client
include(":netsource")     // network sources: Subsonic (original files), WebDAV/HTTP range reads, SMB; block cache
include(":design")     // design system: tokens, palettes, contrast, theme prefs (pure Kotlin)
include(":update")        // app updates from GitHub Releases (checked, SHA-256 verified)
include(":cast")          // DLNA/UPnP casting: SSDP, protocol negotiation, AVTransport, range server
include(":hub-client")     // phone side of the hub: pinned HTTPS, sync, offline copies, playback resolver
include(":hub-control")    // client of the hub's local control pipe (desktop app, CLI)
include(":hub-server")    // Windows hub service: Ktor HTTPS API, pairing, sync, downloads, control pipe
// Android app (Phase 1: the audio engine that replaces Poweramp).
include(":android-app")
// Windows player (Phase 5): Compose Desktop over the Rust WASAPI exclusive-mode engine.
include(":desktop-core")  // the Windows player without a window (driven by the WinUI front end)
include(":desktop-app")
