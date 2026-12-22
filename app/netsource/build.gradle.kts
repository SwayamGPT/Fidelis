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
    api(project(":codec-flac"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // SMB2/3 client (Apache-2.0).
    implementation("com.hierynomus:smbj:0.13.0")
    // HTTP (any method, e.g. WebDAV PROPFIND; Apache-2.0), on Android and Windows alike.
    api("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.ktor:ktor-network-tls-certificates:3.0.3")
}

tasks.test { useJUnit() }
