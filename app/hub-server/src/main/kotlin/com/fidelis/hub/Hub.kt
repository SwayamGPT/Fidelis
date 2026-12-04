package com.fidelis.hub

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.hub.api.AlbumDto
import com.fidelis.hub.api.AlbumTrackDto
import com.fidelis.hub.api.ArtistDto
import com.fidelis.hub.api.AudioFormat
import com.fidelis.hub.api.ChangeDto
import com.fidelis.hub.api.ChangesDto
import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.hub.api.FileDto
import com.fidelis.hub.api.HubEvent
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.LibraryStats
import com.fidelis.hub.api.PlaybackDeviceStatus
import com.fidelis.hub.api.TrackDto
import com.fidelis.hub.db.HubDatabase
import com.fidelis.library.FileEntries
import com.fidelis.library.Library
import com.fidelis.library.ScanReport
import com.fidelis.library.db.Recordings
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.io.File
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class HubConfig(
    val name: String = "Fidelis hub",
    /** Databases, certificate, backups, logs. Owned by the service account only. */
    val dataDir: File,
    /** The music library root. Everything served must resolve inside it. */
    val musicDir: File,
    val host: String = "0.0.0.0",
    val port: Int = 8443,
    val scanIntervalMinutes: Long = 15,
    val verifyBatch: Long = 50,
    val reverifyAfterDays: Long = 90,
    val backupKeep: Int = 7,
    val downloadsPerDevicePerDay: Int = 200,
    val pipeName: String = "fidelis-hub",
    /** SID (Windows) of the interactive user allowed on the control pipe; null = owner only. */
    val pipeUserSid: String? = null,
) {
    companion object {
        /** Reads `hub.properties` in [dataDir] if present; env vars override (FIDELIS_HUB_*). */
        fun load(dataDir: File, env: Map<String, String> = System.getenv()): HubConfig {
            val p = Properties()
            File(dataDir, "hub.properties").takeIf { it.isFile }?.reader()?.use(p::load)
            fun v(key: String) = env["FIDELIS_HUB_" + key.uppercase().replace('.', '_')] ?: p.getProperty(key)
            return HubConfig(
                name = v("name") ?: "Fidelis hub",
                dataDir = dataDir,
                musicDir = File(v("music.dir") ?: error("music.dir is not set (hub.properties or FIDELIS_HUB_MUSIC_DIR)")),
                host = v("host") ?: "0.0.0.0",
                port = v("port")?.toInt() ?: 8443,
                scanIntervalMinutes = v("scan.interval.minutes")?.toLong() ?: 15,
                backupKeep = v("backup.keep")?.toInt() ?: 7,
                downloadsPerDevicePerDay = v("downloads.per.device.per.day")?.toInt() ?: 200,
                pipeUserSid = v("pipe.user.sid"),
            )
        }
    }
}

/** Phase 4 provides the slskd engine; until then requests are stored and wait. */
interface Acquisition {
    val status: String
    fun request(req: DownloadRequest, deviceId: String): DownloadDto
    fun list(): List<DownloadDto>
    fun get(id: String): DownloadDto?
    fun cancel(id: String): Boolean
    fun select(id: String, candidateId: String): DownloadDto?
    fun requestsToday(deviceId: String): Int
    /** Called by the hub after it starts; the engine reports changes through [publish]. */
    fun start(publish: (DownloadDto) -> Unit) {}
    fun stop() {}
}

fun openSqlite(file: File): JdbcSqliteDriver {
    file.parentFile.mkdirs()
    val props = Properties().apply {
        put("foreign_keys", "true")
        put("journal_mode", "WAL")
        put("synchronous", "NORMAL")
        put("busy_timeout", "10000")
    }
    return JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}", props)
}

