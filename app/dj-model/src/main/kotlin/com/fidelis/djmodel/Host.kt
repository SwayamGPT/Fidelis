package com.fidelis.djmodel

import com.fidelis.analysis.MiniJson
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The client of the model host (C12): a separate process speaking length-prefixed JSON. A crash, an
 * out-of-memory or a kill there never touches playback: the app sees "model unavailable" and restarts the
 * process at most once a session. Unloading is ending the process.
 */
class ModelHost(private val start: () -> Process) : AutoCloseable {
    private var proc: Process? = null
    private var restarts = 0
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "fidelis-model-host").apply { isDaemon = true } }
    @Volatile var loadedModel: String? = null; private set

    class Unavailable(why: String) : Exception(why)

    @Synchronized private fun ensure(): Process {
        proc?.takeIf { it.isAlive }?.let { return it }
        if (proc != null) {
            if (restarts >= 1) throw Unavailable("the model stopped and was already restarted once this session")
            restarts++
        }
        loadedModel = null
        return start().also { proc = it }
    }

    @Synchronized fun call(req: Map<String, Any?>, timeoutMs: Long): Map<*, *> {
        val p = ensure()
        val f = io.submit<Map<*, *>> {
            write(p.outputStream, MiniJson.write(req))
            MiniJson.parse(read(p.inputStream) ?: throw Unavailable("the model process ended")) as Map<*, *>
        }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.TimeoutException) { f.cancel(true); kill(); throw Unavailable("the model did not answer in time") }
        catch (e: java.util.concurrent.ExecutionException) { kill(); throw Unavailable(e.cause?.message ?: "the model process failed") }
    }

    fun load(path: String, threads: Int, timeoutMs: Long = 120_000): Map<*, *> {
        val r = call(mapOf("op" to "load", "model" to path, "n_ctx" to Admission.CONTEXT, "threads" to threads), timeoutMs)
        if (r["ok"] == true) loadedModel = path
        return r
    }

    /** Generates with [grammar]; returns the text, or throws [Unavailable]. The caller validates it (C13). */
    fun generate(system: String, user: String, grammar: String, maxTokens: Int = 256, timeoutMs: Long = 20_000, seed: Int = 1): String {
        val r = call(mapOf("op" to "generate", "messages" to listOf(mapOf("role" to "system", "content" to system), mapOf("role" to "user", "content" to user)),
            "grammar" to grammar, "max_tokens" to minOf(maxTokens, 256), "timeout_ms" to timeoutMs, "seed" to seed), timeoutMs + 5_000)
        if (r["ok"] != true) throw Unavailable(r["error"] as? String ?: "generation failed")
        return r["text"] as? String ?: ""
    }

    /** Ends the process now and waits for it, so the next call sees it gone (and restarts it, once). */
    @Synchronized fun kill() { proc?.let { it.destroyForcibly(); it.waitFor(5, TimeUnit.SECONDS) }; loadedModel = null }

    /** Unload = end the process (its memory is fully reclaimed). */
    @Synchronized override fun close() {
        proc?.let { p -> runCatching { if (p.isAlive) { write(p.outputStream, "{\"op\":\"quit\"}") } }; p.waitFor(2, TimeUnit.SECONDS); p.destroyForcibly() }
        proc = null; loadedModel = null
    }

    companion object {
        fun write(o: OutputStream, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            o.write(byteArrayOf(b.size.toByte(), (b.size shr 8).toByte(), (b.size shr 16).toByte(), (b.size shr 24).toByte()))
            o.write(b); o.flush()
        }
        fun read(i: InputStream): String? {
            val h = i.readNBytes(4); if (h.size < 4) return null
            val n = (h[0].toInt() and 0xff) or ((h[1].toInt() and 0xff) shl 8) or ((h[2].toInt() and 0xff) shl 16) or ((h[3].toInt() and 0xff) shl 24)
            require(n in 0..(8 shl 20)) { "a reply is too large" }
            val b = i.readNBytes(n); if (b.size < n) return null
            return String(b, Charsets.UTF_8)
        }
    }
}
