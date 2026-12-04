package com.fidelis.player.spotify

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.fidelis.player.MainActivity
import com.fidelis.player.service.PlayerService

/** Receives fidelis-player://spotify-auth?code=…&state=… and hands it to the service. */
class SpotifyAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.data?.let { PlayerService.pendingSpotifyRedirect = it }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
