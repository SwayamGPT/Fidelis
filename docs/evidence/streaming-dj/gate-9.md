# Gate 9: the optional model: acceptance report

**Scope** (spec "Delivery", steps 11–13; §14, §15, C12, C13). On `feature/dj`, built before gates 6–8 passed
(their open items are in their reports).

| | |
|---|---|
| Branch | `feature/dj` |
| Date | 2026-12-24 |
| Status | **Not passed yet.** Built and tested, including **real Qwen3 models through the whole path on CI**. Open: all device measurements. The Qwen2.5 3B licence has been read: it allows research or evaluation only, so that model is not offered (see below). |

## What was built
- **Model host** (`native/model-host`): a small C++ program over **llama.cpp b13706** (`830f776c…`, MIT),
  in its own process on both platforms, answering length-prefixed JSON on stdin/stdout. It loads one GGUF,
  applies the model's chat template, samples with a **GBNF grammar** (greedy or seeded), caps output at
  **256 tokens**, enforces a **timeout**, and never touches files, the network or anything else.
  - Android: shipped as `libfidelis_model_host.so` in the APK's native library folder (the only place apps may
    execute from; native libraries are now extracted at install) and started as a child process.
    **Deviation from the letter of C12:** the spec names an Android `:dj_model` service process with binder *or*
    a pipe; Fidelis uses the same separate-process-plus-pipe design on both platforms. A crash or
    out-of-memory there cannot reach playback, and unloading is ending the process, which is the guarantee
    C12 asks for. **Verified on the Android 14 emulator** (`ModelHostProcessTest`, x86_64 host build): the host
    runs as a separate process, loads the tiny model and answers through the grammar in 0.42 s; a SIGKILL of
    the host leaves the app process untouched, the client restarts the host once, and unloading ends it.
  - Windows: `fidelis-model-host.exe` bundled in the MSI.
- **`:dj-model`** (Kotlin):
  - the three C13 outputs, the **strict parser** (duplicate keys, nesting > 3, unknown fields,
    NaN/Infinity, out-of-range numbers, control characters, **bidi overrides and invisible characters** (added:
    they could disguise displayed text), length limits, NFC) and a **grammar per output**;
  - the **constraint solver** in C13's exact order (key and mode hard; numeric relaxation over 4 rounds in
    the fixed order BPM → energy → brightness; the messages; the ordinary session limited to H); vocals →
    "Can't filter by vocals yet";
  - the **catalogue** (Qwen3 0.6B/1.7B/4B; Qwen2.5 0.5B/1.5B fallback; Qwen2.5 3B opt-in, non-commercial):
    a model is offered **only when its immutable revision, file, size and SHA-256 are pinned**, and a
    non-commercial one only after its licence text was read by a person. None is pinned yet; none is invented;
  - **download** (C12): disk space before every start and resume, resumable temp file, length and SHA-256
    verified, GGUF header and architecture checked, atomic rename, a working model never replaced, orphans
    cleaned, remove = model + temp + partial + cache, runtime change → "needs update";
  - **admission**: the C12 memory formula with the KV cache from the file's own GGUF header, then a real load
    in the host; a failed load remembered per model and runtime;
  - the **host client**: timeouts, crash → "model unavailable", restart at most once a session;
  - **ideas**: offline "Suggested · not checked"; online only with its switch: ≤ 5 searches per request, one at
    a time, Soulseek ≥ 5 s apart and the Archive at 1 s, de-duplicated for a day; stages shown only as
    reached (not checked / searched, not found / found in search / available); Play only when a stream can
    open, Download only when a download can;
  - **intros**: written only from the recommender's facts (model text, or the DJ's own reasons without a model);
    spoken only between tracks, only on shared outputs, only with an offline voice (Android: voices that need
    no network, embedded synthesis requested; Windows: installed SAPI voices), synthesised during the previous
    track and **skipped if not ready**. On exclusive outputs the UI says "Spoken intros are off while Fidelis
    has exclusive use of your DAC".
    **Deviation from the letter of C12 (recorded in the specification):** Windows uses System.Speech (SAPI)
    rather than `Windows.Media.SpeechSynthesis`. Both use installed local voices only; SAPI has no network voices,
    so there is never a network fallback.
- **Both apps:** Settings → DJ model (download with size and licence, remove, Wi-Fi only on the phone, offline
  ideas, online ideas with its disclosure, spoken intros, remove model data); the DJ screen's request box,
  ideas and the next intro.
- **CI:** `DJ model` workflow builds the host on Linux, Windows and Android arm64 and runs the model tests with
  it (they fail, not skip, without the host); the App workflow bundles the host and its MIT notice in the APK
  and MSI; `Pin DJ models` resolves the pins from the model host and records licence-file hashes.
- **Licence audit** (`docs/licenses.md`): llama.cpp and nlohmann/json MIT (notice bundled); Qwen3 and Qwen2.5
  0.5B/1.5B Apache-2.0 (downloaded, never bundled); Qwen2.5 3B: research or evaluation only (licence read),
  so not offered.

