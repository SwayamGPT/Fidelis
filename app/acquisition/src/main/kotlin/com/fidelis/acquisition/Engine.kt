package com.fidelis.acquisition

import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.flac.FlacTagWriter
import com.fidelis.codec.flac.Md5Status
import com.fidelis.hub.api.CandidateDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.FileEntry
import com.fidelis.library.Library
import com.fidelis.library.db.Downloads
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class EngineConfig(
    /** Where slskd saves completed downloads (its `directories.downloads`); unused with the built-in client. */
    val slskdDownloads: File = File("."),
    /**
     * The library root for [FileImportSink]; staging lives inside it so promotion is an atomic rename.
     * With another sink (Android MediaStore) it is just the engine's working directory.
     */
    val musicDir: File,
    val searchTimeoutMs: Int = 15_000,
    /** Auto-start the download only when the best candidate is this good and nothing needs review. */
    val autoSelectScore: Double = 70.0,
    val maxCandidates: Int = 10,
    val stallTimeoutMs: Long = 10 * 60_000,
    val retryDelaysMs: List<Long> = listOf(60 * 60_000L, 6 * 60 * 60_000L, 24 * 60 * 60_000L),
    val tickMs: Long = 1000,
    /** How long the metadata step waits for a folder cover that is still downloading. */
    val coverWaitMs: Long = 5 * 60_000,
    /** What the authenticity inspection may reject. By default only confirmed damage. */
    val inspectPolicy: com.fidelis.library.inspect.InspectPolicy = com.fidelis.library.inspect.InspectPolicy.DEFAULT,
    /** Read at each verification when set (a setting the user can change while running). */
    val inspectPolicyOf: (() -> com.fidelis.library.inspect.InspectPolicy)? = null,
)

/** Persisted per-download engine state (downloads.work). */
@Serializable
data class Work(
    val identity: Identity? = null,
    val identityTried: Boolean = false,
    val searchId: String? = null,
    val candidates: List<StoredCandidate> = emptyList(),
    val selected: String? = null,
    val failedCandidates: List<String> = emptyList(),
    val enqueuedAt: Long? = null,
    val lastProgressAt: Long? = null,
    val lastBytes: Long = 0,
    val staging: String? = null,
    /** Cover image downloaded with the album (embedded at the metadata step). */
    val cover: String? = null,
    /** The folder's cover is still downloading: the metadata step waits for it (up to coverWaitMs). */
    val coverPending: Boolean = false,
    val coverWaitSince: Long? = null,
    /** The Cover Art Archive was already asked (fallback when the folder has no cover). */
    val caaTried: Boolean = false,
    /** Picked by the user from search results: keep this source, never auto-switch. */
    val picked: Boolean = false,
    val size: Long? = null,
    val trackNumber: Int? = null,
    /** The downloaded file's own tags (direct picks without a MusicBrainz match keep them). */
    val ownTags: Map<String, List<String>> = emptyMap(),
    /** The inspection's label and findings (text) once verified. */
    val quality: String? = null,
    val inspection: String? = null,
)

/** A file the user picked from search results. */
data class FilePick(
    val user: String,
    val path: String,
    val size: Long,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val lengthSec: Int? = null,
    val artist: String? = null,
    val album: String? = null,
    val title: String? = null,
    val trackNumber: Int? = null,
    /** A cover image already downloaded for this album. */
    val cover: File? = null,
    /** The album's cover is being fetched separately and will be attached with [AcquisitionEngine.setCover]. */
    val coverPending: Boolean = false,
)

@Serializable
data class StoredCandidate(
    val id: String,
    val user: String,
    val filename: String,
    val size: Long,
    val score: Double,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val lengthSec: Int? = null,
    val review: List<String> = emptyList(),
)

/**
 * The acquisition state machine (docs/architecture.md, Acquisition):
 * Searching → CandidatesFound → AwaitingSelection / Downloading → Verifying → MetadataMatching →
 * Importing → Available; side exits NotFound, Rejected, Failed (retried with backoff).
 *
 * All state is in the library DB (downloads.state, downloads.work, import_journal), so every step is
 * resumable after a crash or restart. Imports are verify-then-promote: nothing is visible in the
 * library until the file has passed a full decode, carries its tags and sits at its final path.
 */
