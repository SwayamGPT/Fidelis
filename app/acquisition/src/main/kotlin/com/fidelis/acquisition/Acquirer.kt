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
        val AUDIO = setOf("flac", "wav", "wave", "aiff", "aif", "aifc", "ape", "wv", "alac", "m4a", "mp3", "ogg", "opus", "aac", "wma")
        val IMAGES = setOf("jpg", "jpeg", "png")
        /** cover/folder/front first (in the album folder before subfolders), else the largest image. */
        fun bestCover(files: List<FileInfo>): FileInfo? {
            val imgs = files.filter { it.extension in IMAGES }
            val named = imgs.filter { it.basename.lowercase().substringBeforeLast('.').let { n -> n == "cover" || n == "folder" || n == "front" || n.startsWith("front") || n.startsWith("cover") } }
            return named.minByOrNull { it.path.count { c -> c == '\\' } } ?: imgs.maxByOrNull { it.size }
        }

        fun fmtRate(sr: Int) = if (sr % 1000 == 0) "${sr / 1000}" else "%.1f".format(java.util.Locale.ROOT, sr / 1000.0)

        /** Groups one peer's answer into album cards (one per folder that holds audio). */
        fun from(r: SearchResult): List<AlbumHit> = r.files.groupBy { it.folder }.mapNotNull { (folder, files) ->
            val tracks = files.filter { it.extension in AUDIO }.sortedBy { it.path.lowercase() }
            if (tracks.isEmpty()) return@mapNotNull null
            val g = PathGuess.parse(tracks.first().path)
            val cover = bestCover(files)
            // Lossless means every track is in a lossless codec (mixed FLAC/WAV/AIFF albums count).
            val lossless = tracks.all { com.fidelis.codec.flac.AudioFormats.isLossless(it.extension) == true }
            val speedPts = min(30.0, r.uploadSpeed / 100_000.0)   // 3 MB/s and up: full marks
            val score = ((if (r.slotFree) 30 else 0) + speedPts - min(20.0, r.queueLength.toDouble()) +
                (if (lossless) 20 else 0) + (if ((tracks.mapNotNull { it.bitDepth }.maxOrNull() ?: 0) >= 24) 5 else 0) + min(15, tracks.size * 2))
                .toInt().coerceIn(0, 100)
            AlbumHit(r.username, folder, g.artist, g.album ?: folder.substringAfterLast('\\'), g.year, tracks, cover,
                r.slotFree, r.queueLength, r.uploadSpeed, lossless, score)
        }
    }
}

