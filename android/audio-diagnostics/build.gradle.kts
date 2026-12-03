plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fidelis.diag"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fidelis.diag"
        // AudioMixerAttributes / bit-perfect mixer APIs are API 34+.
        minSdk = 34
        targetSdk = 36
        // CI passes -PappVersionCode=<run number> and -PappVersionName=<tag without "v">.
        versionCode = (findProperty("appVersionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("appVersionName") as String?) ?: "0.0.0-dev"
    }

    // Release signing comes only from the environment (GitHub secrets in CI). Without all four
    // variables the release build type stays unsigned, and CI refuses to publish it.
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
        debug {
            isMinifyEnabled = false
        }
        release {
            // Diagnostics spike: no shrinking, nothing to gain and Media3 is easier to debug unshrunk.
            isMinifyEnabled = false
            if (releaseSigning) signingConfig = signingConfigs.getByName("release")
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
