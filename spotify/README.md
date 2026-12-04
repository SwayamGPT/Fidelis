# Fidelis + Spotify: Phase 0 spikes (D1, D2)

Fidelis never decodes Spotify audio. It **remote-controls** the official Spotify app: App Remote
on Android (D1) and Connect via the Web API on Windows (D2). Both need **Spotify Premium**. Read
[`docs/spotify-policy-review.md`](../docs/spotify-policy-review.md) (D3) first: it sets what
Fidelis may do with Spotify at all.

## 1. Create your Spotify developer app (once)

1. Go to <https://developer.spotify.com/dashboard> and choose Create app.
2. Redirect URIs, add both:
   - `http://127.0.0.1:8888/callback` (D2; Spotify requires the loopback IP, not `localhost`)
   - `fidelis-spike://callback` (D1)
3. APIs used: tick **Web API** and **Android**.
4. Android package: `com.fidelis.spotifyremote`, SHA-1 fingerprint:
   `83:BB:FF:6D:7E:70:72:00:54:08:EB:AD:91:31:4F:DF:C1:77:C2:59`
   (the spike's fixed debug key, `android/spotify-remote/spike-debug.keystore`; not a secret).
5. In development mode, only allow-listed accounts (up to 5) can use the app. Add yours under
   User Management.
6. Copy the **Client ID**. It is not a secret: in GitHub, add it as the repository *variable*
   `SPOTIFY_CLIENT_ID` (Settings → Secrets and variables → Actions → Variables), so CI builds
   a D1 APK that can connect.

## D2: Connect (Windows)

Get `fidelis-connect-spike` from the artifact of any *Spotify Connect (D2)* CI run (Java 17+).
Open the Spotify desktop app, signed in with the same account, then run:

```powershell
$env:FIDELIS_SPOTIFY_CLIENT_ID = "<client id>"
bin\fidelis-connect-spike.bat login          # browser opens; approve
bin\fidelis-connect-spike.bat devices
bin\fidelis-connect-spike.bat d2 --track spotify:track:4uLU6hMCjMI75M1A2tKUQC
```

D2 transfers playback to the desktop app, then plays, checks progress, pauses, resumes and
seeks. It ends with the **handoff** check: Fidelis pauses Spotify and must see it stopped
before local playback may start. Send back `d2-report.json`. The token is kept in
`%USERPROFILE%\.fidelis\spotify-token.json` and never printed.

## D1: App Remote (Android)

1. Set the `SPOTIFY_CLIENT_ID` variable (step 6 above) and push, or re-run the Android workflow.
2. Install `fidelis-spotify-remote-debug-*.apk` from that run's artifacts.
3. Have Spotify installed and logged in. Open "Fidelis Spotify Remote (D1)" and tap **Run D1**.
   Approve the Spotify permission screen the first time.
4. D1 checks:
   - connect
   - play and observe player state
   - progress
   - pause and resume
   - **kill**: Fidelis ends Spotify's background process and must notice the disconnect
   - **reconnect**: Spotify relaunches, and playback is controlled again
5. `adb pull` the report path shown on screen (`d1-report.json`).

If the kill step says INCONCLUSIVE, Spotify kept a foreground service alive. Force-stop it in
Settings → Apps → Spotify while D1 waits, or run again with Spotify paused for a while first.

To build it yourself: `android/spotify-remote/fetch-sdk.sh` (or `.ps1`), then
`./gradlew :spotify-remote:assembleDebug -PspotifyClientId=<id>` in `android/`.
