plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// Pure Kotlin: no decoder, no playback, no Android. Input is integer PCM through PcmInput.
dependencies {
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    maxHeapSize = "1g"
    // Regenerating the pinned resampler table (once, by hand): -Dfidelis.analysis.writeChecksums=<file>
    System.getProperty("fidelis.analysis.writeChecksums")?.let { systemProperty("fidelis.analysis.writeChecksums", it) }
    System.getProperty("fidelis.analysis.writeGolden")?.let { systemProperty("fidelis.analysis.writeGolden", it) }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
