# Spotify policy review (Phase 0, D3)

**Read on 2026-12-04** from:
- the Developer Policy (<https://developer.spotify.com/policy>, "Effective as of 15 May, 2025")
- the Developer Terms (<https://developer.spotify.com/terms>, "Version 10, effective as of 15 May, 2025")
- the quota-modes page (<https://developer.spotify.com/documentation/web-api/concepts/quota-modes>, which shows no date)

Quotes are verbatim excerpts. **Not read:**
- Terms Section IX and Appendix A
- the "February 2026 Dev Mode Changes" migration guide and the July 2026 changelog linked from the docs

They may change the conclusions; re-check them before Phase 6. This is an engineering reading of the rules, not legal advice.

## Facts that shape Fidelis

### Access level
- Development mode allows "Up to 5 authenticated Spotify users". "The app owner must have a Spotify Premium account for apps in development mode to function."
- Extended quota: "as of May 15th 2025, Spotify only accepts applications from organizations (not individuals)". It also asks for "at least 250k MAUs".
- **Consequence:** Fidelis's Spotify integration is a personal, development-mode app. It serves you plus at most 4 allow-listed accounts, and that will not change.

### Playback control
- Terms II.14 counts "using the Spotify Platform to control a background Spotify application" as Streaming. Policy IV.1 makes Streaming Premium-only.
- **Consequence:** D1 (App Remote) and D2 (Connect) need Premium. Both spikes report a 403 / auth failure as such.

### Use
- Terms III.1.1 licenses development "for private personal use", and Policy IV.2 says "commercial uses are not permitted for SDAs".
- Policy VI.2: the name "should not begin with “Spot”". "Fidelis" is fine.

### Other audio
- Policy III.7: "Do not permit any device or system to segue, mix, re-mix, or overlap any Spotify Content with any other audio content".
- **Consequence:** this matches frozen decision 8 (Spotify and local playback never overlap). It also rules out crossfades or gapless transitions between a Spotify track and a local track. `SessionArbiter` in the D2 spike pauses Spotify and *confirms* it stopped before local playback may start.

### Integration (the main risk)
- Policy III.5: "Do not create any product or service which is integrated with streams or content from another service." The page does not define "integrated".
- Fidelis plays your own files, which are arguably not "another service". But it also imports files acquired over Soulseek, and the planned resolver (Phase 7) falls back from a local copy to Spotify inside one queue. A strict reading could cover both.

### Metadata
- Terms IV.3.1: "you may not store, aggregate or create compilations or databases of Spotify Content" beyond what is strictly necessary. "Do not store Spotify Content indefinitely."
- Terms IV.3.2: metadata and cover art may be cached only temporarily, for performance.
- Terms II.8 counts "metadata, playlists, and user data" as Spotify Content.
- Policy II.4.1 / II.4.2: attribute content to Spotify and include "a link back to the applicable album" (content or playlist).
- Policy II.5: "there shall be no playback of Spotify Content without showing relevant cover art and metadata".

### Acquisition and transfer of data
- Terms IV.2.2(c) forbids "facilitating “stream ripping” or other functionalities that make it easier for users to capture" or "make permanent copies of Spotify Content".
- Terms IV.4.1 forbids tools that "retrieve, duplicate, or index any portion of the Spotify Service or Spotify Content", which "includes playlist data".
- Terms IV.5 says "do not transfer Spotify Content to third parties".
- Policy III.9 says "Do not build an SDA that enables the transfer of data to another service". Its only exception is a user moving their own personal data or playlist metadata to another service.
- Terms IV.8.1 forbids SDAs associated with "the illegal or unauthorized use or sharing of audio".

### Analysis and machine learning
- Policy III.14: "Do not use the Spotify Platform or any Spotify Content to train a machine learning or AI model".
- Policy III.13: "Do not analyze the Spotify Content or the Spotify Service for any purpose", including listenership metrics.

## Conclusions per feature

| Feature | Verdict | Conditions |
|---|---|---|
| D2: Connect control of the Spotify desktop app | Allowed for personal use | Premium; dev mode (≤5 users); show cover art and metadata with attribution and a link back while Spotify plays |
| D1: App Remote control on Android | Allowed for personal use | Same as D2 |
| Local FLAC playback in the same app | Allowed with care (III.5, III.7) | Never overlap or crossfade with Spotify. Keep the Spotify surface separate (its own provider, clearly labelled, attributed), and never mix Spotify items into local playlists as if they were library items |
| Spotify as resolver fallback in one queue (Phase 7) | **Risk under III.5** | Keep it user-visible and switchable. Each switch hands off sessions explicitly; nothing is spliced. Re-check the wording before building Phase 7 |
| Acquisition with identity typed in or from MusicBrainz | Acceptable | Acquisition must never read Spotify data (already frozen decision 4 and the Spotify section of `architecture.md`) |
| "Find lossless copies of my Spotify playlist" | **Dropped** | Reading playlist data to query Soulseek is "transfer[ring] data to another service" (III.9, IV.5), indexing playlist data (IV.4.1), and makes capture easier (IV.2.2(c)). It conflicts with the current text, so it is not deferred but dropped |
| Storing Spotify metadata in the library DB | Not allowed beyond temporary caching | The library DB stores MusicBrainz identities only. Spotify metadata is fetched live, cached briefly, and kept out of `recordings` and `releases` |
| ML / identity matching on Spotify data | Not allowed | The confidence matcher only uses local tags, MusicBrainz and audio fingerprints |

## Changes to the architecture
1. "Batch 'lossless for a whole playlist'" changes from *deferred* to **dropped** (see above).
2. The `provider/spotify` module may cache metadata only in memory or with a short TTL. It persists only the OAuth token and the user's own settings.
3. Every Spotify playback surface shows cover art, track metadata, Spotify attribution and a link back (Policy II.4, II.5).
4. Phase 6 starts by re-reading the policy pages, the February 2026 dev-mode migration guide and Terms IX / Appendix A.

## Phase 6 re-check (2026-12-04)

Read before building Phase 6, as change 4 above requires:
- Terms Section IX and Appendix A (<https://developer.spotify.com/terms>, still "Version 10, effective as of 15 May, 2025")
- the Policy (still "Effective as of 15 May, 2025")
- the "February 2026 Web API Dev Mode Changes - Migration Guide" (<https://developer.spotify.com/documentation/web-api/tutorials/february-2026-migration-guide>)
- the February 2026 and July 2026 Web API changelogs
- the redirect URI and PKCE pages

Quotes are verbatim.

### What changed
- **Dev-mode limits.** New apps since February 11, 2026; existing apps migrated March 9, 2026.
  - "All Development Mode apps require the app owner to have an active Spotify Premium subscription."
  - "Users per app | 5". The July 2026 changelog raised Client IDs per developer from 1 to 25 and counts quotas "per developer account rather than per Client ID".
- **Search.** "limit maximum | 50 | 10". Fidelis caps search at 10 results (`SpotifyWebApi.SEARCH_LIMIT_MAX`).
- **Removed for dev-mode apps.** Batch fetches (`GET /tracks`, `/albums`, …) and several fields (`popularity`, `available_markets`, `linked_from`; `external_ids` was removed and then "reverted", status unverified).
  - Playlist items are returned "only for playlists the user owns or collaborates on".
  - Fidelis uses none of these.
- **Still listed as available:** `GET /me/player`, `GET /me/player/devices`, `PUT /me/player`, `PUT /me/player/play`, `PUT /me/player/pause`, `PUT /me/player/seek`, `GET /search`, `GET /tracks/{id}`.
  - Their dev-mode behaviour was not tested here. The hardware/account run confirms it.
- **Redirect URIs.**
  - "`localhost` is not allowed as redirect URI."
  - Loopback must be "the explicit IPv4 or IPv6, like `http://127.0.0.1:PORT`", registered "with a loopback IP literal, but without any port number".
  - The desktop registers `http://127.0.0.1/callback` and listens on a free port.
  - Android uses `fidelis-player://spotify-auth`.

### Appendix A
- "You shall only process Spotify Personal Data as is strictly necessary for the provision of your SDA."
- Fidelis requests only the playback scopes (`user-read-playback-state user-modify-playback-state user-read-currently-playing`). It reads no profile, e-mail or library data, and stores only the OAuth token.
- Disconnect deletes the token. A5(c) requires deleting personal data "within five (5) days" when that duty applies.

### Unchanged conclusions, as implemented
- **Only control.** Connect over the Web API on desktop. App Remote on Android, or Connect when the SDK is not built in. No Spotify audio enters Fidelis.
- **III.7, decision 8.** `SessionArbiter` pauses Spotify and *confirms* it stopped before local audio starts, and pauses local audio before Spotify starts. If Spotify is started from its own app, local playback pauses.
- **II.4 / II.5.** The Spotify Now Playing surface is separate from the local one and shows:
  - cover art and metadata;
  - "Content supplied and made available by Spotify";
  - an "Open in Spotify" link.
  - **Open item:** the official Spotify logo is not bundled yet; the attribution is text. Add the logo from Spotify's design guidelines before sharing the app with the other allow-listed users.
- **IV.3.** Search results, track metadata and cover art live in in-memory caches with a 10-minute TTL (`TtlCache`). Nothing Spotify-derived is written to the library DB or to disk, except the token.
- **III.5.** Spotify is a separate surface (its own screen and Now Playing). Spotify items cannot be added to local playlists. The Phase 7 resolver risk stands: re-check before building it.
