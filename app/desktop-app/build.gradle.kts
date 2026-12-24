import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core-playback"))
    implementation(project(":dj")) // the deterministic DJ (off by default)
    implementation(project(":hub-control"))
    implementation(project(":netsource")) // Subsonic (original files), WebDAV, SMB
    implementation(project(":cast")) // DLNA/UPnP casting
    implementation(project(":design")) // design system: tokens, palettes, contrast
    implementation(project(":update")) // updates from GitHub Releases (SHA-256 verified)
    implementation(project(":spotify"))
    implementation(project(":acquisition")) // built-in Soulseek: search, downloads, sharing
    implementation(project(":torrent")) // BitTorrent (experimental, off by default): librqbit engine over JNA
    implementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    implementation("net.java.dev.jna:jna-platform:5.15.0") // DPAPI for the Soulseek password
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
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
    testLogging { events("passed", "skipped", "failed") }
}

// MSI versions must be numeric MAJOR.MINOR.BUILD.
val appVersion = ((findProperty("appVersionName") as String?) ?: "0.1.0").substringBefore('-').let {
    if (Regex("""\d+\.\d+\.\d+""").matches(it)) it else "0.1.0"
}

compose.desktop {
    application {
        mainClass = "com.fidelis.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8")
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Fidelis"
            packageVersion = appVersion
            description = "Fidelis: bit-perfect player"
            vendor = "Fidelis"
            // CI copies fidelis_audio.dll into native/windows/ before packaging (gitignored).
            appResourcesRootDir.set(layout.projectDirectory.dir("native"))
            modules("java.prefs", "jdk.unsupported", "java.net.http", "java.sql")
            windows {
                menuGroup = "Fidelis"
                // App icon: installer, Start menu entry, desktop shortcut and the exe.
                iconFile.set(project.file("icons/fidelis.ico"))
                perUserInstall = true
                // Fixed so later versions upgrade in place.
                upgradeUuid = "6f1f3f2e-4f6b-4d55-9a37-2b8b0f6c1d2a"
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") systemProperty("jna.library.path", nativeDir)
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
