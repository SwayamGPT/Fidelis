package com.fidelis.dj

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The deterministic DJ (spec §12, C11). Two stages: candidates (taste, novelty, time of day: a shortlist that
 * needs no analysis), then transitions over the shortlist (tempo, Camelot, window energy), with diversity and
 * fatigue. `Score(t) = Σ wᵢsᵢ / Σ wᵢ − P(t)` over the components whose inputs are known; unknown components
 * are left out of both sums, never scored 0. Ties: SHA-256(session ‖ track).
 */
class Recommender(
    tracks: List<DjTrack>,
    val taste: Taste,
    val now: Long,
    val hour: Int,
    val sessionId: String,
    val kind: SessionKind = SessionKind.MIX,
    /** ARTIST: the artist id; ALBUM: the release id. */
    val seed: Long? = null,
    val controls: Controls = Controls(),
    val segmentSize: Int = 5,
) {
    companion object {
        const val WEIGHTS_VERSION = 1
        const val SHORTLIST = 200
        const val SMALL_POOL = 30
        private val LN_108 = ln(1.08) / ln(2.0)
    }

    private val all = tracks.associateBy { it.recordingId }
    private val newest: Long? = tracks.mapNotNull { it.addedAt }.maxOrNull()
    private val tieKeys = HashMap<Long, String>()
    private val picked = HashSet<Long>()
    private val removed = HashSet<Long>()
    val picks = ArrayList<Pick>()
    private val segmentThemes = ArrayList<String?>()

    /** The pool this session may use. */
    private fun pool(): List<DjTrack> = all.values.filter { t ->
        t.recordingId !in removed && t.recordingId !in picked && when (kind) {
            SessionKind.ARTIST -> t.artistId == seed
            SessionKind.ALBUM -> t.releaseId == seed
            SessionKind.LIVE -> t.live
            else -> true
        }
    }

    // ---- components (each in [0, 1], or null = unknown) ------------------------------------------------

    internal fun trackVector(t: DjTrack): Map<String, Double> = buildMap {
        put("a:${t.artistId}", 1.0); t.releaseId?.let { put("r:$it", 1.0) }; t.genre?.let { put("g:${it.lowercase()}", 1.0) }
        Taste.featureVector(t.features)?.forEachIndexed { i, v -> put("f$i", v) }
    }

    internal val tasteVector: Map<String, Double> by lazy {
        val v = HashMap<String, Double>()
        fun pos(x: Double) = max(0.0, Taste.sigmoid(x / 3) - 0.5) * 2
        taste.artistAffinity.forEach { (k, x) -> pos(x).takeIf { it > 0 }?.let { v["a:$k"] = it } }
        taste.albumAffinity.forEach { (k, x) -> pos(x).takeIf { it > 0 }?.let { v["r:$k"] = it } }
        taste.genreAffinity.forEach { (k, x) -> pos(x).takeIf { it > 0 }?.let { v["g:$k"] = it } }
        taste.centroid?.forEachIndexed { i, x -> v["f$i"] = x }
        v
    }

    internal fun cosine(a: Map<String, Double>, b: Map<String, Double>): Double {
        var dot = 0.0; for ((k, x) in a) dot += x * (b[k] ?: 0.0)
        val na = sqrt(a.values.sumOf { it * it }); val nb = sqrt(b.values.sumOf { it * it })
        return if (na > 0 && nb > 0) dot / (na * nb) else 0.0
    }

    /** taste = 0.6·cosine + 0.4·sigmoid(affinity_track / 3); unknown without any history or favourites. */
    fun sTaste(t: DjTrack): Double? = if (taste.empty) null else 0.6 * cosine(trackVector(t), tasteVector) + 0.4 * taste.track(t.recordingId)

    /** novelty = 1 − e^(−days/60); never played: 0.7. */
    fun sNovelty(t: DjTrack): Double = taste.lastPlayed[t.recordingId]?.let { 1 - exp(-((now - it).toDouble() / Taste.DAY) / 60) } ?: 0.7

    /** Time of day (C11): smoothed band share against the user's overall share; unknown without enough plays. */
    fun sTime(t: DjTrack): Double? {
        val g = taste.globalBands ?: return null
        val b = Taste.band(hour)
        fun s(counts: IntArray?, min: Int): Double? {
            val n = counts?.sum() ?: return null
            if (n < min) return null
            val p = (counts[b] + 5 * g[b]) / (n + 5)
            return (0.5 + (p - g[b])).coerceIn(0.0, 1.0)
        }
        return s(taste.bandPlays[t.recordingId], 5) ?: s(taste.artistBandPlays[t.artistId], 10)
    }

    data class Transition(val score: Double?, val bpm: Double?, val camelot: Double?, val energy: Double?)

    /** Transition (C11): the mean of the known parts; unknown when none is known. */
    fun sTransition(from: DjTrack?, to: DjTrack): Transition {
        val a = from?.features; val b = to.features
        if (a == null || b == null) return Transition(null, null, null, null)
        val bpm = if (a.bpm != null && b.bpm != null) {
            val d = (-1..1).minOf { k -> abs(ln(a.bpm / (Math.pow(2.0, k.toDouble()) * b.bpm)) / ln(2.0)) }
            max(0.0, 1 - d / LN_108)
        } else null
        val cam = if (a.camelot != null && b.camelot != null) camelotScore(a.camelot!!, b.camelot!!) else null
        val en = if (a.energyLast != null && b.energyFirst != null) max(0.0, 1 - abs(a.energyLast - b.energyFirst) / 50) else null
        val parts = listOfNotNull(bpm, cam, en)
        return Transition(if (parts.isEmpty()) null else parts.average(), bpm, cam, en)
    }

    fun camelotScore(a: Pair<Int, Char>, b: Pair<Int, Char>): Double {
        val d = min(Math.floorMod(a.first - b.first, 12), Math.floorMod(b.first - a.first, 12))
        val same = a.second == b.second
        return when {
            d == 0 && same -> 1.0
            d == 1 && same -> 0.9
            d == 0 -> 0.9               // relative major/minor
            (d == 2 && same) || (d == 1 && !same) -> 0.6
            else -> 0.2
        }
    }

    /** variety = 1 − similarity to the last 3 picks. */
    fun sVariety(t: DjTrack): Double? {
        val last = picks.takeLast(3)
        if (last.isEmpty()) return null
        val v = trackVector(t)
        return 1 - last.map { cosine(v, trackVector(it.track)) }.average()
    }

    /** Fatigue, same artist, album repeat (C11), with the session exceptions. */
    fun penalty(t: DjTrack): Double {
        var p = min(0.5, 0.1 * (taste.plays7d[t.recordingId] ?: 0))
        val prev = picks.lastOrNull()?.track
        if (prev != null && prev.artistId == t.artistId && kind !in setOf(SessionKind.ARTIST, SessionKind.ALBUM, SessionKind.LIVE)) p += 0.3
        if (kind != SessionKind.ALBUM && t.releaseId != null && picks.takeLast(10).any { it.track.releaseId == t.releaseId }) p += 0.2
        return p
    }

    // ---- weights ----------------------------------------------------------------------------------

    private fun weights(poolSize: Int): Map<String, Double> {
        val c = controls
        val transition = 30.0 * (1 - 0.5 * c.varied) * (if (poolSize < SMALL_POOL) 0.5 else 1.0)
        return mapOf("taste" to 30.0 * (1 - 0.5 * c.exploratory), "novelty" to 15.0 * (1 + c.exploratory), "time" to 15.0,
            "transition" to transition, "variety" to 10.0 * (1 + c.varied), "energy" to 20.0 * abs(c.energetic))
    }

    /** The energy-level preference of Relaxed↔Energetic (unknown energy: left out). */
    private fun sEnergy(t: DjTrack): Double? = t.features?.energy?.let { if (controls.energetic >= 0) it / 100 else 1 - it / 100 }

    class Scored(val track: DjTrack, val score: Double, val parts: Map<String, Double?>, val transition: Transition, val penalty: Double)

    fun score(t: DjTrack, poolSize: Int, cold: Boolean = false): Scored {
        val prev = picks.lastOrNull()?.track
        val tr = sTransition(prev, t)
        val parts = mapOf("taste" to sTaste(t), "novelty" to sNovelty(t), "time" to sTime(t), "transition" to tr.score,
            "variety" to sVariety(t), "energy" to (if (controls.energetic != 0.0) sEnergy(t) else null),
            "spread" to (if (cold) spread(t) else null))
        val w = weights(poolSize) + ("spread" to 25.0)
        var num = 0.0; var den = 0.0
        for ((k, v) in parts) { if (v == null) continue; val wk = w[k] ?: 0.0; if (wk == 0.0) continue; num += wk * v; den += wk }
        val p = penalty(t)
        return Scored(t, ((if (den > 0) num / den else 0.0) - p).coerceIn(0.0, 1.0), parts, tr, p)
    }

    /** Cold start: spread across the library (artists, albums, genres, years not picked yet; recently added). */
    private fun spread(t: DjTrack): Double {
        val seenArtists = picks.map { it.track.artistId }.toSet(); val seenGenres = picks.mapNotNull { it.track.genre?.lowercase() }.toSet()
        val seenDecades = picks.mapNotNull { it.track.year?.div(10) }.toSet()
        var s = 0.0
        if (t.artistId !in seenArtists) s += 0.4
        if (t.genre == null || t.genre.lowercase() !in seenGenres) s += 0.25
        if (t.year == null || t.year / 10 !in seenDecades) s += 0.15
        if (t.addedAt != null && newest != null && newest - t.addedAt < 30 * Taste.DAY) s += 0.2
        return s
    }

    private fun tieKey(id: Long): String = tieKeys.getOrPut(id) {
        val md = MessageDigest.getInstance("SHA-256")
        md.digest("$sessionId\u0000$id".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun theme(t: DjTrack) = t.genre?.lowercase() ?: "artist:${t.artistId}"

    /** Stage 1: a shortlist from taste, novelty and time (no analysis needed). */
    fun shortlist(): List<DjTrack> {
        val pool = pool()
        val cold = taste.empty
        return pool.map { t ->
            val parts = if (cold) listOf(sNovelty(t) to 15.0, spread(t) to 25.0)
                else listOfNotNull(sTaste(t)?.let { it to 30.0 * (1 - 0.5 * controls.exploratory) }, sNovelty(t) to 15.0 * (1 + controls.exploratory), sTime(t)?.let { it to 15.0 })
            t to parts.sumOf { it.first * it.second } / parts.sumOf { it.second } - min(0.5, 0.1 * (taste.plays7d[t.recordingId] ?: 0))
        }.sortedWith(compareByDescending<Pair<DjTrack, Double>> { it.second }.thenBy { tieKey(it.first.recordingId) }).take(SHORTLIST).map { it.first }
    }

    /** The next segment (spec §12): stage 2 over the shortlist, with caps and a theme different from the last segment. */
    fun nextSegment(): List<Pick> {
        val seg = segmentThemes.size
        val prevTheme = segmentThemes.lastOrNull()
        val out = ArrayList<Pick>()
        val cold = taste.empty
        val favouriteCap = (segmentSize + 1) / 2
        repeat(segmentSize) {
            val short = shortlist()
            if (short.isEmpty()) return@repeat
            val poolSize = pool().size
            val ranked = short.map { t ->
                val s = score(t, poolSize, cold)
                var adj = s.score
                // Consecutive segments must differ: a candidate repeating the previous segment's theme loses ground.
                if (prevTheme != null && theme(t) == prevTheme && kind !in setOf(SessionKind.ARTIST, SessionKind.ALBUM)) adj -= 0.2
                // Caps: at most half a segment of favourites; an album at most twice in 10 (not in album sessions).
                if (t.recordingId in taste.favourites && out.count { it.track.recordingId in taste.favourites } >= favouriteCap) adj -= 1.0
                if (kind != SessionKind.ALBUM && t.releaseId != null && picks.takeLast(10).count { it.track.releaseId == t.releaseId } >= 2) adj -= 1.0
                s to adj
            }.sortedWith(compareByDescending<Pair<Scored, Double>> { it.second }.thenBy { tieKey(it.first.track.recordingId) })
            val best = ranked.first().first
            val pick = Pick(best.track, best.score, reasons(best, cold), seg, picks.size)
            picks += pick; picked += pick.track.recordingId; out += pick
        }
        if (out.isNotEmpty()) segmentThemes += out.groupingBy { theme(it.track) }.eachCount().maxByOrNull { it.value }?.key
        return out
    }

    /** A track that disappeared mid-session: removed, and the segment refilled from the next best (spec §12). */
    fun replace(recordingId: Long): Pick? {
        removed += recordingId
        val i = picks.indexOfFirst { it.track.recordingId == recordingId }
        if (i < 0) return null
        val old = picks.removeAt(i); picked -= old.track.recordingId
        val saved = ArrayList(picks.subList(i, picks.size)); while (picks.size > i) picks.removeAt(picks.size - 1)
        val short = shortlist()
        val best = short.map { score(it, pool().size, taste.empty) }.sortedWith(compareByDescending<Scored> { it.score }.thenBy { tieKey(it.track.recordingId) }).firstOrNull()
        val p = best?.let { Pick(it.track, it.score, reasons(it, taste.empty), old.segment, i) }
        if (p != null) { picks += p; picked += p.track.recordingId }
        picks.addAll(saved)
        return p
    }

    // ---- reasons ----------------------------------------------------------------------------------

    private fun reasons(s: Scored, cold: Boolean): List<Reason> {
        val t = s.track; val r = ArrayList<Reason>()
        val prev = picks.lastOrNull { it.track.recordingId != t.recordingId }?.track
        if (t.recordingId in taste.favourites) r += Reason("favourite", "One of your favourites")
        else if ((s.parts["taste"] ?: 0.0) > 0.6 && taste.track(t.recordingId) > 0.6) r += Reason("taste_track", "You often play this")
        if (t.recordingId !in taste.favourites && taste.artist(t.artistId) > 0.6) r += Reason("taste_artist", "You like ${t.artist}")
        val last = taste.lastPlayed[t.recordingId]
        if (last == null && !cold && t.recordingId !in taste.favourites) r += Reason("new", "New to you")
        else if (last != null && now - last > 60 * Taste.DAY) r += Reason("not_recent", "Not played for ${(now - last) / (30 * Taste.DAY)} months")
        s.parts["time"]?.takeIf { it >= 0.6 }?.let { r += Reason("time", "Fits your ${listOf("nights", "early mornings", "mornings", "afternoons", "evenings", "late evenings")[Taste.band(hour)]}") }
        val pf = prev?.features; val tf = t.features
        if (s.transition.bpm != null && s.transition.bpm >= 0.8 && pf?.bpm != null && tf?.bpm != null)
            r += Reason("tempo", "Smooth tempo (${pf.bpm.toInt()} → ${tf.bpm.toInt()} BPM)")
        if (s.transition.camelot != null && s.transition.camelot >= 0.9 && pf?.camelot != null && tf?.camelot != null)
            r += Reason("key", "Fits the key (${pf.camelot!!.first}${pf.camelot!!.second} → ${tf.camelot!!.first}${tf.camelot!!.second})")
        if (s.transition.energy != null && pf?.energyLast != null && tf?.energyFirst != null) {
            val d = tf.energyFirst - pf.energyLast
            r += Reason("energy", when { d > 8 -> "Energy rises"; d < -8 -> "Energy eases"; else -> "Energy holds" })
        }
        if ((s.parts["variety"] ?: 0.0) >= 0.8 && prev != null && prev.genre != null && t.genre != null && prev.genre != t.genre) r += Reason("variety", "A change of style")
        if (cold) {
            t.genre?.let { r += Reason("spread_genre", "From your $it") }
            if (t.addedAt != null && newest != null && newest - t.addedAt < 30 * Taste.DAY) r += Reason("recent", "Recently added")
            if (r.isEmpty()) r += Reason("discover", "From your library")
        }
        if (r.isEmpty()) r += Reason("mix", "Fits this session")
        return r
    }
}
