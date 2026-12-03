plugins {
    kotlin("jvm") version "2.0.21"
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.15.0")
    implementation("org.jflac:jflac-codec:1.5.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

application {
    mainClass.set("com.fidelis.spike.MainKt")
    applicationName = "fidelis-spike"
}

// Native engine location: -PnativeDir=<dir containing fidelis_audio.dll / libfidelis_audio.so>.
// Defaults to the Rust crate's release output for the host OS.
val nativeDir = (findProperty("nativeDir") as String?)
    ?: rootDir.resolve("../fidelis-audio/target/release").absolutePath

tasks.test {
    useJUnit()
    systemProperty("jna.library.path", nativeDir)
    environment("FIDELIS_AUDIO_BACKEND", "null")
    testLogging { events("passed", "failed"); showStandardStreams = true }
}

tasks.named<JavaExec>("run") {
    systemProperty("jna.library.path", nativeDir)
}

// Bundle the native library into the distribution's lib/ folder so the zip runs anywhere.
distributions {
    main {
        contents {
            from(nativeDir) {
                include("fidelis_audio.dll", "libfidelis_audio.so", "libfidelis_audio.dylib")
                into("lib")
            }
        }
    }
}
tasks.named<CreateStartScripts>("startScripts") {
    defaultJvmOpts = listOf("-Djna.library.path=__APP_HOME__/lib")
    doLast {
        unixScript.writeText(unixScript.readText().replace("__APP_HOME__", "'\"\$APP_HOME\"'"))
        windowsScript.writeText(windowsScript.readText().replace("__APP_HOME__", "%APP_HOME%"))
    }
}
