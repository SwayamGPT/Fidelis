package com.fidelis.player.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.playback.QueueItem
import java.io.FileInputStream

data class LocalTrack(
    val id: Long,
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val trackNumber: Int,
    val durationMs: Long,
    val relativePath: String,
) {
    fun toQueueItem(ctx: Context) = QueueItem(uri.toString(), title, artist, album) { openSource(ctx, uri) }
}

/** Opens a content:// URI as a random-access [ByteSource] (seekable FileChannel over the fd). */
fun openSource(ctx: Context, uri: Uri): ByteSource {
    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("cannot open $uri")
    val fis = FileInputStream(pfd.fileDescriptor)
    return ChannelSource(fis.channel) { fis.close(); pfd.close() }
}

/**
 * Phase 1 library: every FLAC that Android's MediaStore knows about. Phase 2 replaces this with
 * the Fidelis library (own index, identities, the hub).
 */
object LocalLibrary {
    private val FLAC_MIMES = arrayOf("audio/flac", "audio/x-flac")

    fun scan(ctx: Context): List<LocalTrack> {
        val coll = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.CD_TRACK_NUMBER, MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME,
        )
        val sel = "${MediaStore.Audio.Media.MIME_TYPE} IN (?, ?) OR ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE '%.flac'"
        val out = mutableListOf<LocalTrack>()
        ctx.contentResolver.query(coll, proj, sel, FLAC_MIMES, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(proj[0]); val iTitle = c.getColumnIndexOrThrow(proj[1])
            val iArtist = c.getColumnIndexOrThrow(proj[2]); val iAlbum = c.getColumnIndexOrThrow(proj[3])
            val iTrack = c.getColumnIndexOrThrow(proj[5]); val iDur = c.getColumnIndexOrThrow(proj[6])
            val iPath = c.getColumnIndexOrThrow(proj[7]); val iName = c.getColumnIndexOrThrow(proj[8])
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                val name = c.getString(iName) ?: ""
                out += LocalTrack(
                    id = id,
                    uri = ContentUris.withAppendedId(coll, id),
                    title = c.getString(iTitle)?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.'),
                    artist = c.getString(iArtist)?.takeUnless { it == MediaStore.UNKNOWN_STRING } ?: "Unknown artist",
                    album = c.getString(iAlbum) ?: "",
                    trackNumber = c.getInt(iTrack) % 1000, // MediaStore encodes disc*1000 + track
                    durationMs = c.getLong(iDur),
                    relativePath = c.getString(iPath) ?: "",
                )
            }
        }
        return out.sortedWith(compareBy({ it.artist.lowercase() }, { it.album.lowercase() }, { it.trackNumber }, { it.title.lowercase() }))
    }
}
