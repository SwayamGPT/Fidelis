# Licence audit

Every third-party dependency that is built or shipped is listed below. `scripts/licence-audit.sh`
fails CI if a build file adds a dependency missing from this list, or if a GPL licence header
appears in the sources.

| Dependency | Licence | Where |
|---|---|---|
| org.jetbrains.kotlin (stdlib, plugins) | Apache-2.0 | all |
| org.jetbrains.kotlinx:kotlinx-coroutines-* | Apache-2.0 | all |
| org.jetbrains.kotlinx:kotlinx-serialization-json | Apache-2.0 | all |
| androidx.activity, androidx.compose, androidx.core, androidx.lifecycle | Apache-2.0 | Android |
| com.android.application (AGP) | Apache-2.0 | build |
| app.cash.sqldelight:* | Apache-2.0 | library |
| app.cash.paparazzi:paparazzi-gradle-plugin | Apache-2.0 | build, Android screenshot tests only (opt-in, CI) |
| io.ktor:* | Apache-2.0 | hub server, tests |
| com.squareup.okhttp3:okhttp (+ okio) | Apache-2.0 | netsource |
| com.hierynomus:smbj (+ asn-one Apache-2.0, mbassador MIT, bcprov MIT, slf4j-api MIT) | Apache-2.0 | netsource |
| net.java.dev.jna:jna, jna-platform | Apache-2.0 (dual with LGPL-2.1; used under Apache-2.0) | Windows core |
| com.google.code.gson:gson | Apache-2.0 | spotify |
| org.slf4j:slf4j-simple | MIT | hub server |
| junit:junit | EPL-1.0 | tests only |
| Microsoft.WindowsAppSDK (WinUI 3) | MIT | Windows app (windows/Fidelis.WinUI), bundled self-contained |
| Microsoft.Windows.SDK.BuildTools | MIT | Windows app build only |
| CommunityToolkit.Mvvm | MIT | Windows app |
| xunit, xunit.runner.visualstudio, Microsoft.NET.Test.Sdk | Apache-2.0 / MIT | Windows app tests only (not shipped) |
| FlaUI.UIA3 | MIT | Windows app UI smoke test on CI only (not shipped) |
| OpenJDK runtime (Eclipse Temurin 17, jlink image) | GPL-2.0 with the Classpath Exception | Windows: the core's bundled Java runtime (core\runtime, its notices in core\runtime\legal) |
| WiX Toolset v5 | MS-RL | builds the Windows installer only (not shipped) |
| androidx.test:runner | Apache-2.0 | Android instrumented tests only (not in the app) |
| androidx.test.ext:junit | Apache-2.0 | Android instrumented tests only (not in the app) |
| org.jflac:jflac-codec | LGPL-2.1 | **test spike only** (windows/jna-spike, a cross-check; never shipped) |
| wasapi (Rust crate) | MIT | Windows DLL |
| windows (Rust crate) | MIT OR Apache-2.0 | Windows DLL |

Not shipped: the Steinberg ASIO SDK (see `docs/windows-asio.md`) and the Spotify App Remote
SDK (fetched at build time with a pinned SHA-256, under Spotify's terms; not redistributed in
this repository).

## BitTorrent engine (windows/fidelis-torrent)

| Dependency | Licence | Where |
|---|---|---|
| librqbit 9.1.0 and its sub-crates (vendored copy of librqbit and librqbit-tracker-comms, with small changes marked `FIDELIS PATCH`; see each `FIDELIS-PATCH.md`) | Apache-2.0 | Windows DLL, Android .so |
| cap-std, cap-fs-ext (directory-handle file access) | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT (MIT elected) | Windows DLL, Android .so |
| unicode-normalization, caseless (path rules, pinned) | MIT OR Apache-2.0 | Windows DLL, Android .so |
| jni (Android shim) | MIT OR Apache-2.0 | Android .so |

