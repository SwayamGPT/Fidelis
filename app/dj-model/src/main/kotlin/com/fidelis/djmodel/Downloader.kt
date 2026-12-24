package com.fidelis.djmodel

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The model download (C12): disk space checked before every start and every resume; resumable to a temp file;
 * final length and SHA-256 verified, then the GGUF header, before an atomic rename. A working model is never
 * replaced by an incomplete one. Orphaned temp files are deleted at start-up; removing a model also deletes
 * temp files, partial downloads and any cache.
 */
class ModelStore(
    val dir: File,
    private val open: (url: String, from: Long) -> HttpURLConnection = { u, from ->
        (URL(u).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Fidelis (+https://github.com/SwayamGPT/Fidelis)")
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }
    },
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    init { dir.mkdirs() }
    private fun model(e: ModelEntry) = File(dir, "${e.id}.gguf")
    private fun temp(e: ModelEntry) = File(dir, "${e.id}.gguf.part")
    private fun meta(e: ModelEntry) = File(dir, "${e.id}.json")
    private fun failed() = File(dir, "load-failures.txt")

    /** Start-up: temp files of models no longer being downloaded are removed (C12). */
    fun cleanOrphans(active: Set<String> = emptySet()) {
        dir.listFiles()?.filter { it.name.endsWith(".part") && it.name.removeSuffix(".gguf.part") !in active }?.forEach { it.delete() }
    }

    enum class State { NOT_INSTALLED, PARTIAL, INSTALLED, NEEDS_UPDATE }

    /** INSTALLED only when the file matches the catalogue pin and was downloaded for this runtime. */
    fun state(e: ModelEntry, runtimeCommit: String): State {
        val m = model(e)
        if (!m.isFile) return if (temp(e).isFile) State.PARTIAL else State.NOT_INSTALLED
        val info = runCatching { com.fidelis.analysis.MiniJson.parse(meta(e).readText()) as Map<*, *> }.getOrNull()
        return if (info?.get("sha256") == e.sha256 && info?.get("runtime") == runtimeCommit) State.INSTALLED else State.NEEDS_UPDATE
    }

    fun path(e: ModelEntry) = model(e)

    class NotEnoughSpace(val need: Long, val have: Long) : IOException("not enough free space: ${need shr 20} MB needed, ${have shr 20} MB free")

    /**
     * Downloads (or resumes) [e]. [progress] gets (bytes, total). [cancelled] stops between chunks (the temp file
     * is kept for a resume). Throws on any failure; the installed model, if any, is untouched until success.
     */
    fun download(e: ModelEntry, runtimeCommit: String, progress: (Long, Long) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }) {
        require(e.pinned) { "${e.name} is not pinned in this build" }
        val total = e.size!!
        val t = temp(e)
        var have = if (t.isFile) t.length() else 0L
        if (have > total) { t.delete(); have = 0 }
        // Space for the rest, plus a margin; checked before every start and resume.
        val need = total - have + (64L shl 20)
        val free = usableSpace(dir)
        if (free < need) throw NotEnoughSpace(need, free)
        if (have < total) {
            val c = open(e.url, have)
            try {
                val code = c.responseCode
                if (have > 0 && code == 200) { have = 0 } // the server ignored the range: start over
                else if (code != 200 && code != 206) throw IOException("HTTP $code")
                RandomAccessFile(t, "rw").use { out ->
                    out.setLength(have); out.seek(have)
                    c.inputStream.use { input ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            if (cancelled()) throw IOException("cancelled")
                            val n = input.read(buf); if (n < 0) break
                            if (have + n > total) throw IOException("the server sent more than the pinned size")
                            out.write(buf, 0, n); have += n; progress(have, total)
                        }
                    }
                    out.fd.sync()
                }
            } finally { c.disconnect() }
        }
        if (t.length() != total) throw IOException("incomplete: ${t.length()} of $total bytes (it will resume)")
        val sha = sha256(t)
        if (sha != e.sha256) { t.delete(); throw IOException("the file does not match its pinned SHA-256") }
        val h = runCatching { GgufHeader.read(t) }.getOrElse { t.delete(); throw IOException("not a usable GGUF file: ${it.message}") }
        if (h.architecture != e.family) { t.delete(); throw IOException("unexpected architecture ${h.architecture} (expected ${e.family})") }
        // Atomic replacement: the new model takes the name only now; metadata after the file.
        java.nio.file.Files.move(t.toPath(), model(e).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        meta(e).writeText(com.fidelis.analysis.MiniJson.write(mapOf("id" to e.id, "sha256" to sha, "size" to total, "runtime" to runtimeCommit, "revision" to e.revision)))
    }

    /** Settings → remove: the model, its temp and partial files, metadata and any cache. */
    fun remove(e: ModelEntry) {
        listOf(model(e), temp(e), meta(e), File(dir, "${e.id}.cache")).forEach { if (it.isDirectory) it.deleteRecursively() else it.delete() }
    }

    /** "Remove model data": every model file, temp, cache and remembered failure. */
    fun removeAll() { dir.listFiles()?.forEach { if (it.isDirectory) it.deleteRecursively() else it.delete() } }

    // A failed load is remembered for that model and runtime (C12).
    fun rememberFailure(e: ModelEntry, runtime: String) { failed().appendText("${e.id} ${e.sha256} $runtime\n") }
    fun failedBefore(e: ModelEntry, runtime: String) = failed().isFile && failed().readLines().any { it == "${e.id} ${e.sha256} $runtime" }

    companion object {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
