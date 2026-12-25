val appRemoteAar = file("libs/spotify-app-remote-release-0.8.0.aar")

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    // Final application id is fixed before the first public release (trademark check pending).
    namespace = "com.fidelis.player"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fidelis.player"
        // Bit-perfect USB output (AudioMixerAttributes) needs Android 14.
        minSdk = 34
        targetSdk = 36
        versionCode = (findProperty("appVersionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("appVersionName") as String?) ?: "0.0.0-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Optional default for the Spotify Client ID (the user can also enter it in the app).
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"${(findProperty("spotifyClientId") as String?) ?: ""}\"")
    }

    val releaseKeystore = System.getenv("FIDELIS_KEYSTORE_PATH")
    val releaseSigning = listOf(
        releaseKeystore,
        System.getenv("FIDELIS_KEYSTORE_PASSWORD"),
        System.getenv("FIDELIS_KEY_ALIAS"),
        System.getenv("FIDELIS_KEY_PASSWORD"),
    ).all { !it.isNullOrBlank() }

    signingConfigs {
        if (releaseSigning) {
            create("release") {
                storeFile = file(releaseKeystore!!)
                storePassword = System.getenv("FIDELIS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FIDELIS_KEY_ALIAS")
                keyPassword = System.getenv("FIDELIS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = false
            if (releaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    // Direct USB transport (native usbfs code, src/main/cpp).
    ndkVersion = "27.2.12479018"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    defaultConfig { ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") + listOfNotNull((findProperty("emulatorAbi") as String?)) } }
    // The DJ model host (an executable shipped as libfidelis_model_host.so) must be extracted to run.
    packaging { jniLibs { useLegacyPackaging = true } }
    // C15: the streaming core's own suite (reads, generations, cancellation, deadlines, identity, durability,
    // accounting) also runs on Android, as instrumented tests on the emulator.
    sourceSets.getByName("androidTest").java.srcDir("../stream/src/test/kotlin")
    // The tiny test model (dj-model's test resource) for the model-process test.
    sourceSets.getByName("androidTest").assets.srcDir("../dj-model/src/test/resources")

    // Spotify App Remote (not on Maven Central): compiled in only when ./fetch-spotify-sdk.sh has
    // downloaded the AAR (CI does). Without it Spotify is controlled through Connect.
    if (appRemoteAar.exists()) sourceSets.getByName("main").java.srcDir("src/appremote/kotlin")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core-playback"))
    implementation(project(":library"))
    implementation(project(":dj")) // the deterministic DJ (off by default): listening signals, analysis, sessions
    implementation(project(":spotify"))
    implementation(project(":hub-client"))
    implementation(project(":netsource")) // Subsonic (original files), WebDAV, SMB
    implementation(project(":cast")) // DLNA/UPnP casting
    implementation(project(":design")) // design system: tokens, palettes, contrast
    implementation(project(":update")) // updates from GitHub Releases (SHA-256 verified)
    implementation(project(":acquisition")) // built-in Soulseek search, downloads and sharing
    // BitTorrent (experimental): the engine over JNI (libfidelis_torrent.so, arm64-v8a); JNA is desktop-only.
    implementation(project(":torrent")) { exclude(group = "net.java.dev.jna") }
    if (appRemoteAar.exists()) {
        implementation(files(appRemoteAar))
        implementation("com.google.code.gson:gson:2.11.0") // App Remote's protocol serializer
    }
    implementation("app.cash.sqldelight:android-driver:2.0.2")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
    // Instrumented durability test (C15): a debug-only cache writer process, killed by the test.
    debugImplementation(testFixtures(project(":stream")))
    androidTestImplementation(testFixtures(project(":stream")))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation(kotlin("test"))
    androidTestImplementation(kotlin("test-junit"))
    androidTestImplementation(project(":dj-model"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

// Theme screenshot matrix on the JVM (opt-in: -Pscreenshots; see the root build file).
if (project.hasProperty("screenshots")) {
    apply(plugin = "app.cash.paparazzi")
    android.sourceSets["test"].kotlin.srcDir("src/screenshotTest/kotlin")
}

// The stream suite in androidTest uses the stream module's internal test hooks: the module is a Kotlin friend of
// the instrumented-test compilation only (never of the app).
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().matching { it.name.contains("AndroidTest") }.configureEach {
    val stream = project(":stream").layout.buildDirectory
    compilerOptions.freeCompilerArgs.add("-Xfriend-paths=${stream.get().dir("libs").file("stream.jar").asFile.path},${stream.get().dir("classes/kotlin/main").asFile.path}")
}
