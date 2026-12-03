# Releasing Fidelis

CI lives in `.github/workflows/android.yml`.

| Trigger | What happens |
|---|---|
| Push to any branch, PR, manual run | Unit tests, lint, debug APK. The APK and reports are uploaded as workflow artifacts (kept 14 days). |
| Push of a tag `vX.Y.Z[-suffix]` | All of the above, then a **signed** release APK is published as a GitHub Release with its `.sha256`. `0.x` and suffixed versions are marked pre-release. |

## One-time setup: signing secrets
Add these in the repo under **Settings → Secrets and variables → Actions → New repository secret**. The values are in `fidelis-signing-secrets.txt`.

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | The long single base64 line |
| `ANDROID_KEYSTORE_PASSWORD` | Store password |
| `ANDROID_KEY_ALIAS` | `fidelis` |
| `ANDROID_KEY_PASSWORD` | Key password (same as the store password; it's a PKCS12 keystore) |

If any secret is missing, the release job fails on purpose. It never publishes an unsigned APK.

**Back up `fidelis-release.jks` and the secrets file** (a password manager is ideal). If you lose the key, future builds can't update an installed copy; you'd have to uninstall and lose app data.

Public certificate fingerprint (SHA-256), for checking downloads:
```
8A:87:B3:92:67:0A:CF:1E:4A:58:31:1B:70:A0:CE:66:14:A3:1D:32:17:53:71:A5:6E:83:AE:E8:A6:BE:27:B4
```

## Cutting a release
```bash
git tag v0.1.0
git push origin v0.1.0
```
- `versionName` = the tag without `v`.
- `versionCode` = the workflow run number, so it always increases.

## Installing and verifying
```bash
sha256sum -c fidelis-diagnostics-0.1.0.apk.sha256
apksigner verify --print-certs fidelis-diagnostics-0.1.0.apk   # the SHA-256 must match the fingerprint above
adb install -r fidelis-diagnostics-0.1.0.apk
```
You can also open the APK on the phone after allowing installs from your browser or file manager.

Debug APKs from workflow artifacts are signed with a throwaway CI debug key. Uninstall the release build before installing one, and the other way round.
