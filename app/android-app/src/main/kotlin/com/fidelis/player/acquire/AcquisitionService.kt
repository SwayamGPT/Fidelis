package com.fidelis.player.acquire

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
 * Keeps the process alive while downloads run (foreground, type dataSync), with a progress
 * notification. Stops itself when nothing is left to fetch.
 */
class AcquisitionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            AcquireController.refreshDownloads()
            val (n, bytes) = AcquireController.progress()
            if (n == 0) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
            getSystemService(NotificationManager::class.java).notify(ID, notification(n, bytes.first, bytes.second))
            main.postDelayed(this, 2000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Lint misreads the debug-only manifest (src/debug) and misses this service's foregroundServiceType, which the
    // main manifest declares; ForegroundServiceTypeTest checks the attribute instead.
    @SuppressLint("ForegroundServiceType")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val (n, bytes) = AcquireController.progress()
        startForeground(ID, notification(n.coerceAtLeast(1), bytes.first, bytes.second), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        // The service runs transfers only while it holds the lease (a job may hold it instead).
        if (!AcquireController.takeLease(AcquireController.Owner.SERVICE)) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        main.removeCallbacks(tick); main.postDelayed(tick, 1000)
        return START_NOT_STICKY
    }

    private fun notification(n: Int, done: Long, total: Long): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java).putExtra("tab", "downloads"), PendingIntent.FLAG_IMMUTABLE)
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_fidelis)
            .setContentTitle("Downloading $n ${if (n == 1) "track" else "tracks"}")
            .setContentText(if (total > 0) "%.1f of %.1f MB · checked before it reaches your library".format(done / 1e6, total / 1e6) else "Waiting for senders…")
            .setProgress(100, pct, total == 0L)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
    }

    /**
     * Android 15+: the dataSync time limit was reached. Running tasks are paused (their partial data
     * stays), the lease is handed over, and a user-initiated job continues them; if the job cannot be
     * scheduled now (Fidelis not visible), they resume when Fidelis is next opened.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AcquireController.releaseLease(AcquireController.Owner.SERVICE, "handed over to a transfer job")
        TransferJobService.schedule(this, AcquireController.ui.value.mobileDataAllowed, 0)
        main.removeCallbacks(tick)
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() { main.removeCallbacks(tick); super.onDestroy() }

    companion object {
        private const val CHANNEL = "fidelis-downloads"
        private const val ID = 7
        fun ensureRunning(ctx: Context) { runCatching { ctx.startForegroundService(Intent(ctx, AcquisitionService::class.java)) } }
    }
}
