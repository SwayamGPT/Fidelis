// The Windows player's engine side, without any window: player, library, acquisition, DJ, Spotify, updater.
// The WinUI 3 front end (windows/Fidelis.WinUI) drives it over a named pipe (bridge/UiBridge); until that
// ships, the Compose UI in :desktop-app uses these classes directly.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-library`
    application
}

// The windowless core the WinUI front end starts: `installDist` gives core/{bin/fidelis-core.bat, lib}.
application {
    mainClass.set("com.fidelis.desktop.bridge.CoreMainKt")
    applicationName = "fidelis-core"
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Xss2m")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core-playback"))
    api(project(":dj")) // the deterministic DJ (off by default)
    api(project(":hub-control"))
    api(project(":netsource")) // Subsonic (original files), WebDAV, SMB
    api(project(":cast")) // DLNA/UPnP casting
    api(project(":design")) // design system: tokens, palettes, contrast
    api(project(":update")) // updates from GitHub Releases (SHA-256 verified)
    api(project(":spotify"))
    api(project(":acquisition")) // built-in Soulseek: search, downloads, sharing
    api(project(":torrent")) // BitTorrent (experimental, off by default): librqbit engine over JNA
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    implementation("net.java.dev.jna:jna-platform:5.15.0") // DPAPI for the Soulseek password; NTFS allocation
    implementation("net.java.dev.jna:jna:5.15.0")
    testImplementation(testFixtures(project(":soulseek")))
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

// Native engine: -PnativeDir=<dir containing fidelis_audio.dll / libfidelis_audio.so>.
// Defaults to the Rust crate's release output; tests that need it are skipped when it is absent.
val nativeDir = (findProperty("nativeDir") as String?)
    ?: rootDir.resolve("../windows/fidelis-audio/target/release").absolutePath

tasks.test {
    useJUnit()
    systemProperty("jna.library.path", nativeDir)
    // Never touch a real audio device from tests.
    environment("FIDELIS_AUDIO_BACKEND", "null")
    environment("LC_ALL", "C.UTF-8")
    // The bridge's message formats, shared with the WinUI tests (windows/Fidelis.WinUI.Tests).
    systemProperty("fidelis.bridgeFixtures", rootDir.resolve("../windows/bridge-fixtures").absolutePath)
    System.getProperty("fidelis.bridge.writeFixtures")?.let { systemProperty("fidelis.bridge.writeFixtures", it) }
    testLogging { events("passed", "skipped", "failed") }
}

// Development aid: a stand-in Soulseek network (fake server + a sharing peer) for UI tests.
tasks.register<JavaExec>("demoSoulseek") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.fidelis.desktop.DemoSoulseekKt")
    args(layout.buildDirectory.dir("demo-share").get().asFile.absolutePath)
}

// The Spotify Client ID built into this app (CI passes the repository variable SPOTIFY_CLIENT_ID).
// Not a secret: Fidelis logs in with PKCE and never uses a client secret.
val spotifyClientId = (findProperty("spotifyClientId") as String?)?.trim().orEmpty()
val buildInfo = tasks.register("generateBuildInfo") {
    val out = layout.buildDirectory.dir("generated/buildinfo")
    val fullVersion = (findProperty("appVersionName") as String?) ?: "0.0.0-dev"
    inputs.property("spotifyClientId", spotifyClientId)
    inputs.property("version", fullVersion)
    outputs.dir(out)
    doLast { out.get().file("fidelis-build.properties").asFile.apply { parentFile.mkdirs(); writeText("spotifyClientId=$spotifyClientId\nversion=$fullVersion\n") } }
}
sourceSets["main"].resources.srcDir(buildInfo)
