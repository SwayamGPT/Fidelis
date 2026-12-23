package com.fidelis.player.acquire

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.fidelis.acquisition.ImportSink
import com.fidelis.acquisition.Placement
import com.fidelis.library.LibraryEntry
import com.fidelis.player.library.LocalLibrary
import java.io.File

/**
 * Imports land in Music/Fidelis/<Artist>/<Album>/ through MediaStore, so other apps and the
 * phone's own index see them. The row stays IS_PENDING (invisible) until the copy is complete,
 * which keeps verify-then-promote: nothing half-written ever shows up.
 */
class MediaStoreImportSink(private val ctx: Context) : ImportSink {
    override fun promote(staged: File, placement: Placement, importId: String): String {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, placement.fileName)
            put(MediaStore.Audio.Media.MIME_TYPE, com.fidelis.codec.flac.AudioFormats.byExtension(placement.fileName.substringAfterLast('.', "flac"))?.mimeTypes?.first() ?: "audio/flac")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/Fidelis/${placement.artist}/${placement.album}/")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("MediaStore refused the import")
        try {
            cr.openOutputStream(uri, "w")!!.use { out -> staged.inputStream().use { it.copyTo(out, 1 shl 16) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        staged.delete()
        return uri.toString()
    }

    override fun entry(key: String): LibraryEntry? = LocalLibrary.entryFor(ctx, Uri.parse(key))
}
