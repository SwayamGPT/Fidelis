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

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core-playback"))
    implementation(project(":library"))
    implementation("app.cash.sqldelight:android-driver:2.0.2")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
