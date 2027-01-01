package com.fidelis.dj

import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Which songs the user likes back to back, learned from their own history: for consecutive listens less than
 * [GAP_MS] apart, the follower's reception ([Feedback.weight]: a completion +1, an early skip −1) is added to the
 * pair, decayed with a 180-day half-life. The strength of a pair is normalised by how often each song is played
 * (so a song played all the time does not follow everything) and capped to −1..1.
 */
class CoListen private constructor(private val pairs: Map<Long, Map<Long, Double>>) {
    /** −1..1: how well [next] has been received right after [prev]; 0 when they never followed each other. */
    fun strength(prev: Long, next: Long): Double = pairs[prev]?.get(next) ?: 0.0
    fun has(prev: Long): Boolean = pairs[prev]?.isNotEmpty() == true
    val size get() = pairs.values.sumOf { it.size }

    companion object {
        const val GAP_MS = 30 * 60_000L
        val EMPTY = CoListen(emptyMap())

        fun build(history: List<Listen>, now: Long): CoListen {
            val raw = HashMap<Long, HashMap<Long, Double>>(); val plays = HashMap<Long, Int>()
            val sorted = history.sortedBy { it.playedAt }
            for (l in sorted) plays.merge(l.recordingId, 1, Int::plus)
            for (i in 1 until sorted.size) {
                val a = sorted[i - 1]; val b = sorted[i]
                if (a.recordingId == b.recordingId) continue
                if (b.playedAt - (a.playedAt + a.msPlayed) > GAP_MS) continue
                // The first song must itself have been listened to: after an early skip, the next song says nothing about it.
                val wa = Feedback.weight(a) ?: continue
                if (wa < 0) continue
                val wb = Feedback.weight(b) ?: continue
                val d = 0.5.pow((now - b.playedAt).coerceAtLeast(0) / (180.0 * Taste.DAY))
                raw.getOrPut(a.recordingId) { HashMap() }.merge(b.recordingId, wb * d, Double::plus)
                // Weaker the other way round: a song that follows well usually also leads well.
                if (wb > 0) raw.getOrPut(b.recordingId) { HashMap() }.merge(a.recordingId, 0.4 * wb * d, Double::plus)
            }
            val out = raw.mapValues { (a, m) ->
                m.mapValues { (b, w) -> (w / sqrt(max(1, plays[a] ?: 1).toDouble() * max(1, plays[b] ?: 1)) * 1.5).coerceIn(-1.0, 1.0) }
            }
            return CoListen(out)
        }
    }
}

/**
 * Autoplay: when the queue runs out, a radio seeded by what was just playing, from the user's own library.
 *
 * Each pick is scored over the parts whose inputs are known (unknown parts are left out, never scored 0):
 * - similar: cosine between the candidate (artist, album, genre, audio features) and the seed vector, built from
 *   the last queue tracks (the last one weighing most) and drifting toward each autoplay pick the user finishes;
 * - together: how well the candidate has followed the seeds in the user's history ([CoListen]);
 * - taste, novelty, time of day and the transition (tempo, key, energy) from the DJ's [Recommender];
 * - variety against the last few songs.
 * Minus fatigue and spacing penalties (same artist back to back, the artist or album again too soon, an artist
 * the user skipped in this run). Every fifth pick is a discovery slot (a song never or rarely played). No song
 * repeats in a run; nothing played in the last two hours is picked while other songs remain. Ties are broken by
 * SHA-256(run ‖ track), so a run is deterministic.
 */
