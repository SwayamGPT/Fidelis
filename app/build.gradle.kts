// Android theme screenshots (Paparazzi) are opt-in: -Pscreenshots (CI runs them and uploads the images).
buildscript {
    if (project.hasProperty("screenshots")) {
        repositories { mavenCentral(); google() }
        // Keep the project's own Kotlin Gradle plugin (2.0.21): Paparazzi's would replace it and break compilation.
        dependencies { classpath("app.cash.paparazzi:paparazzi-gradle-plugin:2.0.0-alpha02") { exclude(group = "org.jetbrains.kotlin") } }
    }
}

plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("org.jetbrains.compose") version "1.7.3" apply false
    id("app.cash.sqldelight") version "2.0.2" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}
