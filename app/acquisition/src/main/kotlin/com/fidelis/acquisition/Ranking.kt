package com.fidelis.acquisition

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

/** What to look for on Soulseek: the resolved identity (MusicBrainz) or what the user typed. */
data class TrackQuery(val artist: String, val title: String, val durationSec: Int? = null, val live: Boolean = false) {
    /** Soulseek matches words; punctuation and "feat." credits only narrow the results. */
    val searchText get() = Ranking.normalize("$artist ${title.replace(Regex("\\s*[(\\[](feat|ft|with)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE), "")}")
}

data class Candidate(
    val username: String,
    val file: SearchFile,
    val hasFreeUploadSlot: Boolean,
    val queueLength: Long,
    val uploadSpeed: Long,
    val score: Double,
    val breakdown: Map<String, Double>,
    val manualReview: List<String>,
)

data class Rejection(val username: String, val filename: String, val reason: String)

data class RankResult(val candidates: List<Candidate>, val rejected: List<Rejection>)

/**
 * Two-stage matching from docs/architecture.md:
 *  1. hard checks (FLAC container, not locked, artist present, title present, duration window);
 *  2. weighted ranking: identity 65, release 15, integrity 10, format 5, availability 5.
 * Candidates that need a human (live versions, duration far off but unknown) are flagged.
 */
object Ranking {
    private const val STUDIO_DURATION_TOLERANCE_SEC = 3

    fun normalize(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase()
        .replace("&", " and ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()

    private fun tokens(s: String) = normalize(s).split(' ').filter { it.isNotEmpty() }.toSet()

    private val liveMarkers = setOf("live", "concert", "unplugged", "session", "sessions", "demo", "acoustic", "remix", "rehearsal")

    fun rank(responses: List<SearchResponse>, q: TrackQuery): RankResult {
        val out = mutableListOf<Candidate>()
        val rejected = mutableListOf<Rejection>()
        val artistT = tokens(q.artist)
        val titleT = tokens(q.title)
        val maxSpeed = responses.maxOfOrNull { it.uploadSpeed }?.coerceAtLeast(1) ?: 1
        for (r in responses) for (f in r.files) {
            fun reject(why: String) { rejected += Rejection(r.username, f.filename, why) }
            val ext = (f.extension?.takeIf { it.isNotBlank() } ?: f.filename.substringAfterLast('.', "")).lowercase().trimStart('.')
            if (ext != "flac") { reject("not FLAC ($ext)"); continue }
            if (f.isLocked) { reject("locked"); continue }
            if (f.size <= 0) { reject("empty"); continue }
            val pathT = tokens(f.filename)
            val fileNameT = tokens(f.filename.split('\\', '/').last().substringBeforeLast('.'))
            val artistHit = artistT.count { it in pathT }.toDouble() / artistT.size.coerceAtLeast(1)
            val titleHit = titleT.count { it in fileNameT }.toDouble() / titleT.size.coerceAtLeast(1)
            if (artistHit < 0.5) { reject("artist not in path"); continue }
            if (titleHit < 0.75) { reject("title not in file name"); continue }
            val review = mutableListOf<String>()
            val extraLive = liveMarkers.filter { it in fileNameT && it !in titleT }
            if (extraLive.isNotEmpty() && !q.live) review += "possibly a different recording: ${extraLive.joinToString()}"
            var durationScore = 0.5
            if (q.durationSec != null && f.length != null) {
                val d = abs(f.length - q.durationSec)
                if (d > 30) { reject("duration off by ${d}s"); continue }
                if (d > STUDIO_DURATION_TOLERANCE_SEC) review += "duration differs by ${d}s (pregap / alternate master?)"
                durationScore = if (d <= STUDIO_DURATION_TOLERANCE_SEC) 1.0 else 0.3
            }
            // Extra words in the file name beyond the title (e.g. "remastered", "edit") reduce identity.
            val noise = (fileNameT - titleT - artistT).filter { it.any(Char::isLetter) && it.length > 1 }.size
            val identity = 65 * (0.45 * titleHit + 0.2 * artistHit + 0.25 * durationScore + 0.1 * (1.0 / (1 + noise)))
            // Release: album-looking folder (track-numbered files) beats loose singles.
            val dirName = f.filename.split('\\', '/').dropLast(1).lastOrNull().orEmpty()
            val release = 15 * (if (Regex("^\\d{1,2}[ ._-]").containsMatchIn(f.filename.split('\\', '/').last())) 0.7 else 0.3) +
                (if (dirName.isNotEmpty() && artistT.any { it in tokens(dirName) }) 4.5 else 0.0)
            // Integrity before download: plausible size for the duration (catches truncated or fake files).
            val integrity = 10 * plausibleSize(f)
            val format = 5 * when {
                (f.bitDepth ?: 16) >= 24 -> 1.0
                else -> 0.8
            }
            val availability = 5 * (
                (if (r.hasFreeUploadSlot) 0.6 else 0.0) +
                    0.25 * min(1.0, r.uploadSpeed.toDouble() / maxSpeed) +
                    0.15 / (1 + r.queueLength)
                )
            val b = linkedMapOf("identity" to identity, "release" to min(15.0, release), "integrity" to integrity, "format" to format, "availability" to availability)
            out += Candidate(r.username, f, r.hasFreeUploadSlot, r.queueLength, r.uploadSpeed, b.values.sum(), b, review)
        }
        return RankResult(out.sortedByDescending { it.score }, rejected)
    }

    /** 1.0 when the file size fits lossless audio of its reported duration, lower when implausible. */
    fun plausibleSize(f: SearchFile): Double {
        val len = f.length ?: return 0.5
        if (len <= 0) return 0.0
        val bitsPerSec = f.size * 8.0 / len
        // FLAC 16/44.1 stereo is typically 600..1100 kbps; hi-res up to ~5000+.
        return when {
            bitsPerSec < 250_000 -> 0.0   // too small for lossless: likely a lossy transcode or truncated
            bitsPerSec < 400_000 -> 0.4
            bitsPerSec > 12_000_000 -> 0.3
            else -> 1.0
        }
    }
}
