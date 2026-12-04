plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Your Spotify developer app: -PspotifyClientId=... (CI builds with a placeholder; the app then
// reports "no client id" instead of connecting). The redirect URI must be registered in the
// Spotify developer dashboard together with this package name and the signing SHA-1.
val spotifyClientId = (findProperty("spotifyClientId") as String?) ?: ""
val spotifyRedirectUri = (findProperty("spotifyRedirectUri") as String?) ?: "fidelis-spike://callback"

android {
    namespace = "com.fidelis.spotifyremote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fidelis.spotifyremote"
        minSdk = 34
        targetSdk = 36
        versionCode = (findProperty("appVersionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("appVersionName") as String?) ?: "0.0.0-dev"
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"$spotifyClientId\"")
        buildConfigField("String", "SPOTIFY_REDIRECT_URI", "\"$spotifyRedirectUri\"")
    }

    buildFeatures { buildConfig = true }

    // A fixed, NON-SECRET debug key for this spike only, so the SHA-1 registered in the Spotify
    // dashboard matches every build (CI runners would otherwise make a new debug key each run).
    signingConfigs {
        getByName("debug") {
            storeFile = file("spike-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(files("libs/spotify-app-remote-release-0.8.0.aar"))
    // The App Remote SDK serializes its protocol with Gson.
    implementation("com.google.code.gson:gson:2.11.0")
}
