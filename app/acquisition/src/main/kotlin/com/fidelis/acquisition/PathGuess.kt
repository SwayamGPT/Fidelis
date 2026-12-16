package com.fidelis.acquisition

/**
 * Artist / album / title / track number guessed from a Soulseek path such as
 * `@@x\Music\Artist\Album (2001) [FLAC]\01 - Artist - Title.flac`. Used only until the downloaded
 * file's own tags (or MusicBrainz) say otherwise.
 */
data class PathGuess(val artist: String, val album: String?, val title: String, val track: Int?, val year: String?) {
    companion object {
        // Bracketed format notes anywhere in a folder name: "[24-96 FLAC]", "(WEB)", "[16bit 44.1kHz]", "(Hi-Res)".
        private val noise = Regex("\\s*[\\[(][^\\])]*(?:flac|web|cd|vinyl|lossless|hi-?res|\\d{2}\\s*-?\\s*bit|khz|\\d{2}\\s*[-/]\\s*\\d{2,3}(?:[.,]\\d)?)[^\\])]*[\\])]", RegexOption.IGNORE_CASE)
        private val yearRx = Regex("[\\[(]((?:19|20)\\d{2})[\\])]")
        private val leadYear = Regex("^((?:19|20)\\d{2})\\s*[-–.]\\s*")
        private val trackRx = Regex("^(?:(?:cd|disc)\\s*\\d+\\s*[-.]?\\s*)?(\\d{1,3})(?:\\s*[-._)]\\s*|\\s+)")

        fun parse(path: String): PathGuess {
            val parts = path.split('\\', '/').filter { it.isNotBlank() && !it.startsWith("@@") }
            var name = parts.lastOrNull()?.substringBeforeLast('.') ?: path
            val folder = parts.getOrNull(parts.size - 2)
            val parent = parts.getOrNull(parts.size - 3)

            var track: Int? = null
            trackRx.find(name)?.let { m -> track = m.groupValues[1].toInt().takeIf { it in 1..199 }; name = name.substring(m.range.last + 1) }

            var year: String? = null
            var album: String? = folder?.let { f ->
                yearRx.find(f)?.let { year = it.groupValues[1] }
                var a = noise.replace(f, "").replace(yearRx, "").trim()
                leadYear.find(a)?.let { year = year ?: it.groupValues[1]; a = a.substring(it.range.last + 1) }
                a.trim().ifBlank { null }
            }
            var folderArtist: String? = parent?.let { noise.replace(it, "").trim() }?.takeIf { it.isNotBlank() && !it.equals("music", true) }
            // "Artist - Album" folders
            album?.split(" - ", limit = 2)?.takeIf { it.size == 2 }?.let { (a, b) -> folderArtist = a.trim(); album = b.trim() }

            val bits = name.split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
            val (artist, title) = when {
                bits.size >= 3 -> bits[bits.size - 2] to bits.last()
                bits.size == 2 && folderArtist != null && bits[0].equals(folderArtist, true) -> bits[0] to bits[1]
                bits.size == 2 && folderArtist == null -> bits[0] to bits[1]
                bits.size == 2 -> (folderArtist ?: bits[0]) to "${bits[0]} - ${bits[1]}".let { if (track != null) bits[1] else it }
                else -> (folderArtist ?: "Unknown artist") to name.trim()
            }
            return PathGuess(artist, album, title.ifBlank { name }, track, year)
        }
    }
}
