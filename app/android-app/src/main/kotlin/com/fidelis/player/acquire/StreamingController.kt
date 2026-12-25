package com.fidelis.player.acquire

import android.content.Context
import com.fidelis.playback.QueueItem
import com.fidelis.torrent.stream.StreamingHub
import java.io.File

/**
 * Streaming on the phone (spec §8): one [StreamingHub] for the app (stream cache in app-private storage),
 * fed by the signed-in Soulseek client and the BitTorrent engine. Play buttons turn a result into a
 * queue item; the player shows its state and label.
 */
object StreamingController {
    @Volatile var hub: StreamingHub? = null; private set
    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("streaming", Context.MODE_PRIVATE) }

    @Synchronized fun init(ctx: Context) {
        if (hub != null) return
        app = ctx.applicationContext
        hub = StreamingHub(File(app.filesDir, "stream-cache"), { AcquireController.soulseekClient() }, { TorrentController.service?.streamEngine() },
            prefs.getLong("quota", StreamingHub.DEFAULT_QUOTA), fileOps = com.fidelis.stream.RealFileOps(Fallocate),
            reservedShare = prefs.getFloat("reserved", 0.25f).toDouble())
    }

    fun quota(): Long = prefs.getLong("quota", StreamingHub.DEFAULT_QUOTA)

    /** The cache size (1–20 GB); it applies once the cache is cleared or the app restarts. */
    fun setQuota(bytes: Long) { prefs.edit().putLong("quota", bytes).apply(); hub?.setQuota(bytes) }

    fun clearCache() { hub?.clearCache() }

    fun reservedShare(): Double = prefs.getFloat("reserved", 0.25f).toDouble()
    /** The share kept for the songs playing now and next (C5); applies after Clear or a restart. */
    fun setReservedShare(share: Double) { prefs.edit().putFloat("reserved", share.toFloat()).apply(); hub?.setReservedShare(share) }

    /** A Soulseek file as a queue item to play now, or null when streaming is not ready. */
    fun soulseekItem(user: String, path: String, size: Long, bitrateKbps: Int?, durationSec: Int?, title: String, artist: String, album: String): QueueItem? =
        hub?.soulseek(user, path, size, bitrateKbps, durationSec, title, artist, album)
}
