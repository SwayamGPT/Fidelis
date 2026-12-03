plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.losslesshub.diag"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.losslesshub.diag"
        // AudioMixerAttributes / bit-perfect mixer APIs are API 34+.
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-phase0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

val media3Version = "1.11.1"

dependencies {
    implementation(project(":core-diag"))
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.core:core-ktx:1.13.1")
}
