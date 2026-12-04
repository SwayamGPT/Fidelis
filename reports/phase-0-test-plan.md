# Phase 0: Test plan

Phase 0 proves or disproves the riskiest technical assumptions before any product code is written.
Every test ends as **PASS**, **FAIL**, **INCONCLUSIVE** or **NOT_SUPPORTED**, with evidence.
There are no green checkmarks without evidence.

Execution order:
1. Android audio (this document, §A)
2. Windows WASAPI + JNA (§B)
3. slskd (§C)
4. Spotify (§D)
5. The consolidated report in `phase-0-results.md`

---

## A. Android bit-perfect path (`android/audio-diagnostics`)

### Verification levels
| Level | Meaning | Evidence |
|---|---|---|
| `REQUESTED_ONLY` | `setPreferredMixerAttributes` accepted and read back | API return values. **Never a pass.** |
| `FRAMEWORK_CONFIRMED` | audio_flinger shows an active `BIT_PERFECT` output thread at the source rate with a non-float HAL format that is wide enough for the source | `dumpsys media.audio_flinger` |
| `DEVICE_CONFIRMED` | Framework confirmed **and** the device side reports the source rate | UAC2 clock `GET_CUR`, the kernel's `/proc/asound` "Momentary freq" (within ±0.3 %), or the DAC's own indicator |
| `END_TO_END_VERIFIED` | Sample-exact output | Digital loopback or a measurement rig. Out of scope for Phase 0. |

**MVP acceptance bar:** `FRAMEWORK_CONFIRMED` + `DEVICE_CONFIRMED`, which gives a PASS.

### Setup
1. Phone: Android 14+, Developer options on, **Wireless debugging** on. The DAC occupies the USB port, so adb has to go over Wi-Fi.
2. PC: Android platform-tools (`adb`) installed. Pair the phone with `adb pair` (Developer options → Wireless debugging → Pair device), then `adb connect <ip>:<port>`.
3. Plug the DDHiFi DAC into the phone. **Remove the IEMs or set the DAC volume low.**
4. On the PC, run `android/tools/phase0-capture.ps1 -Apk <path to audio-diagnostics-debug.apk>`. It installs the app, grants `DUMP`, and records framework and kernel snapshots every 3 s.
5. Optional: copy one 16/44.1 FLAC and one 24/96 (or higher) FLAC onto the phone for test A6.

### Tests
| ID | Button | What happens | Pass condition |
|---|---|---|---|
| A1 | 1 · Detect DAC | Lists the USB output, every `AudioMixerAttributes` entry, and the USB descriptors (UAC version, bit resolutions). Asks for USB permission. | DAC found **and** at least one `MIXER_BEHAVIOR_BIT_PERFECT` config is offered |
| A2 | 2 · Direct, 16/44.1 | Our own `AudioTrack` using the **same `AudioFormat`** as the chosen mixer config, routed to the USB device. Plays a -30 dBFS 1 kHz tone. | `DEVICE_CONFIRMED`; track encoding = mixer encoding; routed to USB |
| A3 | 2 · Direct, 24/96 | Same as A2 | Same as A2, plus the 24-bit precision is preserved (`PCM_24_PACKED`, or `PCM_32` as lossless widening; the USB wire format must be at least 24 bits if visible) |
| A4 | 2 · Direct, 24/192 | Same as A2 | Same as A3. Reports `NOT_SUPPORTED` if the phone and DAC don't offer 192 kHz bit-perfect. |
| A5 | 3 · Media3 WAV | ExoPlayer plays generated 16/44.1, 24/96 and 24/192 WAVs. The AudioTrack config Media3 actually creates is captured with `onAudioTrackInitialized`. | Media3's AudioTrack encoding and rate equal the negotiated mixer format, plus the A2–A4 conditions. **A FAIL here means Media3 converts the audio, so Phase 1 uses the custom sink (the A2–A4 path).** |
| A6 | 4 · Media3 FLAC | Same as A5 with your own FLAC file. The STREAMINFO block is read first to learn the true source format. | Same as A5. This tests the real FLAC decoder (MediaCodec) as well. |

Each test asks whether the DAC's indicator shows the expected rate. If the DAC has no indicator, answer "no indicator"; the device level then relies on the USB and kernel evidence.

### Outputs
- In the app: `Android/data/com.fidelis.diag/files/phase0/<session>/`. Contains `report.json` (machine-readable: environment, USB IDs, mixer attributes, every observation, the verdict and the reasons for it) and raw `dumpsys_*.txt` and `asound_*.txt` files.
- On the PC: the `phase0-capture-*/` folder with timestamped `flinger-*.txt` and `asound-*.txt` snapshots, plus `app-reports/`.

Send both back. If the app couldn't read something itself (for example, SELinux blocks `/proc/asound` for apps), the PC snapshots taken at the same time fill the gap. The final verdict is written into `phase-0-results.md`.

### Decision rules after A
- **A2–A4 PASS, A5/A6 PASS:** Phase 1 builds on Media3.
- **A2–A4 PASS, A5/A6 FAIL:** Phase 1 builds the custom sink: MediaCodec/libFLAC → our AudioTrack.
- **A2–A4 FAIL with `FRAMEWORK_CONFIRMED` missing:** this phone's audio HAL does not honour bit-perfect over USB. Re-test on Android 15+, or evaluate a userspace USB driver (the approach UAPP and Poweramp take) as a separate, larger spike.
- **A1 FAIL (no bit-perfect configs offered):** same as above.

---

## B. Windows (`windows/`)
Built: Rust engine `windows/fidelis-audio` plus the JNA control plane `windows/jna-spike`. How to run it is in `windows/README.md`. CI runs every test on a simulated device, on Linux and Windows; the verdicts below need the real DAC.

| ID | Test | Pass |
|---|---|---|
| B1 | WASAPI exclusive | Exclusive stream opens on the DAC and switches between 44.1/96/192 kHz |
| B2 | JNA buffers | 1-hour soak: no corruption, deadlock, leaks or unexplained underruns |
| B3 | Session isolation | Service runs with no user logged in; audio is owned only by the desktop process |
| B4 | Device loss | Unplugging the DAC invalidates the stream; it never keeps claiming exclusive |
| B5 | Producer starvation | Pausing the decoder makes Rust detect and report an underrun, recover, and play no stale PCM (generation IDs) |

## C. slskd (`acquisition/`)
Built: `acquisition/slskd-spike`. How to run it is in `acquisition/README.md`. CI runs the whole flow against a fake slskd; the verdict below needs a real slskd logged in to Soulseek.

| ID | Test | Pass |
|---|---|---|
| C1 | slskd API | Search, download, cancel and resume all work through the REST API; the file passes `flac -t`; the import is atomic and journaled |

## D. Spotify (`spotify/`, `android/spotify-remote/`)
Built. How to run them is in `spotify/README.md`; the policy review is `docs/spotify-policy-review.md`. CI covers D2 against a fake Spotify and builds the D1 APK; the verdicts need a Premium account and a registered developer app.

| ID | Test | Pass |
|---|---|---|
| D1 | App Remote (Android) | Connects, controls playback, observes state, survives Spotify being killed |
| D2 | Connect (Windows) | Controls the Spotify desktop app through the Web API; handoff pauses Spotify before local playback |
| D3 | Policy and account | Developer-mode limits and the developer terms reviewed against the intended integration; conclusion recorded |
