package com.fidelis.player.debugtools

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.fidelis.stream.ManualProvider
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.SourceKey
import com.fidelis.stream.StreamController
import java.io.File

/**
 * Debug builds only (never shipped): streams blocks into a stream cache in its own process, reporting the blocks
 * that were made durable, so the instrumented test can kill this process mid-write (a real process death on the
 * device's file system) and check the recovered cache (C4, C15).
 */
class CacheWriterService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val dir = intent?.getStringExtra("dir") ?: return START_NOT_STICKY
        val seed = intent.getLongExtra("seed", 1)
        Thread {
            File(dir).mkdirs()
            // Written whole, then renamed: the test must never see an empty pid file.
            File(dir, "pid.tmp").apply { writeText(android.os.Process.myPid().toString()) }.renameTo(File(dir, "pid"))
            val p = ManualProvider().apply { sizes["a"] = SIZE }
            val c = StreamController(RealFileOps(), File(dir, "cache").path, POLICY, listOf(p))
            c.open("manual", "a")
            val w = p.writer!!
            val e = c.entry(SourceKey("manual", "a"))!!
            val done = ArrayList<Int>()
            for ((n, b) in (0 until w.blockCount).shuffled(java.util.Random(seed)).withIndex()) {
                w.commit(b, p.block("a", b, POLICY.blockSize)); done += b
                if (n % 50 == 49) {
                    e.checkpoint()
                    // The flushed set, replaced atomically (the test reads it after the kill).
                    val tmp = File(dir, "flushed.tmp"); tmp.writeText(done.joinToString(",")); tmp.renameTo(File(dir, "flushed"))
                }
            }
            Thread.sleep(60_000)
        }.start()
        return START_NOT_STICKY
    }

    companion object {
        const val SIZE = 4000L * 4096
        val POLICY = com.fidelis.stream.CachePolicy(blockSize = 4096, quotaBytes = 64L shl 20, reservedMinBytes = 1L shl 20, checkpointBytes = 64 * 1024,
            checkpointNanos = 20_000_000, compactionNanos = Long.MAX_VALUE, diskMarginBytes = 0)
    }
}
