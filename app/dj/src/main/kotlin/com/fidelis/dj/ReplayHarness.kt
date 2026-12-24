package com.fidelis.dj

/**
 * The local, offline calibration harness (C11): for each past moment the user chose a track themselves, it
 * rebuilds taste from the history before that moment, scores the library as the DJ would, and measures how
 * highly the track the user actually chose was ranked. Deterministic; nothing leaves the device.
 */
object ReplayHarness {
    data class Result(val cases: Int, val hitRateAt10: Double, val meanReciprocalRank: Double)

    fun evaluate(tracks: List<DjTrack>, history: List<Listen>, favourites: Set<Long> = emptySet(), minHistory: Int = 20, controls: Controls = Controls(), maxCases: Int = 500): Result {
        val byId = tracks.associateBy { it.recordingId }
        val sorted = history.sortedBy { it.playedAt }
        var cases = 0; var hits = 0; var rr = 0.0
        for ((i, l) in sorted.withIndex()) {
            if (cases >= maxCases) break
            if (i < minHistory || l.chosenBy != ChosenBy.USER || l.recordingId !in byId) continue
            val past = sorted.subList(0, i)
            val taste = Taste.build(byId, past, favourites, l.playedAt)
            val r = Recommender(tracks, taste, l.playedAt, l.localHour ?: 12, "replay-$i", controls = controls)
            val ranked = tracks.map { r.score(it, tracks.size) }.sortedByDescending { it.score }.map { it.track.recordingId }
            val rank = ranked.indexOf(l.recordingId) + 1
            cases++
            if (rank in 1..10) hits++
            rr += 1.0 / rank
        }
        return Result(cases, if (cases > 0) hits.toDouble() / cases else 0.0, if (cases > 0) rr / cases else 0.0)
    }
}
