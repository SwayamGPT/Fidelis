package com.fidelis.library

import com.fidelis.codec.flac.VorbisComments
import java.text.Normalizer

/** Normalization used for matching keys. Display strings are never altered. */
object Keys {
    private val diacritics = Regex("\\p{Mn}+")
    private val bracketed = Regex("[\\(\\[][^\\)\\]]*[\\)\\]]")
    private val feat = Regex("\\s+(feat\\.?|ft\\.?|featuring)\\s+.*$", RegexOption.IGNORE_CASE)
    private val remasterSuffix = Regex("\\s*[-–—]\\s*(\\d{4}\\s+)?(digital(ly)?\\s+)?remaster(ed)?(\\s+\\d{4})?(\\s+version)?\\s*$", RegexOption.IGNORE_CASE)
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")

    fun fold(s: String): String = diacritics.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase()

    fun artist(name: String): String {
        var s = fold(name).trim()
        s = feat.replace(s, "")
        if (s.startsWith("the ")) s = s.removePrefix("the ")
        s = s.replace("&", " and ")
        return nonWord.replace(s, " ").trim()
    }

    /** Title key: drops remaster suffixes and "feat." credits, keeps live/acoustic/remix markers. */
    fun title(title: String): String {
        var s = remasterSuffix.replace(fold(title).trim(), "")
        s = feat.replace(s, "")
        s = bracketed.replace(s) { m ->
            val inner = m.value.lowercase()
            if (listOf("remaster", "feat", "ft.", "explicit", "album version", "mono", "stereo").any { it in inner }) "" else m.value
        }
        return nonWord.replace(s, " ").trim()
    }

    fun sortName(name: String): String {
        val t = name.trim()
        return if (t.length > 4 && t.startsWith("The ", ignoreCase = true)) t.substring(4) + ", " + t.substring(0, 3) else t
    }
}

enum class RecordingKind { STUDIO, LIVE, ACOUSTIC, ALTERNATE, REMIX, DEMO }

