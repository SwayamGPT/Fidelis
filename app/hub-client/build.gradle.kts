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

// The phone's side of the hub: pinned HTTPS (HttpsURLConnection, so it runs on Android), sync,
// Range streaming, offline copies, playback resolution.
dependencies {
    api(project(":hub-api"))
    api(project(":codec-flac"))
    testImplementation(project(":hub-server"))
    testImplementation(project(":library"))
    testImplementation(project(":acquisition"))
    testImplementation("io.ktor:ktor-server-netty:3.0.3")
    testImplementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test { useJUnit() }
