# Hardware compatibility matrix

One row per device identity (VID:PID plus descriptor hash) and platform. Each column shows the
best evidence so far: **Verified** (seen on the hardware), **Supported** (descriptors or the OS
say so), **Unknown** (not tested), or **Unsupported**. Profiles live in `docs/hardware/`. To
add or update a row, attach the DAC, go to Sound → Certify this device, follow the guided
steps, then copy the profile here.

| Device (identity) | Platform | Bit-perfect mixer | Direct USB | AAudio exclusive | WASAPI exclusive | Scope reached | Hardware volume | DoP | Date | Profile |
|---|---|---|---|---|---|---|---|---|---|---|
| Headphone Zone × DDHiFi USB DAC (06cb:1595, 389795de) | Android 16, OnePlus CPH2805 | Unsupported | Probe Verified; music Unknown | Unknown | n/a | not yet on hardware (host tests: 4b) | Supported | Unknown | 2026-12-22 | [yaml](hardware/06cb-1595-389795de.yaml) |
| Audiocular D07 (friend's Realme) | Android (Realme) | Unsupported (as reported) | Unknown | Unknown | n/a | none | Unknown | Unknown | 2026-12-22 | — |
