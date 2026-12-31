package com.fidelis.library

import app.cash.sqldelight.db.SqlDriver
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.flac.Md5Status
import com.fidelis.library.db.Audio_files
import com.fidelis.library.db.LibraryDatabase
import java.security.MessageDigest

/** One file as a storage backend lists it (a filesystem directory, Android MediaStore, ...). */
interface LibraryEntry {
    /** Stable key: canonical path on the hub, content URI on Android. */
    val path: String
    val size: Long
    val modifiedAt: Long
    /** Name used when the file has no TITLE tag. */
    val displayName: String
    fun open(): ByteSource
}

data class ScanReport(
    val added: Int = 0,
    val updated: Int = 0,
    val unchanged: Int = 0,
    val missing: Int = 0,
    val unreadable: Int = 0,
    val errors: List<String> = emptyList(),
) {
    val seen get() = added + updated + unchanged + unreadable
}

enum class ScanState { OK, MISSING, CORRUPT, UNREADABLE }
enum class SourceAuthenticity { UNKNOWN, CLAIMED_LOSSLESS, VERIFIED_FROM_TRUSTED_SOURCE }

/** Result of a full verification decode. Three separate facts (architecture: AudioVerification). */
data class VerificationResult(
    val fileId: Long,
    /** Full decode passed every frame CRC and the STREAMINFO MD5 (or the file carries none). */
    val containerValid: Boolean,
    val md5: Md5Status,
    /** NONE, or PADDED_BITS when a 24-bit file only ever uses its top 16 bits. */
    val suspiciousTranscode: String,
    val sha256: String?,
    val error: String? = null,
)

/**
 * The library: one SQLite database (SQLDelight) holding catalog, files, playlists, acquisition
 * and the sync change log. On the hub it is the sole writer; on Android it is a local cache
 * synced from the hub plus the phone's own files.
 */
class Library(val driver: SqlDriver, private val clock: () -> Long = System::currentTimeMillis) {
    val db = LibraryDatabase(driver)
    private val cat get() = db.catalogQueries
    private val files get() = db.filesQueries

