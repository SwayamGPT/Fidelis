package com.fidelis.desktop.library

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.hub.api.FileDto
import com.fidelis.hub.api.LibraryDto
import com.fidelis.hub.api.TrackDto
import com.fidelis.playback.QueueItem
import java.io.File

data class DesktopTrack(
    val key: String,
    val title: String,
    val artist: String,
    val album: String,
    val disc: Int,
    val number: Int,
    val durationMs: Long,
    /** e.g. "24/96" */
    val format: String,
    val codec: String = "FLAC",
    /** A streamed track (spec §8): the queue item that carries its stream; null for library files. */
    val streamed: QueueItem? = null,
    val open: () -> ByteSource,
) {
    fun toQueueItem() = streamed ?: QueueItem(key, title, artist, album, open = open)

    companion object {
        /** A streamed item as a queue entry (its format is shown from the stream once known). */
        fun streamed(q: QueueItem, durationMs: Long = 0) = DesktopTrack(q.id, q.title, q.artist, q.album, 0, 0, durationMs, "stream", "Stream", streamed = q, open = q.open)
    }
}

data class DesktopAlbum(val key: String, val title: String, val artist: String, val year: Int?, val tracks: List<DesktopTrack>)

/** Where the desktop player's catalog comes from. */
interface LibrarySource {
    val label: String
    fun load(): List<DesktopAlbum>
}

private fun fmt(rate: Int, bits: Int): String {
    val k = rate / 1000.0
    return "$bits/" + if (k == k.toLong().toDouble()) k.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, k)
}

/**
 * The hub's catalog over the control pipe. Files are opened directly from disk (the desktop app
 * runs as the interactive user, on the same machine); the hub resolves an id to a path only for
 * verified files inside its music root.
 */
class HubLibrarySource(private val resolve: (Long) -> String, private val fetch: () -> LibraryDto) : LibrarySource {
    override val label = "Hub library"

    override fun load(): List<DesktopAlbum> = map(fetch())

    fun map(lib: LibraryDto): List<DesktopAlbum> {
        val albums = lib.albums.map { a ->
            DesktopAlbum("album:${a.id}", a.title, a.artist, a.year,
                a.tracks.sortedWith(compareBy({ it.disc }, { it.position }))
                    .mapNotNull { t -> track(t.track, a.title, t.disc, t.position) })
        }.filter { it.tracks.isNotEmpty() }
        val singles = lib.singles.mapNotNull { track(it, "", 1, 0) }
        return (albums.sortedWith(compareBy({ it.artist.lowercase() }, { it.year ?: 0 }, { it.title.lowercase() })) +
            if (singles.isEmpty()) emptyList() else listOf(DesktopAlbum("singles", "Singles", "Various", null, singles.sortedBy { it.title.lowercase() })))
    }

    private fun best(files: List<FileDto>): FileDto? = files.filter { it.state == "OK" }
        .maxWithOrNull(compareBy({ it.format.bitsPerSample }, { it.format.sampleRate }))

    private fun track(t: TrackDto, album: String, disc: Int, n: Int): DesktopTrack? {
        val f = best(t.files) ?: return null
        return DesktopTrack("file:${f.id}", t.title, t.artist, album, disc, n, t.durationMs ?: f.durationMs,
            if (f.format.bitsPerSample == 1) "DSD${f.format.sampleRate / 44100}" else fmt(f.format.sampleRate, f.format.bitsPerSample),
            if (f.format.bitsPerSample == 1) "DSD" else f.codec) { ChannelSource.open(File(resolve(f.id))) }
    }
}

/** A plain folder of FLAC, WAV, AIFF and DSD (DSF/DFF) files, read directly (no hub needed). Grouped by album artist + album tag. */
class FolderLibrarySource(val root: File) : LibrarySource {
    override val label: String = root.absolutePath

    override fun load(): List<DesktopAlbum> {
        val tracks = root.walkTopDown()
            .onEnter { !it.name.startsWith(".") || it == root }
            .filter { it.isFile && it.extension.lowercase() in com.fidelis.codec.flac.Decoders.EXTENSIONS }
            .mapNotNull { read(it) }
            .toList()
        return tracks.groupBy { it.second to it.first.album }
            .map { (k, ts) ->
                val (albumArtist, album) = k
                DesktopAlbum("folder:$albumArtist/$album", album.ifBlank { "Unknown album" }, albumArtist, ts.firstNotNullOfOrNull { it.third },
                    ts.map { it.first }.sortedWith(compareBy({ it.disc }, { it.number }, { it.title.lowercase() })))
            }
            .sortedWith(compareBy({ it.artist.lowercase() }, { it.year ?: 0 }, { it.title.lowercase() }))
    }

    private fun read(f: File): Triple<DesktopTrack, String, Int?>? = runCatching {
        com.fidelis.codec.flac.Decoders.open(ChannelSource.open(f)).use { d ->
            val c = d.comments
            fun tag(k: String) = c?.first(k)?.trim()?.takeIf { it.isNotEmpty() }
            val artist = tag("ARTIST") ?: "Unknown artist"
            val t = DesktopTrack(
                "path:${f.absolutePath}", tag("TITLE") ?: f.nameWithoutExtension, artist, tag("ALBUM") ?: "",
                tag("DISCNUMBER")?.substringBefore('/')?.toIntOrNull() ?: 1,
                tag("TRACKNUMBER")?.substringBefore('/')?.toIntOrNull() ?: 0,
                d.info.durationMs, (d as? com.fidelis.codec.dsd.DsdDecoder)?.let { "${it.dsdName} · ${"%.4f".format(java.util.Locale.ROOT, it.dsdRate / 1e6)} MHz" } ?: fmt(d.info.sampleRate, d.info.bitsPerSample),
                if (d is com.fidelis.codec.dsd.DsdDecoder) "DSD" else d.capabilities.codec,
            ) { ChannelSource.open(f) }
            Triple(t, tag("ALBUMARTIST") ?: artist, tag("DATE")?.take(4)?.toIntOrNull())
        }
    }.getOrNull()
}
