package com.fidelis.acquisition

import com.fidelis.acquisition.provider.AcquisitionProvider
import com.fidelis.acquisition.provider.AttemptId
import com.fidelis.acquisition.provider.LookupResult
import com.fidelis.acquisition.provider.PayloadLostException
import com.fidelis.acquisition.provider.ResolvedCandidate
import com.fidelis.acquisition.provider.SoulseekProvider
import com.fidelis.acquisition.provider.TaskId
import com.fidelis.acquisition.provider.TerminalRecord
import com.fidelis.acquisition.provider.TransferEvent
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.flac.FlacTagWriter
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
    /** Which formats are accepted and in what order (per track). Read at each search when set. */
    val formatPolicy: FormatPreferencePolicy = FormatPreferencePolicy.DEFAULT,
    val formatPolicyOf: (() -> FormatPreferencePolicy)? = null,
    /** Per-volume space reservations; null = no accounting (tests, hub without limits). */
    val space: SpaceLedger? = null,
    /** Where a provider keeps its payload (torrent payload root, Soulseek downloads), for space accounting. */
    val payloadDirOf: (String) -> File? = { null },
)

/** One tag rewrite at a time across the app: at most one `.part` exists (the space model relies on it). */
object TagPermit

/** Serialises "is this file already in the library? then promote and insert". */
object CommitLock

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
    /** The coordinator's current attempt number, journalled before the provider is asked (0 = none yet). */
    val attemptNo: Int = 0,
    /** Set when the provider's record is ahead of ours: the task waits instead of guessing. */
    val needsReconciliation: String? = null,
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
    /** Claimed codec (FLAC, WAV, AIFF); the actual file decides after download. */
    val codec: String? = null,
    /** Which provider fetches it ("soulseek" or "torrent"); a torrent candidate names its file slot. */
    val provider: String = "soulseek",
    val groupId: String? = null,
    val fileIndex: Int? = null,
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
    /** Further providers (BitTorrent), by id. Soulseek is always present. */
    extraProviders: List<AcquisitionProvider> = emptyList(),
) : StoredAcquisition(library.db, clock) {
    /** The hub route: slskd's REST API, files under [EngineConfig.slskdDownloads]. */
    constructor(library: Library, slskd: SlskdClient, identity: IdentityResolver?, cfg: EngineConfig, clock: () -> Long = System::currentTimeMillis) :
        this(library, SlskdNetwork(slskd, cfg.slskdDownloads), identity, cfg, FileImportSink(cfg.musicDir), clock)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    /** Soulseek behind the provider boundary: its attempt records are the source of truth for transfers. */
    val provider = SoulseekProvider(library.db, net, clock)
    private val providers: Map<String, AcquisitionProvider> = (listOf<AcquisitionProvider>(provider) + extraProviders).associateBy { it.id.value }

    /** The provider of a download's selected candidate (Soulseek when none is named or known). */
    private fun providerOf(w: Work): AcquisitionProvider = selected(w)?.provider?.let { providers[it] } ?: provider
    private fun providerOf(d: Downloads): AcquisitionProvider = providerOf(work(d))
    private val steps get() = library.db.acquisitionQueries
    private var publish: (DownloadDto) -> Unit = {}
    private var exec: ScheduledExecutorService? = null
    @Volatile private var slskdStatus = "starting"
    override val status get() = slskdStatus

    val stagingDir get() = File(cfg.musicDir, ".fidelis-staging")

    /** The format policy in force now. */
    fun formatPolicy(): FormatPreferencePolicy = cfg.formatPolicyOf?.invoke() ?: cfg.formatPolicy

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
        runCatching { providerOf(w).cancel(TaskId(d.id)) }
        w.staging?.let { File(it).delete() }
        steps.importStep(d.id).executeAsOneOrNull()?.staging_path?.let { File(it).delete() }
        steps.deleteImportStep(d.id)
        transition(d.id, States.REJECTED, "cancelled")
        return true
    }

    @Synchronized override fun select(id: String, candidateId: String): DownloadDto? {
        val d = q.downloadById(id).executeAsOneOrNull() ?: return null
        if (d.state != States.AWAITING_SELECTION) return null
        val w = work(d)
        if (w.candidates.none { it.id == candidateId }) return null
        save(d.id, w.copy(selected = candidateId, enqueuedAt = null, attemptNo = w.attemptNo + 1))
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
            source = sel?.let { if (it.provider == "torrent") "BitTorrent · ${it.filename.split('\\', '/').last()}" else "${it.user} · ${it.filename.split('\\', '/').last()}" }, quality = w.quality,
            provider = sel?.provider, format = sel?.codec)
    }

    // ---- duplicate guard ------------------------------------------------------------------------
    private fun norm(s: String?) = s?.let { com.fidelis.library.Keys.fold(it).replace(NON_WORD, "") }.orEmpty()
    // Letters and digits of every script: with [^a-z0-9] every Japanese, Chinese or Korean title became "", so those
    // songs were never recognised as already downloading or already in the library.
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]")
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
        save(id, Work(candidates = listOf(StoredCandidate("c0", p.user, p.path, p.size, 100.0, p.bitDepth, p.sampleRate, p.lengthSec,
                codec = FormatClaim.of(p.path.substringAfterLast('.', ""), p.bitDepth, p.sampleRate).codec)),
            selected = "c0", picked = true, attemptNo = 1, cover = p.cover?.path, coverPending = p.coverPending && p.cover == null, size = p.size, trackNumber = p.trackNumber ?: g.track))
        return get(id)!!.also { publish(it) }
    }

    /** One file of a torrent group, chosen in the Add sheet (only audio files are offered). */
    data class TorrentPick(val groupId: String, val fileIndex: Int, val path: String, val size: Long, val artist: String?, val album: String?, val title: String?)

    /**
     * Files picked from a torrent: one download (coordinator task) per file, each with its own
     * verification, retry and deduplication; the torrent provider selects the file when it starts.
     */
    @Synchronized fun requestTorrentFiles(picks: List<TorrentPick>, deviceId: String, coverPending: Boolean = false): List<DownloadDto> {
        require(providers.containsKey("torrent")) { "BitTorrent is off" }
        // The whole selection must fit (library copies + payload) before anything starts.
        cfg.space?.let { sp ->
            val largest = picks.maxOfOrNull { it.size } ?: 0
            val needs = picks.flatMap { sp.needsOf(cfg.musicDir, it.size, cfg.payloadDirOf("torrent"), it.size) }
            sp.reserve("check:${picks.hashCode()}", needs, transient = largest); sp.release("check:${picks.hashCode()}")
        }
        return picks.map { p ->
            val g = PathGuess.parse(p.path)
            val id = java.util.UUID.randomUUID().toString()
            val now = clock()
            q.insertDownload(id, States.DOWNLOADING, p.artist ?: g.artist, p.title ?: g.title, p.album ?: g.album, null, null, deviceId, now, now)
            save(id, Work(candidates = listOf(StoredCandidate("c0", "torrent", p.path, p.size, 100.0,
                    codec = FormatClaim.of(p.path.substringAfterLast('.', ""), null, null).codec, provider = "torrent", groupId = p.groupId, fileIndex = p.fileIndex)),
                selected = "c0", picked = true, attemptNo = 1, size = p.size, trackNumber = g.track, coverPending = coverPending))
            cfg.space?.reserve(id, cfg.space.needsOf(cfg.musicDir, p.size, cfg.payloadDirOf("torrent"), p.size))
            get(id)!!.also { publish(it) }
        }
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
            runCatching { providerOf(w).pause(TaskId(d.id)) }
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
        // Only Soulseek work waits for Soulseek; other providers and local verify/import go on.
        val soulseekUp = slskdStatus == "connected"
        for (d in q.activeDownloads().executeAsList()) {
            try {
                when (d.state) {
                    States.SEARCHING -> if (soulseekUp && !paused && (d.next_attempt_at ?: 0) <= clock()) search(d)
                    States.DOWNLOADING -> if (!paused && (soulseekUp || providerOf(d) !== provider)) download(d)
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
        val policy = cfg.formatPolicyOf?.invoke() ?: cfg.formatPolicy
        val ranked = Ranking.rank(responses, query, policy).candidates
            .filter { "${it.username}|${it.file.filename}" !in w.failedCandidates }
            .take(cfg.maxCandidates)
            .mapIndexed { i, c -> StoredCandidate("c$i", c.username, c.file.filename, c.file.size, Math.round(c.score * 10) / 10.0, c.file.bitDepth, c.file.sampleRate, c.file.length, c.manualReview, c.claim.codec) }
        w = w.copy(searchId = null, candidates = ranked)
        if (ranked.isEmpty()) { save(d.id, w); retryOrEnd(d, States.NOT_FOUND, "no acceptable lossless file found"); return }
        transition(d.id, States.CANDIDATES_FOUND, null)
        val best = ranked.first()
        val clear = best.score >= cfg.autoSelectScore && best.review.isEmpty() && (ranked.getOrNull(1)?.let { best.score - it.score >= 0 } ?: true)
        if (clear) { save(d.id, w.copy(selected = best.id, enqueuedAt = null, attemptNo = w.attemptNo + 1)); transition(d.id, States.DOWNLOADING, null) }
        else { save(d.id, w); transition(d.id, States.AWAITING_SELECTION, null) }
    }

    private fun selected(w: Work) = w.candidates.firstOrNull { it.id == w.selected }

    /**
     * The coordinator's attempt number `c` is journalled before the provider is asked; the provider's
     * own record (`lookup`, attempt `p`) is the source of truth for the transfer:
     * p == c → follow it; p < c → start attempt c (idempotent); p > c → never guess: wait.
     */
    private fun download(d: Downloads) {
        var w = work(d)
        val c = selected(w) ?: return nextCandidate(d, w, "no candidate selected")
        if (w.attemptNo == 0) { w = w.copy(attemptNo = 1); save(d.id, w) }
        val task = TaskId(d.id)
        val attempt = AttemptId(task, w.attemptNo)
        val now = clock()
        val provider = providerOf(w)
        val lk = provider.lookup(task)
        when {
            lk is LookupResult.Unavailable -> { q.setDownloadState(d.state, "needs reconciliation: ${lk.reason}", now, d.id); return }
            lk.attemptNumber > w.attemptNo -> {
                if (w.needsReconciliation == null) { save(d.id, w.copy(needsReconciliation = "provider attempt ${lk.attemptNumber} is ahead of ${w.attemptNo}")) }
                q.setDownloadState(d.state, "needs reconciliation", now, d.id); return
            }
            lk.attemptNumber < w.attemptNo -> {
                provider.download(task, attempt, ResolvedCandidate(c.user, c.filename, c.size, c.filename.substringAfterLast('.', ""), c.groupId, c.fileIndex))
                save(d.id, w.copy(enqueuedAt = now, lastProgressAt = now, lastBytes = 0)); return
            }
            lk is LookupResult.Starting -> { provider.reattach(task, attempt); return }
            lk is LookupResult.Finished -> when (val t = lk.terminal) {
                is TerminalRecord.Completed -> {
                    // The CAS: exactly one import starts per completed attempt; replays find it started.
                    steps.startImport(d.id, w.attemptNo.toLong(), now)
                    journal(d.id, "downloaded", "attempt ${w.attemptNo}")
                    transition(d.id, States.VERIFYING, null)
                }
                is TerminalRecord.Failed -> nextCandidate(d, w, t.error.message)
                TerminalRecord.Cancelled -> nextCandidate(d, w, "transfer cancelled")
            }
            else -> {
                val e = provider.progress(task)
                val bytes = (e as? TransferEvent.Progress)?.bytes ?: 0L
                val label = when (e) { is TransferEvent.Queued -> e.position?.let { "queued (#$it)" } ?: "queued"; is TransferEvent.Progress -> null; else -> null }
                when {
                    bytes > w.lastBytes -> { save(d.id, w.copy(lastBytes = bytes, lastProgressAt = now)); if (d.error != null) q.setDownloadState(d.state, null, now, d.id) }
                    // Waiting in the sender's queue is not a stall; only a transfer that stopped moving is.
                    w.lastBytes > 0 && now - (w.lastProgressAt ?: now) > cfg.stallTimeoutMs -> { runCatching { provider.cancel(task) }; nextCandidate(d, w, "stalled") }
                    else -> if (label != null && d.error != label && w.lastBytes == 0L) q.setDownloadState(d.state, label, now, d.id)
                }
            }
        }
    }

    private fun nextCandidate(d: Downloads, w: Work, why: String) {
        val failed = w.failedCandidates + listOfNotNull(selected(w)?.let { "${it.user}|${it.filename}" })
        val next = w.candidates.firstOrNull { "${it.user}|${it.filename}" !in failed && it.score >= cfg.autoSelectScore && it.review.isEmpty() }
        if (next != null) {
            save(d.id, w.copy(selected = next.id, failedCandidates = failed, enqueuedAt = null, attemptNo = w.attemptNo + 1))
            q.setDownloadState(States.DOWNLOADING, "previous source failed: $why", clock(), d.id)
            publish(dto(q.downloadById(d.id).executeAsOne()))
        } else {
            save(d.id, w.copy(selected = null, failedCandidates = failed, candidates = emptyList(), enqueuedAt = null))
            retryOrEnd(d, States.FAILED, why)
        }
    }

    private fun stagingFor(id: String, ext: String) = File(stagingDir, "$id.$ext")

    /**
     * Import journal, part 1 (`PREPARED → COPIED → VERIFIED`). The completed file is read only
     * through the provider's validated handle and copied into staging while its SHA-256 and size
     * are measured; then the copy is verified as audio. Every step checks the actual files.
     */
    private fun verify(d: Downloads) {
        var w = work(d)
        val st = steps.importStep(d.id).executeAsOneOrNull() ?: run { transition(d.id, States.DOWNLOADING, null); return }
        when (st.state) {
            "VERIFIED" -> { transition(d.id, States.METADATA_MATCHING, null); return }
            "TAGGED", "PROMOTED" -> { transition(d.id, States.IMPORTING, null); return }
            "DB_COMMITTED" -> { transition(d.id, States.IMPORTING, null); return }
        }
        val task = TaskId(d.id)
        if (st.state == "PREPARED" && cfg.space?.stillFits(cfg.musicDir, w.size ?: 0) == false) {
            q.setDownloadState(d.state, "waiting for free space on the library volume", clock(), d.id); return
        }
        if (st.state == "PREPARED") {
            st.staging_path?.let { File(it).delete() }
            stagingDir.mkdirs()
            val part = File(stagingDir, "${d.id}.part")
            val src = try { providerOf(w).openCompleted(task, AttemptId(task, st.attempt_no.toInt())) } catch (e: PayloadLostException) {
                // The provider rewrote its record to Failed(PAYLOAD_LOST): fetch again as a new attempt.
                steps.deleteImportStep(d.id)
                save(d.id, w.copy(attemptNo = w.attemptNo + 1, enqueuedAt = null, lastBytes = 0))
                q.setDownloadState(States.DOWNLOADING, "the downloaded file was lost; fetching it again", clock(), d.id)
                return
            }
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            var copied = 0L
            src.use { s ->
                java.nio.channels.FileChannel.open(part.toPath(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE).use { out ->
                    val buf = java.nio.ByteBuffer.allocate(1 shl 16)
                    while (true) {
                        buf.clear(); val n = s.channel.read(buf); if (n < 0) break
                        buf.flip(); sha.update(buf.array(), 0, n); copied += n
                        while (buf.hasRemaining()) out.write(buf)
                    }
                    out.force(true)
                }
                if (copied != s.size) { part.delete(); q.setDownloadState(d.state, "copy was short; retrying", clock(), d.id); return }
            }
            val kind = ChannelSource.open(part).use { Decoders.sniff(it) }
            val ext = when (kind) { Decoders.Kind.FLAC -> "flac"; Decoders.Kind.WAV -> "wav"; Decoders.Kind.AIFF -> "aiff"; else -> null }
            if (ext == null) { part.delete(); return reject(d, w, "not a supported lossless audio file") }
            val staged = stagingFor(d.id, ext)
            Files.move(part.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            steps.setImportStep("COPIED", staged.path, null, sha.digest().joinToString("") { "%02x".format(it) }, null, null, null, 0, clock(), d.id)
        }
        val cur = steps.importStep(d.id).executeAsOne()
        val staged = cur.staging_path?.let(::File)?.takeIf { it.isFile } ?: run {
            steps.resetImportStep("PREPARED", clock(), d.id); return
        }
        // COPIED: the staging copy must still be the bytes that were copied.
        if (fileSha(staged) != cur.transfer_sha256) { staged.delete(); steps.resetImportStep("PREPARED", clock(), d.id); return }
        val c = selected(w)
        if (c != null && staged.length() != c.size) return reject(d, w, "size ${staged.length()} differs from advertised ${c.size}")
        // One decode: integrity, the canonical identity and the source assessment.
        val (pcm, report) = ChannelSource.open(staged).use { s -> Decoders.open(s).use { dec ->
            val session = com.fidelis.library.inspect.Inspector.Session(dec.info, dec is com.fidelis.codec.pcm.PcmTrack)
            val r = com.fidelis.codec.pcm.PcmVerify.verify(dec, observer = session::add)
            r to session.finish(dec.md5Status, r.problems)
        } }
        if (pcm.operationalError != null) { q.setDownloadState(d.state, "verification interrupted: ${pcm.operationalError}", clock(), d.id); return }
        val ident = pcm.pcmIdentity
        if (!pcm.verified || ident == null) return reject(d, w, "damaged: " + pcm.problems.joinToString("; ").ifEmpty { "incomplete decode" })
        (cfg.inspectPolicyOf?.invoke() ?: cfg.inspectPolicy).rejects(report)?.let { return reject(d, w, it) }
        // The actual format, not the claim, must be one the policy accepts.
        val policy = cfg.formatPolicyOf?.invoke() ?: cfg.formatPolicy
        val actual = ident.format
        val codec = when (staged.extension) { "flac" -> "FLAC"; "wav" -> "WAV"; else -> "AIFF" }
        policy.refusal(FormatClaim(codec, true, actual.validBits, actual.sampleRate))?.let { return reject(d, w, "actual file: $it") }
        val durationMs = ident.frames * 1000 / actual.sampleRate
        w = w.copy(quality = report.chip, inspection = report.toText()); save(d.id, w)
        journal(d.id, "inspected", report.code)
        val expect = w.identity?.lengthMs ?: d.duration_ms
        if (expect != null && kotlin.math.abs(expect - durationMs) > 3000) return reject(d, w, "duration ${durationMs / 1000}s, expected ${expect / 1000}s")
        steps.setImportStep("VERIFIED", null, null, null, ident.sha256Hex, null, null, 0, clock(), d.id)
        journal(d.id, "verified", "duration=$durationMs")
        transition(d.id, States.METADATA_MATCHING, null)
    }

    private fun fileSha(f: File): String = f.inputStream().use { input ->
        val md = java.security.MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16)
        while (true) { val r = input.read(buf); if (r <= 0) break; md.update(buf, 0, r) }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    /** The source is unusable: discard staging and the provider's copy, then try the next candidate. */
    private fun reject(d: Downloads, w: Work, why: String) {
        steps.importStep(d.id).executeAsOneOrNull()?.staging_path?.let { File(it).delete() }
        steps.deleteImportStep(d.id)
        runCatching { providerOf(w).release(TaskId(d.id)) }
        nextCandidate(d, w, why)
    }

    /**
     * Import journal, part 2 (`VERIFIED → TAGGED`): identity, cover, then the tags, written in
     * staging under the global tag permit. The audio identity must survive tagging unchanged;
     * `file_sha256` is taken from the final, tagged file.
     */
    private fun metadata(d: Downloads) {
        var w = work(d)
        val st = steps.importStep(d.id).executeAsOneOrNull() ?: run { transition(d.id, States.DOWNLOADING, null); return }
        if (st.state == "TAGGED" || st.state == "PROMOTED" || st.state == "DB_COMMITTED") { transition(d.id, States.IMPORTING, null); return }
        if (st.state != "VERIFIED") { transition(d.id, States.VERIFYING, null); return }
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
        val staged = st.staging_path?.let(::File)?.takeIf { it.isFile } ?: run { steps.resetImportStep("PREPARED", clock(), d.id); transition(d.id, States.VERIFYING, "staging lost; copying again"); return }
        // Untrusted artwork: type by signature, size and dimensions capped; anything else is skipped.
        val cover = w.cover?.let(::File)?.takeIf { it.isFile && it.length() in 1..ArtworkGuard.MAX_BYTES.toLong() }?.let { f ->
            val b = f.readBytes()
            ArtworkGuard.check(b)?.let { c -> b to c.type.mime }
        }
        if (w.picked && w.ownTags.isEmpty()) {
            val own = runCatching { ChannelSource.open(staged).use { s -> Decoders.open(s).use { it.comments?.tags } } }.getOrNull().orEmpty()
            if (own.isNotEmpty()) { w = w.copy(ownTags = own); save(d.id, w) }
        }
        // The tag rewrite needs one more copy of the file (its .part) on the library volume.
        if (cfg.space?.stillFits(staged.parentFile, staged.length()) == false) {
            q.setDownloadState(d.state, "waiting for free space to write tags", clock(), d.id); return
        }
        val tags = tags(d, w)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest((tags.toSortedMap().toString() + "|cover=" + (cover?.first?.size ?: 0)).toByteArray()).joinToString("") { "%02x".format(it) }
        steps.setImportStep("VERIFIED", null, null, null, null, digest, null, 0, clock(), d.id)
        synchronized(TagPermit) {
            // Recovery only: when this exact tag set was already journalled (a crash after the rewrite),
            // a file whose tags read back as intended is recognised as done. A first pass always writes.
            val done = st.tags_digest == digest && com.fidelis.codec.tags.ContainerTagWriter.tagsApplied(staged, tags)
            if (!done) {
                if (staged.extension == "flac") FlacTagWriter.rewrite(staged, tags, frontCover = cover)
                else com.fidelis.codec.tags.ContainerTagWriter.rewrite(staged, tags, frontCover = cover)
            }
        }
        // The audio must be exactly what was verified.
        val after = com.fidelis.codec.tags.ContainerTagWriter.pcmSha256(staged)
        if (after != st.pcm_sha256) return fail(d, "tagging changed the audio (identity ${after ?: "lost"}); import stopped")
        steps.setImportStep("TAGGED", null, null, null, null, null, fileSha(staged), 0, clock(), d.id)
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

    /** Deterministic placement: <Album artist>/<Album (Year)>/<NN> <Title>.<ext> (the source's own container). */
    fun placement(d: Downloads, id: Identity?, ext: String = "flac"): Placement {
        fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').take(120).ifBlank { "_" }
        val w = work(d)
        fun own(k: String) = if (id == null) w.ownTags[k]?.firstOrNull()?.takeIf { it.isNotBlank() } else null
        val artist = clean(id?.albumArtist ?: id?.artist ?: own("ALBUMARTIST") ?: own("ARTIST") ?: d.artist)
        val year = id?.date?.take(4) ?: own("DATE")?.take(4)?.takeIf { it.all(Char::isDigit) }
        val album = (id?.album ?: own("ALBUM") ?: d.album)?.let { a -> clean(a + (year?.let { " ($it)" } ?: "")) } ?: "Singles"
        val num = (id?.trackNumber ?: own("TRACKNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull() ?: w.trackNumber)?.let { "%02d ".format(it) } ?: ""
        val disc = (id?.disc ?: own("DISCNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull())?.takeIf { it > 1 }?.let { "$it-" } ?: ""
        return Placement(artist, album, "$disc$num${clean(id?.title ?: own("TITLE") ?: d.title)}.$ext")
    }

    /**
     * Import journal, part 3 (`TAGGED → PROMOTED → DB_COMMITTED`). Under the commit lock: a file
     * whose `file_sha256` is already in the library is linked, not imported twice; otherwise it is
     * promoted atomically and catalogued. Then the provider releases its own copy.
     */
    private fun import(d: Downloads) {
        val w = work(d)
        val st = steps.importStep(d.id).executeAsOneOrNull() ?: run { transition(d.id, States.DOWNLOADING, null); return }
        if (st.state == "VERIFIED") { transition(d.id, States.METADATA_MATCHING, null); return }
        if (st.state == "PREPARED" || st.state == "COPIED") { transition(d.id, States.VERIFYING, null); return }
        val files = library.db.filesQueries
        synchronized(CommitLock) {
            if (st.state == "TAGGED") {
                val staged = st.staging_path?.let(::File)?.takeIf { it.isFile } ?: run {
                    // A crash right after the move: the final file is there with the journalled hash → finish the commit.
                    val ext = st.staging_path?.substringAfterLast('.', "flac") ?: "flac"
                    val moved = sink.existing(placement(d, w.identity, ext))?.takeIf { k -> sink.entry(k) != null && runCatching { fileSha(File(k)) }.getOrNull() == st.file_sha256 }
                    if (moved != null) {
                        steps.setImportStep("PROMOTED", null, moved, null, null, null, null, 0, clock(), d.id)
                        journal(d.id, "promoted", moved)
                    } else {
                        steps.setImportStep("VERIFIED", null, null, null, null, null, null, 0, clock(), d.id)
                        transition(d.id, States.METADATA_MATCHING, "staging lost; redoing metadata"); return
                    }
                    File(moved)
                }
                if (steps.importStep(d.id).executeAsOne().state == "TAGGED") {
                if (fileSha(staged) != st.file_sha256) { steps.setImportStep("VERIFIED", null, null, null, null, null, null, 0, clock(), d.id); transition(d.id, States.METADATA_MATCHING, "staging changed; tagging again"); return }
                val existing = files.fileBySha(st.file_sha256!!).executeAsOneOrNull()
                if (existing != null) {
                    staged.delete()
                    steps.setImportStep("PROMOTED", null, existing.path, null, null, null, null, 1, clock(), d.id)
                } else {
                    // Promotion is a rename on the same volume, except for sinks that copy (MediaStore).
                    if (cfg.space?.stillFits(cfg.musicDir, staged.length()) == false) {
                        q.setDownloadState(d.state, "waiting for free space to finish the import", clock(), d.id); return
                    }
                    val key = sink.promote(staged, placement(d, w.identity, staged.extension), d.id)
                    steps.setImportStep("PROMOTED", null, key, null, null, null, null, 0, clock(), d.id)
                    journal(d.id, "promoted", key)
                }
                }
            }
            val cur = steps.importStep(d.id).executeAsOne()
            if (cur.state == "PROMOTED") {
                if (cur.linked == 0L) {
                    val entry = sink.entry(cur.final_key!!) ?: run { fail(d, "imported file vanished"); return }
                    library.scan(sequenceOf(entry), markMissing = false)
                    libraryIndex = null
                    files.fileByPath(entry.path).executeAsOneOrNull()?.let { row ->
                        files.setAuthenticity("CLAIMED_LOSSLESS", row.id)
                        val owner = files.fileBySha(cur.file_sha256!!).executeAsOneOrNull()?.takeIf { it.id != row.id }
                        if (owner == null) library.db.tagRewritesQueries.setFileContent(cur.file_sha256, row.file_size, row.modified_at, row.id)
                        else files.markDuplicate(owner.id, row.id)
                    }
                    journal(d.id, "committed", entry.path)
                } else journal(d.id, "committed", "linked to ${cur.final_key}")
                steps.setImportStep("DB_COMMITTED", null, null, null, null, null, null, cur.linked, clock(), d.id)
            }
        }
        journal(d.id, "complete", null)
        File(stagingDir, "${d.id}.cover").delete()
        // handed_over: the provider releases its own copy and transfer record (a torrent keeps it for seeding).
        runCatching { providerOf(d).release(TaskId(d.id)) }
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
            // Half-written copies and tag rewrites are always discarded; the journal step redoes them.
            if (id !in active || f.name.endsWith(".part") || f.name.endsWith(".fidelis-part")) f.delete()
        }
        // The step handlers then compare each import_steps row with the actual files and continue.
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
        if (state in States.TERMINAL) cfg.space?.release(id)
        q.setDownloadState(state, error, clock(), id)
        publish(dto(q.downloadById(id).executeAsOne()))
    }

    private fun journal(id: String, step: String, detail: String?) = q.journal(id, step, clock(), detail)

    private fun work(d: Downloads): Work = d.work?.let { runCatching { json.decodeFromString(Work.serializer(), it) }.getOrNull() } ?: Work()
    private fun save(id: String, w: Work) = q.setWork(json.encodeToString(Work.serializer(), w), clock(), id)
}
