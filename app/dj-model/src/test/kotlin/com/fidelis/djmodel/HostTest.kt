package com.fidelis.djmodel

import com.fidelis.dj.DjTrack
import com.fidelis.dj.Features
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gate 9 against the real model host (built from native/model-host) and a tiny random-weights GGUF: loading,
 * grammar-constrained output that always parses, limits, timeouts, crashes and the once-per-session restart.
 * Skipped (with a message) where the host was not built.
 */
class HostTest {
    private val hostPath = System.getProperty("fidelis.modelHost").also {
        // CI builds the host and sets this: the tests must run there, never skip.
        if (it == null && System.getenv("FIDELIS_REQUIRE_HOST") == "1") error("FIDELIS_REQUIRE_HOST is set but no model host was given")
    }
    private val model = File(javaClass.getResource("/tiny-llama.gguf")!!.toURI()).path
    private fun host() = ModelHost { ProcessBuilder(hostPath).start() }

    @Test fun grammar_forced_output_from_a_random_model_always_parses() {
        if (hostPath == null) { println("model host not built: skipped"); return }
        host().use { h ->
            assertEquals(true, h.load(model, 2)["ok"])
            repeat(20) { i ->
                val c = StrictParser.runCatching { constraints(h.generate("sys", "request $i", Grammars.constraints, seed = i)) }
                assertTrue(c.isSuccess || c.exceptionOrNull() is Rejected, "parses or is rejected cleanly")
                // The grammar only allows the schema; values out of range are the parser's job.
                c.exceptionOrNull()?.let { e -> assertTrue(!e.message!!.contains("duplicate"), "the grammar never repeats a field: ${e.message}") }
            }
            var ok = 0
            repeat(10) { i -> if (runCatching { StrictParser.suggestions(h.generate("sys", "ideas $i", Grammars.suggestions, seed = i)) }.isSuccess) ok++ }
            println("tiny model: $ok of 10 suggestion answers parsed")
        }
    }

    @Test fun limits_timeouts_crashes_and_one_restart() {
        if (hostPath == null) return
        host().use { h ->
            h.load(model, 2)
            val free = h.call(mapOf("op" to "generate", "prompt" to "x", "max_tokens" to 10_000), 30_000)
            assertTrue((free["tokens"] as Number).toInt() <= 256, "at most 256 generated tokens")
            // A budget already spent: the host stops with "timeout" instead of generating.
            val slow = h.call(mapOf("op" to "generate", "prompt" to "x", "max_tokens" to 256, "timeout_ms" to -1), 30_000)
            assertEquals("timeout", slow["error"])
            h.kill() // a crash: the next call restarts the process once
            assertEquals(true, h.call(mapOf("op" to "info"), 10_000)["ok"])
            h.kill()
            val e = runCatching { h.call(mapOf("op" to "info"), 10_000) }.exceptionOrNull()
            assertTrue(e is ModelHost.Unavailable, "no second restart in a session: $e")
        }
    }

    @Test fun a_request_through_the_facade_falls_back_cleanly() {
        if (hostPath == null) return
        val dir = kotlin.io.path.createTempDirectory("dm").toFile()
        val bytes = File(model).readBytes()
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val e = ModelEntry("tiny", "Tiny", "SMALL", "llama", "t/t", "F32", 1, "MIT", null, false, false, false, true, 2, 64, bytes.size.toLong(), "a".repeat(40), "tiny.gguf", bytes.size.toLong(), sha)
        val catalog = Catalog("rt", listOf(e))
        val store = ModelStore(dir)
        File(dir, "tiny.gguf").writeBytes(bytes)
        File(dir, "tiny.json").writeText(com.fidelis.analysis.MiniJson.write(mapOf("id" to "tiny", "sha256" to sha, "runtime" to "rt")))
        val dm = DjModel(catalog, store, { host() }, { 8L shl 30 }, windows = false)
        assertEquals(DjModel.Load.Ready, dm.load(e))
        val tracks = (0 until 30).map { DjTrack(it.toLong(), it.toLong(), "T$it", it.toLong(), "A$it", null, false, null, null, null, null, null, Features(80.0 + it * 4, it % 12, it % 2 == 0, it * 3.0, null, null, 2000.0)) }
        val r = dm.request("some instrumental focus music", tracks)
        val msgs = when (r) { is DjModel.Request.Pool -> r.messages; is DjModel.Request.Ordinary -> r.messages }
        assertTrue(msgs.contains(ConstraintSolver.VOCALS_MESSAGE), msgs.toString())
        // Whatever the random model says, the result is a pool honouring parsed constraints, or an ordinary session.
        if (r is DjModel.Request.Pool) assertTrue(r.pool.isNotEmpty())
        dm.unload()
        assertTrue(DjModel(catalog, store, { host() }, { 1L shl 20 }, false).load(e) is DjModel.Load.No, "over the memory budget: no model")
    }
}
