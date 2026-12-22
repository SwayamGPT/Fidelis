# Releasing Fidelis

CI lives in `.github/workflows/android.yml` (diagnostics APK) and `.github/workflows/app.yml` (player APK, Windows player MSI, hub bundle). `.github/workflows/release.yml` is the Release button that tags and starts them.

| Trigger | What happens |
|---|---|
| Push to any branch, PR, manual run | Unit tests, lint, debug APK. The APKs, the Windows MSI and the hub bundle are uploaded as workflow artifacts (kept 14 days), named after `<latest release>-dev.<run>`: e.g. `fidelis-0.0.4-dev.57-debug.apk`, `fidelis-diagnostics-0.0.4-dev.57-debug.apk`, `fidelis-player-windows-0.0.4-dev.57.msi`. |
| Push of a tag `vX.Y.Z[-suffix]` | All of the above, then a **signed** release APK is published as a GitHub Release with its `.sha256`. `0.x` and suffixed versions are marked pre-release. |
| Push of a tag, signing secrets **not** set | The same release, but the APKs are **test builds** signed with CI's throwaway debug key, named `*-debug.apk`, and the release is always a pre-release. The Windows player MSI and hub bundle need no secrets and are attached either way. |

## One-time setup: signing secrets
Add these in the repo under **Settings → Secrets and variables → Actions → New repository secret**. The keystore was made with `keytool -genkeypair -storetype PKCS12 -keystore fidelis-release.jks -alias fidelis -keyalg RSA -keysize 4096 -validity 10000`; keep it and its password backed up outside the repo.

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | The long single base64 line |
| `ANDROID_KEYSTORE_PASSWORD` | Store password |
| `ANDROID_KEY_ALIAS` | `fidelis` |
| `ANDROID_KEY_PASSWORD` | Key password (same as the store password; it's a PKCS12 keystore) |

If any secret is missing, the release jobs log a warning and publish debug-signed test APKs instead (`fidelis-X.Y.Z-debug.apk`, `fidelis-diagnostics-X.Y.Z-debug.apk`). Nothing is ever named or described as signed unless it was signed with the release key.

- The player's test build has its own app id, `com.fidelis.player.debug`, so it installs alongside a later signed build. Nothing has to be uninstalled and no data is lost.
- The diagnostics test build shares the app id `com.fidelis.diag` with the signed one, so uninstall it before installing a signed diagnostics build.

Once the secrets are added, the next tag publishes signed APKs as described below.

**Back up `fidelis-release.jks` and the secrets file** (a password manager is ideal). If you lose the key, future builds can't update an installed copy; you'd have to uninstall and lose app data.

Public certificate fingerprint (SHA-256), for checking downloads:
```
88:78:F0:83:5C:1C:A2:A9:10:C6:0C:20:A3:20:C5:20:AB:2E:3C:6E:8F:CA:DB:DA:22:67:7C:74:F1:4B:60:A0
```

## Cutting a release
**The Release button (recommended):** on GitHub, open **Actions → Release → Run workflow**, keep the branch on `main`, enter the version (e.g. `0.1.0`) and click **Run workflow**. It:
1. checks that the four secrets exist and actually open the release key, and that the key's fingerprint matches the one above. If not, it stops before tagging and names the secret to fix;
2. tags `main` as `v0.1.0`;
3. starts the **App** and **Android** workflows on that tag. Their release jobs sign, verify and attach the APKs, the Windows player MSI and the hub bundle (15–25 min).

Pushing to `main` never signs anything; only a tag does.

**Or from a terminal:**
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

## In-app updates

Both apps update themselves from the GitHub Releases of this repository (Settings → Updates),
so every release must keep the file names and checksums they look for:

- Android: `fidelis-<version>.apk` (signed) or `fidelis-<version>-debug.apk`, each with its
  `.sha256`. Android installs an update only if it is signed with the same key as the installed
  app, so keep the release key (see above).
- Windows: `fidelis-player-windows-<version>.msi` with `fidelis-player-windows-<version>.msi.sha256`.
  The MSI upgrade code must not change; MSI versions are numeric, so a `-suffix` build and the
  plain release of the same number count as the same version to Windows Installer.

The apps download over HTTPS, check the SHA-256 (GitHub's digest or the `.sha256` file) and
refuse a file without a matching checksum. The repository must stay public for unauthenticated
update checks to work.
