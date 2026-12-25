package com.fidelis.djmodel

import com.fidelis.dj.DjTrack

/**
 * C13 constraint handling, in its exact order:
 * 1. key and mode are hard filters → pool H; empty H stops with a message;
 * 2. numeric constraints apply inside H; relaxation only widens them, up to 4 rounds, until ≥ 8 candidates:
 *    BPM ±5 % of its centre per side per round, then energy ±10 points, then brightness ±0.1;
 * 3. after 4 rounds: ≥ 1 candidate plays ("Only N tracks match"); none → "Nothing matches even with wider
 *    ranges" and an ordinary session limited to H is offered;
 * 4. deterministic: the same request on the same library gives the same rounds and result.
 * A track whose feature a constraint needs is unknown does not match that constraint.
 */
object ConstraintSolver {
    const val TARGET = 8

    data class Result(val pool: List<DjTrack>, val hardPool: List<DjTrack>, val rounds: Int, val used: Ranges, val messages: List<String>, val stop: Boolean)

    /** The numeric ranges as they are after relaxation (brightness: a target with a tolerance). */
    data class Ranges(val bpmMin: Double?, val bpmMax: Double?, val energyMin: Double?, val energyMax: Double?, val bright: Double?, val brightTol: Double = 0.1)

    private const val BRIGHT_MAX_HZ = 4000.0

    fun apply(tracks: List<DjTrack>, c: RequestConstraints): Result {
        val msgs = ArrayList<String>()
        val hard = tracks.filter { t -> (c.key == null || t.features?.key == c.key) && (c.minor == null || t.features?.minor == c.minor) }
        var r = Ranges(c.bpmMin, c.bpmMax, c.energyMin, c.energyMax, c.brightness)
        if (hard.isEmpty()) {
            val what = listOfNotNull(c.key?.let { StrictParser.KEYS[it] }, c.minor?.let { if (it) "minor" else "major" }).joinToString(" ")
            msgs += "No tracks in $what in your library"
            return Result(emptyList(), emptyList(), 0, r, msgs, stop = true)
        }
        // Each round widens the next kind present, in the fixed order BPM → energy → brightness (cycling).
        val kinds = listOfNotNull("bpm".takeIf { r.bpmMin != null || r.bpmMax != null }, "energy".takeIf { r.energyMin != null || r.energyMax != null }, "bright".takeIf { r.bright != null })
        var pool = filter(hard, r)
        var rounds = 0
        while (pool.size < TARGET && rounds < 4 && kinds.isNotEmpty()) {
            r = widen(r, kinds[rounds % kinds.size])
            rounds++
            pool = filter(hard, r)
        }
        if (rounds > 0) msgs += "Widened to " + describe(r)
        when {
            pool.isEmpty() -> { msgs += "Nothing matches even with wider ranges"; return Result(emptyList(), hard, rounds, r, msgs, stop = true) }
            pool.size < TARGET -> msgs += "Only ${pool.size} tracks match"
        }
        return Result(pool.sortedBy { it.recordingId }, hard, rounds, r, msgs, stop = false)
    }

    private fun widen(r: Ranges, kind: String): Ranges = when (kind) {
        "bpm" -> { val centre = listOfNotNull(r.bpmMin, r.bpmMax).average(); r.copy(bpmMin = r.bpmMin?.let { it - 0.05 * centre }, bpmMax = r.bpmMax?.let { it + 0.05 * centre }) }
        "energy" -> r.copy(energyMin = r.energyMin?.let { maxOf(0.0, it - 10) }, energyMax = r.energyMax?.let { minOf(100.0, it + 10) })
        else -> r.copy(brightTol = r.brightTol + 0.1)
    }

    private fun filter(h: List<DjTrack>, r: Ranges) = h.filter { t ->
        val bpm = t.features?.bpm; val energy = t.features?.energy; val bright = t.features?.brightnessHz
        (r.bpmMin == null || (bpm != null && bpm >= r.bpmMin)) && (r.bpmMax == null || (bpm != null && bpm <= r.bpmMax)) &&
            (r.energyMin == null || (energy != null && energy >= r.energyMin)) && (r.energyMax == null || (energy != null && energy <= r.energyMax)) &&
            (r.bright == null || (bright != null && Math.abs(bright / BRIGHT_MAX_HZ - r.bright) <= r.brightTol + 1e-9))
    }

    fun describe(r: Ranges): String = listOfNotNull(
        if (r.bpmMin != null || r.bpmMax != null) "${r.bpmMin?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "any"}–${r.bpmMax?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "any"} BPM" else null,
        if (r.energyMin != null || r.energyMax != null) "energy ${r.energyMin?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "0"}–${r.energyMax?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "100"}" else null,
        r.bright?.let { "brightness %.1f ± %.1f".format(java.util.Locale.ROOT, it, r.brightTol) },
    ).joinToString(", ")

