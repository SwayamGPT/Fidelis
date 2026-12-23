package com.fidelis.torrent

import com.fidelis.acquisition.provider.ProviderError
import com.fidelis.acquisition.provider.TransferSource
import java.io.Closeable

/** The C ABI's stable codes (windows/fidelis-torrent/include/fidelis_torrent.h). Never renumbered. */
enum class FtError(val code: Int) {
    INVALID_HANDLE(-1), SHUT_DOWN(-2), INVALID_ARG(-3), PANIC(-4), IO(-5), NO_SPACE(-6), BAD_TORRENT(-7),
    DUPLICATE(-8), UNSAFE_PATH(-9), RESOURCE(-10), NOT_FOUND(-11), NOT_COMPLETE(-12);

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
}
