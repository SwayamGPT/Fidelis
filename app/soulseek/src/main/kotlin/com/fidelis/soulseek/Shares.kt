package com.fidelis.soulseek

import java.io.InputStream
import java.text.Normalizer

/** One shared file: its virtual Soulseek path (with `\`), attributes, and how to read it. */
class SharedEntry(val info: FileInfo, val open: () -> InputStream)

/**
 * What this device shares. Paths are virtual (`@@fidelis\Artist\Album\01 Title.flac`), so no local
 * path ever leaves the device. Matching follows Soulseek clients: every query word must appear in
 * the path, words starting with `-` must not.
 */
class ShareIndex(entries: List<SharedEntry>) {
    private val byPath: Map<String, SharedEntry> = entries.associateBy { it.info.path }
    private val haystack: List<Pair<SharedEntry, String>> = entries.map { it to normalize(it.info.path) }

    val fileCount get() = byPath.size
    val folders: List<SharedFolder> by lazy {
        byPath.values.groupBy { it.info.folder }.map { (folder, files) -> SharedFolder(folder, files.map { it.info }.sortedBy { it.path }) }.sortedBy { it.path }
    }
    val folderCount get() = folders.size

    operator fun get(path: String): SharedEntry? = byPath[path]

    /** Files matching [query], skipping paths that contain any of [excluded] (already normalised). */
    fun match(query: String, limit: Int = 100, excluded: List<String> = emptyList()): List<FileInfo> {
        val words = normalize(query).split(' ').filter { it.isNotBlank() }
        val include = words.filter { !it.startsWith('-') }.filter { it.length >= 2 }
        val exclude = words.filter { it.startsWith('-') && it.length > 1 }.map { it.drop(1) }
        if (include.isEmpty()) return emptyList()
        return haystack.asSequence()
            .filter { (_, h) -> include.all { h.contains(it) } && exclude.none { h.contains(it) } && excluded.none { h.contains(it) } }
            .map { it.first.info }.take(limit).toList()
    }

    /** The folder and its subfolders (FolderContentsResponse). */
    fun folderContents(folder: String): List<SharedFolder> = folders.filter { it.path == folder || it.path.startsWith("$folder\\") }

    companion object {
        val EMPTY = ShareIndex(emptyList())

        // Compiled once: normalize runs for every search the network forwards (often dozens a second).
        private val MARKS = Regex("\\p{M}+")
        private val SEPARATORS = Regex("[^\\p{L}\\p{N}\\-]+")
        fun normalize(s: String): String =
            Normalizer.normalize(s.lowercase(), Normalizer.Form.NFKD).replace(MARKS, "").replace(SEPARATORS, " ").trim()
    }
}
