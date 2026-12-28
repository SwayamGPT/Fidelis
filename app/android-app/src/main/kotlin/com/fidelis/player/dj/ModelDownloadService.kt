package com.fidelis.player.dj

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.fidelis.player.MainActivity
import com.fidelis.player.R

/**
 * Keeps the DJ model download alive while Fidelis is in the background (foreground, type dataSync), with a
 * progress notification. Without it Android cut the connection when the user left the app ("Software caused
 * connection abort"). It stops itself when the download ends.
 */
class ModelDownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val u = DjModelController.ui.value
            if (u.downloading == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
            getSystemService(NotificationManager::class.java).notify(ID, notification(u.progress, u.downloadNote))
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Lint misreads the debug-only manifest (src/debug) and misses this service's foregroundServiceType, which the
    // main manifest declares; ForegroundServiceTypeTest checks the attribute instead.
    @SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "DJ model download", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification(DjModelController.ui.value.progress, null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        main.removeCallbacks(tick); main.postDelayed(tick, 1000)
        return START_NOT_STICKY
    }

    private fun notification(progress: Float, note: String?): Notification {
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pct = (progress * 100).toInt()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_fidelis)
            .setContentTitle("Downloading the DJ model")
            .setContentText(note ?: "$pct % · checked before it is used")
            .setProgress(100, pct, false)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
    }

    /** Android 15+: the dataSync time limit. The partial file stays; Download again continues where it stopped. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        DjModelController.cancelDownload()
        main.removeCallbacks(tick); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() { main.removeCallbacks(tick); super.onDestroy() }

    companion object {
        private const val CHANNEL = "fidelis-dj-model"
        private const val ID = 9
        fun start(ctx: Context) { runCatching { ctx.startForegroundService(Intent(ctx, ModelDownloadService::class.java)) } }
    }
}
