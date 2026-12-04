# Fidelis hub (Windows service)

The hub owns the library on the PC: it indexes the music folder, holds the only writable copy of the
library database, serves paired phones over HTTPS, and runs acquisition (Phase 4). It runs as a
Windows service in Session 0, so it works with nobody logged in, and it never opens audio devices.
The desktop player talks to it over an ACL-restricted named pipe.

## Install (Windows)

1. Download `fidelis-hub-windows-<version>.zip` from the release (or the CI artifact) and extract it.
   It includes its own Java runtime.
2. In an elevated PowerShell:
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\fidelis-hub\windows\install-service.ps1 -MusicDir "D:\Music"
   ```
   This installs the service as `NT SERVICE\FidelisHub` (a virtual account) with these settings:
   - delayed automatic start, and restart on failure
   - an ACL'd data folder at `C:\ProgramData\Fidelis\hub`
   - a firewall rule for TCP 8443 on Private networks only
3. Pair a phone:
   ```powershell
   & "C:\Program Files\Fidelis Hub\bin\fidelis-hub.bat" pair
   ```
   It prints a `fidelis-pair:?code=…&fp=…&a=…` link. Paste it into the phone (Fidelis, then Hub). The link carries the certificate fingerprint, so the phone pins that certificate from its first connection and refuses any other. Codes last 5 minutes and work once.

To uninstall, run `windows\uninstall-service.ps1`. It keeps the data folder unless you pass `-RemoveData`, and it never touches your music.

## API (v1)
| Endpoint | Scope |
|---|---|
| `GET /health` | none |
| `POST /pair` `{code, deviceName}` | none (rate-limited: 5 failures / 10 min per address) |
| `GET /library`, `/tracks/{id}`, `/albums/{id}` | `library:read` |
| `GET /audio/{fileId}` (Range, ETag, If-Range) | `audio:stream` |
| `GET /sync/changes?cursor=N` (410 when expired), `/sync/snapshot` | `sync:read` |
| `GET /downloads[/{id}]`, `GET /downloads/events` (SSE), `GET /events` (SSE) | `downloads:read` |
| `POST /downloads`, `POST /downloads/{id}/select` | `downloads:create` |
| `DELETE /downloads/{id}` | `downloads:cancel` |
| `GET /devices`, `DELETE /devices/{id}`, `POST /library/rescan` | `device:manage` |

**Security:**
- Transport and pairing:
  - TLS uses a self-signed certificate created on first start. Devices pin its SHA-256 fingerprint at pairing.
  - Tokens are 256-bit random values. Only their SHA-256 is stored. They are scoped and revocable.
- Access to files:
  - Audio is served only for files whose canonical path is inside the music folder.
  - Symlinks that escape the folder are ignored.
- Limits and logging:
  - Request bodies are capped at 64 KB.
  - Downloads have a per-device daily quota.
  - Logs are one JSON object per line and never contain tokens or codes.

**Operations:**
- SQLite runs with WAL and foreign keys, and `integrity_check` runs at start (problems show in `/health`).
- Backups:
  - A daily `VACUUM INTO` backup goes to `backups/`.
  - Each backup must pass `integrity_check` (the restore test), and the newest 7 are kept.
- Disk space:
  - `/health` reports the space left on the music volume.
  - Below 2 GB it reports `degraded`.
- Scans:
  - Rescans are incremental, every 15 minutes or on demand.
  - Background verification decodes each file in full once: frame CRCs, MD5, padded-bit check and SHA-256.

## Control pipe (desktop app ↔ service)
The pipe is `\\.\pipe\fidelis-hub`. Its DACL allows SYSTEM, Administrators and the installing user. It rejects remote clients. The protocol is one JSON request per line and one JSON response per line.

Methods:
- `GetHubStatus`, `GetLibrarySnapshot`, `GetDownloadQueue`, `GetPlaybackDeviceStatus`
- `RegisterDesktopSession`, `UpdatePlaybackDeviceStatus`
- `CreatePairingCode`, `ListDevices`, `RevokeDevice`
- `Rescan`, `Backup`

On Linux and macOS, for development, the same protocol runs over the owner-only Unix socket `<data>/control.sock`.

## Develop
```bash
cd app
./gradlew :hub-server:test :hub-server:installDist
printf 'music.dir=/path/to/music\nport=8443\n' > ~/.fidelis/hub/hub.properties
hub-server/build/install/fidelis-hub/bin/fidelis-hub run
```

## Acquisition (slskd)
The hub drives a local [slskd](https://github.com/slskd/slskd) through its REST API. slskd must listen on localhost only. Add these lines to `hub.properties`:
```properties
slskd.url=http://127.0.0.1:5030
slskd.api.key=<slskd API key>          # hub.properties is readable by the service and Administrators only
slskd.downloads.dir=D:/slskd/downloads  # slskd's directories.downloads
```
Each request runs this state machine:

`Searching → CandidatesFound → AwaitingSelection / Downloading → Verifying → MetadataMatching → Importing → Available`

The side exits are `NotFound`, `Rejected` and `Failed`. A request is retried after 1 h, then 6 h, then 24 h before it ends.
- **Identity:** comes from MusicBrainz, by MBID or by a confident search for a studio recording of agreeing length. It is never taken from Spotify data.
- **Candidate choice:**
  - Candidates are ranked in two stages: hard checks, then a weighted score (identity 65, release 15, integrity 10, format 5, availability 5).
  - The best candidate starts on its own only when it is clearly good.
  - Live, acoustic and remix suspects, and durations that disagree, go to `AwaitingSelection` for you to pick.
- **Verification:** every frame CRC and the STREAMINFO MD5 must pass, and the duration must be within ±3 s. Otherwise the next candidate is tried.
- **Import:** verify-then-promote.
  - The file is copied into a staging folder inside the library and tagged there with MusicBrainz ids and `FIDELIS_IMPORT_ID`. The tag rewrite is itself verified and atomic.
  - It is then renamed atomically to `<Album artist>/<Album (Year)>/<NN> <Title>.flac`.
  - Finally it is committed to the database with `source_authenticity = CLAIMED_LOSSLESS`.
  - Each step is recorded in `import_journal`. On restart, orphaned staging files are removed and half-finished imports resume from the last recorded step.
- **Duplicates:** identical audio that already exists is not imported twice.

Only acquire music you have the right to.