**Obligations, implemented by the release pipeline:**
- **Notices:** `scripts/cargo-licence-audit.py --notices` collects the elected licence text and any
  NOTICE file of every shipped crate into `THIRD-PARTY-NOTICES-rust.txt`, bundled in the MSI and
  the APK and attached to each release. The build fails if a crate has no licence text; texts of
  crates published without one are kept, reviewed, in `third_party/licences/`.
- **Apache-2.0:** NOTICE files are included (above); the vendored librqbit changes are marked in the
  files and described in `FIDELIS-PATCH.md` (Apache-2.0 section 4(b)).
- **MPL-2.0** (file-level copyleft): the exact source of every MPL-2.0 crate at the shipped version
  is published as `third-party-sources-<version>.tar.gz` on each GitHub release, and
  THIRD-PARTY-NOTICES says where to obtain it (MPL-2.0 section 3.2). Fidelis' own files are not
  MPL-covered and stay proprietary. Today this is one crate (`option-ext`, unmodified).
- **Elections:** every shipped crate's SPDX expression is parsed; for OR, Fidelis elects one allowed
  branch (recorded below); for AND every term must be allowed; WITH only with the listed exceptions.
  The allow-list: MIT, Apache-2.0, Apache-2.0 WITH LLVM-exception, BSD-2-Clause, BSD-3-Clause, ISC,
  Zlib, Unicode-3.0, Unicode-DFS-2016, CDLA-Permissive-2.0, MPL-2.0. A licence with obligations the
  pipeline does not implement is not on the list.

## DJ: analysis and the optional model (R2, R3)