class AcquisitionEngine(
    private val library: Library,
    private val net: PeerNetwork,
    private val identity: IdentityResolver?,
    private val cfg: EngineConfig,
    private val sink: ImportSink = FileImportSink(cfg.musicDir),
    clock: () -> Long = System::currentTimeMillis,
    /** Fallback covers (Cover Art Archive) when the sharer's folder has none. Null = folder covers only. */
    private val coverArt: CoverArt? = null,
) : StoredAcquisition(library.db, clock) {
    /** The hub route: slskd's REST API, files under [EngineConfig.slskdDownloads]. */
    constructor(library: Library, slskd: SlskdClient, identity: IdentityResolver?, cfg: EngineConfig, clock: () -> Long = System::currentTimeMillis) :
        this(library, SlskdNetwork(slskd, cfg.slskdDownloads), identity, cfg, FileImportSink(cfg.musicDir), clock)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private var publish: (DownloadDto) -> Unit = {}
    private var exec: ScheduledExecutorService? = null
    @Volatile private var slskdStatus = "starting"
    override val status get() = slskdStatus

    val stagingDir get() = File(cfg.musicDir, ".fidelis-staging")

    override fun start(publish: (DownloadDto) -> Unit) {
        this.publish = publish
        reconcile()
        exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "acquisition").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ runCatching { tick() } }, 0, cfg.tickMs, TimeUnit.MILLISECONDS)
        }
    }

    override fun stop() { exec?.shutdownNow() }

    /** For callers that drive [tick] themselves (tests, tools). */
    fun setPublisher(p: (DownloadDto) -> Unit) { publish = p }

    // ---- API -------------------------------------------------------------------------------------

    @Synchronized override fun cancel(id: String): Boolean {
        val d = q.downloadById(id).executeAsOneOrNull() ?: return false
        if (d.state in States.TERMINAL) return true
        val w = work(d)
        w.selected?.let { sel -> w.candidates.firstOrNull { it.id == sel } }?.let { c ->
            runCatching { net.cancel(c.user, c.filename) }
        }
        w.staging?.let { File(it).delete() }
        transition(d.id, States.REJECTED, "cancelled")
        return true
    }

    @Synchronized override fun select(id: String, candidateId: String): DownloadDto? {
        val d = q.downloadById(id).executeAsOneOrNull() ?: return null
        if (d.state != States.AWAITING_SELECTION) return null
        val w = work(d)
        if (w.candidates.none { it.id == candidateId }) return null
        save(d.id, w.copy(selected = candidateId, enqueuedAt = null))
        transition(d.id, States.DOWNLOADING, null)
        return get(id)
    }

    override fun dto(d: Downloads): DownloadDto {
        val w = work(d)
        val sel = selected(w)
        return DownloadDto(d.id, d.state, d.artist, d.title, d.album, d.error, d.attempts.toInt(),
            w.candidates.map { CandidateDto(it.id, it.user, it.filename.split('\\', '/').last(), it.size, it.score,
                listOfNotNull(it.bitDepth?.let { b -> "$b-bit" }, it.sampleRate?.let { r -> "${r / 1000.0} kHz" }).joinToString(" ").ifBlank { null },
                it.lengthSec?.let { s -> s * 1000L }, it.review) },
            d.created_at, d.updated_at,
            bytes = w.lastBytes, sizeBytes = sel?.size,
            source = sel?.let { "${it.user} · ${it.filename.split('\\', '/').last()}" }, quality = w.quality)
    }

    // ---- duplicate guard ------------------------------------------------------------------------
    private fun norm(s: String?) = s?.let { com.fidelis.library.Keys.fold(it).replace(Regex("[^a-z0-9]"), "") }.orEmpty()
    @Volatile private var libraryIndex: Pair<Long, Map<String, List<String>>>? = null

    /** "artist|title" (folded) → file paths of every track in the library; rebuilt at most every 10 s. */
    private fun libraryKeys(): Map<String, List<String>> {
        val now = System.nanoTime() / 1_000_000
        libraryIndex?.takeIf { now - it.first < 10_000 }?.let { return it.second }
        val keys = library.db.catalogQueries.allTracks().executeAsList().groupBy({ norm(it.artist_name) + "|" + norm(it.title) }, { it.path })
        libraryIndex = now to keys
        return keys
    }

    /** Whether the library file [key] is still in storage (the user may have deleted it since). */
    private fun stillThere(key: String) = runCatching { sink.entry(key) != null }.getOrDefault(false)

    /** Whether the file a finished download imported is still there. */
    private fun importStillThere(d: Downloads): Boolean =
        q.journalOf(d.id).executeAsList().firstOrNull { it.step == "promoted" }?.detail?.let(::stillThere) ?: false

    /**
     * Why [p] would be a duplicate, or null: the same file from the same user already queued, or
     * the same artist and title already downloading or already in the library. Songs whose file was
     * deleted do not count: they can be downloaded again.
     */
    @Synchronized fun duplicateOf(p: FilePick): String? {
        val g = PathGuess.parse(p.path)
        val artist = norm(p.artist ?: g.artist)
        val title = norm(p.title ?: g.title)
        for (d in q.allDownloads().executeAsList()) {
            if (d.state in States.TERMINAL && d.state != States.AVAILABLE) continue
            val w = runCatching { work(d) }.getOrNull()
            if (w?.candidates?.any { it.user == p.user && it.filename == p.path } == true) {
                if (d.state != States.AVAILABLE) return "already downloading"
                if (importStillThere(d)) return "already downloaded"
            }
            if (title.isNotEmpty() && norm(d.title) == title && (artist.isEmpty() || norm(d.artist) == artist) && d.state != States.AVAILABLE) return "already downloading"
        }
        if (title.isNotEmpty() && artist.isNotEmpty() && libraryKeys()["$artist|$title"].orEmpty().any(::stillThere)) return "already in your library"
        return null
    }

    /** [requestFile] unless the pick is a duplicate; returns the download or the reason it was skipped. */
    @Synchronized fun requestFileIfNew(p: FilePick, deviceId: String): Pair<DownloadDto?, String?> {
        duplicateOf(p)?.let { return null to it }
        return requestFile(p, deviceId) to null
    }

    /** A file picked on the search screen: straight to Downloading, then the same checks as any import. */
    @Synchronized fun requestFile(p: FilePick, deviceId: String): DownloadDto {
        val g = PathGuess.parse(p.path)
        val id = java.util.UUID.randomUUID().toString()
        val now = clock()
        q.insertDownload(id, States.DOWNLOADING, p.artist ?: g.artist, p.title ?: g.title, p.album ?: g.album, null, p.lengthSec?.let { it * 1000L }, deviceId, now, now)
        save(id, Work(candidates = listOf(StoredCandidate("c0", p.user, p.path, p.size, 100.0, p.bitDepth, p.sampleRate, p.lengthSec)),
            selected = "c0", picked = true, cover = p.cover?.path, coverPending = p.coverPending && p.cover == null, size = p.size, trackNumber = p.trackNumber ?: g.track))
        return get(id)!!.also { publish(it) }
    }

    /**
     * Network work stops (e.g. on mobile data without the user's go-ahead): searches wait and
     * running transfers are dropped, keeping their partial files so they resume later. Files
     * already downloaded still get verified and imported.
     */
    @Volatile var paused = false; private set
    @Volatile var pauseReason: String? = null; private set

    @Synchronized fun pause(reason: String) {
        pauseReason = reason
        if (paused) return
        paused = true
        for (d in q.activeDownloads().executeAsList().filter { it.state == States.DOWNLOADING }) {
            val w = work(d)
            selected(w)?.let { c -> runCatching { net.cancel(c.user, c.filename) } }
            save(d.id, w.copy(enqueuedAt = null))
            q.setDownloadState(States.DOWNLOADING, reason, clock(), d.id)
            publish(dto(q.downloadById(d.id).executeAsOne()))
        }
    }

    fun resume() { paused = false; pauseReason = null }

    /** The album's cover arrived (or [cover] is null: it will not come). Ends the metadata step's wait. */
    @Synchronized fun setCover(id: String, cover: File?) {
        q.downloadById(id).executeAsOneOrNull()?.let { d -> val w = work(d); save(id, w.copy(cover = cover?.path ?: w.cover, coverPending = false)) }
    }

    // ---- engine ----------------------------------------------------------------------------------

    /** One pass over every active download. Each step is idempotent and checks the journal. */
    @Synchronized fun tick() {
        slskdStatus = runCatching { net.status() }.getOrElse { "network: ${it.message}" }
        if (slskdStatus != "connected") return
        for (d in q.activeDownloads().executeAsList()) {
            try {
                when (d.state) {
                    States.SEARCHING -> if (!paused && (d.next_attempt_at ?: 0) <= clock()) search(d)
                    States.DOWNLOADING -> if (!paused) download(d)
                    States.VERIFYING -> verify(d)
                    States.METADATA_MATCHING -> metadata(d)
                    States.IMPORTING -> import(d)
                }
            } catch (e: SlskdException) {
                // Transient slskd problem: leave the state; next tick retries.
                q.setDownloadState(d.state, "slskd: ${e.status}", clock(), d.id)
            } catch (e: Exception) {
                fail(d, "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun search(d: Downloads) {
        var w = work(d)
        if (!w.identityTried) {
            val id = runCatching { identity?.resolve(d.artist, d.title, d.duration_ms, d.mb_recording_id) }.getOrNull()
            w = w.copy(identity = id, identityTried = true); save(d.id, w)
        }
        val ident = w.identity
        val query = TrackQuery(ident?.artist ?: d.artist, ident?.title ?: d.title, (ident?.lengthMs ?: d.duration_ms)?.let { (it / 1000).toInt() })
        if (w.searchId == null) {
            val id = net.startSearch(query.searchText, cfg.searchTimeoutMs)
            save(d.id, w.copy(searchId = id)); return
        }
        if (!net.isSearchComplete(w.searchId!!)) return
        val responses = net.searchResponses(w.searchId!!)
        runCatching { net.deleteSearch(w.searchId!!) }
        val ranked = Ranking.rank(responses, query).candidates
            .filter { "${it.username}|${it.file.filename}" !in w.failedCandidates }
            .take(cfg.maxCandidates)
            .mapIndexed { i, c -> StoredCandidate("c$i", c.username, c.file.filename, c.file.size, Math.round(c.score * 10) / 10.0, c.file.bitDepth, c.file.sampleRate, c.file.length, c.manualReview) }
        w = w.copy(searchId = null, candidates = ranked)
        if (ranked.isEmpty()) { save(d.id, w); retryOrEnd(d, States.NOT_FOUND, "no acceptable FLAC found"); return }
        transition(d.id, States.CANDIDATES_FOUND, null)
        val best = ranked.first()
        val clear = best.score >= cfg.autoSelectScore && best.review.isEmpty() && (ranked.getOrNull(1)?.let { best.score - it.score >= 0 } ?: true)
        if (clear) { save(d.id, w.copy(selected = best.id, enqueuedAt = null)); transition(d.id, States.DOWNLOADING, null) }
        else { save(d.id, w); transition(d.id, States.AWAITING_SELECTION, null) }
    }

    private fun selected(w: Work) = w.candidates.firstOrNull { it.id == w.selected }

    private fun download(d: Downloads) {
        val w = work(d)
        val c = selected(w) ?: return nextCandidate(d, w, "no candidate selected")
        val now = clock()
        if (w.enqueuedAt == null) {
            net.enqueue(c.user, c.filename, c.size)
            save(d.id, w.copy(enqueuedAt = now, lastProgressAt = now, lastBytes = 0)); return
        }
        val t = net.transfer(c.user, c.filename)
        if (t == null) {
            // The transfer was lost (e.g. the app restarted): ask again.
            if (now - w.enqueuedAt > 30_000) save(d.id, w.copy(enqueuedAt = null))
            return
        }
        when {
            t.succeeded && t.localFile != null -> {
                journal(d.id, "downloaded", t.localFile.path)
                transition(d.id, States.VERIFYING, null)
            }
            t.completed -> nextCandidate(d, w, "transfer ${t.state}")
            t.bytes > w.lastBytes -> { save(d.id, w.copy(lastBytes = t.bytes, lastProgressAt = now)); if (d.error != t.state) q.setDownloadState(d.state, null, now, d.id) }
            // Waiting in the sender's queue is not a stall; only a transfer that stopped moving is.
            w.lastBytes > 0 && now - (w.lastProgressAt ?: now) > cfg.stallTimeoutMs -> { runCatching { net.cancel(c.user, c.filename) }; nextCandidate(d, w, "stalled") }
            else -> if (d.error != t.state && w.lastBytes == 0L) q.setDownloadState(d.state, t.state, now, d.id)
        }
    }

    private fun nextCandidate(d: Downloads, w: Work, why: String) {
        val failed = w.failedCandidates + listOfNotNull(selected(w)?.let { "${it.user}|${it.filename}" })
        val next = w.candidates.firstOrNull { "${it.user}|${it.filename}" !in failed && it.score >= cfg.autoSelectScore && it.review.isEmpty() }
        if (next != null) {
            save(d.id, w.copy(selected = next.id, failedCandidates = failed, enqueuedAt = null))
            q.setDownloadState(States.DOWNLOADING, "previous source failed: $why", clock(), d.id)
            publish(dto(q.downloadById(d.id).executeAsOne()))
        } else {
            save(d.id, w.copy(selected = null, failedCandidates = failed, candidates = emptyList(), enqueuedAt = null))
            retryOrEnd(d, States.FAILED, why)
        }
    }

    private fun downloadedFile(d: Downloads): File? = q.journalOf(d.id).executeAsList().lastOrNull { it.step == "downloaded" }?.detail?.let(::File)

    /** Full decode of the downloaded file: frame CRCs and STREAMINFO MD5, plus duration agreement. */
    private fun verify(d: Downloads) {
        val w = work(d)
        val f = downloadedFile(d)
        if (f == null || !f.isFile) return nextCandidate(d, w, "downloaded file missing")
        val c = selected(w)
        if (c != null && f.length() != c.size) return reject(d, w, f, "size ${f.length()} differs from advertised ${c.size}")
        // Full decode (frame CRCs, MD5, length) plus the authenticity inspection, in one pass.
        val report = ChannelSource.open(f).use { com.fidelis.library.inspect.Inspector.inspect(it) }
        (cfg.inspectPolicyOf?.invoke() ?: cfg.inspectPolicy).rejects(report)?.let { return reject(d, w, f, it) }
        val durationMs = try { FlacDecoder(ChannelSource.open(f)).use { it.info.durationMs } } catch (e: FlacFormatException) { 0L }
        save(d.id, w.copy(quality = report.chip, inspection = report.toText()))
        journal(d.id, "inspected", report.code)
        val expect = w.identity?.lengthMs ?: d.duration_ms
        if (expect != null && kotlin.math.abs(expect - durationMs) > 3000) return reject(d, w, f, "duration ${durationMs / 1000}s, expected ${expect / 1000}s")
        journal(d.id, "verified", "duration=$durationMs")
        transition(d.id, States.METADATA_MATCHING, null)
    }

    private fun reject(d: Downloads, w: Work, f: File, why: String) {
        f.delete()
        nextCandidate(d, w, why)
    }

    /** Copies into staging (same volume as the library) and writes the identity's tags there. */
    private fun metadata(d: Downloads) {
        var w = work(d)
        if (!w.identityTried) {
            val id = runCatching { identity?.resolve(d.artist, d.title, d.duration_ms, d.mb_recording_id) }.getOrNull()
            w = w.copy(identity = id, identityTried = true); save(d.id, w)
        }
        if (w.cover?.let { File(it).isFile } != true) {
            // The folder's cover may still be on its way (a busy sharer queues it): wait a little.
            if (w.coverPending) {
                val since = w.coverWaitSince ?: clock().also { save(d.id, w.copy(coverWaitSince = it)) }
                if (clock() - since < cfg.coverWaitMs) return
            }
            // No folder cover: the Cover Art Archive, by the identified release or by album name.
            val ca = coverArt
            if (ca != null && !w.caaTried) {
                val bytes = runCatching { ca.frontFor(w.identity?.releaseId, w.identity?.albumArtist ?: w.identity?.artist ?: d.artist, w.identity?.album ?: d.album) }.getOrNull()
                val f = bytes?.let { b -> File(stagingDir.apply { mkdirs() }, "${d.id}.cover").also { it.writeBytes(b) } }
                w = w.copy(cover = f?.path ?: w.cover, caaTried = true); save(d.id, w)
            }
        }
        val src = downloadedFile(d) ?: return fail(d, "downloaded file missing")
        stagingDir.mkdirs()
        val staged = File(stagingDir, "${d.id}.flac")
        if (!staged.isFile) {
            val tmp = File(stagingDir, "${d.id}.part")
            Files.copy(src.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        val cover = w.cover?.let(::File)?.takeIf { it.isFile && it.length() in 1..(16L shl 20) }?.let { f ->
            val b = f.readBytes()
            // PNG files start with 0x89 'P' 'N' 'G'; everything else we embed is JPEG.
            b to (if (b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()) "image/png" else "image/jpeg")
        }
        if (w.picked && w.ownTags.isEmpty()) {
            val own = runCatching { FlacDecoder(ChannelSource.open(staged)).use { it.comments?.tags } }.getOrNull().orEmpty()
            if (own.isNotEmpty()) { w = w.copy(ownTags = own); save(d.id, w) }
        }
        FlacTagWriter.rewrite(staged, tags(d, w), frontCover = cover)
        save(d.id, w.copy(staging = staged.path))
        journal(d.id, "metadata", w.identity?.source ?: "request")
        transition(d.id, States.IMPORTING, null)
    }

    private fun tags(d: Downloads, w: Work): Map<String, List<String>> {
        val id = w.identity
        // A pick that MusicBrainz could not identify keeps the sharer's tags (filled in where missing).
        if (id == null && w.ownTags.isNotEmpty()) return LinkedHashMap(w.ownTags).apply {
            putIfAbsent("TITLE", listOf(d.title)); putIfAbsent("ARTIST", listOf(d.artist))
            d.album?.let { putIfAbsent("ALBUM", listOf(it)) }
            w.trackNumber?.let { putIfAbsent("TRACKNUMBER", listOf(it.toString())) }
            put("FIDELIS_IMPORT_ID", listOf(d.id))
        }
        return tagsFor(d, id, w.trackNumber)
    }

    private fun tagsFor(d: Downloads, id: Identity?, track: Int?): Map<String, List<String>> = buildMap {
        put("TITLE", listOf(id?.title ?: d.title))
        put("ARTIST", listOf(id?.artist ?: d.artist))
        (id?.album ?: d.album)?.let { put("ALBUM", listOf(it)) }
        (id?.albumArtist)?.let { put("ALBUMARTIST", listOf(it)) }
        (id?.trackNumber ?: track)?.let { put("TRACKNUMBER", listOf(it.toString())) }
        id?.trackCount?.let { put("TRACKTOTAL", listOf(it.toString())) }
        id?.disc?.let { put("DISCNUMBER", listOf(it.toString())) }
        id?.date?.let { put("DATE", listOf(it)) }
        id?.isrc?.let { put("ISRC", listOf(it)) }
        id?.recordingId?.let { put("MUSICBRAINZ_TRACKID", listOf(it)) }
        id?.artistId?.let { put("MUSICBRAINZ_ARTISTID", listOf(it)) }
        id?.releaseId?.let { put("MUSICBRAINZ_ALBUMID", listOf(it)) }
        id?.releaseTrackId?.let { put("MUSICBRAINZ_RELEASETRACKID", listOf(it)) }
        put("FIDELIS_IMPORT_ID", listOf(d.id))
    }

    /** Deterministic placement: <Album artist>/<Album (Year)>/<NN> <Title>.flac */
    fun placement(d: Downloads, id: Identity?): Placement {
        fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').take(120).ifBlank { "_" }
        val w = work(d)
        fun own(k: String) = if (id == null) w.ownTags[k]?.firstOrNull()?.takeIf { it.isNotBlank() } else null
        val artist = clean(id?.albumArtist ?: id?.artist ?: own("ALBUMARTIST") ?: own("ARTIST") ?: d.artist)
        val year = id?.date?.take(4) ?: own("DATE")?.take(4)?.takeIf { it.all(Char::isDigit) }
        val album = (id?.album ?: own("ALBUM") ?: d.album)?.let { a -> clean(a + (year?.let { " ($it)" } ?: "")) } ?: "Singles"
        val num = (id?.trackNumber ?: own("TRACKNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull() ?: w.trackNumber)?.let { "%02d ".format(it) } ?: ""
        val disc = (id?.disc ?: own("DISCNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull())?.takeIf { it > 1 }?.let { "$it-" } ?: ""
        return Placement(artist, album, "$disc$num${clean(id?.title ?: own("TITLE") ?: d.title)}.flac")
    }

    private fun import(d: Downloads) {
        val w = work(d)
        val steps = q.journalOf(d.id).executeAsList().associate { it.step to it.detail }
        var key = steps["promoted"]
        if (key == null) {
            val staged = w.staging?.let(::File)?.takeIf { it.isFile } ?: run { transition(d.id, States.METADATA_MATCHING, "staging lost; redoing metadata"); return }
            key = sink.promote(staged, placement(d, w.identity), d.id)
            journal(d.id, "promoted", key)
        }
        if ("committed" !in steps) {
            val entry = sink.entry(key) ?: run { fail(d, "imported file vanished"); return }
            library.scan(sequenceOf(entry), markMissing = false)
            libraryIndex = null
            library.db.filesQueries.fileByPath(entry.path).executeAsOneOrNull()?.let { library.db.filesQueries.setAuthenticity("CLAIMED_LOSSLESS", it.id) }
            journal(d.id, "committed", entry.path)
        }
        journal(d.id, "complete", null)
        File(stagingDir, "${d.id}.cover").delete()
        // Clean up the network side: the downloaded copy and the transfer record.
        downloadedFile(d)?.delete()
        selected(w)?.let { c -> runCatching { net.cancel(c.user, c.filename, remove = true) } }
        transition(d.id, States.AVAILABLE, null)
    }

    /**
     * Startup recovery: staging files without an active import are removed; imports that were
     * promoted but not committed are committed by the next tick (the journal says where they are).
     */
    fun reconcile() {
        val active = q.activeDownloads().executeAsList().map { it.id }.toSet()
        stagingDir.listFiles()?.forEach { f ->
            val id = f.name.substringBefore('.')
            if (id !in active) f.delete() else if (f.name.endsWith(".part")) f.delete()
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun retryOrEnd(d: Downloads, terminal: String, why: String) {
        val attempt = d.attempts.toInt()
        if (attempt < cfg.retryDelaysMs.size) {
            q.scheduleRetry(clock() + cfg.retryDelaysMs[attempt], why, clock(), d.id)
            save(d.id, work(q.downloadById(d.id).executeAsOne()).copy(searchId = null, selected = null, enqueuedAt = null))
            publish(dto(q.downloadById(d.id).executeAsOne()))
        } else transition(d.id, terminal, why)
    }

    private fun fail(d: Downloads, why: String) = retryOrEnd(d, States.FAILED, why)

    private fun transition(id: String, state: String, error: String?) {
        q.setDownloadState(state, error, clock(), id)
        publish(dto(q.downloadById(id).executeAsOne()))
    }

    private fun journal(id: String, step: String, detail: String?) = q.journal(id, step, clock(), detail)

    private fun work(d: Downloads): Work = d.work?.let { runCatching { json.decodeFromString(Work.serializer(), it) }.getOrNull() } ?: Work()
    private fun save(id: String, w: Work) = q.setWork(json.encodeToString(Work.serializer(), w), clock(), id)
}
