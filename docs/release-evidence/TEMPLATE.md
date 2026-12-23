# Release evidence: <version>

Copy this file to `<version>.md` before the feature branch merges. Every row needs its evidence
(report excerpt, log line or screenshot reference); nothing is marked passed without it.

| Field | Value |
|---|---|
| App version and commit | |
| Phone (model, Android version and build) | |
| PC (Windows version and build) | |
| DAC (name, VID:PID) | |

## Playback

| Test | Output path | Report verification level | Result | Date | Evidence |
|---|---|---|---|---|---|
| WAV 24/96 plays bit-perfect | Direct USB | 4b expected (4c stays "not proven") | | | |
| AIFF 16/44.1 plays bit-perfect | Direct USB | 4b | | | |
| WAV/AIFF gapless album | Direct USB | 4b | | | |
| WAV 24/96 | WASAPI exclusive | 4a | | | |

## Acquisition

| Test | Result | Date | Evidence |
|---|---|---|---|
| Soulseek WAV download: verified wording "Complete decode and structural checks passed; no embedded checksum available" | | | |
| `libfidelis_torrent.so` loads on the phone (Settings → BitTorrent can be turned on) | | | |
| Magnet download, seeding on: payload unchanged after the library copy was tagged | | | |
| Magnet download, seeding off | | | |
| Process killed mid-transfer: resumes, no duplicate | | | |
| Reboot mid-transfer: offered again when Fidelis opens | | | |
| Force stop mid-transfer | | | |
| Task Manager stop: "Stopped by you", resumes only on Resume | | | |
| Notification permission denied: transfer still runs | | | |
| Windows: torrent download and seeding in the background | | | |
