# Fidelis acquisition: Phase 0 slskd spike

Fidelis never talks to the Soulseek network itself. [slskd](https://github.com/slskd/slskd)
does that, and Fidelis drives it through slskd's REST API on **localhost only**. This spike
(`slskd-spike/`) proves the API covers what Phase 4 needs: **search, download, cancel,
resume**, then a `flac -t` integrity check and an atomic import into the library.

Only acquire music you have the right to.

## What it does (test C1)

```
Searching -> CandidatesFound -> Downloading -> (cancel at 20%) -> (re-enqueue: resume)
          -> Verifying (flac -t, STREAMINFO, SHA-256) -> MetadataMatching -> Importing -> Available
side exits: NotFound, Rejected (failed flac -t: never imported), Failed
```

- **Ranking** is the two-stage matcher from `docs/architecture.md`.
  - Hard checks: FLAC only, not locked, artist in path, title in file name, duration within 30 s.
  - Then a weighted score: identity 65, release 15, integrity 10, format 5, availability 5.
  - Live, remix or demo versions and duration differences over 3 s are flagged for manual review, never auto-picked.
- **Import journal** (`fidelis-import-journal.jsonl`): `Downloaded -> Verified -> Metadata -> Promoted -> Complete`. Each line is fsynced before the step runs.
- **Import IDs** are stable: the same request and the same source give the same ID, so a retry never imports twice.
- **Promotion** goes temp file + fsync + atomic rename to `<library>/<Artist>/<Artist> - <Title>.flac`. A crash never leaves a partial file in the library, and startup reconciliation removes orphaned temp files.

## Run it against your slskd (Windows)

1. Install slskd from its GitHub releases (`slskd-<ver>-win-x64.zip`) and the reference
   `flac.exe` from Xiph (<https://xiph.org/flac/download.html>).
2. Configure `slskd.yml` (next to `slskd.exe`, or `%LOCALAPPDATA%\slskd\slskd.yml`):
   ```yaml
   web:
     port: 5030
     authentication:
       api_keys:
         fidelis:
           key: <a long random string, 32+ chars>
           role: readwrite
           cidr: 127.0.0.1/32         # the key only works from this PC
   soulseek:
     username: <your soulseek user>
     password: <your soulseek password>
   directories:
     downloads: D:\slskd\downloads
     incomplete: D:\slskd\incomplete
   shares:
     directories: [ D:\Music ]      # share back: Soulseek etiquette
   ```
   Check the slskd configuration docs for your version's exact key names, and keep the web UI
   off the network: bind it to localhost if your version supports that, or block inbound TCP 5030
   in Windows Firewall. Only the Soulseek listen port should be reachable from outside.
3. Start slskd. Open <http://127.0.0.1:5030> once to confirm it shows "Logged in".
4. Get `fidelis-slskd-spike` from the `fidelis-slskd-spike` artifact of any
   *Acquisition (slskd)* CI run (Java 17+ required), then in PowerShell:
   ```powershell
   $env:SLSKD_API_KEY = "<the key from slskd.yml>"
   bin\fidelis-slskd-spike.bat status
   bin\fidelis-slskd-spike.bat search --artist "Daft Punk" --title "Get Lucky" --duration 369
   bin\fidelis-slskd-spike.bat c1 --artist "Daft Punk" --title "Get Lucky" --duration 369 `
       --downloads D:\slskd\downloads --library D:\FidelisTest\Library --flac "C:\Program Files\flac\flac.exe"
   ```
   Use a track you own. Bigger (24-bit) files make the cancel step easier to hit; with small
   files the transfer may finish before it can be cancelled, which reports `cancel: INCONCLUSIVE`.
5. Send back `c1-report.json` (it contains no key or password).

## Verdicts

| Check | PASS means |
|---|---|
| slskd reachable | REST API answered with the API key; Soulseek login active (not logged in = INCONCLUSIVE) |
| search | Search completed; responses ranked |
| download started | Transfer reached the configured fraction |
| cancel | slskd reports `Completed, Cancelled` |
| resume | Re-enqueued transfer completed; evidence says whether it resumed from an offset or restarted |
| flac -t | Full decode with CRC + MD5 check passes |
| import | Library copy is byte-identical (SHA-256) |

CI runs C1 end to end against an in-process fake slskd (`src/test/.../FakeSlskd.kt`) that
mimics the v0 API, including resume offsets and a corrupt file that must be rejected.