| Component | Licence | Where | Notes |
|---|---|---|---|
| `:analysis`, `:dj`, `:dj-model` | Fidelis (proprietary) | both apps | own code |
| llama.cpp at b13706 (`830f776c…`), including ggml | MIT | the model host (Windows .exe, Android `libfidelis_model_host.so`) | its LICENSE is bundled next to the host (`THIRD-PARTY-NOTICES-llama.txt`) |
| nlohmann/json (vendored in llama.cpp) | MIT | the model host | covered by the same notice file |
| Qwen3 0.6B / 1.7B / 4B (GGUF) | Apache-2.0 | **downloaded by the user** on first use, never bundled | licence shown before download and in Settings |
| Qwen2.5 0.5B / 1.5B Instruct (fallback) | Apache-2.0 | downloaded, only if a Qwen3 build does not load | as above |
| Qwen2.5 3B Instruct | Qwen RESEARCH LICENSE AGREEMENT (2024-09-19): use **"for research or evaluation purposes only"** | **not offered** | Text read at the pinned revision on 2026-12-25 (SHA-256 `ef52482b…` matches). Everyday listening in a free app is not research or evaluation, so it is not offered (`licenceChecked` false; the project owner's decision, 2026-12-25). If ever offered, it would be labelled evaluation-only, show the agreement and the required notice, and must be removed if Fidelis becomes commercial. Details in `docs/evidence/streaming-dj/gate-9.md`. |
| tools/analysis-ref, tools/model-ref (NumPy, gguf-py) | BSD-3-Clause, MIT | developer tools only | never shipped |
| Energy calibration set (78 tracks from the Internet Archive: 34 CC0, 23 public domain, 22 CC BY) | CC0 / CC BY / public domain only, checked per item | CI only, to compute constants | every file with its licence URL in `docs/evidence/streaming-dj/calibration-manifest.txt`; no audio is shipped or committed, only the derived percentiles |

## Rust crates (shipped), licence elections

Generated by `scripts/cargo-licence-audit.py --write`; CI fails when it is out of date.

<!-- cargo-elections:start -->
| Crate | Version | Licence expression | Elected |
|---|---|---|---|
| adler2 | 2.0.1 | 0BSD OR MIT OR Apache-2.0 | MIT |
| aho-corasick | 1.1.5 | Unlicense OR MIT | MIT |
| allocator-api2 | 0.2.22 | MIT OR Apache-2.0 | MIT |
| ambient-authority | 0.0.2 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| android_system_properties | 0.1.7 | MIT OR Apache-2.0 | MIT |
| anyhow | 1.0.105 | MIT OR Apache-2.0 | MIT |
| arc-swap | 1.9.5 | MIT OR Apache-2.0 | MIT |
| arrayvec | 0.7.9 | MIT OR Apache-2.0 | MIT |
| assert_cfg | 0.1.0 | Zlib | Zlib |
| async-compression | 0.4.54 | MIT OR Apache-2.0 | MIT |
| async-stream | 0.3.6 | MIT | MIT |
| async-stream-impl | 0.3.6 | MIT | MIT |
| async-trait | 0.1.92 | MIT OR Apache-2.0 | MIT |
| atoi | 3.1.1 | MIT | MIT |
| atomic-waker | 1.1.2 | Apache-2.0 OR MIT | MIT |
| aws-lc-rs | 1.20.0 | ISC AND (Apache-2.0 OR ISC) | ISC AND Apache-2.0 |
| aws-lc-sys | 0.48.0 | ISC AND (Apache-2.0 OR ISC) AND Apache-2.0 AND MIT AND BSD-3-Clause AND (Apache-2.0 OR ISC OR MIT) AND (Apache-2.0 OR ISC OR MIT-0) | ISC AND Apache-2.0 AND Apache-2.0 AND MIT AND BSD-3-Clause AND MIT AND Apache-2.0 |
| axum | 0.8.9 | MIT | MIT |
| axum-core | 0.5.6 | MIT | MIT |
| axum-extra | 0.12.7 | MIT | MIT |
| backon | 1.7.1 | Apache-2.0 | Apache-2.0 |
| base64 | 0.23.1 | MIT OR Apache-2.0 | MIT |
| bitflags | 2.13.2 | MIT OR Apache-2.0 | MIT |
| bitvec | 1.1.1 | MIT | MIT |
| bs58 | 0.5.1 | MIT/Apache-2.0 | MIT |
| bstr | 1.14.0 | MIT OR Apache-2.0 | MIT |
| byteorder | 1.5.1 | Unlicense OR MIT | MIT |
| bytes | 1.12.2 | MIT | MIT |
| cap-fs-ext | 3.4.6 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| cap-primitives | 3.4.6 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| cap-std | 3.4.6 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| caseless | 0.2.2 | MIT | MIT |
| cesu8 | 1.1.0 | Apache-2.0/MIT | Apache-2.0 |
| cfg-if | 1.0.5 | MIT OR Apache-2.0 | MIT |
| chacha20 | 0.10.2 | MIT OR Apache-2.0 | MIT |
| chardetng | 1.0.0 | Apache-2.0 OR MIT | MIT |
| chrono | 0.4.46 | MIT OR Apache-2.0 | MIT |
| combine | 4.6.10 | MIT | MIT |
| compression-codecs | 0.4.49 | MIT OR Apache-2.0 | MIT |
| compression-core | 0.4.34 | MIT OR Apache-2.0 | MIT |
| const_panic | 0.2.17 | Zlib | Zlib |
| core_detect | 1.0.0 | MIT/Apache-2.0 | MIT |
| cpufeatures | 0.3.2 | MIT OR Apache-2.0 | MIT |
| crc32fast | 1.5.6 | MIT OR Apache-2.0 | MIT |
| crossbeam-utils | 0.8.23 | MIT OR Apache-2.0 | MIT |
| darling | 0.24.1 | MIT | MIT |
| darling_core | 0.24.1 | MIT | MIT |
| darling_macro | 0.24.1 | MIT | MIT |
| dashmap | 6.2.1 | MIT | MIT |
| data-encoding | 2.11.1 | MIT | MIT |
| deranged | 0.5.9 | MIT OR Apache-2.0 | MIT |
| directories | 6.0.0 | MIT OR Apache-2.0 | MIT |
| dirs-sys | 0.5.0 | MIT OR Apache-2.0 | MIT |
| displaydoc | 0.2.7 | MIT OR Apache-2.0 | MIT |
| dontfrag | 1.0.2 | MIT OR Apache-2.0 | MIT |
| dyn-clone | 1.0.20 | MIT OR Apache-2.0 | MIT |
| either | 1.19.0 | MIT OR Apache-2.0 | MIT |
| encoding_rs | 0.8.44 | (Apache-2.0 OR MIT) AND BSD-3-Clause | MIT AND BSD-3-Clause |
| equivalent | 1.0.3 | Apache-2.0 OR MIT | MIT |
| errno | 0.3.15 | MIT OR Apache-2.0 | MIT |
| fastrand | 2.5.0 | Apache-2.0 OR MIT | MIT |
| flate2 | 1.1.11 | MIT OR Apache-2.0 | MIT |
| foldhash | 0.2.0 | Zlib | Zlib |
| form_urlencoded | 1.2.3 | MIT OR Apache-2.0 | MIT |
| fs-set-times | 0.20.4 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| funty | 2.0.0 | MIT | MIT |
| futures | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-channel | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-core | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-executor | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-io | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-macro | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-sink | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-task | 0.3.34 | MIT OR Apache-2.0 | MIT |
| futures-timer | 3.0.4 | MIT/Apache-2.0 | MIT |
| futures-util | 0.3.34 | MIT OR Apache-2.0 | MIT |
| generic-array | 0.12.4 | MIT | MIT |
| getrandom | 0.2.17 | MIT OR Apache-2.0 | MIT |
| getrandom | 0.3.4 | MIT OR Apache-2.0 | MIT |
| getrandom | 0.4.4 | MIT OR Apache-2.0 | MIT |
| governor | 0.10.4 | MIT | MIT |
| hashbrown | 0.12.3 | MIT OR Apache-2.0 | MIT |
| hashbrown | 0.14.5 | MIT OR Apache-2.0 | MIT |
| hashbrown | 0.16.1 | MIT OR Apache-2.0 | MIT |
| hashbrown | 0.17.2 | MIT OR Apache-2.0 | MIT |
| hex | 0.4.3 | MIT OR Apache-2.0 | MIT |
| http | 1.6.0 | MIT OR Apache-2.0 | MIT |
| http-body | 1.1.0 | MIT | MIT |
| http-body-util | 0.1.5 | MIT | MIT |
| httparse | 1.10.1 | MIT OR Apache-2.0 | MIT |
| httpdate | 1.0.4 | MIT OR Apache-2.0 | MIT |
| hyper | 1.13.1 | MIT | MIT |
| hyper-rustls | 0.27.11 | Apache-2.0 OR ISC OR MIT | MIT |
| hyper-util | 0.1.22 | MIT | MIT |
| iana-time-zone | 0.1.65 | MIT OR Apache-2.0 | MIT |
| icu_collections | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_locale_core | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_normalizer | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_normalizer_data | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_properties | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_properties_data | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| icu_provider | 2.4.0 | Unicode-3.0 | Unicode-3.0 |
| ident_case | 1.0.1 | MIT/Apache-2.0 | MIT |
| idna | 1.1.0 | MIT OR Apache-2.0 | MIT |
| idna_adapter | 1.2.2 | Apache-2.0 OR MIT | MIT |
| indexmap | 1.9.3 | Apache-2.0 OR MIT | MIT |
| indexmap | 2.15.0 | Apache-2.0 OR MIT | MIT |
| intervaltree | 0.2.7 | MIT | MIT |
| io-extras | 0.18.4 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| io-lifetimes | 2.0.4 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| ipnet | 2.12.3 | MIT OR Apache-2.0 | MIT |
| itertools | 0.15.0 | MIT OR Apache-2.0 | MIT |
| itoa | 1.0.19 | MIT OR Apache-2.0 | MIT |
| jiff | 0.2.46 | Unlicense OR MIT | MIT |
| jiff | 1.1.1 | Unlicense OR MIT | MIT |
| jiff-core | 0.1.8 | Unlicense OR MIT | MIT |
| jiff-core | 1.1.1 | Unlicense OR MIT | MIT |
| jiff-tzdb | 0.1.10 | Unlicense OR MIT | MIT |
| jiff-tzdb | 1.0.0 | Unlicense OR MIT | MIT |
| jiff-tzdb-platform | 0.1.3 | Unlicense OR MIT | MIT |
| jiff-tzdb-platform | 1.0.0 | Unlicense OR MIT | MIT |
| jni | 0.21.1 | MIT/Apache-2.0 | MIT |
| jni | 0.22.5 | MIT OR Apache-2.0 | MIT |
| jni-macros | 0.22.5 | MIT OR Apache-2.0 | MIT |
| jni-sys | 0.3.1 | MIT OR Apache-2.0 | MIT |
| jni-sys | 0.4.1 | MIT OR Apache-2.0 | MIT |
| jni-sys-macros | 0.4.1 | MIT OR Apache-2.0 | MIT |
| lazy_static | 1.5.1 | MIT OR Apache-2.0 | MIT |
| leaky-bucket | 1.1.5 | MIT OR Apache-2.0 | MIT |
| libc | 0.2.192 | MIT OR Apache-2.0 | MIT |
| librqbit | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-bencode | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-buffers | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-clone-to-owned | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-core | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-dht | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-dualstack-sockets | 0.7.0 | Apache-2.0 | Apache-2.0 |
| librqbit-lsd | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-peer-protocol | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-sha1-wrapper | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-tracker-comms | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-upnp | 9.1.0 | Apache-2.0 | Apache-2.0 |
| librqbit-utp | 0.7.0 | Apache-2.0 | Apache-2.0 |
| linux-raw-sys | 0.12.1 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| litemap | 0.8.3 | Unicode-3.0 | Unicode-3.0 |
| lock_api | 0.4.14 | MIT OR Apache-2.0 | MIT |
| lock_api | 0.5.0 | MIT OR Apache-2.0 | MIT |
| log | 0.4.35 | MIT OR Apache-2.0 | MIT |
| lru-slab | 0.1.3 | MIT OR Apache-2.0 OR Zlib | MIT |
| matchit | 0.8.4 | MIT AND BSD-3-Clause | MIT AND BSD-3-Clause |
| maybe-owned | 0.3.4 | MIT OR Apache-2.0 | MIT |
| memchr | 2.8.4 | Unlicense OR MIT | MIT |
| memmap2 | 0.9.12 | MIT OR Apache-2.0 | MIT |
| metrics | 0.24.6 | MIT | MIT |
| mime | 0.3.18 | MIT OR Apache-2.0 | MIT |
| mime_guess | 2.0.5 | MIT | MIT |
| miniz_oxide | 0.9.1 | MIT OR Zlib OR Apache-2.0 | MIT |
| mio | 1.2.6 | MIT | MIT |
| multiversion_no_op | 1.0.0 | Apache-2.0 OR MIT | MIT |
| network-interface | 2.0.5 | MIT OR Apache-2.0 | MIT |
| nix | 0.30.1 | MIT | MIT |
| nonzero_ext | 0.3.0 | Apache-2.0 | Apache-2.0 |
| num | 0.2.1 | MIT/Apache-2.0 | MIT |
| num-complex | 0.2.4 | MIT/Apache-2.0 | MIT |
| num-conv | 0.2.2 | MIT OR Apache-2.0 | MIT |
| num-integer | 0.1.47 | MIT OR Apache-2.0 | MIT |
| num-iter | 0.1.46 | MIT OR Apache-2.0 | MIT |
| num-rational | 0.2.4 | MIT/Apache-2.0 | MIT |
| num-traits | 0.2.19 | MIT OR Apache-2.0 | MIT |
| once_cell | 1.21.4 | MIT OR Apache-2.0 | MIT |
| option-ext | 0.2.0 | MPL-2.0 | MPL-2.0 |
| parking_lot | 0.12.5 | MIT OR Apache-2.0 | MIT |
| parking_lot | 0.13.0 | MIT OR Apache-2.0 | MIT |
| parking_lot_core | 0.10.0 | MIT OR Apache-2.0 | MIT |
| parking_lot_core | 0.9.12 | MIT OR Apache-2.0 | MIT |
| percent-encoding | 2.3.2 | MIT OR Apache-2.0 | MIT |
| pin-project-lite | 0.2.19 | Apache-2.0 OR MIT | MIT |
| portable-atomic | 1.15.0 | Apache-2.0 OR MIT | MIT |
| portable-atomic-util | 0.2.8 | Apache-2.0 OR MIT | MIT |
| potential_utf | 0.1.6 | Unicode-3.0 | Unicode-3.0 |
| powerfmt | 0.2.1 | MIT OR Apache-2.0 | MIT |
| ppv-lite86 | 0.2.21 | MIT OR Apache-2.0 | MIT |
| proc-macro2 | 1.0.107 | MIT OR Apache-2.0 | MIT |
| quanta | 0.12.6 | MIT | MIT |
| quick-xml | 0.41.0 | MIT | MIT |
| quinn | 0.11.12 | MIT OR Apache-2.0 | MIT |
| quinn-proto | 0.11.19 | MIT OR Apache-2.0 | MIT |
| quinn-udp | 0.5.16 | MIT OR Apache-2.0 | MIT |
| quote | 1.0.47 | MIT OR Apache-2.0 | MIT |
| radium | 0.7.0 | MIT | MIT |
| rand | 0.10.5 | MIT OR Apache-2.0 | MIT |
| rand | 0.9.5 | MIT OR Apache-2.0 | MIT |
| rand_chacha | 0.9.0 | MIT OR Apache-2.0 | MIT |
| rand_core | 0.10.1 | MIT OR Apache-2.0 | MIT |
| rand_core | 0.9.5 | MIT OR Apache-2.0 | MIT |
| rand_pcg | 0.10.3 | MIT OR Apache-2.0 | MIT |
| rapidhash | 4.5.1 | MIT OR Apache-2.0 | MIT |
| raw-cpuid | 11.6.0 | MIT | MIT |
| ref-cast | 1.0.27 | MIT OR Apache-2.0 | MIT |
| ref-cast-impl | 1.0.27 | MIT OR Apache-2.0 | MIT |
| regex | 1.13.2 | MIT OR Apache-2.0 | MIT |
| regex-automata | 0.4.19 | MIT OR Apache-2.0 | MIT |
| regex-syntax | 0.8.12 | MIT OR Apache-2.0 | MIT |
| reqwest | 0.13.5 | MIT OR Apache-2.0 | MIT |
| ring | 0.17.14 | Apache-2.0 AND ISC | Apache-2.0 AND ISC |
| ringbuf | 0.4.8 | MIT/Apache-2.0 | MIT |
| rlimit | 0.11.0 | MIT | MIT |
| rustc-hash | 2.1.5 | Apache-2.0 OR MIT | MIT |
| rustix | 1.1.7 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| rustix-linux-procfs | 0.1.1 | Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT | MIT |
| rustls | 0.23.49 | Apache-2.0 OR ISC OR MIT | MIT |
| rustls-pki-types | 1.16.0 | MIT OR Apache-2.0 | MIT |
| rustls-platform-verifier | 0.7.1 | MIT OR Apache-2.0 | MIT |
| rustls-platform-verifier-android | 0.2.0 | MIT OR Apache-2.0 | MIT |
| rustls-webpki | 0.103.17 | ISC | ISC |
| rustversion | 1.0.23 | MIT OR Apache-2.0 | MIT |
| ryu | 1.0.23 | Apache-2.0 OR BSL-1.0 | Apache-2.0 |
| same-file | 1.0.6 | Unlicense/MIT | MIT |
| schemars | 0.9.0 | MIT | MIT |
| schemars | 1.2.3 | MIT | MIT |
| scopeguard | 1.2.0 | MIT OR Apache-2.0 | MIT |
| serde | 1.0.230 | MIT OR Apache-2.0 | MIT |
| serde_core | 1.0.230 | MIT OR Apache-2.0 | MIT |
| serde_derive | 1.0.230 | MIT OR Apache-2.0 | MIT |
| serde_html_form | 0.2.8 | MIT | MIT |
| serde_json | 1.0.157 | MIT OR Apache-2.0 | MIT |
| serde_path_to_error | 0.1.20 | MIT OR Apache-2.0 | MIT |
| serde_urlencoded | 0.7.1 | MIT/Apache-2.0 | MIT |
| serde_with | 3.25.0 | MIT OR Apache-2.0 | MIT |
| serde_with_macros | 3.25.0 | MIT OR Apache-2.0 | MIT |
| simd-adler32 | 0.3.10 | MIT | MIT |
| simd_cesu8 | 1.2.1 | Apache-2.0 OR MIT | MIT |
| simdutf8 | 0.1.5 | MIT OR Apache-2.0 | MIT |
| size_format | 1.0.2 | MIT OR Apache-2.0 | MIT |
| slab | 0.4.12 | MIT | MIT |
| smallvec | 1.16.7 | MIT OR Apache-2.0 | MIT |
| socket2 | 0.6.7 | MIT OR Apache-2.0 | MIT |
| spinning_top | 0.3.1 | MIT OR Apache-2.0 | MIT |
| stable_deref_trait | 1.2.1 | MIT OR Apache-2.0 | MIT |
| strsim | 0.11.1 | MIT | MIT |
| subtle | 2.6.1 | BSD-3-Clause | BSD-3-Clause |
| syn | 2.0.119 | MIT OR Apache-2.0 | MIT |
| syn | 3.0.10 | MIT OR Apache-2.0 | MIT |
| sync_wrapper | 1.0.3 | Apache-2.0 | Apache-2.0 |
| synstructure | 0.14.0 | MIT | MIT |
| tap | 1.0.1 | MIT | MIT |
| thiserror | 1.0.69 | MIT OR Apache-2.0 | MIT |
| thiserror | 2.0.21 | MIT OR Apache-2.0 | MIT |
| thiserror-impl | 1.0.69 | MIT OR Apache-2.0 | MIT |
| thiserror-impl | 2.0.21 | MIT OR Apache-2.0 | MIT |
| time | 0.3.55 | MIT OR Apache-2.0 | MIT |
| time-core | 0.1.9 | MIT OR Apache-2.0 | MIT |
| time-macros | 0.2.32 | MIT OR Apache-2.0 | MIT |
| tinystr | 0.8.5 | Unicode-3.0 | Unicode-3.0 |
| tinyvec | 1.13.3 | Zlib OR Apache-2.0 OR MIT | MIT |
| tokio | 1.55.0 | MIT | MIT |
| tokio-macros | 2.7.2 | MIT | MIT |
| tokio-rustls | 0.26.6 | MIT OR Apache-2.0 | MIT |
| tokio-socks | 0.5.3 | MIT | MIT |
| tokio-stream | 0.1.19 | MIT | MIT |
| tokio-util | 0.7.20 | MIT | MIT |
| tower | 0.5.3 | MIT | MIT |
| tower-http | 0.6.11 | MIT | MIT |
| tower-layer | 0.3.3 | MIT | MIT |
| tower-service | 0.3.3 | MIT | MIT |
| tracing | 0.1.45 | MIT | MIT |
| tracing-attributes | 0.1.32 | MIT | MIT |
| tracing-core | 0.1.37 | MIT | MIT |
| try-lock | 0.2.5 | MIT | MIT |
| typenum | 1.20.1 | MIT OR Apache-2.0 | MIT |
| typewit | 1.15.2 | Zlib | Zlib |
| unicase | 2.10.0 | MIT OR Apache-2.0 | MIT |
| unicode-ident | 1.0.27 | (MIT OR Apache-2.0) AND Unicode-3.0 | MIT AND Unicode-3.0 |
| unicode-normalization | 0.1.26 | (MIT OR Apache-2.0) AND Unicode-3.0 | MIT AND Unicode-3.0 |
| untrusted | 0.7.1 | ISC | ISC |
| untrusted | 0.9.0 | ISC | ISC |
| url | 2.5.9 | MIT OR Apache-2.0 | MIT |
| urlencoding | 2.1.3 | MIT | MIT |
| utf8_iter | 1.1.0 | Apache-2.0 OR MIT | MIT |
| utf_types | 1.0.0 | Apache-2.0 OR MIT | MIT |
| uuid | 1.30.0 | Apache-2.0 OR MIT | MIT |
| walkdir | 2.5.1 | Unlicense/MIT | MIT |
| want | 0.3.2 | MIT | MIT |
| wasapi | 0.28.0 | MIT | MIT |
| web-time | 1.1.0 | MIT OR Apache-2.0 | MIT |
| winapi | 0.3.9 | MIT/Apache-2.0 | MIT |
| winapi-util | 0.1.11 | Unlicense OR MIT | MIT |
| windows | 0.62.2 | MIT OR Apache-2.0 | MIT |
| windows-collections | 0.3.2 | MIT OR Apache-2.0 | MIT |
| windows-core | 0.62.2 | MIT OR Apache-2.0 | MIT |
| windows-future | 0.3.2 | MIT OR Apache-2.0 | MIT |
| windows-implement | 0.60.2 | MIT OR Apache-2.0 | MIT |
| windows-interface | 0.59.3 | MIT OR Apache-2.0 | MIT |
| windows-link | 0.101.0 | MIT OR Apache-2.0 | MIT |
| windows-link | 0.2.1 | MIT OR Apache-2.0 | MIT |
| windows-numerics | 0.3.1 | MIT OR Apache-2.0 | MIT |
| windows-result | 0.4.1 | MIT OR Apache-2.0 | MIT |
| windows-strings | 0.5.1 | MIT OR Apache-2.0 | MIT |
| windows-sys | 0.101.0 | MIT OR Apache-2.0 | MIT |
| windows-sys | 0.59.0 | MIT OR Apache-2.0 | MIT |
| windows-sys | 0.61.2 | MIT OR Apache-2.0 | MIT |
| windows-targets | 0.52.6 | MIT OR Apache-2.0 | MIT |
| windows-threading | 0.2.1 | MIT OR Apache-2.0 | MIT |
| windows_x86_64_msvc | 0.52.6 | MIT OR Apache-2.0 | MIT |
| winx | 0.36.5 | Apache-2.0 WITH LLVM-exception | Apache-2.0 WITH LLVM-exception |
| writeable | 0.6.4 | Unicode-3.0 | Unicode-3.0 |
| wyz | 0.5.1 | MIT | MIT |
| yoke | 0.8.4 | Unicode-3.0 | Unicode-3.0 |
| yoke-derive | 0.8.4 | Unicode-3.0 | Unicode-3.0 |
| zerocopy | 0.8.66 | BSD-2-Clause OR Apache-2.0 OR MIT | MIT |
| zerofrom | 0.1.8 | Unicode-3.0 | Unicode-3.0 |
| zerofrom-derive | 0.1.8 | Unicode-3.0 | Unicode-3.0 |
| zeroize | 1.9.2 | Apache-2.0 OR MIT | MIT |
| zerotrie | 0.2.5 | Unicode-3.0 | Unicode-3.0 |
| zerovec | 0.11.9 | Unicode-3.0 | Unicode-3.0 |
| zerovec-derive | 0.11.7 | Unicode-3.0 | Unicode-3.0 |
| zlib-rs | 0.6.10 | Zlib | Zlib |
| zmij | 1.0.23 | MIT | MIT |
<!-- cargo-elections:end -->
