plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("app.cash.sqldelight")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

application {
    mainClass.set("com.fidelis.hub.MainKt")
    applicationName = "fidelis-hub"
}

sqldelight {
    databases {
        create("HubDatabase") {
            packageName.set("com.fidelis.hub.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:2.0.2")
        }
    }
}

val ktor = "3.0.3"
dependencies {
    implementation(project(":library"))
    implementation(project(":acquisition"))
    implementation(project(":hub-api"))
    implementation(project(":hub-control"))
    implementation("app.cash.sqldelight:sqlite-driver:2.0.2")
    implementation("io.ktor:ktor-server-core:$ktor")
    implementation("io.ktor:ktor-server-netty:$ktor")
    implementation("io.ktor:ktor-server-content-negotiation:$ktor")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktor")
    implementation("io.ktor:ktor-server-partial-content:$ktor")
    implementation("io.ktor:ktor-server-auto-head-response:$ktor")
    implementation("io.ktor:ktor-server-status-pages:$ktor")
    implementation("io.ktor:ktor-server-sse:$ktor")
    implementation("io.ktor:ktor-server-conditional-headers:$ktor")
    implementation("io.ktor:ktor-network-tls-certificates:$ktor")
    implementation("net.java.dev.jna:jna-platform:5.15.0")
    implementation("org.slf4j:slf4j-simple:2.0.16")
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.ktor:ktor-client-content-negotiation:$ktor")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test { useJUnit() }

// Ship the Windows service scripts inside the distribution (windows/install-service.ps1).
distributions {
    main {
        contents { from("windows") { into("windows") } }
    }
}
