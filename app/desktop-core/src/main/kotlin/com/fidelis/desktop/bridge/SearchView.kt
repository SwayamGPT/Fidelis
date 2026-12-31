package com.fidelis.desktop.bridge

import com.fidelis.acquisition.AlbumHit
import com.fidelis.desktop.acquire.SearchState
import com.fidelis.soulseek.FileInfo

/** A Soulseek search as the Windows front end shows it: results with what the old page computed (format, size, per-file details). */
data class SearchView(val query: String, val albums: List<HitView>, val searching: Boolean, val responses: Int, val files: Int, val blocked: String?) {
    companion object {
        fun of(s: SearchState?) = s?.let { SearchView(it.query, it.albums.map(HitView::of), it.searching, it.responses, it.files, it.blocked) }
    }
}

data class HitView(
    val key: String, val user: String, val folder: String, val artist: String, val album: String, val year: String?,
    /** "FLAC 24/96", "MP3 320". */
    val format: String, val lossless: Boolean, val score: Int, val totalSize: Long,
    val slotFree: Boolean, val queueLength: Long, val uploadSpeed: Long, val tracks: List<FileView>,
) {
    companion object {
        fun of(h: AlbumHit) = HitView(h.key, h.user, h.folder, h.artist, h.album, h.year, h.format, h.lossless, h.score, h.totalSize,
            h.slotFree, h.queueLength, h.uploadSpeed, h.tracks.map(FileView::of))
    }
}

data class FileView(
    val path: String, val name: String, val extension: String, val size: Long,
    val bitDepth: Int?, val sampleRate: Int?, val durationSec: Int?,
    /** Can be played straight away as a stream (lossless formats the engine decodes progressively). */
    val streamable: Boolean,
    /** Can be downloaded on its own (FLAC only, as the old page). */
    val downloadable: Boolean,
) {
    companion object {
        val STREAMABLE = setOf("flac", "wav", "aiff", "aif")
        fun of(f: FileInfo) = FileView(f.path, f.basename.substringBeforeLast('.'), f.extension, f.size, f.bitDepth, f.sampleRate, f.durationSec,
            f.extension in STREAMABLE, f.extension == "flac")
    }
}
