package com.fidelis.acquisition

import com.fidelis.hub.api.DownloadDto
import com.fidelis.library.Library
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * "Save to library / Like / Add to playlist" for a song that is only streamed (Soulseek, BitTorrent, the Internet
 * Archive). Playlists point at library recordings, so a streamed song joins them once its download is verified
 * and imported. Until then the wish is kept here (in [file], surviving restarts), matched to its download by
 * source (file path and size, as the download's candidate lists them), and applied by [reconcile] on the apps'
 * usual download refresh. A song already in the library is added at once.
 */
class SaveIntents(private val library: Library, private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    @Serializable
    data class Intent(
        val path: String, val size: Long, val title: String, val artist: String,
        /** Add to Favourites (Fidelis' liked songs). */
        val favourite: Boolean = false,
        /** Add to these playlists. */
        val playlists: Set<Long> = emptySet(),
        val createdAt: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val intents = ArrayList<Intent>(runCatching { json.decodeFromString(ListSerializer(Intent.serializer()), file.readText()) }.getOrDefault(emptyList()))

    @Synchronized fun pending(): List<Intent> = intents.toList()

    /** Songs on their way (source path → what will happen), so a screen can show "Saving…" on them. */
    @Synchronized fun isPending(path: String, size: Long) = intents.any { it.path == path && it.size == size }

    /** Remembers a wish; a second wish for the same source is merged into the first. */
    @Synchronized fun add(i: Intent) {
        val at = intents.indexOfFirst { it.path == i.path && it.size == i.size }
        if (at >= 0) { val o = intents[at]; intents[at] = o.copy(favourite = o.favourite || i.favourite, playlists = o.playlists + i.playlists) }
        else intents += i.copy(createdAt = i.createdAt.takeIf { it > 0 } ?: clock())
        persist()
    }

    /**
     * Applies the wishes whose downloads finished. Returns what to tell the user ("Added X to Favourites", or why a
     * save failed). A download that failed drops its wish; one that is still running keeps it.
     */
    @Synchronized fun reconcile(downloads: List<DownloadDto>,
                                finalKey: (String) -> String? = { id -> library.db.acquisitionQueries.importStep(id).executeAsOneOrNull()?.final_key }): List<String> {
        if (intents.isEmpty()) return emptyList()
        val said = ArrayList<String>()
        val it = intents.iterator()
        while (it.hasNext()) {
            val i = it.next()
            val d = downloads.filter { d -> d.candidates.any { c -> c.filename == i.path && c.sizeBytes == i.size } }.maxByOrNull { d -> d.updatedAt } ?: continue
            when (d.state) {
                States.AVAILABLE -> {
                    val rec = finalKey(d.id)?.let(::recordingOfPath) ?: continue
                    said += apply(rec, i)
                    it.remove()
                }
                States.FAILED, States.REJECTED, States.NOT_FOUND -> {
                    said += "Could not save ${i.title}" + (d.error?.let { e -> ": $e" } ?: "")
                    it.remove()
                }
            }
        }
        persist()
        return said
    }

    /** Adds [recordingId] to what [i] asked for (no duplicates); returns what happened in words. */
    fun apply(recordingId: Long, i: Intent): String {
        val q = library.db.playlistsQueries
        val now = clock()
        val names = ArrayList<String>()
        library.db.transaction {
            fun addTo(pid: Long) {
                if (q.entriesOf(pid).executeAsList().none { e -> e.recording_id == recordingId })
                    q.insertEntry(pid, (q.maxPosition(pid).executeAsOne().pos ?: 0) + 1, recordingId, now)
                q.touchPlaylist(now, pid)
            }
            if (i.favourite) {
                val pid = q.playlistByName("Favourites").executeAsOneOrNull()?.id ?: run { q.insertPlaylist("Favourites", now, now); q.lastPlaylistId().executeAsOne() }
                addTo(pid); names += "Favourites"
            }
            val all = q.allPlaylists().executeAsList().associateBy { it.id }
            for (pid in i.playlists) all[pid]?.let { p -> addTo(pid); names += p.name }
        }
        return if (names.isEmpty()) "Saved ${i.title} to your library" else "Saved ${i.title} and added it to ${names.joinToString(", ")}"
    }

    /** The library recording of a file path (an imported download's final key). */
    fun recordingOfPath(path: String): Long? =
        library.db.catalogQueries.allTracks().executeAsList().firstOrNull { it.path == path }?.recording_id

    private fun persist() {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(ListSerializer(Intent.serializer()), intents))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}
