package com.fidelis.acquisition

import com.fidelis.soulseek.ClientState
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.SearchHandle
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.TransferState
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** A transfer as the engine sees it. [localFile] is where the finished file is. */
data class TransferInfo(val bytes: Long, val size: Long, val completed: Boolean, val succeeded: Boolean, val state: String, val localFile: File?)

/** What the acquisition engine needs from Soulseek: the built-in client or slskd. */
interface PeerNetwork {
    /** "connected" when usable; otherwise a short reason shown to the user. */
    fun status(): String
    fun startSearch(text: String, timeoutMs: Int): String
    fun isSearchComplete(id: String): Boolean
    fun searchResponses(id: String): List<SearchResponse>
    fun deleteSearch(id: String)
    fun enqueue(user: String, filename: String, size: Long)
    fun transfer(user: String, filename: String): TransferInfo?
    fun cancel(user: String, filename: String, remove: Boolean = false)
}

/** slskd over its REST API (the optional hub route). */
class SlskdNetwork(private val slskd: SlskdClient, private val downloadsDir: File) : PeerNetwork {
    override fun status() = runCatching { slskd.application().server.let { if (it.isLoggedIn) "connected" else "slskd not logged in (${it.state})" } }.getOrElse { "slskd unreachable" }
    override fun startSearch(text: String, timeoutMs: Int) = slskd.startSearch(text, timeoutMs).id
    override fun isSearchComplete(id: String) = slskd.search(id).isComplete
    override fun searchResponses(id: String) = slskd.searchResponses(id)
    override fun deleteSearch(id: String) { slskd.deleteSearch(id) }
    override fun enqueue(user: String, filename: String, size: Long) = slskd.enqueue(user, listOf(EnqueueFile(filename, size)))
    override fun transfer(user: String, filename: String): TransferInfo? = slskd.findTransfer(user, filename)?.let { t ->
        TransferInfo(t.bytesTransferred, t.size, t.isCompleted, t.succeeded, t.state.substringAfter(", "), if (t.succeeded) localPathFor(downloadsDir, filename) else null)
    }
    override fun cancel(user: String, filename: String, remove: Boolean) {
        slskd.findTransfer(user, filename)?.let { t -> if (remove || !t.isCompleted) slskd.cancel(user, t.id, remove) }
    }
}

/** The built-in Soulseek client (phone and Windows player; no slskd). */
class NativeNetwork(val client: SoulseekClient, private val downloadDir: File) : PeerNetwork {
    private class Running(val handle: SearchHandle, val timeoutMs: Int)
    private val searches = ConcurrentHashMap<String, Running>()

    override fun status() = if (client.state is ClientState.LoggedIn) "connected" else client.state.toString()

    override fun startSearch(text: String, timeoutMs: Int): String {
        val h = client.search(text)
        return h.token.toString().also { searches[it] = Running(h, timeoutMs) }
    }

    /** A search that was lost (app restart) counts as finished with no results; the engine retries later. */
    override fun isSearchComplete(id: String) = searches[id]?.let { System.currentTimeMillis() - it.handle.startedAt >= it.timeoutMs } ?: true
    override fun searchResponses(id: String) = searches[id]?.handle?.results?.map { it.toResponse() } ?: emptyList()
    override fun deleteSearch(id: String) { searches.remove(id)?.handle?.close() }

    override fun enqueue(user: String, filename: String, size: Long) { client.download(user, filename, size, localFile(user, filename)) }

    override fun transfer(user: String, filename: String): TransferInfo? {
        val d = client.lastDownload(user, filename)
        if (d == null) {
            // Finished before a restart: the file is there and complete.
            val f = localFile(user, filename)
            return if (f.isFile) TransferInfo(f.length(), f.length(), true, true, "Succeeded", f) else null
        }
        return TransferInfo(d.bytes, d.size, d.state.terminal, d.state == TransferState.COMPLETED,
            when (d.state) { TransferState.QUEUED_REMOTELY -> d.placeInQueue?.let { "queued (#$it)" } ?: "queued"; else -> d.error ?: d.state.name.lowercase() },
            if (d.state == TransferState.COMPLETED) d.dest else null)
    }

    override fun cancel(user: String, filename: String, remove: Boolean) {
        client.download(user, filename)?.cancel()
        if (remove) { localFile(user, filename).delete(); File(localFile(user, filename).path + ".part").delete() }
    }

    /**
     * Save to library from a stream (spec §3): writes the stream cache's original bytes (a prefix, or
     * the whole file) as this file's `.part`, so the normal download resumes after them, fetching nothing
     * twice, and the normal import (verify → tag → promote) runs on it. Written to a temp file, then renamed.
     */
    fun preseed(user: String, filename: String, prefix: com.fidelis.codec.flac.ByteSource, length: Long) {
        val part = File(localFile(user, filename).path + ".part")
        val tmp = File(part.path + ".tmp")
        tmp.outputStream().use { out ->
            val buf = ByteArray(256 * 1024); var pos = 0L
            while (pos < length) {
                val n = prefix.read(pos, buf, 0, minOf(buf.size.toLong(), length - pos).toInt())
                if (n <= 0) break
                out.write(buf, 0, n); pos += n
            }
            out.fd.sync()
        }
        if (!tmp.renameTo(part)) { tmp.delete(); throw java.io.IOException("could not stage $filename") }
    }

    fun localFile(user: String, filename: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest("$user|$filename".toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
        val ext = filename.substringAfterLast('.', "flac").lowercase().takeIf { it.length <= 5 } ?: "bin"
        return File(downloadDir, "$h.$ext")
    }

    companion object {
        fun FileInfo.toSearchFile(locked: Boolean = false) = SearchFile(path, size, extension, bitDepth, sampleRate, bitRate, durationSec, locked)
        fun com.fidelis.soulseek.SearchResult.toResponse() =
            SearchResponse(username, files.map { it.toSearchFile() }, slotFree, queueLength, uploadSpeed, locked.map { it.toSearchFile(true) })
    }
}
