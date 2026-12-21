package com.fidelis.spotify

/**
 * What the Spotify developer dashboard must contain for Fidelis. Spotify has no API for app
 * settings, so the apps show these values to copy once; everything else is automatic.
 */
object SpotifySetup {
    const val DASHBOARD_URL = "https://developer.spotify.com/dashboard"
    const val ANDROID_REDIRECT = "fidelis-player://spotify-auth"
    /** Fixed loopback port so it matches the dashboard entry exactly. */
    const val DESKTOP_PORT = 48219
    const val DESKTOP_REDIRECT = "http://127.0.0.1:$DESKTOP_PORT/callback"
    const val ANDROID_PACKAGE = "com.fidelis.player"

    /** Turns Spotify's terse login errors into what to change in the dashboard. */
    fun explain(error: String?, redirect: String): String? {
        val e = error?.lowercase() ?: return null
        return when {
            "redirect" in e -> "Spotify doesn't know this app's redirect address. In your Spotify dashboard, add the Redirect URI $redirect, save, and try again."
            "invalid_client" in e || "invalid client" in e -> "Spotify doesn't recognise the Client ID. Check the SPOTIFY_CLIENT_ID repository variable (or the ID entered here)."
            "access_denied" in e -> "The Spotify login was cancelled."
            "user not registered" in e || "user_not_registered" in e -> "This Spotify account isn't on the app's allow-list. In development mode, add it under Users Management in the dashboard."
            else -> null
        }
    }
}
