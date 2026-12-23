package com.fidelis.acquisition

import com.fidelis.codec.flac.ChannelSource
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
    /** The key of a file already at [placement] (crash recovery after the move), or null when unknown. */
    fun existing(placement: Placement): String? = null
}

/** Desktop and hub: a folder tree under the music directory, with an atomic rename. */
class FileImportSink(private val musicDir: File) : ImportSink {
    fun target(p: Placement) = File(File(File(musicDir, p.artist), p.album), p.fileName)

    override fun promote(staged: File, placement: Placement, importId: String): String {
        var target = target(placement)
        if (target.exists()) {
            // Same audio already there (a previous import or the user's own copy): keep that one.
            if (sameAudio(target, staged)) { staged.delete(); return target.toPath().toRealPath().toString() }
            target = File(target.parentFile, target.nameWithoutExtension + " [" + importId.take(8) + "]." + target.extension)
        }
        target.parentFile.mkdirs()
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target.toPath().toRealPath().toString()
    }

    override fun entry(key: String): LibraryEntry? = File(key).takeIf { it.isFile }?.let { FileEntry(it, key) }

    override fun existing(placement: Placement): String? = target(placement).takeIf { it.isFile }?.toPath()?.toRealPath()?.toString()

    /** Same audio = equal canonical identity (pcm_sha256 and pcm_format), both verified. */
    private fun sameAudio(a: File, b: File): Boolean = runCatching {
        fun id(f: File) = ChannelSource.open(f).use { s -> com.fidelis.codec.flac.Decoders.open(s).use { com.fidelis.codec.pcm.PcmVerify.verify(it).pcmIdentity } }
        val x = id(a); val y = id(b)
        x != null && y != null && x.sha256Hex == y.sha256Hex && x.format.text() == y.format.text()
    }.getOrDefault(false)
}
