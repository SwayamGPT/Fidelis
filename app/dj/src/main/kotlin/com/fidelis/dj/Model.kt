package com.fidelis.dj

/** How a listen ended (spec §9). Only user actions count as feedback; INTERRUPTED and ERROR never do. */
enum class Ended { COMPLETED_NATURAL, SKIPPED, SOUGHT_AWAY, STOPPED_BY_USER, INTERRUPTED, ERROR }

/** Who chose the track (spec §9). */
enum class ChosenBy { USER, QUEUE, SHUFFLE, DJ, AUTOPLAY }

/** One listen, as the DJ reads it. */
data class Listen(
    val recordingId: Long, val artistId: Long?, val playedAt: Long, val msPlayed: Long, val durationMs: Long?,
    val ended: Ended?, val chosenBy: ChosenBy?, val seeks: Int, val replay: Boolean, val localHour: Int?,
) {
    /** Share of the track that played (null when the length is unknown). */
    val fraction: Double? get() = durationMs?.takeIf { it > 0 }?.let { msPlayed.toDouble() / it }
}

/** A track's measured features (null = unknown: never scored, never claimed in a reason). */
data class Features(
    val bpm: Double?, val key: Int?, val minor: Boolean?, val energy: Double?,
    val energyFirst: Double?, val energyLast: Double?, val brightnessHz: Double?,
) {
    val camelot: Pair<Int, Char>? get() = if (key != null && minor != null) camelotOf(key, minor) else null

    companion object {
        /** Camelot number (1–12) and letter (A minor, B major). */
        fun camelotOf(key: Int, minor: Boolean): Pair<Int, Char> {
            val steps = if (minor) Math.floorMod((key - 9) * 7, 12) else Math.floorMod(key * 7, 12)
            return ((steps + 7) % 12 + 1) to (if (minor) 'A' else 'B')
        }
    }
}

/** A playable recording in the library. */
data class DjTrack(
    val recordingId: Long, val fileId: Long, val title: String, val artistId: Long, val artist: String,
    val genre: String?, val live: Boolean, val releaseId: Long?, val album: String?, val year: Int?, val addedAt: Long?,
    val durationMs: Long?, val features: Features?,
)

/** The three controls (spec §12): −1..1 each; they only change weights. */
data class Controls(val exploratory: Double = 0.0, val energetic: Double = 0.0, val varied: Double = 0.0) {
    init { require(exploratory in -1.0..1.0 && energetic in -1.0..1.0 && varied in -1.0..1.0) }
}

enum class SessionKind { DISCOVERY, MIX, ARTIST, ALBUM, LIVE }

/** Why a track was picked (shown in the segment card). Never claimed from unknown features. */
data class Reason(val code: String, val text: String)

data class Pick(val track: DjTrack, val score: Double, val reasons: List<Reason>, val segment: Int, val position: Int)
