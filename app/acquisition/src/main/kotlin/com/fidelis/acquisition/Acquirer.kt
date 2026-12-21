package com.fidelis.acquisition

import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.Library
import com.fidelis.soulseek.Attr
import com.fidelis.soulseek.ClientState
import com.fidelis.soulseek.FileInfo
import com.fidelis.soulseek.SearchHandle
import com.fidelis.soulseek.SearchResult
import com.fidelis.soulseek.ShareIndex
import com.fidelis.soulseek.SharedEntry
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.TransferState
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.min

/** One folder of one user's search results, shown as an album card. */
data class AlbumHit(
    val user: String,
    val folder: String,
    val artist: String,
    val album: String,
    val year: String?,
    val tracks: List<FileInfo>,
    val cover: FileInfo?,
    val slotFree: Boolean,
    val queueLength: Long,
    val uploadSpeed: Long,
    /** Every track is FLAC. */
    val lossless: Boolean,
    /** 0–100: source quality (free slot, speed, queue), format and completeness. */
    val score: Int,
) {
    val key get() = "$user|$folder"
    val totalSize get() = tracks.sumOf { it.size }
    val bitDepth get() = tracks.mapNotNull { it.bitDepth }.maxOrNull()
    val sampleRate get() = tracks.mapNotNull { it.sampleRate }.maxOrNull()
    /** "FLAC 24/96", "FLAC 16/44.1", "MP3 320". */
    val format: String get() {
        val ext = tracks.map { it.extension.uppercase() }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: "?"
        val bd = bitDepth; val sr = sampleRate
        return when {
            bd != null && sr != null -> "$ext $bd/${fmtRate(sr)}"
            ext == "MP3" -> tracks.mapNotNull { it.bitRate }.maxOrNull()?.let { "MP3 $it" } ?: "MP3"
            else -> ext
        }
    }

    companion object {
        val AUDIO = setOf("flac", "wav", "aiff", "aif", "ape", "wv", "alac", "m4a", "mp3", "ogg", "opus", "aac", "wma")
        val IMAGES = setOf("jpg", "jpeg", "png")
        fun fmtRate(sr: Int) = if (sr % 1000 == 0) "${sr / 1000}" else "%.1f".format(java.util.Locale.ROOT, sr / 1000.0)

        /** Groups one peer's answer into album cards (one per folder that holds audio). */
        fun from(r: SearchResult): List<AlbumHit> = r.files.groupBy { it.folder }.mapNotNull { (folder, files) ->
            val tracks = files.filter { it.extension in AUDIO }.sortedBy { it.path.lowercase() }
            if (tracks.isEmpty()) return@mapNotNull null
            val g = PathGuess.parse(tracks.first().path)
            val cover = files.filter { it.extension in IMAGES }.let { imgs ->
                imgs.firstOrNull { it.basename.lowercase().substringBeforeLast('.') in setOf("cover", "folder", "front") } ?: imgs.maxByOrNull { it.size }
            }
            val lossless = tracks.all { it.extension == "flac" }
            val speedPts = min(30.0, r.uploadSpeed / 100_000.0)   // 3 MB/s and up: full marks
            val score = ((if (r.slotFree) 30 else 0) + speedPts - min(20.0, r.queueLength.toDouble()) +
                (if (lossless) 20 else 0) + (if ((tracks.mapNotNull { it.bitDepth }.maxOrNull() ?: 0) >= 24) 5 else 0) + min(15, tracks.size * 2))
                .toInt().coerceIn(0, 100)
            AlbumHit(r.username, folder, g.artist, g.album ?: folder.substringAfterLast('\\'), g.year, tracks, cover,
                r.slotFree, r.queueLength, r.uploadSpeed, lossless, score)
        }
    }
}

/** A running search, as album cards ordered best first. [onChange] fires as results arrive. */
class LiveSearch internal constructor(private val handle: SearchHandle, val blocked: String? = null) : Closeable {
    /** How many users answered, and with how many files (all formats, before grouping). */
    val responses get() = handle.results.size
    val files get() = handle.results.sumOf { it.files.size }
    private val hits = CopyOnWriteArrayList<AlbumHit>()
    private val listeners = CopyOnWriteArrayList<(List<AlbumHit>) -> Unit>()
    val query get() = handle.query
    val startedAt get() = handle.startedAt
    init { handle.onResult { r -> hits.addAll(AlbumHit.from(r)); val snap = albums; listeners.forEach { runCatching { it(snap) } } } }
    val albums: List<AlbumHit> get() = hits.sortedWith(compareByDescending<AlbumHit> { it.lossless }.thenByDescending { it.score })
    fun onChange(l: (List<AlbumHit>) -> Unit) { listeners += l; l(albums) }
    override fun close() = handle.close()
}

/**
 * Soulseek acquisition on this device (phone or Windows player): the built-in client, the engine
 * (verify-then-promote into the library) and the album download flow. Platform code supplies the
 * import sink, the working directory and how shared files are opened.
 */
