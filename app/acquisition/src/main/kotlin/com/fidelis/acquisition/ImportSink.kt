package com.fidelis.acquisition

import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.library.FileEntry
import com.fidelis.library.LibraryEntry
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Where a verified, tagged file lands: relative folder parts and a file name. */
data class Placement(val artist: String, val album: String, val fileName: String)

/**
 * The last step of an import. [promote] moves the staged file to its final place and returns the
 * library key (a path, or a content URI on Android). It must be safe to call again after a crash:
 * the engine journals the key and calls [entry] for it on recovery.
 */
interface ImportSink {
    fun promote(staged: File, placement: Placement, importId: String): String
    fun entry(key: String): LibraryEntry?
}

/** Desktop and hub: a folder tree under the music directory, with an atomic rename. */
class FileImportSink(private val musicDir: File) : ImportSink {
    fun target(p: Placement) = File(File(File(musicDir, p.artist), p.album), p.fileName)

    override fun promote(staged: File, placement: Placement, importId: String): String {
        var target = target(placement)
        if (target.exists()) {
            // Same audio already there (a previous import or the user's own copy): keep that one.
            if (sameAudio(target, staged)) { staged.delete(); return target.toPath().toRealPath().toString() }
            target = File(target.parentFile, target.nameWithoutExtension + " [" + importId.take(8) + "].flac")
        }
        target.parentFile.mkdirs()
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target.toPath().toRealPath().toString()
    }

    override fun entry(key: String): LibraryEntry? = File(key).takeIf { it.isFile }?.let { FileEntry(it, key) }

    private fun sameAudio(a: File, b: File): Boolean = runCatching {
        FlacDecoder(ChannelSource.open(a)).use { x -> FlacDecoder(ChannelSource.open(b)).use { y -> x.info.md5Known && x.info == y.info } }
    }.getOrDefault(false)
}
