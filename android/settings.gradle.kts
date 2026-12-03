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

rootProject.name = "lossless-hub-android-phase0"

// Pure-Kotlin verdict/parsing logic, unit-tested on the JVM.
include(":core-diag")
// The diagnostics APK: USB DAC detection, direct AudioTrack bit-perfect tests, Media3 spike.
include(":audio-diagnostics")
