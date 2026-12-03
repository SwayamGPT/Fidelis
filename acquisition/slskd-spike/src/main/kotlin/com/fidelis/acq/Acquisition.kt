package com.fidelis.acq

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

/** States from docs/architecture.md (Acquisition). */
enum class AcqState {
    Searching, CandidatesFound, AwaitingSelection, Downloading, Verifying, MetadataMatching, Importing, Available,
    NotFound, Rejected, Failed,
}

/** Import journal steps, in order. Recovery resumes from the last one recorded. */
enum class JournalStep { Downloaded, Verified, Metadata, Promoted, DbCommitted, Complete }

@Serializable
data class JournalEntry(val importId: String, val step: String, val at: String, val detail: Map<String, String> = emptyMap())

/** Append-only JSON-lines journal; each line is flushed and fsynced before the step is acted on. */
class ImportJournal(private val file: File) {
    private val json = Json { encodeDefaults = true }
    init { file.parentFile?.mkdirs() }

    fun record(importId: String, step: JournalStep, detail: Map<String, String> = emptyMap()) {
        val line = json.encodeToString(JournalEntry(importId, step.name, Instant.now().toString(), detail)) + "\n"
        java.io.FileOutputStream(file, true).use { out -> out.write(line.toByteArray()); out.fd.sync() }
    }

    fun entries(): List<JournalEntry> =
        if (!file.exists()) emptyList()
        else file.readLines().filter { it.isNotBlank() }.mapNotNull { runCatching { json.decodeFromString<JournalEntry>(it) }.getOrNull() }

    /** importId -> last step reached. */
    fun lastSteps(): Map<String, JournalStep> =
        entries().groupBy { it.importId }.mapValues { (_, v) -> JournalStep.valueOf(v.last().step) }
}

/** Three separate facts (docs/architecture.md: AudioVerification). */
data class AudioVerification(
    val containerValid: Boolean,
    val containerDetail: String,
    val identityConfidence: Double,
    val suspiciousTranscode: Boolean?,
    val sourceAuthenticity: String = "CLAIMED_LOSSLESS",
)

data class FlacInfo(val sampleRate: Int, val bitsPerSample: Int, val channels: Int, val totalSamples: Long, val md5: String) {
    val durationSec get() = if (sampleRate > 0) totalSamples.toDouble() / sampleRate else 0.0
}

object FlacTools {
    /** Reads STREAMINFO directly (no external tool). Null when not a FLAC file. */
    fun streamInfo(f: File): FlacInfo? = f.inputStream().buffered().use { inp ->
        val magic = ByteArray(4); if (inp.read(magic) != 4 || String(magic, Charsets.US_ASCII) != "fLaC") return null
        while (true) {
            val hdr = ByteArray(4); if (inp.read(hdr) != 4) return null
            val type = hdr[0].toInt() and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
            val body = ByteArray(len); if (inp.readNBytes(body, 0, len) != len) return null
            if (type == 0 && len >= 34) {
                val b = body.map { it.toLong() and 0xFF }
                val rate = ((b[10] shl 12) or (b[11] shl 4) or (b[12] shr 4)).toInt()
                val ch = (((b[12] shr 1) and 0x7) + 1).toInt()
                val bps = ((((b[12] and 1) shl 4) or (b[13] shr 4)) + 1).toInt()
                val total = ((b[13] and 0xF) shl 32) or (b[14] shl 24) or (b[15] shl 16) or (b[16] shl 8) or b[17]
                val md5 = body.copyOfRange(18, 34).joinToString("") { "%02x".format(it) }
                return FlacInfo(rate, bps, ch, total, md5)
            }
            if (hdr[0].toInt() and 0x80 != 0) return null
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    /** `flac -t`: decodes the whole file and checks frame CRCs and the STREAMINFO MD5. */
    fun test(f: File, flacExe: String = "flac"): Pair<Boolean, String> = try {
        val p = ProcessBuilder(flacExe, "-t", "-s", f.absolutePath).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString().trim()
        if (!p.waitFor(10, TimeUnit.MINUTES)) { p.destroyForcibly(); false to "flac -t timed out" }
        else (p.exitValue() == 0) to (if (p.exitValue() == 0) "flac -t ok" else "flac -t failed: ${out.take(300)}")
    } catch (e: java.io.IOException) {
        false to "flac not runnable ($flacExe): ${e.message}"
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val buf = ByteArray(1 shl 16); while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Deterministic destination: `<library>/<Artist>/<Artist> - <Title>.flac`, sanitized for Windows. */
fun destinationFor(library: File, q: TrackQuery): File {
    fun clean(s: String) = s.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1F]"), "_").trim().trimEnd('.').ifEmpty { "_" }.take(120)
    return File(File(library, clean(q.artist)), "${clean(q.artist)} - ${clean(q.title)}.flac")
}

/** Stable import id: same request + same source file = same id, so a retry never imports twice. */
fun importIdFor(q: TrackQuery, username: String, filename: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("${Ranking.normalize(q.artist)}\u0000${Ranking.normalize(q.title)}\u0000$username\u0000$filename".toByteArray())
    return md.digest().take(12).joinToString("") { "%02x".format(it) }
}

/**
 * Verify-then-promote: copy to a temp file next to the destination, fsync, atomic move.
 * A crash at any point leaves either no file or a complete one, never a partial "available" file.
 */
fun promote(src: File, dest: File) {
    dest.parentFile.mkdirs()
    val tmp = File(dest.parentFile, ".${dest.name}.fidelis-tmp")
    src.inputStream().use { i -> java.io.FileOutputStream(tmp).use { o -> i.copyTo(o, 1 shl 16); o.fd.sync() } }
    Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

/** Startup reconciliation: remove temp files and report imports that stopped half-way. */
fun reconcile(library: File, journal: ImportJournal): List<String> {
    val notes = mutableListOf<String>()
    library.walkTopDown().filter { it.isFile && it.name.endsWith(".fidelis-tmp") }.forEach { it.delete(); notes += "removed orphan temp ${it.name}" }
    for ((id, step) in journal.lastSteps()) if (step != JournalStep.Complete) notes += "import $id stopped after $step: will be retried"
    return notes
}
