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
| D1 | Spotify App Remote | not built | | | |
| D2 | Spotify Connect | not built | | | |
| D3 | Spotify policy and account review | not started | | | |

## Decisions
_Recorded here after each group of tests, following the decision rules in `phase-0-test-plan.md`._