    companion object {
        /** Creates the schema on a fresh database; sets the pragmas every connection needs. */
        fun open(driver: SqlDriver, clock: () -> Long = System::currentTimeMillis): Library {
            driver.execute(null, "PRAGMA foreign_keys = ON", 0)
            val version = driver.executeQuery(null, "PRAGMA user_version", { c -> app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getLong(0) else 0L) }, 0).value ?: 0L
            if (version == 0L) {
                LibraryDatabase.Schema.create(driver)
                driver.execute(null, "PRAGMA user_version = ${LibraryDatabase.Schema.version}", 0)
            } else if (version < LibraryDatabase.Schema.version) {
                // One transaction (spec §10): an interrupted migration leaves the old version intact and readable.
                // SQLite DDL and PRAGMA user_version are both transactional.
                // The driver's own transaction binds one connection on every platform (raw BEGIN/COMMIT does not on JDBC).
                object : app.cash.sqldelight.TransacterImpl(driver) {}.transaction {
                    LibraryDatabase.Schema.migrate(driver, version, LibraryDatabase.Schema.version)
                    driver.execute(null, "PRAGMA user_version = ${LibraryDatabase.Schema.version}", 0)
                }
            }
            return Library(driver, clock)
        }
    }

    // ---- scanning ------------------------------------------------------------------------------

    /**
     * Incremental scan: unchanged files (same size and mtime) are skipped; changed or new files are
     * (re)read; files no longer listed become MISSING (kept, so identities and playlists survive a
     * disconnected drive). Each file commits in its own transaction.
     */
    /**
     * @param markMissing false for a partial scan (e.g. one imported file): files not listed are left alone.
     */
    /**
     * [missingUnder]: only files under this folder can be marked missing (a scan of one folder says nothing about
     * files in other folders). Null: every file not listed counts as missing.
     */
    fun scan(entries: Sequence<LibraryEntry>, removeMissing: Boolean = false, markMissing: Boolean = true, missingUnder: String? = null): ScanReport {
        var added = 0; var updated = 0; var unchanged = 0; var unreadable = 0
        val errors = mutableListOf<String>()
        val seen = HashSet<String>()
        // Taken before anything is listed: a file imported while this scan runs is not in the listing, but is not missing.
        val before = if (markMissing) files.allFilePaths().executeAsList().associateBy { it.id } else emptyMap()
        for (e in entries) {
            seen += e.path
            val existing = files.fileByPath(e.path).executeAsOneOrNull()
            if (existing != null && existing.file_size == e.size && existing.modified_at == e.modifiedAt && existing.scan_state == ScanState.OK.name) {
                unchanged++; continue
            }
            val read = runCatching { e.open().use { src -> com.fidelis.codec.flac.Decoders.open(src).use { d ->
                // DSD is catalogued at its own rate (bits = 1), not at the PCM rate it may be converted to.
                val info = if (d is com.fidelis.codec.dsd.DsdDecoder) d.info.copy(sampleRate = d.dsdRate, bitsPerSample = 1, totalSamples = d.dsd.totalBits) else d.info
                Triple(info, d.comments, if (d is com.fidelis.codec.dsd.DsdDecoder) "DSD" else d.capabilities.codec) } } }
            read.onFailure { t ->
                unreadable++
                errors += "${e.displayName}: ${t.message}"
                db.transaction {
                    if (existing != null) files.setScanState(ScanState.UNREADABLE.name, existing.id)
                    else files.insertFile(e.path, null, null, e.size, e.modifiedAt, 0, 0, 0, 0, null, ScanState.UNREADABLE.name,
                        "FILENAME", 0.0, SourceAuthenticity.UNKNOWN.name, clock(), "UNKNOWN", "PENDING")
                }
            }
            read.onSuccess { (info, comments, codec) ->
                val vstate = if (codec == "DSD") "NOT_APPLICABLE" else "PENDING"

                val tags = TrackTags.from(comments, e.displayName.substringBeforeLast('.'))
                db.transaction {
                    val placed = place(tags, info.durationMs)
                    val md5 = if (info.md5Known) info.md5.joinToString("") { "%02x".format(it) } else null
                    val source = if (comments != null) "TAGS" else "FILENAME"
                    if (existing == null) {
                        files.insertFile(e.path, placed.variantId, placed.releaseTrackId, e.size, e.modifiedAt, info.sampleRate.toLong(),
                            info.bitsPerSample.toLong(), info.channels.toLong(), info.totalSamples, md5, ScanState.OK.name, source,
                            placed.match.confidence, SourceAuthenticity.UNKNOWN.name, clock(), codec, vstate)
                        added++
                    } else {
                        files.updateFileScan(placed.variantId, placed.releaseTrackId, e.size, e.modifiedAt, info.sampleRate.toLong(),
                            info.bitsPerSample.toLong(), info.channels.toLong(), info.totalSamples, md5, ScanState.OK.name, source,
                            placed.match.confidence, codec, vstate, existing.id)
                        updated++
                    }
                }
            }
        }
        var missing = 0
        if (markMissing) db.transaction {
            for (f in files.allFilePaths().executeAsList()) {
                if (f.path in seen || before[f.id] != f) continue
                if (missingUnder != null && !f.path.startsWith(missingUnder)) continue
                if (removeMissing) files.deleteFile(f.id)
                else if (f.scan_state != ScanState.MISSING.name) files.setScanState(ScanState.MISSING.name, f.id)
                missing++
            }
            if (removeMissing) cleanup()
        }
        return ScanReport(added, updated, unchanged, missing, unreadable, errors)
    }

    /** Removes catalog rows nothing refers to any more (never manually confirmed identities). */
    fun cleanup() = db.transaction {
        cat.deleteOrphanRecordings()
        cat.deleteEmptyReleases()
        cat.deleteEmptyArtists()
    }

    private data class Placement(val variantId: Long, val releaseTrackId: Long?, val match: IdentityMatch)

    /** Finds or creates artist → recording (+ evidence) → variant → release → release track. Inside a transaction. */
    private fun place(t: TrackTags, durationMs: Long): Placement {
        val artistId = artist(t.artist, t.artistMbid)
        val titleKey = Keys.title(t.title)
        val match = IdentityMatcher.match(
            t, durationMs,
            byMbid = { cat.recordingByMbid(it).executeAsOneOrNull()?.candidate() },
            byIsrc = { cat.recordingsByIsrc(it).executeAsList().map { r -> r.candidate() } },
            byName = { cat.recordingsByArtistTitle(artistId, titleKey).executeAsList().map { r -> r.candidate() } },
        )
        val recordingId = match.recordingId?.also { cat.fillRecordingIds(t.recordingMbid, t.isrc, durationMs, it); if (t.genre != null) cat.fillGenre(t.genre, it) } ?: run {
            cat.insertRecording(artistId, t.title, titleKey, durationMs, t.kind.name, t.recordingMbid, t.isrc, t.genre)
            lastId()
        }
        for (ev in match.evidence) cat.upsertIdentifier(recordingId, ev.type.name, ev.value, ev.source, match.confidence, 0)

        // The file's master: named only when the tags say so; otherwise "unknown" (no false claim of "original").
        val label = t.masteringLabel ?: "unknown"
        val variantId = cat.variantFor(recordingId, label).executeAsOneOrNull()?.id ?: run {
            cat.insertVariant(recordingId, label, t.masteringYear?.toLong()); lastId()
        }

        val releaseTrackId = t.album?.let { album ->
            val albumArtistId = if (Keys.artist(t.albumArtist) == Keys.artist(t.artist)) artistId else artist(t.albumArtist, null)
            val releaseId = t.releaseMbid?.let { cat.releaseByMbid(it).executeAsOneOrNull()?.id }
                ?: cat.releaseByKey(albumArtistId, Keys.title(album)).executeAsOneOrNull()?.id
                ?: run { cat.insertRelease(albumArtistId, album, Keys.title(album), t.year?.toLong(), t.releaseMbid); lastId() }
            // The release may have come from a track without a date or MBID: fill them in (order-independent).
            t.year?.let { cat.fillReleaseYear(it.toLong(), releaseId) }
            t.releaseMbid?.let { if (cat.releaseByMbid(it).executeAsOneOrNull() == null) cat.fillReleaseMbid(it, releaseId) }
            val pos = (t.trackNumber ?: 0).toLong()
            // A release track is tied to a specific master only on strong evidence (MusicBrainz ids).
            val strong = t.releaseTrackMbid != null || (t.releaseMbid != null && t.recordingMbid != null)
            val resolution = if (strong) "RESOLVED" else "UNRESOLVED"
            val rv = if (strong) variantId else null
            val existing = if (pos > 0) cat.releaseTrackAt(releaseId, t.discNumber.toLong(), pos).executeAsOneOrNull() else null
            when {
                existing == null -> {
                    val p = if (pos > 0) pos else nextFreePosition(releaseId, t.discNumber.toLong())
                    cat.insertReleaseTrack(releaseId, t.discNumber.toLong(), p, recordingId, rv, resolution); lastId()
                }
                existing.recording_id == recordingId -> {
                    if (strong && existing.resolution != "RESOLVED") cat.updateReleaseTrack(recordingId, rv, resolution, existing.id)
                    existing.id
                }
                // Two different recordings claim the same slot (bad tags): keep both, second goes to the end.
                else -> { cat.insertReleaseTrack(releaseId, t.discNumber.toLong(), nextFreePosition(releaseId, t.discNumber.toLong()), recordingId, rv, resolution); lastId() }
            }
        }
        return Placement(variantId, releaseTrackId, match.copy(recordingId = recordingId))
    }

    private fun nextFreePosition(releaseId: Long, disc: Long): Long =
        (cat.tracksOfRelease(releaseId).executeAsList().filter { it.disc == disc }.maxOfOrNull { it.position } ?: 0) + 1

    private fun artist(name: String, mbid: String?): Long {
        mbid?.let { cat.artistByMbid(it).executeAsOneOrNull()?.let { a -> return a.id } }
        val key = Keys.artist(name)
        cat.artistByKey(key).executeAsOneOrNull()?.let { a -> if (mbid != null) cat.setArtistMbid(mbid, a.id); return a.id }
        cat.insertArtist(name, Keys.sortName(name), key, mbid)
        return lastId()
    }

    private fun lastId(): Long = cat.lastInsertId().executeAsOne()

    private fun com.fidelis.library.db.Recordings.candidate() =
        RecordingCandidate(id, duration_ms, runCatching { RecordingKind.valueOf(kind) }.getOrDefault(RecordingKind.STUDIO), mbid, isrc)

    // ---- verification --------------------------------------------------------------------------

    /**
     * Full decode of one file, once: container checks, frame CRCs and MD5 (FLAC), the canonical
     * PCM identity (FLAC/WAV/AIFF), the source assessment and a whole-file SHA-256.
     * An I/O failure is operational: the file stays PENDING and is retried; it is never marked
     * damaged. Verified files with identical audio join one mastering variant (same recording only).
     */
    fun verify(fileId: Long, open: (Audio_files) -> ByteSource): VerificationResult {
        val f = files.fileById(fileId).executeAsOne()
        val outcome: Pair<VerificationResult, com.fidelis.codec.pcm.VerificationResult?> = try {
            open(f).use { src ->
                val sha = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(1 shl 16)
                var pos = 0L
                while (true) { val n = src.read(pos, buf, 0, buf.size); if (n <= 0) break; sha.update(buf, 0, n); pos += n }
                val fileSha = sha.digest().joinToString("") { "%02x".format(it) }
                val kind = com.fidelis.codec.flac.Decoders.sniff(src)
                if (kind == com.fidelis.codec.flac.Decoders.Kind.DSF || kind == com.fidelis.codec.flac.Decoders.Kind.DFF) {
                    // DSD has no checksum: the container is valid when every channel's data can be read to the end.
                    val dsd = com.fidelis.codec.dsd.DsdSource(src)
                    val per = Array(dsd.channels) { ByteArray(1 shl 16) }
                    var p = 0L
                    while (true) { val n = dsd.read(p, per[0].size, per); if (n <= 0) break; p += n }
                    val complete = p * 8 >= dsd.totalBits
                    return@use VerificationResult(fileId, complete, Md5Status.NOT_PRESENT, "NONE", fileSha, if (complete) null else "DSD data ends early") to null
                }
                com.fidelis.codec.flac.Decoders.open(src).use { d ->
                    val session = com.fidelis.library.inspect.Inspector.Session(d.info, d is com.fidelis.codec.pcm.PcmTrack)
                    val r = com.fidelis.codec.pcm.PcmVerify.verify(d, withMd5 = true, observer = session::add)
                    if (r.operationalError != null) return@use VerificationResult(fileId, false, Md5Status.INCOMPLETE, "NONE", null, r.operationalError) to r
                    val report = if (r.decodeCompleteness == com.fidelis.codec.pcm.DecodeStatus.COMPLETE || r.decodeCompleteness == com.fidelis.codec.pcm.DecodeStatus.TRUNCATED)
                        session.finish(d.md5Status, r.problems) else null
                    VerificationResult(fileId, r.verified, if (d is FlacDecoder) d.md5Status else Md5Status.NOT_PRESENT,
                        report?.code ?: "NONE", fileSha, if (r.verified) null else r.problems.joinToString("; ").ifEmpty { "incomplete decode" }) to r
                }
            }
        } catch (e: FlacFormatException) {
            VerificationResult(fileId, false, Md5Status.INCOMPLETE, "NONE", null, e.message) to null
        } catch (e: java.io.IOException) {
            VerificationResult(fileId, false, Md5Status.INCOMPLETE, "NONE", null, e.message) to
                com.fidelis.codec.pcm.VerificationResult(com.fidelis.codec.pcm.RecognitionStatus.RECOGNISED, com.fidelis.codec.pcm.PlaybackStatus.PARTIAL,
                    com.fidelis.codec.pcm.IntegrityStatus.NOT_CHECKED, com.fidelis.codec.pcm.DecodeStatus.PENDING, com.fidelis.codec.pcm.ChecksumStatus.ABSENT,
                    null, operationalError = e.message ?: "read error")
        }
        val (result, pcm) = outcome
        db.transaction {
            if (pcm?.operationalError != null) {
                files.setTransientError(pcm.operationalError, clock(), fileId)
                return@transaction
            }
            // A file hash already owned by another row: this row is a duplicate copy of that file.
            val owner = result.sha256?.let { files.fileBySha(it).executeAsOneOrNull() }?.takeIf { it.id != fileId }
            files.setVerification(if (result.containerValid) 1 else 0, result.suspiciousTranscode, clock(),
                if (owner == null) result.sha256 else null, if (result.containerValid) 1 else 0, fileId)
            if (owner != null) files.markDuplicate(owner.id, fileId)
            val id = pcm?.pcmIdentity
            val state = when {
                f.codec == "DSD" || (pcm == null && result.containerValid) -> "NOT_APPLICABLE"
                pcm == null -> "DAMAGED"
                else -> pcm.state.name
            }
            files.setIdentity(state, id?.sha256Hex, id?.md5?.joinToString("") { "%02x".format(it) }, id?.format?.text(), id?.headerHex,
                null, null, fileId)
            if (id != null) mergeIdentical(fileId, id)
        }
        return result
    }

    /**
     * Files with exactly the same audio (pcm_sha256 and pcm_format equal, both VERIFIED) join one
     * mastering variant, within the same recording. Description layouts (kind 3) never merge.
     */
    private fun mergeIdentical(fileId: Long, id: com.fidelis.codec.pcm.PcmIdentity) {
        if (id.format.layout.kind == com.fidelis.codec.pcm.LayoutKind.DESCRIPTIONS) return
        val me = files.fileById(fileId).executeAsOne()
        val myVariant = me.variant_id ?: return
        val myRecording = cat.variantById(myVariant).executeAsOneOrNull()?.recording_id ?: return
        for (other in files.sameAudio(id.sha256Hex, id.format.text(), fileId).executeAsList()) {
            val ov = other.variant_id ?: continue
            if (ov == myVariant) continue
            if (cat.variantById(ov).executeAsOneOrNull()?.recording_id != myRecording) continue
            files.setVariant(ov, fileId)
            return
        }
    }

    /** Groups of verified files with identical audio (same audio, different container or copy). */
    fun sameAudioGroups() = files.pcmDuplicateGroups().executeAsList()

    // ---- loudness (EBU R128) ----------------------------------------------------------------------

    /** Measures up to [limit] files without a current loudness measurement; returns how many. */
    fun scanLoudness(limit: Long, open: (Audio_files) -> ByteSource): Int {
        val todo = db.loudnessQueries.filesWithoutLoudness(limit).executeAsList()
        for (f in todo) {
            val r = runCatching {
                open(f).use { src ->
                    if (com.fidelis.codec.flac.Decoders.sniff(src) !in com.fidelis.codec.flac.Decoders.PCM_KINDS) return@use null
                    com.fidelis.codec.flac.Decoders.open(src).use { d ->
                        val sc = com.fidelis.dsp.LoudnessScanner(d.info.sampleRate, d.info.channels, d.info.bitsPerSample)
                        while (true) { val fr = d.decodeFrame() ?: break; sc.add(fr.samples, fr.blockSize) }
                        sc.result()
                    }
                }
            }.getOrNull()
            // DSD and unreadable files get a marker row so they are not retried forever.
            db.loudnessQueries.upsert(f.id, r?.integratedLufs?.takeIf { it.isFinite() } ?: -1000.0, r?.lraLu ?: 0.0,
                r?.truePeakDb ?: 0.0, r?.samplePeakDb ?: 0.0, clock())
        }
        return todo.size
    }

    /**
     * Normalisation gain for the file at [path] (dB): track or album loudness to -18 LUFS, never
     * above -1 dBTP. Null when not measured yet (or silent).
     */
    fun loudnessGain(path: String, album: Boolean): Double? {
        val q = db.loudnessQueries
        val t = q.forPath(path).executeAsOneOrNull()?.takeIf { it.integrated_lufs > -999 } ?: return null
        if (album) {
            val rel: Long? = q.releaseOfPath(path).executeAsOneOrNull()
            val all = rel?.let { q.albumLoudness(it).executeAsList().filter { r -> r.integrated_lufs > -999 } }.orEmpty()
            if (all.size > 1) {
                // Energy-weighted mean of the tracks' integrated loudness (an approximation of album gating).
                val e = all.map { Math.pow(10.0, (it.integrated_lufs + 0.691) / 10) }.average()
                val albumLufs = -0.691 + 10 * kotlin.math.log10(e)
                val peak = all.maxOf { it.true_peak }
                return minOf(com.fidelis.dsp.LoudnessResult.TARGET_LUFS - albumLufs, -1.0 - peak)
            }
        }
        return minOf(com.fidelis.dsp.LoudnessResult.TARGET_LUFS - t.integrated_lufs, -1.0 - t.true_peak)
    }

    /** Verifies files never checked or last checked before [olderThan]; returns what it did. */
    fun verifyPending(olderThan: Long, limit: Long, open: (Audio_files) -> ByteSource): List<VerificationResult> =
        files.filesNeedingVerification(olderThan, limit).executeAsList().map { verify(it.id, open) }

    // ---- sync feed -----------------------------------------------------------------------------

    sealed interface Changes {
        data class Page(val changes: List<com.fidelis.library.db.Library_changes>, val nextCursor: Long, val more: Boolean) : Changes
        /** The cursor is older than the retained log: the client must take a snapshot (HTTP 410). */
        data object Expired : Changes
    }

    fun changesSince(cursor: Long, limit: Long = 500): Changes {
        val sync = db.syncQueries
        val oldest = sync.oldestRetained().executeAsOne().seq
        val latest = sync.latestSeq().executeAsOne()
        if (cursor > latest) return Changes.Expired // cursor from another database
        if (oldest != null && cursor < oldest - 1) return Changes.Expired
        val page = sync.changesSince(cursor, limit).executeAsList()
        val next = page.lastOrNull()?.seq ?: cursor
        return Changes.Page(page, next, next < latest)
    }

    /** Keeps the log bounded; devices with older cursors re-snapshot. */
    fun pruneChanges(keepLast: Long) {
        val latest = db.syncQueries.latestSeq().executeAsOne()
        if (latest > keepLast) db.syncQueries.pruneChanges(latest - keepLast + 1)
    }
}