    /**
     * Key and mode are hard filters (C13), so they are honoured only when the user's own words name them:
     * a key letter written as a key ("A minor", "C major", "F# min", "key of D", "in Eb"), or the words major /
     * minor for the mode alone ("a minor key", "something in major"). Anything else the model added is dropped.
     * A real small model was seen adding "C major" to requests that named no key.
     */
    fun keepNamedKeyAndMode(c: RequestConstraints, userText: String): RequestConstraints {
        val keyNamed = KEY_NAMED.containsMatchIn(userText)
        val modeNamed = MODE_WORD.containsMatchIn(userText)
        return c.copy(key = if (keyNamed) c.key else null, minor = if (modeNamed) c.minor else null)
    }
    // A capital key letter (so "a minor key" is not A), optionally sharp or flat, followed by a mode, or after "key of" / "in".
    private val KEY_NAMED = Regex("(?:\\b(?:key of|in)\\s+[A-G](?:#|♯|b|♭)?(?![A-Za-z]))|(?:\\b[A-G](?:#|♯|b|♭)?\\s*(?:major|minor|maj|min)\\b)")
    private val MODE_WORD = Regex("(?i)\\b(major|minor|maj|min)\\b")

    private val TEMPO = Regex("(?i)\\b(bpm|tempo|fast|faster|slow|slower|upbeat|uptempo|downtempo|dance|dancing|run|running|jog|workout|gym|beats? per minute)\\b|\\b\\d{2,3}\\s*bpm\\b")
    private val ENERGY = Regex("(?i)\\b(calm|chill|relax\\w*|quiet|soft|gentle|mellow|sleep\\w*|study\\w*|reading|focus\\w*|energetic|energy|intense|loud|hard|heavy|party|workout|gym|hype|powerful|aggressive|peaceful|ambient)\\b")
    private val BRIGHT = Regex("(?i)\\b(bright|dark|happy|sad|gloomy|sunny|cheerful|melanchol\\w*|moody|uplifting|somber|sombre|light)\\b")
    private val LOW_ENERGY = Regex("(?i)\\b(calm|chill|relax\\w*|quiet|soft|gentle|mellow|sleep\\w*|study\\w*|reading|focus\\w*|peaceful|ambient)\\b")
    private val HIGH_ENERGY = Regex("(?i)\\b(energetic|intense|loud|hard|heavy|party|workout|gym|hype|powerful|aggressive)\\b")
    private val DARK = Regex("(?i)\\b(dark|sad|gloomy|melanchol\\w*|moody|somber|sombre)\\b")
    private val LIGHT = Regex("(?i)\\b(bright|happy|sunny|cheerful|uplifting|light)\\b")
    private val SLOW = Regex("(?i)\\b(slow|slower|downtempo)\\b")
    private val FAST = Regex("(?i)\\b(fast|faster|upbeat|uptempo|dance|dancing|run|running)\\b")

    /**
     * The model proposes; the request decides what it concerns. A numeric field is kept only when the request
     * speaks of it (tempo words for BPM, energy words for energy, mood words for brightness), and not when it
     * contradicts the request's own direction ("calm" with energy ≥ 50, "slow" with ≥ 110 BPM). A small real
     * model was seen filling every field the same way whatever was asked.
     */
    fun keepRelevant(c: RequestConstraints, userText: String): RequestConstraints {
        var r = c
        val explicitBpm = Regex("(?i)\\b\\d{2,3}\\s*bpm\\b").containsMatchIn(userText)
        if (!TEMPO.containsMatchIn(userText)) r = r.copy(bpmMin = null, bpmMax = null)
        else if (!explicitBpm && ((SLOW.containsMatchIn(userText) && (r.bpmMin ?: 0.0) >= 110) || (FAST.containsMatchIn(userText) && (r.bpmMax ?: 999.0) <= 100))) r = r.copy(bpmMin = null, bpmMax = null)
        if (!ENERGY.containsMatchIn(userText)) r = r.copy(energyMin = null, energyMax = null)
        else if ((LOW_ENERGY.containsMatchIn(userText) && (r.energyMin ?: 0.0) >= 50) || (HIGH_ENERGY.containsMatchIn(userText) && (r.energyMax ?: 100.0) <= 50)) r = r.copy(energyMin = null, energyMax = null)
        if (!BRIGHT.containsMatchIn(userText)) r = r.copy(brightness = null)
        else if ((DARK.containsMatchIn(userText) && (r.brightness ?: 0.0) > 0.5) || (LIGHT.containsMatchIn(userText) && (r.brightness ?: 1.0) < 0.5)) r = r.copy(brightness = null)
        return r
    }

    /** Requests the DJ cannot honour (spec §15): vocals. */
    private val VOCALS = Regex("(?i)\\b(vocals?|vocal-free|instrumental|singing|singer|lyrics|no voice|without voice|a cappella)\\b")
    fun vocalsRequested(userText: String) = VOCALS.containsMatchIn(userText)
    const val VOCALS_MESSAGE = "Can't filter by vocals yet"
}
