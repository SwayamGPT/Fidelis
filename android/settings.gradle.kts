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

rootProject.name = "fidelis-android-phase0"

// Pure-Kotlin verdict/parsing logic, unit-tested on the JVM.
include(":core-diag")
// The diagnostics APK: USB DAC detection, direct AudioTrack bit-perfect tests, Media3 spike.
include(":audio-diagnostics")
// Spotify App Remote spike (D1). The SDK AAR is not on Maven Central: run
// spotify-remote/fetch-sdk.sh (CI does) and the module joins the build.
if (file("spotify-remote/libs/spotify-app-remote-release-0.8.0.aar").exists()) {
    include(":spotify-remote")
}
