package com.fidelis.player.acquire

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.fidelis.player.MainActivity
import com.fidelis.player.R

/**
 * A User-Initiated Data Transfer job (Android 14+) for long transfers: BitTorrent, and Soulseek work
 * handed over when the dataSync foreground service reaches its Android 15 time limit.
 *
 * - Started only while Fidelis is visible (a user action), with the notification Android requires.
 * - An OS stop (quota, conditions) persists state and asks to be rescheduled: "Paused by Android".
 * - A stop from the system Task Manager is the user's decision: not rescheduled, "Stopped by you",
 *   resumed only when the user presses Resume in Fidelis.
 * - Only the job's lease holder runs transfers (see [AcquireController.takeLease]), so the service and
 *   the job never run the same task at once.
 */
class TransferJobService : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private var params: JobParameters? = null

    private val tick = object : Runnable {
        override fun run() {
            val p = params ?: return
            AcquireController.refreshDownloads(); TorrentController.refresh()
            val (n, bytes) = AcquireController.progress()
            if (n == 0) { finish(p); return }
            runCatching { setNotification(p, ID, notification(n, bytes.first, bytes.second), JOB_END_NOTIFICATION_POLICY_REMOVE) }
            main.postDelayed(this, 2000)
        }
    }

    override fun onStartJob(p: JobParameters): Boolean {
        params = p
        TorrentController.init(this); AcquireController.init(this)
        val (n, bytes) = AcquireController.progress()
        setNotification(p, ID, notification(n.coerceAtLeast(1), bytes.first, bytes.second), JOB_END_NOTIFICATION_POLICY_REMOVE)
        AcquireController.takeLease(AcquireController.Owner.JOB)
        TorrentController.setJobRunning(true)
        TorrentController.setStopped(byUser = false, byAndroid = false)
        main.postDelayed(tick, 1000)
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean {
        main.removeCallbacks(tick)
        params = null
        TorrentController.setJobRunning(false)
        AcquireController.releaseLease(AcquireController.Owner.JOB, "paused")
        val byUser = p.stopReason == JobParameters.STOP_REASON_USER
        TorrentController.setStopped(byUser = byUser, byAndroid = !byUser)
        return !byUser // reschedule after a system stop; never after the user's
    }

    private fun finish(p: JobParameters) {
        main.removeCallbacks(tick)
        params = null
        TorrentController.setJobRunning(false)
        AcquireController.releaseLease(AcquireController.Owner.JOB, null)
        jobFinished(p, false)
    }

    private fun notification(n: Int, done: Long, total: Long): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transfers", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java).putExtra("tab", "downloads"), PendingIntent.FLAG_IMMUTABLE)
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_fidelis)
            .setContentTitle("Transferring $n ${if (n == 1) "track" else "tracks"}")
            .setContentText(if (total > 0) "%.1f of %.1f MB · checked before it reaches your library".format(done / 1e6, total / 1e6) else "Connecting…")
            .setProgress(100, pct, total == 0L)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "fidelis-transfers"
        private const val ID = 8
        const val JOB_ID = 4711

        /**
         * Schedules the job. Must be called while Fidelis is visible (user-initiated jobs require it);
         * otherwise the tasks stay paused until Fidelis is next opened.
         */
        fun schedule(ctx: Context, mobileData: Boolean, bytes: Long): Boolean {
            val js = ctx.getSystemService(JobScheduler::class.java)
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, TransferJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(if (mobileData) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
                .setEstimatedNetworkBytes(bytes.coerceAtLeast(0), 0)
                .build()
            return runCatching { js.schedule(info) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
        }
    }
}
