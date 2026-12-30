import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":desktop-core")) // the engine side; this module is only the Compose UI
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("net.java.dev.jna:jna-platform:5.15.0") // Windows accent colour and dark mode (theme)
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

// Native engine: -PnativeDir=<dir containing fidelis_audio.dll / libfidelis_audio.so>.
// Defaults to the Rust crate's release output; tests that need it are skipped when it is absent.
val nativeDir = (findProperty("nativeDir") as String?)
    ?: rootDir.resolve("../windows/fidelis-audio/target/release").absolutePath

tasks.test {
    useJUnit()
    systemProperty("jna.library.path", nativeDir)
    // Never touch a real audio device from tests.
    environment("FIDELIS_AUDIO_BACKEND", "null")
    testLogging { events("passed", "skipped", "failed") }
}

// MSI versions must be numeric MAJOR.MINOR.BUILD.
val appVersion = ((findProperty("appVersionName") as String?) ?: "0.1.0").substringBefore('-').let {
    if (Regex("""\d+\.\d+\.\d+""").matches(it)) it else "0.1.0"
}

compose.desktop {
    application {
        mainClass = "com.fidelis.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8")
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Fidelis"
            packageVersion = appVersion
            description = "Fidelis: bit-perfect player"
            vendor = "Fidelis"
            // CI copies fidelis_audio.dll into native/windows/ before packaging (gitignored).
            appResourcesRootDir.set(layout.projectDirectory.dir("native"))
            modules("java.prefs", "jdk.unsupported", "java.net.http", "java.sql")
            windows {
                menuGroup = "Fidelis"
                // App icon: installer, Start menu entry, desktop shortcut and the exe.
                iconFile.set(project.file("icons/fidelis.ico"))
                perUserInstall = true
                // Fixed so later versions upgrade in place.
                upgradeUuid = "6f1f3f2e-4f6b-4d55-9a37-2b8b0f6c1d2a"
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") systemProperty("jna.library.path", nativeDir)
}
