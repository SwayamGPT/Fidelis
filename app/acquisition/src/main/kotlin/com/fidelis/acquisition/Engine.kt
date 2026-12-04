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
    /** Where slskd saves completed downloads (its `directories.downloads`). */
    val slskdDownloads: File,
    /** The library root; imports land here. Staging lives inside it so promotion is an atomic rename. */
    val musicDir: File,
    val searchTimeoutMs: Int = 15_000,
    /** Auto-start the download only when the best candidate is this good and nothing needs review. */
    val autoSelectScore: Double = 70.0,
    val maxCandidates: Int = 10,
    val stallTimeoutMs: Long = 10 * 60_000,
    val retryDelaysMs: List<Long> = listOf(60 * 60_000L, 6 * 60 * 60_000L, 24 * 60 * 60_000L),
    val tickMs: Long = 1000,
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
    private val slskd: SlskdClient,
    private val identity: IdentityResolver?,
    private val cfg: EngineConfig,
    clock: () -> Long = System::currentTimeMillis,
) : StoredAcquisition(library.db, clock) {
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

    override fun cancel(id: String): Boolean {
        val d = q.downloadById(id).executeAsOneOrNull() ?: return false
        if (d.state in States.TERMINAL) return true
        val w = work(d)
        w.selected?.let { sel -> w.candidates.firstOrNull { it.id == sel } }?.let { c ->
            runCatching { slskd.findTransfer(c.user, c.filename)?.let { t -> if (!t.isCompleted) slskd.cancel(c.user, t.id) } }
        }
        w.staging?.let { File(it).delete() }
        transition(d.id, States.REJECTED, "cancelled")
        return true
    }

    override fun select(id: String, candidateId: String): DownloadDto? {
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
        return DownloadDto(d.id, d.state, d.artist, d.title, d.album, d.error, d.attempts.toInt(),
            w.candidates.map { CandidateDto(it.id, it.user, it.filename.split('\\', '/').last(), it.size, it.score,
                listOfNotNull(it.bitDepth?.let { b -> "$b-bit" }, it.sampleRate?.let { r -> "${r / 1000.0} kHz" }).joinToString(" ").ifBlank { null },
                it.lengthSec?.let { s -> s * 1000L }, it.review) },
            d.created_at, d.updated_at)
    }

    // ---- engine ----------------------------------------------------------------------------------

    /** One pass over every active download. Each step is idempotent and checks the journal. */
    fun tick() {
        slskdStatus = runCatching { slskd.application().server.let { if (it.isLoggedIn) "connected" else "slskd not logged in (${it.state})" } }
            .getOrElse { "slskd unreachable" }
        if (slskdStatus != "connected") return
        for (d in q.activeDownloads().executeAsList()) {
            try {
                when (d.state) {
                    States.SEARCHING -> if ((d.next_attempt_at ?: 0) <= clock()) search(d)
                    States.DOWNLOADING -> download(d)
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
            val s = slskd.startSearch(query.searchText, cfg.searchTimeoutMs)
            save(d.id, w.copy(searchId = s.id)); return
        }
        if (!slskd.search(w.searchId!!).isComplete) return
        val responses = slskd.searchResponses(w.searchId!!)
        runCatching { slskd.deleteSearch(w.searchId!!) }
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
            slskd.enqueue(c.user, listOf(EnqueueFile(c.filename, c.size)))
            save(d.id, w.copy(enqueuedAt = now, lastProgressAt = now, lastBytes = 0)); return
        }
        val t = slskd.findTransfer(c.user, c.filename) ?: return
        when {
            t.succeeded -> {
                journal(d.id, "downloaded", localPathFor(cfg.slskdDownloads, c.filename).path)
                transition(d.id, States.VERIFYING, null)
            }
            t.isCompleted -> nextCandidate(d, w, "transfer ${t.state.substringAfter(", ")}")
            t.bytesTransferred > w.lastBytes -> save(d.id, w.copy(lastBytes = t.bytesTransferred, lastProgressAt = now))
            now - (w.lastProgressAt ?: now) > cfg.stallTimeoutMs -> { runCatching { slskd.cancel(c.user, t.id) }; nextCandidate(d, w, "stalled") }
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
        val (ok, why, durationMs) = try {
            FlacDecoder(ChannelSource.open(f)).use { dec ->
                while (dec.decodeFrame() != null) { /* CRC-checked */ }
                when (dec.md5Status) {
                    Md5Status.MISMATCH -> Triple(false, "decoded audio does not match its MD5", dec.info.durationMs)
                    else -> Triple(true, null, dec.info.durationMs)
                }
            }
        } catch (e: FlacFormatException) { Triple(false, "not a valid FLAC: ${e.message}", 0L) }
        if (!ok) return reject(d, w, f, why!!)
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
        val w = work(d)
        val src = downloadedFile(d) ?: return fail(d, "downloaded file missing")
        stagingDir.mkdirs()
        val staged = File(stagingDir, "${d.id}.flac")
        if (!staged.isFile) {
            val tmp = File(stagingDir, "${d.id}.part")
            Files.copy(src.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        FlacTagWriter.rewrite(staged, tags(d, w.identity))
        save(d.id, w.copy(staging = staged.path))
        journal(d.id, "metadata", w.identity?.source ?: "request")
        transition(d.id, States.IMPORTING, null)
    }

    private fun tags(d: Downloads, id: Identity?): Map<String, List<String>> = buildMap {
        put("TITLE", listOf(id?.title ?: d.title))
        put("ARTIST", listOf(id?.artist ?: d.artist))
        (id?.album ?: d.album)?.let { put("ALBUM", listOf(it)) }
        (id?.albumArtist)?.let { put("ALBUMARTIST", listOf(it)) }
        id?.trackNumber?.let { put("TRACKNUMBER", listOf(it.toString())) }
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

    /** Deterministic destination: <music>/<Album artist>/<Album (Year)>/<NN> <Title>.flac */
    fun destination(d: Downloads, id: Identity?): File {
        fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').take(120).ifBlank { "_" }
        val artist = clean(id?.albumArtist ?: id?.artist ?: d.artist)
        val album = (id?.album ?: d.album)?.let { a -> clean(a + (id?.date?.take(4)?.let { " ($it)" } ?: "")) } ?: "Singles"
        val num = id?.trackNumber?.let { "%02d ".format(it) } ?: ""
        val disc = id?.disc?.takeIf { it > 1 }?.let { "$it-" } ?: ""
        return File(File(File(cfg.musicDir, artist), album), "$disc$num${clean(id?.title ?: d.title)}.flac")
    }

    private fun import(d: Downloads) {
        val w = work(d)
        val steps = q.journalOf(d.id).executeAsList().associate { it.step to it.detail }
        var dest = steps["promoted"]?.let(::File)
        if (dest == null) {
            val staged = w.staging?.let(::File)?.takeIf { it.isFile } ?: run { transition(d.id, States.METADATA_MATCHING, "staging lost; redoing metadata"); return }
            var target = destination(d, w.identity)
            if (target.exists()) {
                // Same audio already there (a previous import or the user's own copy): keep that one.
                if (sameAudio(target, staged)) { staged.delete(); journal(d.id, "promoted", target.path); dest = target }
                else target = File(target.parentFile, target.nameWithoutExtension + " [" + d.id.take(8) + "].flac")
            }
            if (dest == null) {
                target.parentFile.mkdirs()
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                journal(d.id, "promoted", target.path)
                dest = target
            }
        }
        if ("committed" !in steps) {
            val real = dest.toPath().toRealPath().toFile()
            library.scan(sequenceOf(FileEntry(real, real.path)), markMissing = false)
            library.db.filesQueries.fileByPath(real.path).executeAsOneOrNull()?.let { library.db.filesQueries.setAuthenticity("CLAIMED_LOSSLESS", it.id) }
            journal(d.id, "committed", real.path)
        }
        journal(d.id, "complete", null)
        // Clean up the slskd side: the downloaded copy and the transfer record.
        downloadedFile(d)?.delete()
        selected(w)?.let { c -> runCatching { slskd.findTransfer(c.user, c.filename)?.let { slskd.cancel(c.user, it.id, remove = true) } } }
        transition(d.id, States.AVAILABLE, null)
    }

    private fun sameAudio(a: File, b: File): Boolean = runCatching {
        FlacDecoder(ChannelSource.open(a)).use { x -> FlacDecoder(ChannelSource.open(b)).use { y -> x.info.md5Known && x.info == y.info } }
    }.getOrDefault(false)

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