val QUALITY_ORDER: Comparator<AlbumHit> = compareByDescending<AlbumHit> { it.lossless }
    .thenByDescending { it.bitDepth ?: 0 }.thenByDescending { it.sampleRate ?: 0 }.thenByDescending { it.score }
    .thenBy { it.key }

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
    /** Best first: lossless, then bit depth, then sample rate, then the source's score (speed, slot, queue). */
    val albums: List<AlbumHit> get() = hits.sortedWith(QUALITY_ORDER)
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
    /** Fallback covers when a sharer's folder has none (Cover Art Archive). Null in tests. */
    coverArt: CoverArt? = CoverArt(),
    /** Further providers (BitTorrent), when the user turned them on. */
    extraProviders: List<com.fidelis.acquisition.provider.AcquisitionProvider> = emptyList(),
) : Closeable {
    private val coversDir = File(workDir, "covers").apply { mkdirs() }
    val network = NativeNetwork(client, File(workDir, "downloads").apply { mkdirs() })

    /** Save to library from a stream: stage the cached bytes so the download resumes after them (spec §3). */
    fun preseedFromStream(user: String, path: String, prefix: com.fidelis.codec.flac.ByteSource, length: Long) = network.preseed(user, path, prefix, length)
    val engine = AcquisitionEngine(library, network, identity, cfg, sink, coverArt = coverArt, extraProviders = extraProviders)
    private val bg = Executors.newCachedThreadPool { Thread(it, "acquirer").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArrayList<(DownloadDto) -> Unit>()

    fun onDownload(l: (DownloadDto) -> Unit) { listeners += l }

    /** [soulseek] false: only other providers run (BitTorrent without a Soulseek account). */
    fun start(soulseek: Boolean = true) {
        if (soulseek) client.start()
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
     * Downloads [tracks] of an album (all of them by default). The folder is listed first (to find
     * tracks the search did not show, and the cover). The cover is requested before the tracks, so
     * it is first in the sharer's queue, but nothing waits for it: each track's metadata step
     * waits a few minutes for it, then falls back to the Cover Art Archive.
     */
    fun downloadAlbum(hit: AlbumHit, tracks: List<FileInfo>? = null, onQueued: (Int) -> Unit = {}) =
        downloadAlbumGuarded(hit, tracks, allowDuplicates = false) { n, _ -> onQueued(n) }

    /**
     * Like [downloadAlbum], but reports what the duplicate guard skipped ("3 already in your
     * library"). [allowDuplicates] downloads them anyway.
     */
    fun downloadAlbumGuarded(hit: AlbumHit, tracks: List<FileInfo>? = null, allowDuplicates: Boolean = false,
                             onQueued: (Int, Map<String, Int>) -> Unit = { _, _ -> }) = bg.execute {
        var files = tracks ?: hit.tracks
        var cover = hit.cover
        runCatching { client.folderContents(hit.user, hit.folder, timeoutMs = 20_000) }.getOrNull()?.let { listing ->
            // The album folder and its subfolders (Scans, Artwork, CD1/CD2…).
            val inFolder = listing.filter { it.folder == hit.folder || it.folder.startsWith(hit.folder + "\\") }
            if (tracks == null) inFolder.filter { it.folder == hit.folder && it.extension in AlbumHit.AUDIO }
                .takeIf { it.size > files.size }?.let { files = it.sortedBy { f -> f.path.lowercase() } }
            cover = cover ?: AlbumHit.bestCover(inFolder)
        }
        // Per track: every file the format policy accepts (a mixed-format album is allowed).
        val flacs = files.filter { f -> engine.formatPolicy().refusal(FormatClaim.of(f.extension, f.bitDepth, f.sampleRate)) == null }
        val coverDownload = cover?.takeIf { it.size <= 16L shl 20 }?.let { img ->
            val dest = File(coversDir, network.localFile(hit.user, img.path).name)
            if (dest.isFile && dest.length() == img.size) null to dest else client.download(hit.user, img.path, img.size, dest) to dest
        }
        val ready = coverDownload?.takeIf { it.first == null }?.second
        val skipped = linkedMapOf<String, Int>()
        val ids = flacs.mapNotNull { f ->
            val pick = FilePick(hit.user, f.path, f.size, f.bitDepth, f.sampleRate, f.durationSec,
                artist = hit.artist, album = hit.album, cover = ready, coverPending = coverDownload != null && ready == null)
            if (allowDuplicates) engine.requestFile(pick, deviceId).id
            else engine.requestFileIfNew(pick, deviceId).let { (d, why) -> if (why != null) skipped.merge(why, 1, Int::plus); d?.id }
        }
        onQueued(ids.size, skipped)
        val d = coverDownload?.first ?: return@execute
        // Attach the cover when it lands; give up after 30 min (the import has fallen back by then).
        val end = System.currentTimeMillis() + 30 * 60_000
        while (!d.state.terminal && System.currentTimeMillis() < end) Thread.sleep(500)
        if (!d.state.terminal) d.cancel()
        val got = coverDownload.second.takeIf { d.state == TransferState.COMPLETED && it.isFile }
        ids.forEach { engine.setCover(it, got) }
    }

    @Volatile var shareSettings: ShareSettings = ShareSettings(); private set
    @Volatile private var metered = false

    /** Rebuilds what this device shares from its library. [open] reads a library file by its path/URI. */
    fun refreshShares(open: (String) -> InputStream) = bg.execute { client.setShares(sharesOf(library, open, shareSettings)) }

    fun setSharing(on: Boolean) { shareSettings = shareSettings.copy(enabled = on); applySharing() }

    /** The per-service controls; rebuild the shares with [refreshShares] after a folder or format change. */
    fun setShareSettings(s: ShareSettings) { shareSettings = s; client.setUploadLimits(s.uploadSlots, s.uploadLimitBps); applySharing() }

    /** The network became metered (mobile data) or not: uploads follow "uploads on mobile data". */
    fun setMetered(m: Boolean) { metered = m; applySharing() }

    private fun applySharing() = client.setSharing(shareSettings.enabled && (!metered || shareSettings.uploadsOnMobileData))

    companion object {
        /**
         * Virtual paths: `@@fidelis\Artist\Album (Year)\NN Title.<ext>`, the extension of the file's own
         * codec. Local paths never leave the device. Only what [settings] allows is shared: by default
         * verified files of every shareable codec.
         */
        fun sharesOf(library: Library, open: (String) -> InputStream, settings: ShareSettings = ShareSettings()): ShareIndex {
            fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "_" }
            val seen = HashSet<String>()
            val entries = library.db.catalogQueries.sharedTracks().executeAsList().mapNotNull { t ->
                if (!settings.allows(t.path, t.codec, t.verification_state)) return@mapNotNull null
                val ext = com.fidelis.codec.flac.AudioFormats.byCodec(t.codec)?.extensions?.let { e -> e.firstOrNull { t.path.lowercase().endsWith(".$it") } ?: e.first() } ?: "flac"
                val album = t.album?.let { a -> clean(a) + (t.year?.let { " ($it)" } ?: "") } ?: "Singles"
                val num = t.position?.let { "%02d ".format(it) } ?: ""
                var path = "@@fidelis\\${clean(t.artist_name)}\\$album\\$num${clean(t.title)}.$ext"
                if (!seen.add(path)) path = path.removeSuffix(".$ext") + " (${seen.size}).$ext"
                val secs = if (t.sample_rate > 0) (t.total_samples / t.sample_rate).toInt() else 0
                SharedEntry(FileInfo(path, t.file_size, mapOf(Attr.DURATION to secs, Attr.SAMPLE_RATE to t.sample_rate.toInt(), Attr.BIT_DEPTH to t.bits_per_sample.toInt()))) { open(t.path) }
            }
            return ShareIndex(entries)
        }
    }
}
