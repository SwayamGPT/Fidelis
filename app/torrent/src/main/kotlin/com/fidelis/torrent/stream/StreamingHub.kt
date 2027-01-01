package com.fidelis.torrent.stream

import com.fidelis.acquisition.stream.SoulseekStreamProvider
import com.fidelis.playback.PlayState
import com.fidelis.playback.QueueItem
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.stream.CachePolicy
import com.fidelis.stream.RealFileOps
import com.fidelis.stream.ResourceManager
import com.fidelis.stream.SaveAction
import com.fidelis.stream.SourceState
import com.fidelis.stream.StreamController
import com.fidelis.stream.StreamItem
import com.fidelis.stream.StreamStatus
import com.fidelis.torrent.TorrentEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Streaming for an app (spec §8): one stream cache, the three providers, the resource manager, and
 * what the UI needs (queue items for Play, labels, Save to library, cache size, clear). Both apps use it.
 */
class StreamingHub(
    private val cacheDir: File,
    soulseek: () -> SoulseekClient?,
    torrent: () -> TorrentEngine?,
    quotaBytes: Long = DEFAULT_QUOTA,
    /** Real files with the platform's physical reservation hook (C4): Android posix_fallocate, NTFS FileAllocationInfo. */
    private val fileOps: com.fidelis.stream.FileOps = RealFileOps(),
    archive: ArchiveStreamProvider = ArchiveStreamProvider(),
    /** Share of the cache reserved for the current and next streams (C5). */
    reservedShare: Double = 0.25,
) : AutoCloseable {
    @Volatile var reservedShare: Double = reservedShare.coerceIn(0.1, 0.5); private set
    val resources = ResourceManager()
    val soulseekProvider = SoulseekStreamProvider(soulseek)
    val torrentProvider = TorrentStreamProvider(torrent)
    val archiveProvider = archive
    @Volatile var quotaBytes: Long = quotaBytes.coerceIn(MIN_QUOTA, MAX_QUOTA); private set
    @Volatile private var controller = newController(fileOps)
    private val items = ConcurrentHashMap<String, StreamItem>()

    private fun newController(ops: com.fidelis.stream.FileOps) =
        StreamController(ops, cacheDir.path, CachePolicy(quotaBytes = quotaBytes, reservedShare = reservedShare), listOf(soulseekProvider, torrentProvider, archiveProvider))

    /** Where a queue item streams from, for the source chip ("Streaming · Soulseek"). */
    fun sourceName(item: QueueItem): String? = (item.stream as? StreamItem)?.let { com.fidelis.stream.StreamLabels.sourceName(it.provider) }

    private fun item(provider: String, ref: String, id: String, title: String, artist: String, album: String): QueueItem {
        val s = items.getOrPut(id) { StreamItem(controller, provider, ref, resources) }
        return s.queueItem(id, title, artist, album)
    }

    /** A Soulseek search result, to play now. */
    fun soulseek(user: String, path: String, size: Long, bitrateKbps: Int?, durationSec: Int?, title: String, artist: String = "", album: String = ""): QueueItem =
        item("soulseek", SoulseekStreamProvider.Ref(user, path, size, bitrateKbps, durationSec).encode(), "stream:slsk:$user:$path", title, artist, album)

    /** A file of an Internet Archive item. */
    fun archive(identifier: String, file: String, size: Long, md5: String?, title: String, artist: String = "", album: String = "", bitrateBps: Long? = null): QueueItem =
        item("archive", ArchiveStreamProvider.Ref(identifier, file, size, md5, bitrateBps).encode(), "stream:ia:$identifier/$file", title, artist, album)

    /** A file of a torrent (from the Add sheet: a .torrent or a magnet). */
    fun torrent(infoHash: String, file: Int, size: Long, title: String, torrent: ByteArray? = null, magnet: String? = null, artist: String = "", album: String = ""): QueueItem {
        val ref = torrentProvider.register(infoHash, file, size, torrent, magnet)
        return item("bittorrent", ref, "stream:bt:$infoHash:$file", title, artist, album)
    }

    /** The stream status of a queue item, or null for a local track / a stream not open yet. */
    fun status(item: QueueItem): StreamStatus? = (item.stream as? StreamItem)?.handleOrNull()?.status()

    /** The label the UI shows for a streamed item (spec §7). */
    fun label(item: QueueItem, state: PlayState): String? {
        val s = item.stream as? StreamItem ?: return null
        val st = status(item)
        return com.fidelis.stream.StreamLabels.label(s.provider, state, st?.state, st?.note)
    }

    /** What "Save to library" does for this item now (spec §3). */
    fun saveAction(item: QueueItem): SaveAction? = (item.stream as? StreamItem)?.handleOrNull()?.let { controller.saveAction(it) }

    /**
     * The stream cache's original bytes of [item] from byte 0 up to the first missing byte (the whole file
     * when complete), with their length; null for sources whose payload another owner keeps (BitTorrent).
     */
    fun cachedPrefix(item: QueueItem): Pair<com.fidelis.codec.flac.ByteSource, Long>? {
        val st = status(item) ?: return null
        val e = controller.entry(st.key) ?: return null
        val first = st.bufferedRanges.firstOrNull()?.takeIf { it.first == 0L } ?: return null
        return com.fidelis.stream.EntrySource(e) to (first.last + 1)
    }

    /** The Soulseek file a streamed item comes from (user, path, size), for Save to library. */
    fun soulseekSource(item: QueueItem): Triple<String, String, Long>? {
        val s = item.stream as? StreamItem ?: return null
        if (s.provider != "soulseek") return null
        val r = SoulseekStreamProvider.Ref.decode(s.ref)
        return Triple(r.user, r.path, r.size)
    }

    /** Where a streamed item would be saved from (Save to library, Like, Add to playlist). */
    sealed interface SaveSource {
        val size: Long
        data class Soulseek(val user: String, val path: String, override val size: Long) : SaveSource
        data class Archive(val identifier: String, val file: String, override val size: Long) : SaveSource
        data class Torrent(val infoHash: String, val file: Int, override val size: Long, val torrent: ByteArray?, val magnet: String?) : SaveSource
    }

    fun saveSource(item: QueueItem): SaveSource? {
        val s = item.stream as? StreamItem ?: return null
        return runCatching {
            when (s.provider) {
                "soulseek" -> SoulseekStreamProvider.Ref.decode(s.ref).let { SaveSource.Soulseek(it.user, it.path, it.size) }
                "archive" -> ArchiveStreamProvider.Ref.decode(s.ref).let { SaveSource.Archive(it.identifier, it.file, it.size) }
                "bittorrent" -> {
                    val p = s.ref.split('\u001F')
                    val reg = torrentProvider.registered(p[0]) ?: return null
                    SaveSource.Torrent(p[0], p[1].toInt(), p[2].toLong(), reg.first, reg.second)
                }
                else -> null
            }
        }.getOrNull()
    }

    /** Buffered seconds ahead, for the buffer bar; null when unknown. */
    fun bufferedSeconds(item: QueueItem): Double? = status(item)?.bufferedAheadSeconds

    fun setQuota(bytes: Long) { quotaBytes = bytes.coerceIn(MIN_QUOTA, MAX_QUOTA) }
    /** Like the quota, applies after Clear or a restart (the cache's accounting is fixed while it runs). */
    fun setReservedShare(share: Double) { reservedShare = share.coerceIn(0.1, 0.5) }

    /** Stream info (spec §8): what the expandable section shows. */
    data class StreamInfo(val rateBytesPerSecond: Long?, val bufferedSeconds: Double?, val cache: String, val integrity: String?, val mode: String?)

    private val rateSamples = ConcurrentHashMap<String, Pair<Long, Long>>() // item id → (time ns, committed bytes)

    fun streamInfo(item: QueueItem): StreamInfo? {
        val st = status(item) ?: return null
        val total = st.bufferedRanges.sumOf { it.last - it.first + 1 }
        val now = System.nanoTime()
        val prev = rateSamples.put(item.id, now to total)
        val rate = prev?.let { (t, b) -> if (now - t > 200_000_000) ((total - b).coerceAtLeast(0) * 1_000_000_000L / (now - t)) else null }
        val cache = when {
            st.ring -> st.ringWindowSeconds?.let { (a, b) -> "Cache full: this song won't be kept (≈ ${a.toInt()} s ahead · ${b.toInt()} s back)" } ?: "Cache full: this song won't be kept"
            st.state == SourceState.COMPLETE -> "Kept in the stream cache"
            else -> "${total * 100 / maxOf(1, st.size)} % in the stream cache"
        }
        val integrity = when (st.state) {
            SourceState.COMPLETE -> st.note
            SourceState.INTEGRITY_FAILURE -> "Damaged"
            else -> when ((item.stream as? StreamItem)?.provider) { "bittorrent" -> "Pieces verified so far"; "soulseek" -> "Source not verified"; else -> null }
        }
        return StreamInfo(rate, st.bufferedAheadSeconds, cache, integrity, st.note?.takeIf { st.state != SourceState.COMPLETE })
    }

    /** Clears the stream cache (entries in use are kept). */
    fun clearCache() {
        val old = controller
        old.close()
        cacheDir.resolve("entries").deleteRecursively()
        controller = newController(fileOps)
        items.clear()
    }

    /** Bytes the cache uses now. */
    fun usedBytes(): Long = cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    override fun close() = controller.close()

    companion object {
        const val DEFAULT_QUOTA = 2L shl 30
        const val MIN_QUOTA = 1L shl 30
        const val MAX_QUOTA = 20L shl 30
    }
}
