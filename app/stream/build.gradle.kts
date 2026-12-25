plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":codec-flac")) // ByteSource
    api(project(":core-playback")) // the engine's StreamingSource hook (gate 2)
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testFixturesImplementation(kotlin("test"))
}

tasks.test {
    useJUnit()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
    maxHeapSize = "1g"
    // Stress and crash suites scale with this (CI default; the gate report runs larger).
    systemProperty("fidelis.stress.iterations", System.getProperty("fidelis.stress.iterations") ?: "300")
    systemProperty("fidelis.soak.minutes", System.getProperty("fidelis.soak.minutes") ?: "0.25")
    // A long soak must not be cut short by Gradle's own timeouts.
    if (System.getProperty("fidelis.soak.minutes") != null) maxHeapSize = "2g"
    // A long soak prints its summary (rounds, seeks, frames checked, heap) to the CI log.
    if (System.getProperty("fidelis.soak.minutes") != null) testLogging.showStandardStreams = true
}
