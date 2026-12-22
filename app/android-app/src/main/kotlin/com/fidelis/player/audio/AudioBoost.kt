package com.fidelis.player.audio

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process

/**
 * Keeps playback threads running smoothly on a busy or slow phone:
 *  - urgent-audio priority for the engine and decode threads from the moment they start (before,
 *    it was raised only after the engine had already fallen behind once);
 *  - an Android performance hint session (ADPF): the threads report how long each decode took
 *    against a budget, so the system raises CPU speed before audio runs late instead of after.
 * Only scheduling and CPU speed change; the audio itself is untouched.
 */
object AudioBoost {
    private val tids = LinkedHashSet<Int>()
    @Volatile private var session: PerformanceHintManager.Session? = null
    private var target = 0L
    @Volatile private var app: Context? = null
    @Volatile var hinting = false; private set

    fun init(ctx: Context) { app = ctx.applicationContext }

    /** Called first on each audio thread. */
    fun onAudioThread() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val tid = Process.myTid()
        synchronized(this) {
            tids += tid
            // Decode threads come and go per track: keep the newest few.
            while (tids.size > 4) tids.remove(tids.first())
            val s = session
            if (s != null) {
                if (runCatching { s.setThreads(tids.toIntArray()) }.isFailure) { runCatching { s.close() }; session = null; tids.retainAll(setOf(tid)) }
            }
            if (session == null) session = runCatching {
                app?.getSystemService(PerformanceHintManager::class.java)?.createHintSession(tids.toIntArray(), 10_000_000L)
            }.getOrNull()
            hinting = session != null
        }
    }

    /** One decode took [workNs] and produced [audioNs] of audio. The budget is a quarter of the audio's length. */
    fun report(workNs: Long, audioNs: Long) {
        val s = session ?: return
        val want = (audioNs / 4).coerceIn(2_000_000L, 50_000_000L)
        runCatching {
            if (kotlin.math.abs(want - target) > target / 4) { s.updateTargetWorkDuration(want); target = want }
            s.reportActualWorkDuration(workNs.coerceAtLeast(1))
        }
    }
}
