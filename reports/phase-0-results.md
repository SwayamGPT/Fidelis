# Phase 0: Results

The results are filled in from returned `report.json` files and capture folders. Every row needs evidence.

| ID | Test | Status | Level | Evidence (file / key lines) | Notes |
|---|---|---|---|---|---|
| A1 | USB detection + mixer formats | pending | n/a | | |
| A2 | Direct 16/44.1 | pending | | | |
| A3 | Direct 24/96 | pending | | | |
| A4 | Direct 24/192 | pending | | | |
| A5 | Media3 WAV (16/44.1, 24/96, 24/192) | pending | | | |
| A6 | Media3 FLAC (user file) | pending | | | |
| B1 | WASAPI exclusive + rate switching | awaiting hardware | | CI: PASS on null device | `fidelis-spike` in `windows/README.md` |
| B2 | JNA buffer 1-hour soak | awaiting hardware | | CI: PASS on null device | `fidelis-spike` in `windows/README.md` |
| B3 | Session isolation | awaiting hardware | | | manual Task Scheduler procedure, `windows/README.md` |
| B4 | Device loss | awaiting hardware | | CI: PASS on null device | `fidelis-spike` in `windows/README.md` |
| B5 | Producer starvation | awaiting hardware | | CI: PASS on null device | `fidelis-spike` in `windows/README.md` |
| C1 | slskd search/download/cancel/resume | awaiting real slskd | | CI: PASS against fake slskd | `fidelis-slskd-spike c1`, see `acquisition/README.md` |
| D1 | Spotify App Remote | awaiting device + client id | | CI: APK builds | `spotify/README.md` |
| D2 | Spotify Connect | awaiting account + client id | | CI: PASS against fake Spotify | `spotify/README.md` |
| D3 | Spotify policy and account review | done | n/a | `docs/spotify-policy-review.md` (pages read 2026-12-04) | Dev mode only (≤5 users, Premium). Policy III.5 is a risk for the Phase 7 resolver. Playlist-to-Soulseek feature dropped |

## Decisions
_Recorded here after each group of tests, following the decision rules in `phase-0-test-plan.md`._

- **D3 (2026-12-04):**
  - Spotify stays a personal, development-mode integration.
  - The "lossless copies of my Spotify playlist" feature is dropped (Policy III.9, Terms IV.4.1 / IV.5 / IV.2.2(c)).
  - Spotify metadata is never persisted in the library DB.
  - The Phase 7 local→Spotify fallback is re-reviewed against Policy III.5 before it is built.