## Results (Linux, real host, tiny random-weights model)
| Test | Measured | Threshold | Result |
|---|---|---|---|
| Host: load, chat template, grammar-constrained answers (20 requests) | every answer parses or is cleanly rejected; suggestions: 8 of 10 parsed from **random weights** | schema-valid or rejected | pass |
| Host: 10 000 tokens asked | ≤ 256 produced | 256 | pass |
| Host: spent time budget | "timeout" | — | pass |
| Host killed: next call restarts it once; killed again: "model unavailable" | as listed | once a session | pass |
| Facade: a vocals request; the answer becomes a pool or an ordinary session; over the memory budget → no model | as listed | — | pass |
| C13 parser: every rejection case; NFC; hostile text (injection, markup, URLs, shell) stays inert data; extra fields (an "action", a URL) rejected; huge and truncated output rejected | as listed | — | pass |
| Constraints: key/mode hard with the message; rounds BPM → energy; key never relaxed; "Only N match"; "Nothing matches" with H offered after 4 rounds; deterministic; unknown features never match | as listed | — | pass |
| Download: interrupted → resumed with Range and verified; wrong hash, oversize, non-GGUF and wrong architecture rejected with nothing installed; disk space refused before resume; a working model kept through a failed download; runtime change → needs update; orphans and removal leave nothing | as listed | — | pass |
| Catalogue: nothing offered until pinned; Qwen2.5 3B non-commercial; memory formula exact | as listed | — | pass |
| Ideas: 50 hallucinated ideas → **5 searches**, ≥ 5 s apart; 45 "not checked", 4 "searched, not found", 1 available; repeat uses the cache; switch off → 0 searches | as listed | ≤ 5 | pass |
| Intros: refused on bit-perfect, direct USB and exclusive outputs with the reason; no offline voice → text with the reason; not ready → skipped, never waited for | as listed | — | pass |
| Full suites: dj-model 24, dj 18, analysis 19, library 56, torrent 53, stream 65, acquisition 60, soulseek 13, core-playback 38, desktop 37; Android compile + lint; desktop compile | 0 failures | 0 | pass |

## Pins (resolved by the Pin DJ models workflow, 2026-12-25)
Every catalogue entry now has its immutable revision, file, size and SHA-256, computed by CI from the official
Qwen repositories (none typed in). Qwen3 0.6B and 1.7B use the **official Q8_0** files (0.64 / 1.83 GB): those
repositories publish no Q4_K_M; Fidelis takes no third-party quantisation. Qwen3 4B and the Qwen2.5 entries are
Q4_K_M. Qwen2.5 3B: pinned, its licence file's SHA-256 recorded, **not offered** until a person reads it.

## Qwen2.5 3B licence, read (2026-12-25)
Fetched from the pinned revision by the *Read a model licence* workflow; its SHA-256 matches the recorded
`ef52482b…`. It is the **Qwen RESEARCH LICENSE AGREEMENT** (19 September 2024). What matters for Fidelis:
- **Use is limited to "Non-Commercial", defined as "for research or evaluation purposes only"** (1.i, 2.a). This
  is narrower than "not for money": a free player using it for everyday listening is not research or evaluation.
  Every user who downloads it accepts the agreement themselves (preamble), so the limit applies to them.
- Redistribution needs a copy of the agreement, change notices, and the notice "Qwen is licensed under the Qwen
  RESEARCH LICENSE AGREEMENT, Copyright (c) Alibaba Cloud. All Rights Reserved." (3). Fidelis does not
  redistribute the file (each device downloads it from Qwen's repository), but would show both if offered.
- Chinese law and the courts of Hangzhou govern it (8); the user indemnifies Alibaba Cloud (6.d).

**Result: not offered** (`licenceChecked` stays false). Offering it as an opt-in labelled "for evaluation only"
is possible, but it is the project owner's call; the specification's premise (allowed because Fidelis is
non-commercial) does not hold on the actual text. Qwen3 4B (Apache-2.0) remains the large tier.

## Real models on CI (GitHub's Linux runner, 2 threads; not a device measurement)
| | Qwen3 0.6B (Small) | Qwen3 1.7B (Medium) |
|---|---|---|
| Download + SHA-256 + GGUF check | 3.9 s (0.64 GB) | 12.3 s (1.83 GB) |
| GGUF read by Fidelis | qwen3, 28 layers, KV width 1024 | qwen3, 28 layers, KV width 1024 |
| Load in the host | 0.5 s | 0.6 s |
| Time to first token (grammar on) | 165 ms | 426 ms |
| One request, end to end | 4.3–4.8 s | 5.1–8.3 s |
| Five plain requests → constraints | 3 of 5 (the other two became ordinary sessions: one empty answer, one contradicting the request, now dropped) | **5 of 5**, all sensible ("upbeat around 128 bpm" → 122–134 BPM; "calm music for reading" → energy ≤ 35; "bright and happy" → brightness 1.0) |
| Intro | short, factual | factual, from the reasons given |
| Ideas | none produced | real artists and songs (shown "not checked" until searched) |

What the real models taught (fixed, each with tests):
- the 0.6B model added **"C major"** to requests naming no key: key and mode are hard filters, so it ended
  sessions. They are now kept only when the request's own words name them;
- it **filled every numeric field** the same way (e.g. "calm" → energy 50–100). A field is now kept only when
  the request concerns it and does not contradict its direction; explicit numbers ("128 bpm") always stay;
- the constraints grammar **allowed a field to repeat**, and a model looped on it (the parser rejected it). The
  grammar is now generated so each field appears at most once, in order; a raw generation now ends after
  9 tokens in 0.84 s (1.7B) instead of running to the cap.
- **Recommendation from these numbers:** the Medium tier (1.7B) is the one that understands requests well; the
  Small tier is usable but weak. The catalogue already makes Medium the default from 6 GB of RAM and on Windows.

## Not done yet (gate 9 does not pass without these)
| Item | How |
|---|---|
| Decide on Qwen2.5 3B: its licence (read, above) allows research or evaluation only; not offered unless the project owner chooses an evaluation-only opt-in | the project owner |
| A Qwen3 model through the whole path on the phone and the PC (CI has run it on Linux) | the user's devices |
| R3 measurements (p50/p95): download incl. an interrupted one, time to first token, latency, memory, battery and temperature over an hour | the user's devices |
| Windows and Android host builds and the Windows model tests | done: the DJ model workflow (CI) |
