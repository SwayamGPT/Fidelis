package com.fidelis.torrent.stream

import com.fidelis.codec.flac.ByteSource
import com.fidelis.stream.BlockWriter
import com.fidelis.stream.DirectGroup
import com.fidelis.stream.DirectRead
import com.fidelis.stream.DirectStream
import com.fidelis.stream.DirectStreamProvider
import com.fidelis.stream.SourceDescription
import com.fidelis.stream.SourceKey
import com.fidelis.stream.StreamUnavailableException
import com.fidelis.stream.Transfer
import com.fidelis.torrent.FtError
import com.fidelis.torrent.TorrentEngine
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * BitTorrent streaming (spec §6, C5, C8). The payload belongs to librqbit, in a separate **stream
 * session** whose root is inside the stream cache; Fidelis never copies it into the block cache and never
 * deletes its files itself (removal goes through the engine, which deletes a group when its last stream
 * closes). Integrity: BitTorrent v1 piece hashes (librqbit marks a piece readable only after its hash
 * check); v2-only torrents are refused by the engine.
 *
 * A torrent is [register]ed first (from the Add sheet or an Internet Archive result); the returned
 * reference names one file of it.
 */
class TorrentStreamProvider(private val engine: () -> TorrentEngine?) : DirectStreamProvider {
    override val name = "bittorrent"
    override val supportsRing = false

    private class Registered(val torrent: ByteArray?, val magnet: String?, val peers: List<String>)
    private val registry = ConcurrentHashMap<String, Registered>()

    /** Makes a torrent streamable; returns the reference of file [file] ([size] bytes). */
    fun register(infoHash: String, file: Int, size: Long, torrent: ByteArray? = null, magnet: String? = null, peers: List<String> = emptyList(), bitrateBps: Long? = null): String {
        require(torrent != null || magnet != null) { "a .torrent or a magnet is needed" }
        registry[infoHash.lowercase()] = Registered(torrent, magnet, peers)
        return listOf(infoHash.lowercase(), file.toString(), size.toString(), bitrateBps?.toString() ?: "").joinToString("\u001F")
    }

    /** The .torrent bytes and magnet a stream of [infoHash] was registered with (for Save to library). */
    fun registered(infoHash: String): Pair<ByteArray?, String?>? = registry[infoHash.lowercase()]?.let { it.torrent to it.magnet }

    private data class Ref(val infoHash: String, val file: Int, val size: Long, val bitrate: Long?)
    private fun parse(ref: String): Ref {
        val p = ref.split('\u001F')
        require(p.size == 4) { "not a torrent stream reference" }
        return Ref(p[0], p[1].toInt(), p[2].toLong(), p[3].toLongOrNull())
    }

    override fun describe(ref: String): SourceDescription {
        val r = parse(ref)
        return SourceDescription(SourceKey(name, "${r.infoHash}:${r.file}"), r.size, mapOf("infohash" to r.infoHash, "file" to r.file.toString()), r.bitrate)
    }

    override fun completionLabel() = "integrity checked (BitTorrent v1 piece hashes)"

    override fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer =
        throw UnsupportedOperationException("BitTorrent streams read librqbit's payload directly")

    override fun openGroup(ref: String, desc: SourceDescription): DirectGroup {
        val e = engine() ?: throw StreamUnavailableException("BitTorrent is not running")
        val r = parse(ref)
        val reg = registry[r.infoHash] ?: throw StreamUnavailableException("this torrent is not registered for streaming")
        val group = "s-" + r.infoHash.take(32)
        // Re-adding an existing group resumes it (pieces rechecked); a new one starts empty.
        val existing = runCatching { e.groups().firstOrNull { it.group == group } }.getOrNull()
        val id = existing?.engineId ?: when {
            reg.torrent != null -> runCatching { e.addTorrent(group, reg.torrent, listOf(r.file), resume = false) }
                .recoverCatching { e.addTorrent(group, reg.torrent, listOf(r.file), resume = true) }.getOrThrow()
            else -> e.addMagnet(group, reg.magnet!!, listOf(r.file))
        }
        for (p in reg.peers) runCatching { e.addPeer(id, p) }
        return Group(e, id, r.file)
    }

    private class Group(private val e: TorrentEngine, private val id: Long, private val file: Int) : DirectGroup {
        @Volatile private var removed = false
        private fun st() = runCatching { e.fileStatus(id, file) }.getOrNull()
        override fun openStream(): DirectStream = Stream(e, e.streamOpen(id, file))
        override fun ranges(): List<LongRange> = st()?.have?.map { it.first..it.last } ?: emptyList()
        override val finished: Boolean get() = st()?.finished == true
        override fun lost(): String? = if (removed || runCatching { e.groupState(id) }.getOrDefault(0) != 0) "the torrent was removed" else null
        override fun completedSource(): ByteSource? = if (!finished) null else ReopeningSource({ e.openFile(id, file) }, st()!!.fileLength)
        override fun remove() { removed = true; runCatching { e.groupRemove(id, true) } }
    }

    private class Stream(private val e: TorrentEngine, private val sid: Long) : DirectStream {
        override fun read(offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int, readId: Long): DirectRead =
            when (val n = e.streamRead(sid, readId, offset, buf, off, len, timeoutMs)) {
                FtError.TIMEOUT.code -> DirectRead.Timeout
                FtError.CANCELLED.code -> DirectRead.Cancelled
                FtError.REMOVED.code -> DirectRead.Removed
                0 -> DirectRead.Eof
                else -> DirectRead.Bytes(n)
            }
        override fun cancelRead(readId: Long) { runCatching { e.streamCancelRead(sid, readId) } }
        override fun close() { runCatching { e.streamClose(sid) } }
    }

    /**
     * Random access over the engine's sequential, owned read handle: forward reads skip ahead; a read
     * behind the position reopens the file (imports and decode checks read in order).
     */
    private class ReopeningSource(private val open: () -> com.fidelis.acquisition.provider.TransferSource, override val length: Long) : ByteSource {
        private var src = open()
        private var pos = 0L
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (position >= length) return -1
            if (position < pos) { src.close(); src = open(); pos = 0 }
            val skip = ByteBuffer.allocate(64 * 1024)
            while (pos < position) {
                skip.clear(); skip.limit(minOf(skip.capacity().toLong(), position - pos).toInt())
                val n = src.channel.read(skip); if (n < 0) return -1; pos += n
            }
            val n = src.channel.read(ByteBuffer.wrap(dst, off, len))
            if (n > 0) pos += n
            return n
        }
        override fun close() = src.close()
    }
}
