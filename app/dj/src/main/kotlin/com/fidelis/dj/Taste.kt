package com.fidelis.dj

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Taste (C11), bounded and derived from history alone (rebuildable):
 * - `affinity_track = Σ feedback_weight × decay(age)`, a recent layer (30-day half-life) and a long-term one
 *   (365 days), mixed 0.6/0.4, or 0.3/0.7 with fewer than 50 plays in the last 30 days;
 * - a USER choice adds +0.5 decaying like the recent layer; a favourite adds a non-decaying +2.0 to the track
 *   and +0.5 to its artist and album;
 * - artist, album and genre affinities are the sum of their tracks' affinities ÷ √(tracks they have);
 * - every affinity goes through `sigmoid(x / 3)`; the taste vector is L2-normalised.
 */
class Taste(
    val trackAffinity: Map<Long, Double>,
    val artistAffinity: Map<Long, Double>,
    val albumAffinity: Map<Long, Double>,
    val genreAffinity: Map<String, Double>,
    /** Feature centroid of liked tracks (energy, tempo, brightness, each 0–1), null when nothing liked is analysed. */
    val centroid: DoubleArray?,
    val lastPlayed: Map<Long, Long>,
    val plays7d: Map<Long, Int>,
    val bandPlays: Map<Long, IntArray>,
    val artistBandPlays: Map<Long, IntArray>,
    val globalBands: DoubleArray?,
    val favourites: Set<Long>,
    val listens: Int,
) {
    val empty get() = listens == 0 && favourites.isEmpty()

    fun track(id: Long) = sigmoid((trackAffinity[id] ?: 0.0) / 3)
    fun artist(id: Long) = sigmoid((artistAffinity[id] ?: 0.0) / 3)

    companion object {
        const val DAY = 86_400_000L
        fun sigmoid(x: Double) = 1.0 / (1.0 + exp(-x))
        private fun decay(ageMs: Long, halfLifeDays: Double) = 0.5.pow(ageMs.coerceAtLeast(0) / (halfLifeDays * DAY))
        fun band(hour: Int) = (hour.coerceIn(0, 23)) / 4

        /** Normalised features for the centroid and the cosine: energy/100, tempo (60–200 BPM), brightness (0–4 kHz). */
        fun featureVector(f: Features?): DoubleArray? {
            if (f == null) return null
            val e = f.energy ?: return null
            val b = f.bpm?.let { ((it - 60) / 140).coerceIn(0.0, 1.0) } ?: 0.5
            val br = f.brightnessHz?.let { (it / 4000).coerceIn(0.0, 1.0) } ?: 0.5
            return doubleArrayOf(e / 100, b, br)
        }

        fun build(tracks: Map<Long, DjTrack>, history: List<Listen>, favourites: Set<Long>, now: Long,
                  rollupLong: Map<Long, Pair<Double, Long?>> = emptyMap()): Taste {
            val recent = HashMap<Long, Double>(); val long = HashMap<Long, Double>()
            val last = HashMap<Long, Long>(); val p7 = HashMap<Long, Int>()
            val bands = HashMap<Long, IntArray>(); val artistBands = HashMap<Long, IntArray>(); val global = IntArray(6)
            var plays30 = 0
            for (l in history) {
                val age = now - l.playedAt
                Feedback.weight(l)?.let { w ->
                    recent.merge(l.recordingId, w * decay(age, 30.0), Double::plus)
                    long.merge(l.recordingId, w * decay(age, 365.0), Double::plus)
                }
                if (l.chosenBy == ChosenBy.USER) recent.merge(l.recordingId, Feedback.USER_CHOICE * decay(age, 30.0), Double::plus)
                val played = l.ended == Ended.COMPLETED_NATURAL || l.ended == Ended.SOUGHT_AWAY || l.msPlayed >= 30_000
                if (played) {
                    last.merge(l.recordingId, l.playedAt, ::maxOf)
                    if (age <= 7 * DAY) p7.merge(l.recordingId, 1, Int::plus)
                    if (age <= 30 * DAY) plays30++
                    l.localHour?.let { h ->
                        val b = band(h); global[b]++
                        bands.getOrPut(l.recordingId) { IntArray(6) }[b]++
                        l.artistId?.let { artistBands.getOrPut(it) { IntArray(6) }[b]++ }
                    }
                }
            }
            for ((id, v) in rollupLong) { long.merge(id, v.first, Double::plus); v.second?.let { last.merge(id, it, ::maxOf) } }
            val (wr, wl) = if (plays30 < 50) 0.3 to 0.7 else 0.6 to 0.4
            val aff = HashMap<Long, Double>()
            for (id in recent.keys + long.keys) aff[id] = wr * (recent[id] ?: 0.0) + wl * (long[id] ?: 0.0)
            for (id in favourites) aff.merge(id, Feedback.FAVOURITE_TRACK, Double::plus)

            // Artist / album / genre: sum ÷ √(tracks they have in the library), favourites' +0.5 on top.
            val byArtist = tracks.values.groupBy { it.artistId }; val byAlbum = tracks.values.filter { it.releaseId != null }.groupBy { it.releaseId!! }
            val byGenre = tracks.values.filter { it.genre != null }.groupBy { it.genre!!.lowercase() }
            fun <K> group(g: Map<K, List<DjTrack>>) = g.mapValues { (_, ts) -> ts.sumOf { aff[it.recordingId] ?: 0.0 } / sqrt(ts.size.toDouble()) }.filterValues { it != 0.0 }
            val artist = HashMap(group(byArtist)); val album = HashMap(group(byAlbum))
            for (id in favourites) tracks[id]?.let { t ->
                artist.merge(t.artistId, Feedback.FAVOURITE_ARTIST_ALBUM, Double::plus)
                t.releaseId?.let { album.merge(it, Feedback.FAVOURITE_ARTIST_ALBUM, Double::plus) }
            }
            // The centroid of liked, analysed tracks, weighted by their positive affinity.
            var cw = 0.0; val c = DoubleArray(3)
            for ((id, a) in aff) if (a > 0) featureVector(tracks[id]?.features)?.let { v -> for (i in 0..2) c[i] += a * v[i]; cw += a }
            val gsum = global.sum()
            return Taste(aff, artist, album, group(byGenre), if (cw > 0) DoubleArray(3) { c[it] / cw } else null, last, p7, bands, artistBands,
                if (gsum > 0) DoubleArray(6) { global[it].toDouble() / gsum } else null, favourites, history.size)
        }
    }
}