class Autoplay(
    tracks: List<DjTrack>,
    val taste: Taste,
    private val together: CoListen,
    seeds: List<DjTrack>,
    /** Everything in the queue now (never picked again). */
    queued: Collection<Long>,
    val now: Long,
    val hour: Int,
    val runId: String,
) {
    companion object {
        const val BATCH = 5
        const val SHORTLIST = 300
        const val RECENT_MS = 2 * 3_600_000L
        const val EXPLORE_EVERY = 5
        private val SEED_WEIGHTS = doubleArrayOf(1.0, 0.7, 0.5, 0.35, 0.25)
        private val WEIGHTS = mapOf("similar" to 30.0, "together" to 25.0, "taste" to 25.0, "transition" to 20.0,
            "novelty" to 10.0, "time" to 10.0, "variety" to 5.0)
    }

    private val all = tracks.associateBy { it.recordingId }
    /** The DJ's scorer, used for its taste, novelty, time and transition parts. */
    private val base = Recommender(tracks, taste, now, hour, runId)
    private val vectors = HashMap<Long, Map<String, Double>>()
    private fun vec(t: DjTrack) = vectors.getOrPut(t.recordingId) { base.trackVector(t) }
    private val tieKeys = HashMap<Long, String>()

    /** Recent songs, oldest first: the seeds, then every pick. */
    private val recent = ArrayList<DjTrack>()
    private val excluded = HashSet<Long>(queued)
    private val skippedArtists = HashSet<Long>()
    private var earlySkipsInARow = 0
    private var seed: Map<String, Double>
    val picks = ArrayList<Pick>()
    /** The seed songs, newest first (for the reasons). */
    private val seedTracks: List<DjTrack>

    init {
        val s = seeds.takeLast(SEED_WEIGHTS.size)
        seedTracks = s.reversed()
        recent += s
        excluded += s.map { it.recordingId }
        val v = HashMap<String, Double>()
        seedTracks.forEachIndexed { i, t -> for ((k, x) in vec(t)) v.merge(k, SEED_WEIGHTS[i] * x, Double::plus) }
        seed = if (v.isEmpty()) base.tasteVector else v
    }

    private fun blend(a: Map<String, Double>, wa: Double, b: Map<String, Double>, wb: Double): Map<String, Double> {
        val out = HashMap<String, Double>()
        for ((k, x) in a) out[k] = wa * x
        for ((k, x) in b) out.merge(k, wb * x, Double::plus)
        return out.filterValues { it > 1e-6 }
    }

    // ---- learning from the listener ----------------------------------------------------------------

    /** An autoplay song played to its end: the station drifts toward it. */
    fun completed(recordingId: Long) {
        val t = all[recordingId] ?: return
        earlySkipsInARow = 0
        seed = blend(seed, 0.75, normalised(vec(t)), 0.25 * norm(seed))
        // What was just heard is what the next song follows.
        if (recent.none { it.recordingId == recordingId }) recent += t
    }

    /**
     * An autoplay song skipped in its first 30 s: the station moves away from it and its artist is spaced out; a
     * second early skip in a row turns the station toward the user's overall taste.
     */
    fun skippedEarly(recordingId: Long) {
        val t = all[recordingId] ?: return
        skippedArtists += t.artistId
        earlySkipsInARow++
        // A rejected song is not what the next one should follow (it stays out of the run).
        recent.removeAll { it.recordingId == recordingId }
        val away = HashMap(seed); for ((k, x) in vec(t)) away.merge(k, -0.6 * x * norm(seed) / max(1e-9, norm(vec(t))), Double::plus)
        seed = away.filterValues { it > 1e-6 }
        if (earlySkipsInARow >= 2 && base.tasteVector.isNotEmpty()) seed = blend(seed, 0.4, normalised(base.tasteVector), 0.6 * max(norm(seed), 1.0))
    }

    /** Picks not yet played are forgotten (they are about to be re-picked after a skip). */
    fun forget(recordingIds: Collection<Long>) {
        val ids = recordingIds.toSet()
        picks.removeAll { it.track.recordingId in ids }
        recent.removeAll { it.recordingId in ids }
        excluded -= ids
    }

    private fun norm(v: Map<String, Double>) = sqrt(v.values.sumOf { it * it })
    private fun normalised(v: Map<String, Double>): Map<String, Double> { val n = norm(v); return if (n > 0) v.mapValues { it.value / n } else v }

    // ---- scoring ------------------------------------------------------------------------------------

    fun sSimilar(t: DjTrack): Double? = if (seed.isEmpty()) null else base.cosine(vec(t), seed)

    /** −1..1: the co-listen strength with the recent songs (newest weighs most); null without any such history. */
    private fun togetherRaw(t: DjTrack): Double? {
        val last = recent.takeLast(3).reversed()
        if (last.none { together.has(it.recordingId) }) return null
        var s = 0.0; var w = 0.0
        last.forEachIndexed { i, p -> if (together.has(p.recordingId)) { val wi = 1.0 / (i + 1); s += wi * together.strength(p.recordingId, t.recordingId); w += wi } }
        return s / w
    }

    /** 0..1 from [togetherRaw] (a pair never played together sits at 0.3, below any that worked). */
    fun sTogether(t: DjTrack): Double? = togetherRaw(t)?.let { (0.3 + 0.7 * it).coerceIn(0.0, 1.0) }

    private fun sVariety(t: DjTrack): Double? {
        val last = recent.takeLast(3)
        if (last.isEmpty()) return null
        return 1 - last.map { base.cosine(vec(t), vec(it)) }.average()
    }

    fun penalty(t: DjTrack): Double {
        // Gentler than the DJ's fatigue: in a small library favourites come round often, and that is fine.
        var p = min(0.25, 0.04 * ((taste.plays7d[t.recordingId] ?: 0) - 2).coerceAtLeast(0))
        val prev = recent.lastOrNull()
        if (prev != null && prev.artistId == t.artistId) p += 0.35
        else if (recent.takeLast(4).any { it.artistId == t.artistId }) p += 0.15
        if (t.releaseId != null && recent.takeLast(8).count { it.releaseId == t.releaseId } >= 1) p += 0.15
        if (t.artistId in skippedArtists) p += 0.4
        return p
    }

    class Scored(val track: DjTrack, val score: Double, val parts: Map<String, Double?>)

    fun score(t: DjTrack): Scored {
        val tr = base.sTransition(recent.lastOrNull(), t)
        val raw = togetherRaw(t)
        val parts = mapOf("similar" to sSimilar(t), "together" to raw?.let { (0.3 + 0.7 * it).coerceIn(0.0, 1.0) }, "taste" to base.sTaste(t),
            "transition" to tr.score, "novelty" to base.sNovelty(t), "time" to base.sTime(t), "variety" to sVariety(t))
        // What the user has shown works beats how well two songs mix on paper; after an early skip a smooth
        // continuation matters less than a change of direction.
        val proven = max(0.0, raw ?: 0.0)
        val w = WEIGHTS + ("transition" to WEIGHTS.getValue("transition") * (1 - proven) * (if (earlySkipsInARow > 0) 0.4 else 1.0))
        var num = 0.0; var den = 0.0
        for ((k, v) in parts) { if (v == null) continue; val wk = w[k] ?: 0.0; num += wk * v; den += wk }
        return Scored(t, ((if (den > 0) num / den else 0.0) + 0.2 * proven - penalty(t)).coerceIn(0.0, 1.0), parts)
    }

    private fun tieKey(id: Long): String = tieKeys.getOrPut(id) {
        MessageDigest.getInstance("SHA-256").digest("$runId\u0000$id".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Songs that may be picked now: not in the queue or this run, and (while others remain) not played in the last two hours. */
    private fun pool(): List<DjTrack> {
        val open = all.values.filter { it.recordingId !in excluded }
        val fresh = open.filter { t -> taste.lastPlayed[t.recordingId]?.let { now - it >= RECENT_MS } ?: true }
        return fresh.ifEmpty { open }
    }

    /** Stage 1: a cheap shortlist (similarity, taste, co-listen) so stage 2 stays fast on large libraries. */
    private fun shortlist(pool: List<DjTrack>, discovery: Boolean): List<DjTrack> {
        val candidates = if (discovery) pool.filter { (taste.plays7d[it.recordingId] ?: 0) == 0 && taste.track(it.recordingId) <= 0.55 }.ifEmpty { pool } else pool
        if (candidates.size <= SHORTLIST) return candidates
        return candidates.sortedWith(compareByDescending<DjTrack> { t ->
            (sSimilar(t) ?: 0.0) + 0.8 * (sTogether(t) ?: 0.3) + 0.6 * (base.sTaste(t) ?: 0.0)
        }.thenBy { tieKey(it.recordingId) }).take(SHORTLIST)
    }

    /** The next [n] songs. */
    fun next(n: Int = BATCH): List<Pick> {
        val out = ArrayList<Pick>()
        repeat(n) {
            val pool = pool()
            if (pool.isEmpty()) return out
            val discovery = (picks.size + 1) % EXPLORE_EVERY == 0
            val ranked = shortlist(pool, discovery).map { t ->
                val s = score(t)
                // A discovery slot still has to fit: similarity and taste decide among the songs new to the user.
                s to if (discovery) 0.5 * s.score + 0.5 * ((sSimilar(t) ?: 0.0) * 0.6 + (base.sTaste(t) ?: 0.5) * 0.4) else s.score
            }.sortedWith(compareByDescending<Pair<Scored, Double>> { it.second }.thenBy { tieKey(it.first.track.recordingId) })
            val best = ranked.firstOrNull()?.first ?: return out
            val pick = Pick(best.track, best.score, reasons(best, discovery), 0, picks.size)
            picks += pick; out += pick; recent += best.track; excluded += best.track.recordingId
        }
        return out
    }

    private fun reasons(s: Scored, discovery: Boolean): List<Reason> {
        val t = s.track; val r = ArrayList<Reason>()
        val after = recent.lastOrNull()
        if ((s.parts["together"] ?: 0.0) >= 0.65 && after != null) r += Reason("together", "You often play this after ${after.artist}")
        if (discovery) r += Reason("discover", if (taste.lastPlayed[t.recordingId] == null) "Something new from your library" else "One you rarely play")
        if (r.isEmpty() && (s.parts["similar"] ?: 0.0) >= 0.35) {
            val like = seedTracks.maxByOrNull { base.cosine(vec(t), vec(it)) }
            if (like != null) r += Reason("similar", "Because you played ${like.title}")
        }
        if (t.recordingId in taste.favourites) r += Reason("favourite", "One of your favourites")
        else if (taste.artist(t.artistId) > 0.6 && r.none { it.code == "together" }) r += Reason("taste_artist", "You like ${t.artist}")
        if (r.isEmpty()) r += Reason("mix", "Fits what you were playing")
        return r
    }
}
