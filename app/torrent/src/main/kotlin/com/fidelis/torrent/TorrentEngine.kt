package com.fidelis.torrent

import com.fidelis.acquisition.provider.ProviderError
import com.fidelis.acquisition.provider.TransferSource
import java.io.Closeable

/** The C ABI's stable codes (windows/fidelis-torrent/include/fidelis_torrent.h). Never renumbered. */
enum class FtError(val code: Int) {
    INVALID_HANDLE(-1), SHUT_DOWN(-2), INVALID_ARG(-3), PANIC(-4), IO(-5), NO_SPACE(-6), BAD_TORRENT(-7),
    DUPLICATE(-8), UNSAFE_PATH(-9), RESOURCE(-10), NOT_FOUND(-11), NOT_COMPLETE(-12),
    /** Stream reads (C8): the deadline passed, the read was cancelled, the torrent is being removed. */
    TIMEOUT(-13), CANCELLED(-14), REMOVED(-15);

    companion object { fun of(code: Int): FtError? = entries.firstOrNull { it.code == code } }
}

/** A failed engine call. [error] is null for an unknown code (treated as an engine failure). */
class TorrentException(val error: FtError?, val code: Int, message: String) : Exception(message) {
    /** The provider-level meaning (plan step 7, Kotlin mapping column). */
    fun toProviderError(): ProviderError = when (error) {
        FtError.IO -> ProviderError(true, message ?: "I/O error")
        FtError.NO_SPACE -> ProviderError(true, "not enough space")
        FtError.BAD_TORRENT -> ProviderError(false, "bad torrent: $message")
        FtError.UNSAFE_PATH -> ProviderError(false, "unsafe file names: $message")
        FtError.RESOURCE -> ProviderError(true, "this torrent needs more memory than Fidelis allows")
        FtError.NOT_COMPLETE -> ProviderError(true, "the file is not complete yet")
        else -> ProviderError(true, "torrent engine failed: $message")
    }
}

/** The engine is closed (FT_E_SHUT_DOWN). */
class EngineClosed(message: String) : IllegalStateException(message)

data class TorrentFile(val index: Int, val path: String, val length: Long, val selected: Boolean)

data class TorrentMetadata(val group: String, val infoHash: String, val name: String?, val torrent: ByteArray, val files: List<TorrentFile>)

data class TorrentStatus(
    val state: String, val paused: Boolean, val finished: Boolean, val error: String?,
    val progressBytes: Long, val uploadedBytes: Long, val totalBytes: Long,
    val fileProgress: List<Long>, val fileLengths: List<Long>,
    val downBps: Long?, val upBps: Long?, val peers: Int?,
) {
    fun fileComplete(i: Int) = i in fileLengths.indices && i in fileProgress.indices && fileProgress[i] == fileLengths[i]
}

data class EngineGroup(val group: String, val engineId: Long, val infoHash: String?, val dirName: String, val state: String)

/** Network policy passed to the engine (enforced inside it, for trackers, DHT and peers). */
data class TorrentNetworkPolicy(val allowLan: Boolean = false, val dht: Boolean = true, val trackers: Boolean = true)

/**
 * Kotlin's view of the engine (one session per process). Every call is bounded except [close], which
 * blocks until the engine has stopped: call it off the UI thread.
 */
interface TorrentEngine : Closeable {
    /** [resume] re-adds a group whose directory exists (every piece is rechecked). Returns the engine id. */
    fun addTorrent(group: String, torrent: ByteArray, selection: List<Int>?, resume: Boolean): Long
    fun addMagnet(group: String, magnet: String, selection: List<Int>?): Long
    fun addPeer(id: Long, address: String)
    fun status(id: Long): TorrentStatus
    fun metadata(id: Long): TorrentMetadata
    fun groups(): List<EngineGroup>
    /** Changes the selection; the torrent is re-added, so a new engine id is returned. */
    fun selectFiles(id: Long, selection: List<Int>): Long
    fun pause(id: Long)
    fun resume(id: Long)
    fun remove(id: Long, deletePayload: Boolean)
    fun setSeeding(id: Long, on: Boolean)
    fun setLimits(downBps: Int, upBps: Int)
    fun setLan(on: Boolean)
    /** A fresh read handle of a completed file, owned by the caller. */
    fun openFile(id: Long, index: Int): TransferSource

    // ---- streaming (C8); a session opened as a stream session ----------------------------------------
    /** Opens a stream of file [file] of torrent [id]; returns a generation-tagged stream id. */
    fun streamOpen(id: Long, file: Int): Long = throw UnsupportedOperationException("streaming")
    /**
     * Reads at most [len] bytes at [offset] into [buf] from [off], waiting at most [timeoutMs]. Returns the
     * byte count (0 = end of file), or a negative [FtError] code: TIMEOUT, CANCELLED (nothing copied) or REMOVED.
     */
    fun streamRead(stream: Long, readId: Long, offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int = throw UnsupportedOperationException("streaming")
    fun streamCancelRead(stream: Long, readId: Long): Unit = throw UnsupportedOperationException("streaming")
    fun streamCancelReads(stream: Long): Unit = throw UnsupportedOperationException("streaming")
    /** Cancels the stream's reads, waits for them (bounded), frees it. */
    fun streamClose(stream: Long): Unit = throw UnsupportedOperationException("streaming")
    fun streamStatus(stream: Long): StreamFileStatus = throw UnsupportedOperationException("streaming")
    /** A file's verified ranges without opening a stream (a stream would steer piece priority). */
    fun fileStatus(id: Long, file: Int): StreamFileStatus = throw UnsupportedOperationException("streaming")
    /** Removing now; Removed (payload deleted) when its last stream closes (C8). */
    fun groupRemove(id: Long, deletePayload: Boolean): Unit = throw UnsupportedOperationException("streaming")
    /** 0 active, 1 removing, 2 removed. */
    fun groupState(id: Long): Int = throw UnsupportedOperationException("streaming")
}

/** A streamed file's verified byte ranges ([start, end)), from hash-verified pieces only. */
data class StreamFileStatus(val fileLength: Long, val have: List<LongRange>, val finished: Boolean, val state: String) {
    companion object {
        private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        fun parse(s: String): StreamFileStatus {
            val o = json.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject
            fun p(k: String) = (o[k] as kotlinx.serialization.json.JsonPrimitive).content
            val have = (o["have"] as kotlinx.serialization.json.JsonArray).map { r ->
                val a = r as kotlinx.serialization.json.JsonArray
                (a[0] as kotlinx.serialization.json.JsonPrimitive).content.toLong() until (a[1] as kotlinx.serialization.json.JsonPrimitive).content.toLong()
            }
            return StreamFileStatus(p("file_len").toLong(), have, p("finished").toBoolean(), p("state"))
        }
    }
}