class Acquirer(
    private val library: Library,
    val client: SoulseekClient,
    workDir: File,
    sink: ImportSink,
    identity: IdentityResolver?,
    private val deviceId: String,
    cfg: EngineConfig = EngineConfig(musicDir = workDir),
) : Closeable {
    private val coversDir = File(workDir, "covers").apply { mkdirs() }
    val network = NativeNetwork(client, File(workDir, "downloads").apply { mkdirs() })
    val engine = AcquisitionEngine(library, network, identity, cfg, sink)
    private val bg = Executors.newSingleThreadExecutor { Thread(it, "acquirer").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArrayList<(DownloadDto) -> Unit>()

    fun onDownload(l: (DownloadDto) -> Unit) { listeners += l }

    fun start() {
        client.start()
        engine.start { d -> listeners.forEach { runCatching { it(d) } } }
    }

    override fun close() { engine.stop(); client.close(); bg.shutdownNow() }

    val state: ClientState get() = client.state
    fun downloads(): List<DownloadDto> = engine.list()
    fun cancel(id: String) = engine.cancel(id)
    fun select(id: String, candidateId: String) = engine.select(id, candidateId)
    /** Asks for a track by name: the engine searches, ranks and picks (the "Get FLACs" route). */
    fun requestByName(artist: String, title: String, album: String? = null) =
        engine.request(com.fidelis.hub.api.DownloadRequest(artist, title, album), deviceId)

    fun search(query: String): LiveSearch = LiveSearch(client.search(query), client.blockedPhrase(query))

    /**
     * Downloads [tracks] of an album (all of them by default). The folder is listed first when the
     * search showed only part of it, and its cover is fetched so imports carry it.
     */
    fun downloadAlbum(hit: AlbumHit, tracks: List<FileInfo>? = null, onQueued: (Int) -> Unit = {}) = bg.execute {
        var files = tracks ?: hit.tracks
        var cover = hit.cover
        if (tracks == null) runCatching { client.folderContents(hit.user, hit.folder) }.getOrNull()?.let { listing ->
            val inFolder = listing.filter { it.folder == hit.folder }
            inFolder.filter { it.extension in AlbumHit.AUDIO }.takeIf { it.size > files.size }?.let { files = it.sortedBy { f -> f.path.lowercase() } }
            cover = cover ?: inFolder.filter { it.extension in AlbumHit.IMAGES }.maxByOrNull { it.size }
        }
        val coverFile = cover?.let { fetchCover(hit.user, it) }
        files.filter { it.extension == "flac" }.forEach { f ->
            engine.requestFile(FilePick(hit.user, f.path, f.size, f.bitDepth, f.sampleRate, f.durationSec,
                artist = hit.artist, album = hit.album, cover = coverFile), deviceId)
        }
        onQueued(files.count { it.extension == "flac" })
    }

    private fun fetchCover(user: String, img: FileInfo): File? {
        if (img.size > 16L shl 20) return null
        val dest = File(coversDir, network.localFile(user, img.path).name)
        if (dest.isFile && dest.length() == img.size) return dest
        val d = client.download(user, img.path, img.size, dest)
        val end = System.currentTimeMillis() + 60_000
        while (!d.state.terminal && System.currentTimeMillis() < end) Thread.sleep(200)
        if (!d.state.terminal) d.cancel()
        return dest.takeIf { d.state == TransferState.COMPLETED && it.isFile }
    }

    /** Rebuilds what this device shares from its library. [open] reads a library file by its path/URI. */
    fun refreshShares(open: (String) -> InputStream) = bg.execute { client.setShares(sharesOf(library, open)) }

    fun setSharing(on: Boolean) = client.setSharing(on)

    companion object {
        /** Virtual paths: `@@fidelis\Artist\Album (Year)\NN Title.flac`. Local paths never leave the device. */
        fun sharesOf(library: Library, open: (String) -> InputStream): ShareIndex {
            fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "_" }
            val seen = HashSet<String>()
            val entries = library.db.catalogQueries.sharedTracks().executeAsList().mapNotNull { t ->
                val album = t.album?.let { a -> clean(a) + (t.year?.let { " ($it)" } ?: "") } ?: "Singles"
                val num = t.position?.let { "%02d ".format(it) } ?: ""
                var path = "@@fidelis\\${clean(t.artist_name)}\\$album\\$num${clean(t.title)}.flac"
                if (!seen.add(path)) path = path.removeSuffix(".flac") + " (${seen.size}).flac"
                val secs = if (t.sample_rate > 0) (t.total_samples / t.sample_rate).toInt() else 0
                SharedEntry(FileInfo(path, t.file_size, mapOf(Attr.DURATION to secs, Attr.SAMPLE_RATE to t.sample_rate.toInt(), Attr.BIT_DEPTH to t.bits_per_sample.toInt()))) { open(t.path) }
            }
            return ShareIndex(entries)
        }
    }
}
