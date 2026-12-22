# Licence audit

Fidelis contains **no code from Mornye** (GPL-3.0). Mornye was read for ideas only. Checked
2026-12-22 by comparing every source line of 60 or more characters in this repository against
the Mornye sources: the only identical lines are Android platform boilerplate (manifest
permission entries and standard Android API override signatures), not copied code.

Every third-party dependency that is built or shipped is listed below. `scripts/licence-audit.sh`
fails CI if a build file adds a dependency missing from this list, or if a GPL licence header
appears in the sources.

| Dependency | Licence | Where |
|---|---|---|
| org.jetbrains.kotlin (stdlib, plugins) | Apache-2.0 | all |
| org.jetbrains.kotlinx:kotlinx-coroutines-* | Apache-2.0 | all |
| org.jetbrains.kotlinx:kotlinx-serialization-json | Apache-2.0 | all |
| org.jetbrains.compose (Compose Multiplatform) | Apache-2.0 | desktop |
| androidx.activity, androidx.compose, androidx.core, androidx.lifecycle | Apache-2.0 | Android |
| com.android.application (AGP) | Apache-2.0 | build |
| app.cash.sqldelight:* | Apache-2.0 | library |
| io.ktor:* | Apache-2.0 | hub server, tests |
| com.squareup.okhttp3:okhttp (+ okio) | Apache-2.0 | netsource |
| com.hierynomus:smbj (+ asn-one Apache-2.0, mbassador MIT, bcprov MIT, slf4j-api MIT) | Apache-2.0 | netsource |
| net.java.dev.jna:jna, jna-platform | Apache-2.0 (dual with LGPL-2.1; used under Apache-2.0) | desktop |
| com.google.code.gson:gson | Apache-2.0 | spotify |
| org.slf4j:slf4j-simple | MIT | hub server |
| junit:junit | EPL-1.0 | tests only |
| org.jflac:jflac-codec | LGPL-2.1 | **test spike only** (windows/jna-spike, a cross-check; never shipped) |
| wasapi (Rust crate) | MIT | Windows DLL |
| windows (Rust crate) | MIT OR Apache-2.0 | Windows DLL |

Not shipped: the Steinberg ASIO SDK (see `docs/windows-asio.md`) and the Spotify App Remote
SDK (fetched at build time with a pinned SHA-256, under Spotify's terms; not redistributed in
this repository).
