pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "fidelis"

// Shared Kotlin/JVM modules: used by the Android app and the Windows (Compose Desktop) app.
include(":codec-flac")    // bit-exact FLAC decoder with STREAMINFO MD5 verification
include(":audio-api")     // formats, negotiation, output status + verification levels
include(":core-playback") // queue + playback state machine (generation ids)
include(":library")       // library DB (SQLDelight), indexer, identity, verification
// Android app (Phase 1: the audio engine that replaces Poweramp).
include(":android-app")
