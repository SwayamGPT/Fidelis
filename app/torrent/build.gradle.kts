plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":dj-model")) // online checking of the DJ model's ideas (Soulseek, Internet Archive)
    api(project(":acquisition"))
    implementation("net.java.dev.jna:jna:5.15.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0") // Torznab client (pinned DNS, manual redirects)
    implementation("net.java.dev.jna:jna-platform:5.15.0")
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

// The engine library for tests: -PtorrentNativeDir=<dir with libfidelis_torrent.so / fidelis_torrent.dll>,
// built with the test-policy feature (cargo build in windows/fidelis-torrent with --features test-policy).
// Tests that need it are skipped when it is absent.
val torrentNativeDir = (findProperty("torrentNativeDir") as String?)
    ?: rootDir.resolve("../windows/fidelis-torrent/target/debug").absolutePath

tasks.test {
    useJUnit()
    systemProperty("jna.library.path", torrentNativeDir)
    System.getenv("FIDELIS_LIVE_ARCHIVE")?.let { environment("FIDELIS_LIVE_ARCHIVE", it) }
    systemProperty("fidelis.torrent.header", rootDir.resolve("../windows/fidelis-torrent/include/fidelis_torrent.h").absolutePath)
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
