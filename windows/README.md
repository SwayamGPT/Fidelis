# Fidelis on Windows: Phase 0 spike

Two parts, mirroring the production split:

| Path | What |
|---|---|
| `fidelis-audio/` | Rust engine: WASAPI **exclusive** event-driven output, the PCM buffer pool and generation contract, exposed as a C ABI (`include/fidelis_audio.h`). Builds `fidelis_audio.dll`. |
| `jna-spike/` | Kotlin/JVM control plane calling the DLL through JNA: FLAC decode (jFLAC), the producer worker, and the B1–B5 tests. |

The render thread is native, never the JVM: GC pauses can delay the producer, and the
buffer queue absorbs that. If the producer falls behind, the engine writes digital silence
and **reports** the underrun. It never replays stale or half-written PCM.

## Get the build

Every CI run (`.github/workflows/windows.yml`) uploads `fidelis-spike-windows`, a zip with
`bin/fidelis-spike.bat`, the jars and `lib/fidelis_audio.dll`. You need Java 17+
(for example `winget install EclipseAdoptium.Temurin.21.JRE`).

To build it yourself: `cargo build --release` in `fidelis-audio`, then
`gradlew installDist` in `jna-spike` (output in `build/install/fidelis-spike`).

## Run the hardware tests (Moondrop Chu II + DDHiFi DAC)

1. Plug in the DAC. In Sound settings → the DAC → Properties → Advanced, tick both
   "Allow applications to take exclusive control" boxes. Close every app that is playing audio.
2. Find the DAC's id: `fidelis-spike devices`. It prints a JSON list; copy the `id` of the DAC.
3. **Turn the volume down.** Test tones are -30 dBFS, but the DAC runs at full digital level.
4. Run, from a folder where you want the report:

```
fidelis-spike rates        --device "<id>"        # B1, ~20 s
fidelis-spike starve       --device "<id>"        # B5, ~8 s
fidelis-spike soak         --device "<id>" --minutes 60   # B2, 1 h
fidelis-spike device-loss  --device "<id>"        # B4: unplug the DAC when told
fidelis-spike play "C:\Music\some 24-96 file.flac" --device "<id>"   # listening check
```

Each test command writes `phase0-windows-report.json` (`--report <file>` to rename it). Send
the reports back; they fill `reports/phase-0-results.md`.

What each verdict means:

| Test | PASS | Common non-pass |
|---|---|---|
| B1 rates | Exclusive at 16/44.1, 24/96, 24/192, twice round, with format switches and no underruns | `NOT_SUPPORTED` for a rate the DAC lacks; a 24-bit refusal retries in a 32-bit container automatically |
| B2 soak | Frames advance every second, the buffer census always sums to the pool, no underruns, heap growth < 32 MiB, over seeks every 7 s and format switches every 5 min | FAIL lists the second and the reason |
| B4 device loss | After unplugging: state `DEVICE_INVALIDATED`, `exclusive=false` | INCONCLUSIVE if not unplugged in 60 s |
| B5 starvation | A 1.5 s producer stall is one underrun event, playback recovers, and old-generation buffers injected after a seek are dropped unplayed | |

## B3: session isolation (manual)

The production hub runs as a Windows service in Session 0, where it has no desktop and
must never own the audio device. Audio is played only by the desktop app in the user's
session. This probe checks that a headless Session 0 process runs our JVM stack and records
what it can see:

1. Unzip the spike to `C:\fidelis-spike` (a path SYSTEM can read).
2. In an **admin** terminal:
   ```
   schtasks /Create /TN FidelisIsolationProbe /RU SYSTEM /SC ONSTART /RL HIGHEST ^
     /TR "C:\fidelis-spike\bin\fidelis-spike.bat isolation-probe --out C:\fidelis-spike\probe.txt --report C:\fidelis-spike\probe.json"
   ```
3. Reboot, **do not log in** for 2 minutes, then log in.
4. Check `C:\fidelis-spike\probe.txt`. You want `SESSIONNAME` to be empty or `Services`,
   `user=SYSTEM` (shown as the machine account), and `headless=true`. `endpointsVisible`
   records which endpoints Session 0 can enumerate. It is evidence, not a pass condition.
5. Delete the task: `schtasks /Delete /TN FidelisIsolationProbe /F`.

Then run `fidelis-spike play ...` from your normal session while the probe task runs, to
confirm the desktop process still gets exclusive access.

## Without hardware

`--device null` (or `FIDELIS_AUDIO_BACKEND=null`) uses a simulated device that keeps
real-time pacing. CI runs every test this way, on Linux and on Windows.
