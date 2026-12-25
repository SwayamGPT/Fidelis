package com.fidelis.player

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fidelis.djmodel.Grammars
import com.fidelis.djmodel.ModelHost
import com.fidelis.djmodel.Rejected
import com.fidelis.djmodel.StrictParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * C12 / C15 on Android: the model runs in its own process (the shipped host executable), answers through the
 * grammar, and a crash there (SIGKILL) never takes the app down: the client restarts it once. Closing it ends
 * the process, so its memory is fully reclaimed.
 */
@RunWith(AndroidJUnit4::class)
class ModelHostProcessTest {
    @Test fun the_model_runs_isolated_and_survives_a_kill_by_restarting_once() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val host = File(ctx.applicationInfo.nativeLibraryDir, "libfidelis_model_host.so")
        assumeTrue("the model host is not in this APK's ABI", host.canExecute())
        val model = File(ctx.cacheDir, "tiny-llama.gguf")
        InstrumentationRegistry.getInstrumentation().context.assets.open("tiny-llama.gguf").use { i -> model.outputStream().use { i.copyTo(it) } }
        val pids = ArrayList<Int>()
        ModelHost {
            ProcessBuilder(host.path).start().also { p -> Regex("pid=(\\d+)").find(p.toString())?.groupValues?.get(1)?.toInt()?.let { synchronized(pids) { pids += it } } }
        }.use { h ->
            val t0 = System.nanoTime()
            assertEquals(true, h.load(model.path, 2)["ok"])
            val out = h.generate("sys", "something upbeat", Grammars.constraints, maxTokens = 64)
            println("model host test: loaded and answered in ${(System.nanoTime() - t0) / 1_000_000} ms: $out")
            val parsed = runCatching { StrictParser.constraints(out) }
            assertTrue("parses or is rejected cleanly", parsed.isSuccess || parsed.exceptionOrNull() is Rejected)
            val first = synchronized(pids) { pids.single() }
            assertNotEquals("the model is not in the app's process", android.os.Process.myPid(), first)
            Os.kill(first, OsConstants.SIGKILL) // a crash in the model process
            Thread.sleep(300)
            assertTrue("the model process is gone", !File("/proc/$first").exists())
            assertEquals("the client restarts it once", true, h.call(mapOf("op" to "info"), 15_000)["ok"])
            val second = synchronized(pids) { pids.last() }
            assertNotEquals(first, second)
            h.close()
            val end = System.currentTimeMillis() + 5_000
            while (File("/proc/$second").exists() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("unloading ends the process (memory reclaimed)", !File("/proc/$second").exists())
            println("model host test: pid $first killed, restarted as $second, ended on unload; the app process ${android.os.Process.myPid()} was unaffected")
        }
        model.delete()
    }
}
