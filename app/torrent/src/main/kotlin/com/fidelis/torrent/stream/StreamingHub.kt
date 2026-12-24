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
    /** A platform hook (Android: posix_fallocate) for physical reservation (C4); null on the JVM. */
    fileOps: com.fidelis.stream.FileOps = RealFileOps(),
    archive: ArchiveStreamProvider = ArchiveStreamProvider(),
) : AutoCloseable {
    val resources = ResourceManager()
    val soulseekProvider = SoulseekStreamProvider(soulseek)
    val torrentProvider = TorrentStreamProvider(torrent)
    val archiveProvider = archive
    @Volatile var quotaBytes: Long = quotaBytes.coerceIn(MIN_QUOTA, MAX_QUOTA); private set
    @Volatile private var controller = newController(fileOps)
    private val items = ConcurrentHashMap<String, StreamItem>()

    private fun newController(ops: com.fidelis.stream.FileOps) =
        StreamController(ops, cacheDir.path, CachePolicy(quotaBytes = quotaBytes), listOf(soulseekProvider, torrentProvider, archiveProvider))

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

    /** Buffered seconds ahead, for the buffer bar; null when unknown. */
    fun bufferedSeconds(item: QueueItem): Double? = status(item)?.bufferedAheadSeconds

    fun setQuota(bytes: Long) { quotaBytes = bytes.coerceIn(MIN_QUOTA, MAX_QUOTA) }

    /** Clears the stream cache (entries in use are kept). */
    fun clearCache() {
        val old = controller
        old.close()
        cacheDir.resolve("entries").deleteRecursively()
        controller = newController(RealFileOps())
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
