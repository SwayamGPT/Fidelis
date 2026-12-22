package com.fidelis.library

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.ChannelSource
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** A FLAC or DSD (DSF/DFF) file on a local filesystem (the hub's music storage, a desktop folder). */
class FileEntry(val file: File, override val path: String) : LibraryEntry {
    override val size: Long get() = file.length()
    override val modifiedAt: Long get() = file.lastModified()
    override val displayName: String get() = file.name
    override fun open(): ByteSource = ChannelSource.open(file)
}

object FileEntries {
    /**
     * Every *.flac, *.dsf and *.dff under [root]. Paths are canonical; anything that resolves outside the root
     * (a symlink escaping the library) is skipped, as are hidden files and our own temp files.
     */
    fun walk(root: File): Sequence<FileEntry> {
        val base: Path = root.toPath().toRealPath()
        return root.walkTopDown()
            .onEnter { !it.name.startsWith(".") || it == root }
            .filter { it.isFile && it.extension.lowercase() in com.fidelis.codec.flac.Decoders.EXTENSIONS && !it.name.startsWith(".") }
            .mapNotNull { f ->
                val real = runCatching { f.toPath().toRealPath() }.getOrNull() ?: return@mapNotNull null
                if (!real.startsWith(base) || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) null
                else FileEntry(real.toFile(), real.toString())
            }
            // Filesystems list files in different orders; scans must behave the same everywhere.
            .sortedBy { it.path }
    }

    /** Resolves a stored path for reading, refusing anything outside [root]. */
    fun resolveInside(root: File, path: String): File? {
        val base = root.toPath().toRealPath()
        val real = runCatching { Path.of(path).toRealPath() }.getOrNull() ?: return null
        return if (real.startsWith(base)) real.toFile() else null
    }
}
