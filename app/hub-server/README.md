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
   Enter the code on the phone and check that the certificate fingerprint shown there matches. Codes last 5 minutes and work once.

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