/** Everything the hub service holds. HTTP routes and the control pipe are thin layers over this. */
class Hub(
    val config: HubConfig,
    val library: Library,
    hubDriver: app.cash.sqldelight.db.SqlDriver,
    acquisitionFactory: (Library) -> Acquisition,
    val clock: () -> Long = System::currentTimeMillis,
    val version: String = Hub::class.java.`package`?.implementationVersion ?: "dev",
) : AutoCloseable {
    val auth = Auth(hubDriver, clock)
    val acquisition = acquisitionFactory(library)
    private val _events = MutableSharedFlow<HubEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<HubEvent> = _events
    val eventSubscribers: Int get() = _events.subscriptionCount.value
    val problems = mutableListOf<String>()
    @Volatile var lastScan: ScanReport? = null; private set
    val playback = AtomicReference(PlaybackDeviceStatus(null, null, null, null, null, null))
    var certificateSha256: String = ""
    private var scheduler: ScheduledExecutorService? = null

    companion object {
        fun open(config: HubConfig, acquisitionFactory: (Library) -> Acquisition = { StoredAcquisition(it.db, System::currentTimeMillis) }): Hub {
            config.dataDir.mkdirs()
            val lib = Library.open(openSqlite(File(config.dataDir, "library.db")))
            val hubDriver = openSqlite(File(config.dataDir, "hub.db"))
            val version = hubDriver.executeQuery(null, "PRAGMA user_version", { c -> app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getLong(0) else 0L) }, 0).value ?: 0L
            if (version == 0L) { HubDatabase.Schema.create(hubDriver); hubDriver.execute(null, "PRAGMA user_version = ${HubDatabase.Schema.version}", 0) }
            return Hub(config, lib, hubDriver, acquisitionFactory)
        }
    }

    fun publish(e: HubEvent) { _events.tryEmit(e) }

    /** Background work: periodic scans + verification, daily backups. Never touches audio devices. */
    fun startBackground() {
        problems.clear(); problems += integrityProblems()
        acquisition.start { publish(HubEvent.Download(it)) }
        val s = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hub-maintenance").apply { isDaemon = true } }
        s.scheduleWithFixedDelay({ runCatching { rescan(); verifySome() }.onFailure { log("scan failed: ${it.message}") } }, 0, config.scanIntervalMinutes, TimeUnit.MINUTES)
        s.scheduleWithFixedDelay({ runCatching { backup() }.onFailure { log("backup failed: ${it.message}") } }, 1, 24 * 60, TimeUnit.MINUTES)
        scheduler = s
    }

    @Synchronized fun rescan(): ScanReport {
        if (!config.musicDir.isDirectory) { log("music dir missing: ${config.musicDir}"); return ScanReport(errors = listOf("music dir missing")) }
        val r = library.scan(FileEntries.walk(config.musicDir))
        lastScan = r
        if (r.added + r.updated + r.missing > 0) publish(HubEvent.Library(library.db.syncQueries.latestSeq().executeAsOne()))
        log("scan: +${r.added} ~${r.updated} =${r.unchanged} missing ${r.missing} unreadable ${r.unreadable}")
        library.pruneChanges(keepLast = 200_000)
        return r
    }

    private fun verifySome() {
        val due = clock() - config.reverifyAfterDays * 86_400_000
        library.verifyPending(due, config.verifyBatch) { f ->
            ChannelSource.open(FileEntries.resolveInside(config.musicDir, f.path) ?: error("outside library"))
        }.filter { !it.containerValid }.forEach { log("verification failed for file ${it.fileId}: ${it.error}") }
    }

    /** SQLite online backup via VACUUM INTO; keeps the newest [HubConfig.backupKeep]. */
    fun backup(): File {
        val dir = File(config.dataDir, "backups").apply { mkdirs() }
        val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val out = File(dir, "library-$stamp.db")
        library.driver.execute(null, "VACUUM INTO '${out.absolutePath.replace("'", "''")}'", 0)
        // Restore test: the backup must open and pass integrity_check.
        val check = JdbcSqliteDriver("jdbc:sqlite:${out.absolutePath}").use { d ->
            d.executeQuery(null, "PRAGMA integrity_check", { c -> app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getString(0) else null) }, 0).value
        }
        if (check != "ok") { out.delete(); error("backup failed integrity_check: $check") }
        dir.listFiles { f -> f.name.startsWith("library-") && f.name.endsWith(".db") }!!.sortedByDescending { it.name }
            .drop(config.backupKeep).forEach { it.delete() }
        return out
    }

    fun integrityProblems(): List<String> {
        val r = library.driver.executeQuery(null, "PRAGMA integrity_check", { c ->
            val out = mutableListOf<String>(); while (c.next().value) out += c.getString(0) ?: ""; app.cash.sqldelight.db.QueryResult.Value(out)
        }, 0).value
        return if (r == listOf("ok")) emptyList() else r.map { "library.db: $it" }
    }

    fun diskFree(): Long = config.musicDir.takeIf { it.exists() }?.usableSpace ?: config.dataDir.usableSpace

    fun stats(): LibraryStats = library.db.filesQueries.stats().executeAsOne().let {
        LibraryStats(it.files, it.problem_files, it.recordings, it.releases, it.artists, it.bytes)
    }

    // ---- catalog → API -------------------------------------------------------------------------

    private val cat get() = library.db.catalogQueries
    private val files get() = library.db.filesQueries

    fun track(r: Recordings): TrackDto {
        val artist = cat.artistById(r.artist_id).executeAsOne()
        val fs = files.filesWithVariant(r.id).executeAsList().map {
            FileDto(it.id, AudioFormat(it.sample_rate.toInt(), it.bits_per_sample.toInt(), it.channels.toInt()), it.file_size,
                if (it.sample_rate > 0) it.total_samples * 1000 / it.sample_rate else 0, it.content_sha256, it.streaminfo_md5,
                it.container_valid?.let { v -> v == 1L }, it.suspicious_transcode, it.source_authenticity, it.mastering, it.scan_state)
        }
        return TrackDto(r.id, r.title, artist.name, artist.id, r.duration_ms, r.kind, r.mbid, r.isrc, fs)
    }

    fun track(recordingId: Long): TrackDto? = cat.recordingById(recordingId).executeAsOneOrNull()?.let(::track)

    fun album(id: Long): AlbumDto? {
        val rel = cat.releaseById(id).executeAsOneOrNull() ?: return null
        val artist = cat.artistById(rel.artist_id).executeAsOne()
        val tracks = cat.tracksOfRelease(id).executeAsList().map { t ->
            AlbumTrackDto(t.disc.toInt(), t.position.toInt(), t.resolution, track(t.recording_id)!!)
        }
        return AlbumDto(rel.id, rel.title, artist.name, artist.id, rel.year?.toInt(), rel.mbid, tracks)
    }

    /** Consistent snapshot of the whole catalog plus the cursor it corresponds to. */
    fun libraryDto(): LibraryDto = library.db.transactionWithResult {
        val cursor = library.db.syncQueries.latestSeq().executeAsOne()
        val artists = cat.allArtists().executeAsList().map { ArtistDto(it.id, it.name, it.sort_name, it.mbid) }
        val albums = cat.allReleases().executeAsList().mapNotNull { album(it.id) }
        val singles = cat.recordingsWithoutRelease().executeAsList().map(::track)
        LibraryDto(artists, albums, singles, cursor)
    }

    sealed interface ChangesResult { data class Ok(val dto: ChangesDto) : ChangesResult; data object Expired : ChangesResult }

    fun changes(cursor: Long, limit: Long): ChangesResult = when (val c = library.changesSince(cursor, limit.coerceIn(1, 5000))) {
        is Library.Changes.Expired -> ChangesResult.Expired
        is Library.Changes.Page -> ChangesResult.Ok(ChangesDto(c.changes.map { ChangeDto(it.seq, it.entity, it.entity_id, it.op) }, c.nextCursor, c.more))
    }

    /** The audio file for streaming, only if it is OK and resolves inside the music root. */
    fun audioFile(id: Long): Pair<File, com.fidelis.library.db.Audio_files>? {
        val f = files.fileById(id).executeAsOneOrNull() ?: return null
        if (f.scan_state != "OK") return null
        val file = FileEntries.resolveInside(config.musicDir, f.path) ?: return null
        return file to f
    }

    fun log(msg: String) = Log.info(msg)

    override fun close() {
        scheduler?.shutdownNow()
        acquisition.stop()
        library.driver.close()
    }
}

