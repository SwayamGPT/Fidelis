# Hardware compatibility matrix

One row per device identity (VID:PID plus descriptor hash) and platform. Each column shows the
best evidence so far: **Verified** (seen on the hardware), **Supported** (descriptors or the OS
say so), **Unknown** (not tested), or **Unsupported**. Profiles live in `docs/hardware/`. To
add or update a row, attach the DAC, go to Settings → Advanced → Certify this device, follow the guided
steps, then copy the profile here.

| Device (identity) | Platform | Bit-perfect mixer | Direct USB | AAudio exclusive | WASAPI exclusive | Scope reached | Hardware volume | DoP | Date | Profile |
|---|---|---|---|---|---|---|---|---|---|---|
| Headphone Zone × DDHiFi USB DAC (06cb:1595, 389795de) | Android 16, OnePlus CPH2805 | Unsupported | **Verified** (24/96 FLAC, bit-perfect) | Unknown | n/a | USB transfer completion (4b), on hardware | Supported | Unknown | 2026-12-22 | [yaml](hardware/06cb-1595-389795de.yaml) |
| Headphone Zone × DDHiFi USB DAC (06cb:1595) | Windows (owner's PC) | n/a | n/a | n/a | **Verified** (16/44.1 FLAC: exclusive, raw mode granted, 0 active effects) | bytes submitted by the host (4a); Windows reports no transfer completion | Unknown | Unknown | 2026-12-22 | — |
| Audiocular D07 (friend's Realme) | Android (Realme) | Unsupported (as reported) | Unknown | Unknown | n/a | none | Unknown | Unknown | 2026-12-22 | — |
