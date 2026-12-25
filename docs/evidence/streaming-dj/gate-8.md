# Gate 8: the deterministic DJ: acceptance report

**Scope** (spec "Delivery", steps 9–10; §9, §12, §13, C11, C14). On `feature/dj`, built before gates 6 and 7
passed (their open items are listed in their reports). Works with no model.

| | |
|---|---|
| Branch | `feature/dj` |
| Date | 2026-12-24 |
| Status | **Not passed yet.** Code and tests pass on Linux; both apps compile and lint. Open: sessions on the phone and the PC (real libraries, real history), and the replay harness on the user's own history; gate 7's calibration (energy is provisional). |

## What was built
- **`:dj`** (pure Kotlin over the library):
  - listening signals: `PlaybackListens` turns player events into listens (`ended`, `chosen_by`, context,
    seeks, replay, local hour); recorded only while listening history is on;
  - taste (C11): recent and long-term layers with their half-lives and the mixing rule, USER choice +0.5,
    favourites +2.0 / +0.5, artist/album/genre ÷ √n, sigmoid, feature centroid;
  - the recommender: stage 1 shortlist (taste, novelty, time of day; no analysis needed), stage 2 scoring
    `Σwᵢsᵢ/Σwᵢ − P` over known components only, tempo (half/double), Camelot, window energy, variety, fatigue,
    same-artist and album penalties with session exceptions, favourite and album caps, consecutive segments
    of different themes, refill of a missing track, SHA-256 tie-breaks, controls that only move weights,
    reasons never claimed from unknown features, cold start spread across the library;
  - retention with roll-ups, forget (events, roll-ups, taste, sessions; analysis kept), clear sessions,
    compaction (WAL checkpoint + VACUUM);
  - `ReplayHarness`: hit@10 and MRR on past user choices.
- **Android and Windows:** the DJ screen/page (session kinds, three controls, segment cards with reasons,
  Skip segment, past sessions with played/skipped counts), the queue extends itself two segments ahead;
  Settings → DJ (off by default; analysis status, analyse now / only while charging on the phone, clear
  sessions, clear analysis) and Settings → Privacy (history switch, retention 6 months–forever, forget). The
  history the apps used to write at track start (no outcome) is replaced by listens with their signals.
- **Analysis scheduling:** only while the DJ is on; on the phone only while charging unless "Analyse now";
  both only when the resource manager says playback is stable; the session's candidates go first.

## Results (Linux)
| Test | Measured | Threshold | Result |
|---|---|---|---|
| Interruptions are not feedback; skips demote; favourites promote | 0.5 / < 0.5 / > 0.6 | — | pass |
| A binge (40 plays this week) does not erase long-term taste; fatigue at its cap | long-term 0.75+; penalty ≥ 0.5 | — | pass |
| **Cold start, 10 000 tracks** (dominant artist, compilations, duplicate album titles, missing genres and years): 4 segments | **911 ms**; 20 distinct tracks, ≥ 14 artists, dominant artist ≤ 5, never the same artist twice in a row, no feature reasons | < 20 s | pass (76 s before the per-candidate O(n²) scan and repeated hashing were removed) |
| 10-track and single-artist libraries | whole library, then empty; artist session works | — | pass |
| All features unknown | no tempo/key/energy reasons; unknown transition left out (not 0) | — | pass |
| C11 transition values (tempo, half/double, 8 %, Camelot table, energy) | exact | exact | pass |
| Mostly fatigued library | the 2 rested tracks first | — | pass |
| Artist repeats penalised in mixes; allowed in artist and album sessions | as listed | — | pass |
| Consecutive segments differ; a missing track is refilled | as listed | — | pass |
| Ties repeatable within a session, different between sessions | as listed | — | pass |
| Controls: energetic/relaxed, exploratory/familiar | ≥ 4 of 5 / more new tracks | — | pass |
| Reasons true (a favourite is never "new to you", found and fixed) | — | — | pass |
| **Forget history on a WAL database file**: marker strings in history, sessions, taste, roll-ups | **no trace in the database, -wal or -shm files** after forget + compact; analysis kept | none | pass |
| History off: nothing recorded; the DJ runs from metadata | as listed | — | pass |
| Listen classification (natural, sought away, skipped, interrupted; chosen by; replay; played time excludes sought-over parts) | as listed | — | pass |
| Player events → listens (user pick, queue, skip at 20 s, unplugged, DJ queue, stop) | as listed | — | pass |
| Retention: 11 old events rolled up then deleted; taste unchanged within 0.02 | as listed | — | pass |
| Replay harness on a synthetic history (jazz evenings, rock mornings, 100 tracks) | **hit@10 0.33, MRR 0.131** (chance 0.10) | > 0.3 | pass |
| Full suites: dj 18, analysis 19, library 56, desktop 37, core-playback 38, stream 65; Android compile + lint | 0 failures | 0 | pass |

## Screenshot (2026-12-25)
`screenshots/dj-segment-ideas.png` (Paparazzi, rendered from the app's own views and reason texts; not from a
phone): a segment card with the reasons for each pick, and new-song ideas at each stage they can reach. Energy
reasons now use the frozen calibration v1 (gate 7).

## Not done yet
| Item | How |
|---|---|
| Sessions on the phone and the PC with a real library and history; screenshots from the devices | the user's devices |
| Replay harness on the user's own history (weights may only change with that evidence, ±50 %) | after some weeks of history |
