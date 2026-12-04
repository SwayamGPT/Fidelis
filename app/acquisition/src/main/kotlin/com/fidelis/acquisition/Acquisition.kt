package com.fidelis.acquisition

import com.fidelis.hub.api.DownloadDto
import com.fidelis.hub.api.DownloadRequest
import com.fidelis.library.db.Downloads
import com.fidelis.library.db.LibraryDatabase

/** What the hub needs from acquisition. Implemented by [AcquisitionEngine]; [StoredAcquisition] when slskd is not configured. */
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

object States {
    const val SEARCHING = "Searching"
    const val CANDIDATES_FOUND = "CandidatesFound"
    const val AWAITING_SELECTION = "AwaitingSelection"
    const val DOWNLOADING = "Downloading"
    const val VERIFYING = "Verifying"
    const val METADATA_MATCHING = "MetadataMatching"
    const val IMPORTING = "Importing"
    const val AVAILABLE = "Available"
    const val NOT_FOUND = "NotFound"
    const val REJECTED = "Rejected"
    const val FAILED = "Failed"
    val TERMINAL = setOf(AVAILABLE, NOT_FOUND, REJECTED, FAILED)
}

/** Requests are stored durably; nothing searches until slskd is configured. */
open class StoredAcquisition(protected val db: LibraryDatabase, protected val clock: () -> Long = System::currentTimeMillis) : Acquisition {
    override val status: String get() = "not configured"
    protected val q get() = db.acquisitionQueries

    override fun request(req: DownloadRequest, deviceId: String): DownloadDto {
        val id = java.util.UUID.randomUUID().toString()
        val now = clock()
        q.insertDownload(id, States.SEARCHING, req.artist.trim(), req.title.trim(), req.album?.trim(), req.mbRecordingId, req.durationMs, deviceId, now, now)
        return get(id)!!
    }
    override fun list() = q.allDownloads().executeAsList().map { dto(it) }
    override fun get(id: String) = q.downloadById(id).executeAsOneOrNull()?.let { dto(it) }
    override fun cancel(id: String): Boolean {
        val d = q.downloadById(id).executeAsOneOrNull() ?: return false
        if (d.state !in States.TERMINAL) q.setDownloadState(States.REJECTED, "cancelled", clock(), id)
        return true
    }
    override fun select(id: String, candidateId: String): DownloadDto? = null
    override fun requestsToday(deviceId: String) = q.allDownloads().executeAsList().count { it.requested_by == deviceId && it.created_at > clock() - 86_400_000 }

    protected open fun dto(d: Downloads) = DownloadDto(d.id, d.state, d.artist, d.title, d.album, d.error, d.attempts.toInt(), emptyList(), d.created_at, d.updated_at)
}
