package com.fidelis.player.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.library.Library
import com.fidelis.library.LibraryEntry
import com.fidelis.library.ScanReport
import com.fidelis.library.db.AllTracks
import com.fidelis.library.db.LibraryDatabase
import com.fidelis.library.db.ReleasesWithFiles
import com.fidelis.playback.QueueItem
import java.io.FileInputStream

/** Opens a content:// URI as a random-access [ByteSource] (seekable FileChannel over the fd). */
fun openSource(ctx: Context, uri: Uri): ByteSource {
    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("cannot open $uri")
    val fis = FileInputStream(pfd.fileDescriptor)
    return ChannelSource(fis.channel) { fis.close(); pfd.close() }
}

/** A FLAC file MediaStore knows about. The library key is its content URI. */
internal class MediaStoreEntry(private val ctx: Context, val uri: Uri, override val size: Long, override val modifiedAt: Long, override val displayName: String) : LibraryEntry {
    override val path: String get() = uri.toString()
    override fun open(): ByteSource = openSource(ctx, uri)
}

data class LibrarySnapshot(val tracks: List<AllTracks>, val releases: List<ReleasesWithFiles>, val report: ScanReport?)

fun AllTracks.toQueueItem(ctx: Context) =
    QueueItem(path, title, artist_name, album ?: "") { openSource(ctx, Uri.parse(path)) }

/**
 * The phone's library: Fidelis' own index (the shared library module) over the FLAC files
 * MediaStore lists. Tags are read by Fidelis' decoder, not MediaStore, so identities, releases and
 * formats match what the hub computes for the same files.
 */
object LocalLibrary {
    @Volatile private var lib: Library? = null

    fun get(ctx: Context): Library = lib ?: synchronized(this) {
        lib ?: Library.open(AndroidSqliteDriver(LibraryDatabase.Schema, ctx.applicationContext, "library.db")).also { lib = it }
    }

    fun snapshot(ctx: Context, report: ScanReport? = null): LibrarySnapshot {
        val q = get(ctx).db.catalogQueries
        return LibrarySnapshot(q.allTracks().executeAsList(), q.releasesWithFiles().executeAsList(), report)
    }

    /** Incremental: only new or changed files are read. Removed files are dropped (phone storage is the truth here). */
    fun scan(ctx: Context): LibrarySnapshot {
        val report = get(ctx).scan(mediaStoreFlacs(ctx), removeMissing = true)
        return snapshot(ctx, report)
    }

    /**
     * Full verification with the authenticity inspection, a few files at a time, for files not
     * checked yet. Returns how many were checked.
     */
    fun verifySome(ctx: Context, limit: Long = 8): Int =
        get(ctx).verifyPending(System.currentTimeMillis() - 180L * 24 * 3600 * 1000, limit) { f -> openSource(ctx, Uri.parse(f.path)) }.size

    fun scanLoudness(ctx: Context, limit: Long = 8): Int = get(ctx).scanLoudness(limit) { f -> openSource(ctx, Uri.parse(f.path)) }

    /** The library entry for one MediaStore item (after an import), or null if it is deleted or in the trash. */
    fun entryFor(ctx: Context, uri: Uri): LibraryEntry? {
        val proj = arrayOf(MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.IS_TRASHED)
        return ctx.contentResolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst() && c.getInt(3) == 0) MediaStoreEntry(ctx, uri, c.getLong(0), c.getLong(1) * 1000, c.getString(2) ?: "track") else null
        }
    }

    /**
     * Every audio file MediaStore lists by a registry MIME type **or** a registry extension
     * (providers report MIME types inconsistently). Each hit is then identified by its content
     * when it is scanned: the decoder's sniff wins over the name and the MIME type.
     * Lazy: MediaStore is asked when the scan starts reading, so imports during the scan are not
     * taken for removed files.
     */
    private fun mediaStoreFlacs(ctx: Context): Sequence<LibraryEntry> = sequence {
        val coll = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED, MediaStore.Audio.Media.DISPLAY_NAME)
        val mimes = com.fidelis.codec.flac.AudioFormats.playableMimeTypes.toList()
        val exts = com.fidelis.codec.flac.AudioFormats.playableExtensions.toList()
        val sel = "${MediaStore.Audio.Media.MIME_TYPE} IN (${mimes.joinToString(", ") { "?" }})" +
            exts.joinToString("") { " OR ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?" }
        val args = (mimes + exts.map { "%.$it" }).toTypedArray()
        val out = mutableListOf<LibraryEntry>()
        ctx.contentResolver.query(coll, proj, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += MediaStoreEntry(ctx, ContentUris.withAppendedId(coll, id), c.getLong(1), c.getLong(2) * 1000, c.getString(3) ?: "track")
            }
        }
        yieldAll(out)
    }
}
