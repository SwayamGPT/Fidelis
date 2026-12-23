package com.fidelis.library

import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.tags.ContainerTagWriter
import com.fidelis.codec.tags.RewriteJournal
import java.io.File
import java.nio.file.FileSystemException
import java.security.MessageDigest

/**
 * Edits the tags of WAV/AIFF files already in the library, crash-consistently:
 * `PREPARED → TEMP_VERIFIED → FILE_REPLACED → DB_COMMITTED`, journalled in `tag_rewrites`.
 * The filesystem and the database are never assumed to have changed together: [reconcile]
 * finishes or discards every unfinished entry by looking at the actual files.
 *
 * Rewrites are serialised (one `.part` at a time) by [permit].
 */
class LibraryTagEditor(
    private val library: Library,
    private val openFiles: OpenFileRegistry,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Overridable so tests can simulate a crash at a given step. */
    internal val crashAfter: (String) -> Unit = {},
) {
    sealed interface Outcome {
        data object Done : Outcome
        /** The file is in use; the edit is journalled and retried by [retryDeferred]. */
        data object Deferred : Outcome
        data class Failed(val reason: String) : Outcome
    }

    private val q get() = library.db.tagRewritesQueries
    private val permit = Any()

    fun edit(fileId: Long, file: File, tags: Map<String, List<String>>): Outcome {
        val json = TagJson.encode(ContainerTagWriterNormalize.of(tags))
        val id = q.transactionWithResult {
            q.insertRewrite(fileId, file.path, ContainerTagWriter.partFile(file).path, json, sha256(json.toByteArray()), 0, clock(), clock())
            q.lastRewriteId().executeAsOne()
        }
        return run(id, file, tags)
    }

    /** Retries edits deferred because their file was open. */
    fun retryDeferred(): List<Outcome> = q.openRewrites().executeAsList().filter { it.deferred == 1L && it.state == "PREPARED" }
        .map { run(it.id, File(it.path), TagJson.decode(it.tags_json)) }

    private fun run(id: Long, file: File, tags: Map<String, List<String>>): Outcome = synchronized(permit) {
        if (openFiles.isOpen(file.path)) { set(id, "PREPARED", deferred = true); return Outcome.Deferred }
        try {
            ContainerTagWriter.rewrite(file, tags, journal = object : RewriteJournal {
                override fun prepared(part: File) { crashAfter("PREPARED") }
                override fun tempVerified(part: File, pcmSha256: String) { set(id, "TEMP_VERIFIED", pcm = pcmSha256); crashAfter("TEMP_VERIFIED") }
                override fun replaced(file: File) { set(id, "FILE_REPLACED"); crashAfter("FILE_REPLACED") }
            })
        } catch (e: FileSystemException) {
            // Windows refuses to replace a file another process has open: wait and retry.
            set(id, "PREPARED", deferred = true, error = e.message)
            return Outcome.Deferred
        } catch (e: Exception) {
            set(id, "ABANDONED", error = e.message)
            return Outcome.Failed(e.message ?: "tag rewrite failed")
        }
        commit(id, q.rewriteById(id).executeAsOne().file_id, file)
        Outcome.Done
    }

    /** Runs at startup, before anything else touches library files. Idempotent. */
    fun reconcile(): Int {
        var n = 0
        for (r in q.openRewrites().executeAsList()) {
            val file = File(r.path); val part = File(r.part_path)
            val tags = TagJson.decode(r.tags_json)
            when (r.state) {
                "PREPARED" -> {
                    part.delete()
                    if (r.deferred == 0L) set(r.id, "ABANDONED", error = "interrupted before the rewrite was verified")
                }
                "TEMP_VERIFIED" -> {
                    if (part.exists()) {
                        val ok = ContainerTagWriter.pcmSha256(part) == r.pcm_sha256 && ContainerTagWriter.tagsApplied(part, tags)
                        if (ok) {
                            java.nio.file.Files.move(part.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                            set(r.id, "FILE_REPLACED"); commit(r.id, r.file_id, file)
                        } else { part.delete(); set(r.id, "ABANDONED", error = "the verified copy did not survive") }
                    } else if (ContainerTagWriter.tagsApplied(file, tags) && ContainerTagWriter.pcmSha256(file) == r.pcm_sha256) {
                        set(r.id, "FILE_REPLACED"); commit(r.id, r.file_id, file)
                    } else set(r.id, "ABANDONED", error = "interrupted before the file was replaced")
                }
                "FILE_REPLACED" -> commit(r.id, r.file_id, file)
            }
            n++
        }
        return n
    }

    /** The database follows the actual file: hash, size and time read from disk now. */
    private fun commit(id: Long, fileId: Long, file: File) {
        val sha = file.inputStream().use { input ->
            val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16)
            while (true) { val r = input.read(buf); if (r <= 0) break; md.update(buf, 0, r) }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        library.db.transaction {
            // If the edit made this file byte-identical to another library file, it becomes its duplicate.
            val owner = library.db.filesQueries.fileBySha(sha).executeAsOneOrNull()?.takeIf { it.id != fileId }
            q.setFileContent(if (owner == null) sha else null, file.length(), file.lastModified(), fileId)
            if (owner != null) library.db.filesQueries.markDuplicate(owner.id, fileId)
            q.setRewriteState("DB_COMMITTED", null, 0, null, clock(), id)
        }
    }

    private fun set(id: Long, state: String, pcm: String? = null, deferred: Boolean = false, error: String? = null) =
        q.setRewriteState(state, pcm, if (deferred) 1 else 0, error, clock(), id)

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Thrown by tests' [crashAfter] to stop a rewrite as a process death would (an Error, so no cleanup runs). */
    class SimulatedCrash : Error()

    companion object {
        /** True when the file is a container this editor handles. */
        fun handles(file: File) = runCatching { ChannelSource.open(file).use { Decoders.sniff(it) } }
            .getOrNull() in setOf(Decoders.Kind.WAV, Decoders.Kind.AIFF)
    }
}

internal object ContainerTagWriterNormalize {
    fun of(tags: Map<String, List<String>>): Map<String, List<String>> {
        val m = sortedMapOf<String, MutableList<String>>()
        tags.forEach { (k, vs) -> vs.filter { it.isNotBlank() }.forEach { m.getOrPut(k.uppercase()) { mutableListOf() } += it.trim() } }
        return m
    }
}

/** Canonical JSON for a tag map: keys sorted, values in order, minimal escaping. */
internal object TagJson {
    fun encode(tags: Map<String, List<String>>): String = tags.toSortedMap().entries.joinToString(",", "{", "}") { (k, vs) ->
        str(k) + ":" + vs.joinToString(",", "[", "]") { str(it) }
    }

    private fun str(s: String) = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\""); c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    fun decode(s: String): Map<String, List<String>> {
        var p = 0
        fun ws() { while (p < s.length && s[p].isWhitespace()) p++ }
        fun expect(c: Char) { ws(); require(p < s.length && s[p] == c) { "bad tag json at $p" }; p++ }
        fun string(): String {
            expect('"')
            val b = StringBuilder()
            while (s[p] != '"') {
                if (s[p] == '\\') {
                    p++
                    when (s[p]) { 'u' -> { b.append(s.substring(p + 1, p + 5).toInt(16).toChar()); p += 4 } else -> b.append(s[p]) }
                } else b.append(s[p])
                p++
            }
            p++
            return b.toString()
        }
        val out = linkedMapOf<String, List<String>>()
        expect('{'); ws()
        if (s[p] == '}') return out
        while (true) {
            val k = string(); expect(':'); expect('[')
            val vs = mutableListOf<String>(); ws()
            if (s[p] != ']') while (true) { vs += string(); ws(); if (s[p] == ',') p++ else break }
            expect(']'); out[k] = vs; ws()
            if (s[p] == ',') p++ else break
        }
        expect('}')
        return out
    }
}
