package com.fidelis.player

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fidelis.player.debugtools.CacheWriterService
import com.fidelis.stream.EntrySource
import com.fidelis.stream.ManualProvider
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.SourceKey
import com.fidelis.stream.StreamController
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C4 / C15 on Android: a writer process streams into the stream cache on the device's own file system and is
 * killed (SIGKILL) at a random moment; the cache then recovers with every flushed block present and every present
 * block correct. Repeated across runs.
 */
@RunWith(AndroidJUnit4::class)
class CacheProcessKillTest {
    @Test fun a_killed_writer_process_leaves_a_consistent_cache() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val rnd = java.util.Random(11)
        val fs = runCatching { File("/proc/mounts").readLines().firstOrNull { it.split(" ").getOrNull(1) == "/data" }?.split(" ")?.getOrNull(2) }.getOrNull()
        println("cache kill test: /data is ${fs ?: "unknown"}")
        repeat(8) { run ->
            val dir = File(ctx.filesDir, "killtest-$run").apply { deleteRecursively(); mkdirs() }
            ctx.startService(Intent(ctx, CacheWriterService::class.java).putExtra("dir", dir.path).putExtra("seed", run.toLong()))
            val pidFile = File(dir, "pid")
            val until = System.currentTimeMillis() + 20_000
            var pid: Int? = null
            while (pid == null && System.currentTimeMillis() < until) { pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull(); if (pid == null) Thread.sleep(20) }
            assertTrue("run $run: the writer process started", pid != null)
            pid!!
            Thread.sleep(300L + rnd.nextInt(900))
            android.os.Process.killProcess(pid)
            val gone = System.currentTimeMillis() + 10_000
            while (File("/proc/$pid").exists() && System.currentTimeMillis() < gone) Thread.sleep(20)
            assertTrue("run $run: the writer process ended", !File("/proc/$pid").exists())
            val flushed = File(dir, "flushed").takeIf { it.isFile }?.readText()?.split(',')?.filter { it.isNotBlank() }?.map { it.toInt() }?.toSet() ?: emptySet()
            val p = ManualProvider().apply { sizes["a"] = CacheWriterService.SIZE }
            val c = StreamController(RealFileOps(), File(dir, "cache").path, CacheWriterService.POLICY, listOf(p))
            c.checkInvariants()
            val e = c.entry(SourceKey("manual", "a"))
            if (e == null) { assertTrue("run $run: entry lost after flushes", flushed.isEmpty()); c.close(); return@repeat }
            val bits = e.bitmap()
            for (b in flushed) assertTrue("run $run: flushed block $b lost", bits[b])
            val src = EntrySource(e)
            var i = bits.nextSetBit(0); var checked = 0
            while (i >= 0) {
                val exp = p.block("a", i, CacheWriterService.POLICY.blockSize); val got = ByteArray(exp.size)
                src.read(i.toLong() * CacheWriterService.POLICY.blockSize, got, 0, got.size)
                assertTrue("run $run: block $i wrong after the kill", exp.contentEquals(got))
                checked++; i = bits.nextSetBit(i + 1)
            }
            println("cache kill test: run $run: ${flushed.size} flushed blocks kept, $checked present blocks correct")
            c.close()
        }
    }
}