/** Structured one-line JSON logs on stdout (the service wrapper captures them). Never logs secrets. */
object Log {
    fun info(msg: String, vararg kv: Pair<String, Any?>) = write("info", msg, kv)
    fun warn(msg: String, vararg kv: Pair<String, Any?>) = write("warn", msg, kv)
    private fun write(level: String, msg: String, kv: Array<out Pair<String, Any?>>) {
        val fields = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("t", kotlinx.serialization.json.JsonPrimitive(java.time.Instant.now().toString()))
            put("level", kotlinx.serialization.json.JsonPrimitive(level))
            put("msg", kotlinx.serialization.json.JsonPrimitive(msg))
            kv.forEach { (k, v) -> put(k, kotlinx.serialization.json.JsonPrimitive(v?.toString())) }
        }
        println(kotlinx.serialization.json.JsonObject(fields))
    }
}

/** Phase 3 acquisition: requests are stored durably; nothing searches until the Phase 4 engine is plugged in. */
class StoredAcquisition(private val db: com.fidelis.library.db.LibraryDatabase, private val clock: () -> Long) : Acquisition {
    override val status = "not configured"
    private val q get() = db.acquisitionQueries
    override fun request(req: DownloadRequest, deviceId: String): DownloadDto {
        val id = java.util.UUID.randomUUID().toString()
        val now = clock()
        q.insertDownload(id, "Searching", req.artist, req.title, req.album, req.mbRecordingId, req.durationMs, deviceId, now, now)
        return get(id)!!
    }
    override fun list() = q.allDownloads().executeAsList().map { it.dto() }
    override fun get(id: String) = q.downloadById(id).executeAsOneOrNull()?.dto()
    override fun cancel(id: String): Boolean { if (get(id) == null) return false; q.setDownloadState("Rejected", "cancelled", clock(), id); return true }
    override fun select(id: String, candidateId: String): DownloadDto? = null
    override fun requestsToday(deviceId: String) = q.allDownloads().executeAsList().count { it.requested_by == deviceId && it.created_at > clock() - 86_400_000 }
}

fun com.fidelis.library.db.Downloads.dto() = DownloadDto(id, state, artist, title, album, error, attempts.toInt(), emptyList(), created_at, updated_at)
