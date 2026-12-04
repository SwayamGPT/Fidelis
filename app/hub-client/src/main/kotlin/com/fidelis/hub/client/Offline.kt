package com.fidelis.hub.client

import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.Md5Status
import com.fidelis.hub.api.FileDto
import com.fidelis.hub.api.HubJson
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

@Serializable
data class OfflineCopy(val fileId: Long, val path: String, val size: Long, val sha256: String?, val pinned: Boolean, val lastUsedAt: Long)

@Serializable
private data class OfflineIndex(val copies: List<OfflineCopy> = emptyList())

/** Streams bytes of a hub file from [from] to the end (Range). */
fun interface AudioFetcher { fun open(fileId: Long, from: Long): InputStream }

fun HubClient.asFetcher() = AudioFetcher { id, from -> audio(id, from) }

/**
 * Device copies of hub files. Downloads resume from a `.part` file; a copy is promoted only after
 * its size and SHA-256 match the hub's record and a full decode matches the FLAC's own MD5
 * (verify-then-promote). Pinning decides how long a copy is kept, never which copy plays.
 */
class OfflineStore(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val indexFile = File(dir, "offline.json")
    private var index: MutableMap<Long, OfflineCopy> = load()

    private fun load(): MutableMap<Long, OfflineCopy> {
        dir.mkdirs()
        val i = if (indexFile.isFile) runCatching { HubJson.decodeFromString(OfflineIndex.serializer(), indexFile.readText()) }.getOrNull() else null
        return (i?.copies ?: emptyList()).associateBy { it.fileId }.toMutableMap()
    }

    private fun persist() {
        val tmp = File(dir, "offline.json.tmp")
        tmp.writeText(HubJson.encodeToString(OfflineIndex.serializer(), OfflineIndex(index.values.sortedBy { it.fileId })))
        Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized fun copies(): List<OfflineCopy> = index.values.toList()
    @Synchronized fun bytesUsed(): Long = index.values.sumOf { it.size }

    /** "Valid" = present in the index, the file exists, and its size matches. (SHA-256 was checked at promotion.) */
    @Synchronized fun valid(f: FileDto): File? {
        val c = index[f.id] ?: return null
        val file = File(c.path)
        if (!file.isFile || file.length() != c.size || c.size != f.sizeBytes || (f.sha256 != null && c.sha256 != null && f.sha256 != c.sha256)) return null
        index[f.id] = c.copy(lastUsedAt = clock()); persist()
        return file
    }

    @Synchronized fun setPinned(fileId: Long, pinned: Boolean) { index[fileId]?.let { index[fileId] = it.copy(pinned = pinned); persist() } }

    /**
     * Downloads [f] (resuming a previous partial download), verifies, promotes. [onProgress] gets
     * bytes so far. Returns the promoted file; throws when verification fails (the bytes are discarded).
     */
    fun download(f: FileDto, fetcher: AudioFetcher, pinned: Boolean, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        valid(f)?.let { if (pinned) setPinned(f.id, true); return it }
        val part = File(dir, "${f.id}.flac.part")
        val dest = File(dir, "${f.id}.flac")
        if (part.length() > f.sizeBytes) part.delete()
        var have = part.length()
        if (have < f.sizeBytes) {
            fetcher.open(f.id, have).use { input ->
                FileOutputStream(part, true).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); have += n
                        onProgress(have, f.sizeBytes)
                        if (have > f.sizeBytes) break
                    }
                    out.fd.sync()
                }
            }
        }
        try {
            if (part.length() != f.sizeBytes) throw IOException("size ${part.length()} != ${f.sizeBytes}: download incomplete")
            val sha = sha256(part)
            if (f.sha256 != null && !sha.equals(f.sha256, ignoreCase = true)) throw IOException("SHA-256 mismatch: transfer corrupted")
            val md5 = FlacDecoder(ChannelSource.open(part)).use { d -> while (d.decodeFrame() != null) { }; d.md5Status }
            if (md5 == Md5Status.MISMATCH) throw IOException("FLAC MD5 mismatch: the file does not decode to its own audio")
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            synchronized(this) { index[f.id] = OfflineCopy(f.id, dest.absolutePath, f.sizeBytes, sha, pinned, clock()); persist() }
            return dest
        } catch (e: Exception) {
            if (e is IOException && e.message?.startsWith("size") == true && part.length() < f.sizeBytes) throw e // keep for resume
            part.delete()
            throw e
        }
    }

    @Synchronized fun remove(fileId: Long) {
        index.remove(fileId)?.let { File(it.path).delete() }
        persist()
    }

    /** Frees space down to [maxBytes] by removing unpinned copies, least recently used first. */
    @Synchronized fun evict(maxBytes: Long): List<Long> {
        val removed = mutableListOf<Long>()
        for (c in index.values.filter { !it.pinned }.sortedBy { it.lastUsedAt }) {
            if (bytesUsed() <= maxBytes) break
            File(c.path).delete(); index.remove(c.fileId); removed += c.fileId
        }
        if (removed.isNotEmpty()) persist()
        return removed
    }

    /** Startup: drop index entries whose file vanished, and stray files not in the index. */
    @Synchronized fun reconcile() {
        index.values.filter { !File(it.path).isFile }.forEach { index.remove(it.fileId) }
        val known = index.values.map { File(it.path).name }.toSet()
        dir.listFiles()?.filter { it.name.endsWith(".flac") && it.name !in known }?.forEach { it.delete() }
        persist()
    }

    companion object {
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
