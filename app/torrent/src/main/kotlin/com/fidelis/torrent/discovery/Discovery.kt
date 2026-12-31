package com.fidelis.torrent.discovery

import com.fidelis.codec.flac.AudioFormats
import kotlinx.coroutines.flow.Flow

/**
 * Discovery is separate from the engine: a source finds torrents; everything it returns is an
 * untrusted claim. This release has two kinds: manual input (a magnet or a `.torrent` file) and
 * user-configured Torznab indexers. Nothing is bundled; there are no site-specific integrations.
 */
interface DiscoverySource {
    val id: String
    val displayName: String
    suspend fun capabilities(): DiscoveryCaps
    fun search(query: MusicQuery): Flow<DiscoveryResult>
}

data class MusicQuery(val artist: String?, val album: String?, val text: String? = null) {
    val free: String get() = text ?: listOfNotNull(artist, album).joinToString(" ")
}

data class DiscoveryCaps(val musicSearch: Boolean, val musicParams: Set<String>, val audioCategories: Set<Int>, val maxResults: Int?)

/** One result, exactly as claimed by its source, plus where it came from. */
data class DiscoveryResult(
    val title: String,
    val magnet: String?,
    val torrentUrl: String?,
    val size: Long?,
    val seeders: Int?,
    val peers: Int?,
    val categories: Set<Int>,
    val files: List<String>?,
    val relevance: Relevance,
    val provenance: Provenance,
    /** The content licence, where the source states one (Internet Archive items). */
    val licence: String? = null,
)

/** A source whose results are fetched as `.torrent` files through its own safe client. */
interface TorrentFetcher {
    fun fetchTorrent(url: String): ByteArray

    /** A result's download: the `.torrent` file, or the magnet link the server answered with instead. */
    fun fetch(url: String): Fetched = Fetched.Torrent(fetchTorrent(url))
}

sealed interface Fetched {
    class Torrent(val bytes: ByteArray) : Fetched
    data class Magnet(val uri: String) : Fetched
}

data class Provenance(val source: String, val resultId: String?, val infoHash: String?)

enum class Relevance { AUDIO, UNKNOWN_WITH_AUDIO_FILES }

/** What is shown to the user: music only. Fidelis is not a general torrent client. */
object RelevanceFilter {
    enum class Category { AUDIO, NON_AUDIO, UNKNOWN }
    enum class Decision { KEEP, DROP, NEEDS_FILES }

    val LOSSY_AUDIO = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "wma", "ape", "wv", "alac", "mka", "mpc")
    val AUDIO: Set<String> get() = AudioFormats.ALL.flatMap { it.extensions }.toSet() + LOSSY_AUDIO
    val ARTWORK = setOf("jpg", "jpeg", "png", "webp")
    val VIDEO = setOf("mkv", "mp4", "avi", "mov", "wmv", "m4v", "ts", "webm", "flv", "mpg", "mpeg", "vob")
    val SOFTWARE = setOf("exe", "msi", "dmg", "apk", "iso", "bin", "img", "deb", "rpm", "app", "bat", "cmd", "sh", "scr")
    val ARCHIVE = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "cab")

    /** From the result's **own** category values; caps only lists which subcategories are audio. */
    fun category(cats: Set<Int>, audioSubcats: Set<Int>): Category = when {
        cats.isEmpty() -> Category.UNKNOWN
        cats.any { it in 3000..3999 || it in audioSubcats } -> Category.AUDIO
        cats.any { it in 1000..2999 || it in 4000..8999 || it >= 100_000 && it !in audioSubcats } -> Category.NON_AUDIO
        else -> Category.UNKNOWN
    }

    fun ext(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    fun hasAudio(files: List<String>) = files.any { ext(it) in AUDIO }

    /** Only video, software or archives (whatever the category says) → dropped. */
    fun onlyNonAudio(files: List<String>) = files.isNotEmpty() && !hasAudio(files) &&
        files.filter { ext(it) !in ARTWORK && ext(it) !in setOf("cue", "log", "txt", "nfo", "m3u", "m3u8", "pdf", "md5", "sfv", "accurip") }
            .let { rest -> rest.isNotEmpty() && rest.all { ext(it) in VIDEO || ext(it) in SOFTWARE || ext(it) in ARCHIVE } }

    fun decide(cat: Category, files: List<String>?): Decision = when {
        cat == Category.NON_AUDIO -> Decision.DROP
        files != null && (onlyNonAudio(files) || !hasAudio(files)) -> Decision.DROP
        files != null -> Decision.KEEP
        cat == Category.AUDIO -> Decision.KEEP
        else -> Decision.NEEDS_FILES
    }

    /** Selectable in the Add sheet: audio files and validated artwork only. */
    fun selectable(path: String) = ext(path) in AUDIO || ext(path) in ARTWORK
}