/** What a FLAC file's tags say about it (Vorbis comment conventions as written by MusicBrainz Picard). */
data class TrackTags(
    val title: String,
    val artist: String,
    val albumArtist: String,
    val album: String?,
    val trackNumber: Int?,
    val discNumber: Int,
    val year: Int?,
    val recordingMbid: String?,
    val artistMbid: String?,
    val releaseMbid: String?,
    val releaseTrackMbid: String?,
    val isrc: String?,
    val kind: RecordingKind,
    /** Mastering label: "remaster 2011", or null when the tags say nothing about the master. */
    val masteringLabel: String?,
    val masteringYear: Int?,
    /** The GENRE tag (first value), for the DJ. */
    val genre: String? = null,
) {
    companion object {
        private val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val isrcRx = Regex("^[A-Z]{2}[A-Z0-9]{3}\\d{7}$")
        private val year = Regex("(19|20)\\d{2}")
        private val remasterYear = Regex("(?i)(?:(\\d{4})\\s+)?(?:digital(?:ly)?\\s+)?remaster(?:ed)?(?:\\s+(\\d{4}))?")

        fun from(c: VorbisComments?, fallbackName: String): TrackTags {
            fun t(vararg k: String) = k.firstNotNullOfOrNull { c?.first(it)?.trim()?.takeIf { v -> v.isNotEmpty() } }
            fun id(vararg k: String) = t(*k)?.lowercase()?.takeIf { uuid.matches(it) }
            val title = t("TITLE") ?: fallbackName
            val artist = t("ARTIST") ?: t("ALBUMARTIST") ?: "Unknown artist"
            val version = t("VERSION", "SUBTITLE")
            val text = listOfNotNull(title, version).joinToString(" ").lowercase()
            val kind = when {
                Regex("\\blive\\b").containsMatchIn(text) -> RecordingKind.LIVE
                "acoustic" in text || "unplugged" in text -> RecordingKind.ACOUSTIC
                Regex("\\b(remix|re-mix|rmx|mix\\))").containsMatchIn(text) -> RecordingKind.REMIX
                Regex("\\bdemo\\b").containsMatchIn(text) -> RecordingKind.DEMO
                Regex("\\b(alternate|alt\\.|take \\d|outtake)\\b").containsMatchIn(text) -> RecordingKind.ALTERNATE
                else -> RecordingKind.STUDIO
            }
            val rm = remasterYear.find(text)
            val rmYear = rm?.let { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toIntOrNull() }
            return TrackTags(
                title = title,
                artist = artist,
                albumArtist = t("ALBUMARTIST", "ALBUM ARTIST") ?: artist,
                album = t("ALBUM"),
                trackNumber = t("TRACKNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull(),
                discNumber = t("DISCNUMBER")?.substringBefore('/')?.trim()?.toIntOrNull() ?: 1,
                year = t("ORIGINALDATE", "DATE", "YEAR")?.let { year.find(it)?.value?.toInt() },
                recordingMbid = id("MUSICBRAINZ_TRACKID"),
                artistMbid = id("MUSICBRAINZ_ARTISTID"),
                releaseMbid = id("MUSICBRAINZ_ALBUMID"),
                releaseTrackMbid = id("MUSICBRAINZ_RELEASETRACKID"),
                isrc = t("ISRC")?.uppercase()?.replace("-", "")?.takeIf { isrcRx.matches(it) },
                kind = kind,
                masteringLabel = rm?.let { if (rmYear != null) "remaster $rmYear" else "remaster" },
                masteringYear = rmYear,
                genre = t("GENRE")?.split(';', '/')?.first()?.trim()?.take(100)?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

enum class EvidenceType { MBID, ISRC, TAG_MATCH, MANUAL }

data class Evidence(val type: EvidenceType, val value: String, val source: String)

/** Result of matching a file to a recording. */
data class IdentityMatch(
    val recordingId: Long?,
    val confidence: Double,
    val evidence: List<Evidence>,
    val manuallyConfirmed: Boolean = false,
)

/** Candidate recordings as the matcher sees them. */
data class RecordingCandidate(val id: Long, val durationMs: Long?, val kind: RecordingKind, val mbid: String?, val isrc: String?)

/**
 * Confidence-based matching. Strong identifiers win; name matches need agreeing duration and kind.
 * Live/acoustic/remix/alternate versions never merge into the studio recording.
 */
object IdentityMatcher {
    const val MBID_CONFIDENCE = 1.0
    const val ISRC_CONFIDENCE = 0.95
    const val NAME_DURATION_CONFIDENCE = 0.8
    const val NAME_ONLY_CONFIDENCE = 0.6
    /** Studio tracks tolerate about ±3 s (pregaps, fades); other kinds must be closer. */
    fun durationTolerance(kind: RecordingKind) = if (kind == RecordingKind.STUDIO) 3_000L else 1_500L

    fun match(
        tags: TrackTags,
        durationMs: Long,
        byMbid: (String) -> RecordingCandidate?,
        byIsrc: (String) -> List<RecordingCandidate>,
        byName: () -> List<RecordingCandidate>,
        source: String = "file tags",
    ): IdentityMatch {
        val ev = mutableListOf<Evidence>()
        tags.recordingMbid?.let { mbid ->
            ev += Evidence(EvidenceType.MBID, mbid, source)
            return IdentityMatch(byMbid(mbid)?.id, MBID_CONFIDENCE, ev)
        }
        tags.isrc?.let { isrc ->
            ev += Evidence(EvidenceType.ISRC, isrc, source)
            // One ISRC can be reused across a remaster; require the same kind and a sane duration.
            val c = byIsrc(isrc).firstOrNull { it.kind == tags.kind && durationOk(it, durationMs, tags.kind) }
            if (c != null) return IdentityMatch(c.id, ISRC_CONFIDENCE, ev)
        }
        val nameValue = "${Keys.artist(tags.artist)} / ${Keys.title(tags.title)}"
        val sameKind = byName().filter { it.kind == tags.kind && (tags.recordingMbid == null || it.mbid == null) }
        val withDuration = sameKind.filter { it.durationMs != null && durationOk(it, durationMs, tags.kind) }
        ev += Evidence(EvidenceType.TAG_MATCH, nameValue, source)
        return when {
            withDuration.isNotEmpty() -> IdentityMatch(withDuration.minBy { kotlin.math.abs(it.durationMs!! - durationMs) }.id, NAME_DURATION_CONFIDENCE, ev)
            // Only a name match, and the candidate has no duration to compare: weak.
            sameKind.any { it.durationMs == null } -> IdentityMatch(sameKind.first { it.durationMs == null }.id, NAME_ONLY_CONFIDENCE, ev)
            // Nothing suitable: new recording, identified by its tags only.
            else -> IdentityMatch(null, if (tags.isrc != null) ISRC_CONFIDENCE else NAME_ONLY_CONFIDENCE, ev)
        }
    }

    private fun durationOk(c: RecordingCandidate, ms: Long, kind: RecordingKind) =
        c.durationMs == null || kotlin.math.abs(c.durationMs - ms) <= durationTolerance(kind)
}
