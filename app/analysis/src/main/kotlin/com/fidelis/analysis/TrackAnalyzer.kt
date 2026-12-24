package com.fidelis.analysis

/** A planned analysis window: start, middle and end, 30 s each (spec §11). */
data class WindowPlan(val index: Int, val startFrame: Long, val frames: Long)

/** One window's measures (checkpointed as JSON; an interrupted track resumes at its next window). */
class WindowResult(
    val index: Int, val startMs: Long, val lengthMs: Long,
    val silent: Boolean, val phaseAnomaly: Boolean,
    val bpm: Double?, val bpmConfidence: Double, val bpmAlt: Double?, val periodFrames: Double, val phaseFrames: Double, val beatStrength: Double,
    val chroma: DoubleArray?, val tuningCents: Double, val key: Int?, val minor: Boolean?, val keyConfidence: Double,
    val loudness: Double?, val loudnessRange: Double?, val flux: Double?, val onsetDensity: Double?, val lowFrequency: Double?, val brightnessHz: Double?,
    val energy: Double?, val clipping: Double, val nearFullScale: Double,
    /** ms from the window start: first sound, first sustained activity, first and last aligned beats, last sound. */
    val firstSoundMs: Long?, val firstActivityMs: Long?, val firstBeatMs: Long?, val lastBeatMs: Long?, val lastSoundMs: Long?,
) {
    fun toJson(): String = MiniJson.write(linkedMapOf(
        "index" to index, "start_ms" to startMs, "length_ms" to lengthMs, "silent" to silent, "phase_anomaly" to phaseAnomaly,
        "bpm" to bpm, "bpm_confidence" to bpmConfidence, "bpm_alt" to bpmAlt, "period_frames" to periodFrames, "phase_frames" to phaseFrames, "beat_strength" to beatStrength,
        "chroma" to chroma?.toList(), "tuning_cents" to tuningCents, "key" to key, "minor" to minor, "key_confidence" to keyConfidence,
        "loudness" to loudness, "loudness_range" to loudnessRange, "spectral_flux" to flux, "onset_density" to onsetDensity, "low_frequency" to lowFrequency,
        "brightness_hz" to brightnessHz, "energy" to energy, "clipping" to clipping, "near_full_scale" to nearFullScale,
        "first_sound_ms" to firstSoundMs, "first_activity_ms" to firstActivityMs, "first_beat_ms" to firstBeatMs, "last_beat_ms" to lastBeatMs, "last_sound_ms" to lastSoundMs))

    companion object {
        fun fromJson(s: String): WindowResult {
            val m = MiniJson.parse(s) as Map<*, *>
            fun d(k: String) = (m[k] as Number?)?.toDouble()
            fun l(k: String) = (m[k] as Number?)?.toLong()
            return WindowResult((m["index"] as Number).toInt(), l("start_ms")!!, l("length_ms")!!, m["silent"] == true, m["phase_anomaly"] == true,
                d("bpm"), d("bpm_confidence")!!, d("bpm_alt"), d("period_frames")!!, d("phase_frames")!!, d("beat_strength")!!,
                (m["chroma"] as List<*>?)?.map { (it as Number).toDouble() }?.toDoubleArray(), d("tuning_cents")!!, (m["key"] as Number?)?.toInt(), m["minor"] as Boolean?, d("key_confidence")!!,
                d("loudness"), d("loudness_range"), d("spectral_flux"), d("onset_density"), d("low_frequency"), d("brightness_hz"),
                d("energy"), d("clipping")!!, d("near_full_scale")!!, l("first_sound_ms"), l("first_activity_ms"), l("first_beat_ms"), l("last_beat_ms"), l("last_sound_ms"))
        }
    }
}

/** Track-level values (spec §11, C10). Unknown values are null, never guessed. */
class TrackFeatures(
    val analysisVersion: Int, val calibrationVersion: Int,
    val bpm: Double?, val bpmConfidence: Double, val bpmAlt: Double?,
    val key: Int?, val minor: Boolean?, val keyConfidence: Double, val keyWindowsAgree: Boolean?, val tuningCents: Double?,
    val energy: Double?, val energyConfidence: Double, val energyVariation: Double?,
    val brightnessHz: Double?, val beatStrength: Double?,
    val leadSilenceMs: Long?, val firstActivityMs: Long?, val firstBeatMs: Long?, val lastBeatMs: Long?, val trailSilenceMs: Long?, val edgesConfidence: Double,
    val nearFullScale: Double, val clipping: Double,
    val features: Map<String, Double?>,
    val windows: List<WindowResult>,
) {
    val camelot: String? get() = if (key != null && minor != null) Key.camelot(key, minor) else null
}

/**
 * Analyses a track through [PcmInput] (spec §11): three 30 s windows (start, middle, end), silent windows
 * skipped, each window checkpointed through [checkpoint] so an interrupted track resumes; then the track
 * values (finalisation is a separate step: [finalise]).
 */
class TrackAnalyzer(val calibration: EnergyCalibration = EnergyCalibration.v1()) {
    companion object {
        const val VERSION = 1
        const val WINDOW_SECONDS = 30
        const val SILENCE_DBFS = -60.0
        const val ACTIVITY_DBFS = -40.0
        private const val CHUNK = 16384

        fun plan(totalFrames: Long, rate: Int): List<WindowPlan> {
            val w = WINDOW_SECONDS.toLong() * rate
            if (totalFrames <= 0) return emptyList()
            if (totalFrames <= w) return listOf(WindowPlan(0, 0, totalFrames))
            val mid = ((totalFrames - w) / 2)
            return listOf(WindowPlan(0, 0, w), WindowPlan(1, mid, w), WindowPlan(2, totalFrames - w, w))
        }
    }

    class Cancelled : RuntimeException("analysis cancelled")

    /** Analyses the windows not yet in [done], reporting each through [checkpoint]; then [finalise]s. */
    fun analyze(input: PcmInput, done: Map<Int, WindowResult> = emptyMap(), checkpoint: (WindowResult) -> Unit = {}, cancelled: () -> Boolean = { false }): TrackFeatures {
        require(input.sampleRate in Resampler.INPUT_RATES) { "unsupported sample rate ${input.sampleRate}" }
        require(input.bits in 1..32 && input.channels >= 1)
        val total = input.totalFrames
        require(total > 0) { "unknown length" }
        val plans = plan(total, input.sampleRate)
        val results = plans.map { p ->
            done[p.index] ?: run {
                if (cancelled()) throw Cancelled()
                window(input, p, isFirst = p.index == 0, isLast = p.index == plans.last().index, cancelled).also(checkpoint)
            }
        }
        return finalise(results, total * 1000 / input.sampleRate)
    }

    /** One window: pass 1 (phase, clipping), pass 2 (streamed conversion and resampling), then the measures. */
    fun window(input: PcmInput, p: WindowPlan, isFirst: Boolean, isLast: Boolean, cancelled: () -> Boolean = { false }): WindowResult {
        val ch = input.channels; val buf = IntArray(CHUNK * ch)
        val acc = AnalysisPcm.Accumulator(ch, input.bits)
        input.seek(p.startFrame)
        var left = p.frames
        while (left > 0) {
            if (cancelled()) throw Cancelled()
            val n = input.read(buf, minOf(CHUNK.toLong(), left).toInt()); if (n <= 0) break
            acc.feed(buf, n); left -= n
        }
        val anomaly = AnalysisPcm.anomalous(ch, acc.finish())
        val rate = input.sampleRate
        val on11 = Resampler.of(rate, 11025).Stream()
        val ch11 = if (anomaly) Resampler.of(rate, 11025).Stream() else null
        val on22 = Resampler.of(rate, 22050).Stream()
        val br22 = if (anomaly) Resampler.of(rate, 22050).Stream() else null
        input.seek(p.startFrame); left = p.frames
        while (left > 0) {
            if (cancelled()) throw Cancelled()
            val n = input.read(buf, minOf(CHUNK.toLong(), left).toInt()); if (n <= 0) break
            val (_, onset, chroma) = AnalysisPcm.convertChunk(buf, n, ch, input.bits, anomaly)
            on11.feed(onset); on22.feed(onset)
            ch11?.feed(chroma); br22?.feed(chroma)
            left -= n
        }
        val x11 = on11.finish(); val c11 = ch11?.finish() ?: x11
        val e22 = on22.finish(); val b22 = br22?.finish() ?: e22
        val startMs = p.startFrame * 1000 / rate; val lengthMs = p.frames * 1000 / rate
        val clipping = if (acc.samples > 0) acc.clipped.toDouble() / acc.samples else 0.0
        val near = if (acc.samples > 0) acc.near.toDouble() / acc.samples else 0.0

        val rmsDb = dbfs(x11)
        if (rmsDb < SILENCE_DBFS) return WindowResult(p.index, startMs, lengthMs, true, anomaly, null, 0.0, null, 0.0, 0.0, 0.0, null, 0.0, null, null, 0.0,
            null, null, null, null, null, null, null, clipping, near, null, null, null, null, null)

        val env = Onsets.envelope(x11)
        val tempo = Tempo.estimate(env)
        val density = Onsets.density(env)
        val kall = Fft.of(Key.N).magnitudes(c11, Key.HOP)
        val kmags = Key.harmonic(kall)
        val tonal = Key.harmonicShare(kall, kmags) >= Key.MIN_HARMONIC
        val tuning = if (tonal) Key.tuning(kmags) else 0.0
        val chroma = if (tonal) Key.chroma(kmags, tuning) else null
        val key = Key.detect(chroma)
        val loud = Loudness.measure(e22, 22050)
        val spec = Fft.of(1024).magnitudes(e22, 512)
        val flux = flux(spec)
        val low = lowShare(spec, 22050, 1024)
        val bright = centroid(if (br22 != null) Fft.of(1024).magnitudes(b22, 512) else spec, 22050, 1024)
        val feats = mapOf("loudness" to loud.mean, "spectral_flux" to flux, "onset_density" to density, "low_frequency" to low, "loudness_range" to loud.range)
        val energy = calibration.energy(feats)?.first

        // Edges (spec §11): sound and activity from 50 ms RMS frames; beats from the window's grid.
        val frameLen = 551 // 50 ms at 11 025 Hz
        val frames = (0 until x11.size / frameLen).map { f -> dbfs(x11, f * frameLen, frameLen) }
        val firstSound = frames.indexOfFirst { it > SILENCE_DBFS }.takeIf { it >= 0 }?.let { it * 50L }
        val lastSound = frames.indexOfLast { it > SILENCE_DBFS }.takeIf { it >= 0 }?.let { (it + 1) * 50L }
        // Sustained activity: the mean level over the next second (20 frames) is above −40 dBFS.
        val power = frames.map { StrictMath.pow(10.0, it / 10) }
        val firstActivity = (0..frames.size - 20).firstOrNull { s -> 10 * StrictMath.log10(maxOf((s until s + 20).sumOf { power[it] } / 20, 1e-20)) > ACTIVITY_DBFS }?.let { it * 50L }
        var firstBeat: Long? = null; var lastBeat: Long? = null
        if (tempo.bpm != null && (isFirst || isLast)) {
            val beats = alignedBeats(env, tempo.periodFrames, tempo.phaseFrames)
            if (isFirst) firstBeat = beats.firstOrNull()?.let { (it * 1000 / Onsets.FPS).toLong() }
            if (isLast) lastBeat = beats.lastOrNull()?.let { (it * 1000 / Onsets.FPS).toLong() }
        }
        return WindowResult(p.index, startMs, lengthMs, false, anomaly, tempo.bpm, tempo.confidence, tempo.alt, tempo.periodFrames, tempo.phaseFrames, tempo.beatStrength,
            chroma, tuning, key.key, key.minor, key.confidence, loud.mean, loud.range, flux, density, low, bright, energy, clipping, near,
            firstSound, firstActivity, firstBeat, lastBeat, lastSound)
    }

    /** Track values from the windows (C10). */
    fun finalise(ws: List<WindowResult>, durationMs: Long): TrackFeatures {
        val live = ws.filter { !it.silent }
        // BPM: the confident windows; agreeing windows (within 4 %, octave-aware) strengthen it, a tempo change weakens it.
        val known = live.filter { it.bpm != null }
        var bpm: Double? = null; var bpmConf = 0.0; var alt: Double? = null
        if (known.isNotEmpty()) {
            val lead = known.maxBy { it.bpmConfidence }
            fun same(a: Double, b: Double) = Math.abs(a / b - 1) <= 0.04
            fun octave(a: Double, b: Double) = same(a, b * 2) || same(a, b / 2)
            val agree = known.filter { same(it.bpm!!, lead.bpm!!) }
            val octaveOnly = known.count { octave(it.bpm!!, lead.bpm!!) }
            bpm = agree.sumOf { it.bpm!! * it.bpmConfidence } / agree.sumOf { it.bpmConfidence }
            bpmConf = agree.sumOf { it.bpmConfidence } / live.size * (if (agree.size + octaveOnly < known.size) 0.5 else 1.0)
            alt = lead.bpmAlt
            if (bpmConf < Tempo.UNKNOWN_BELOW) { bpm = null; alt = null }
        }
        // Key: summed chroma over windows; the windows' own keys say whether they agree.
        val chromas = live.mapNotNull { it.chroma }
        val sum = if (chromas.isEmpty()) null else DoubleArray(12) { i -> chromas.sumOf { it[i] } / chromas.size }
        val k = Key.detect(sum)
        val keyed = live.filter { it.key != null }
        val agreeKeys = if (keyed.size >= 2) keyed.all { it.key == keyed[0].key && it.minor == keyed[0].minor } else null
        val keyConf = k.confidence * (if (agreeKeys == false) 0.7 else 1.0)
        val tuning = if (live.isEmpty()) null else live.map { it.tuningCents }.average()
        // Energy: window energies; their spread is variation, not uncertainty (C10).
        val energies = live.mapNotNull { it.energy }
        val energy = if (energies.isEmpty()) null else energies.average()
        val variation = if (energies.size >= 2) StrictMath.sqrt(energies.sumOf { (it - energy!!) * (it - energy) } / energies.size) else null
        val avail = live.map { w -> calibration.energy(featuresOf(w))?.second ?: 0.0 }.let { if (it.isEmpty()) 0.0 else it.average() }
        val clipping = ws.map { it.clipping }.average()
        val coverage = if (ws.isEmpty()) 0.0 else live.size.toDouble() / ws.size
        val energyConf = if (energy == null) 0.0 else avail * (1 - 0.5 * minOf(1.0, clipping / 0.005)) * coverage * (if (live.any { it.phaseAnomaly }) 0.8 else 1.0)
        // Edges from the first and last windows (absolute times).
        val first = ws.firstOrNull(); val last = ws.lastOrNull()
        val lead = first?.firstSoundMs; val activity = first?.firstActivityMs; val fb = first?.firstBeatMs
        val lb = last?.lastBeatMs?.let { last.startMs + it }; val ls = last?.lastSoundMs?.let { last.startMs + it }
        val trail = ls?.let { (durationMs - it).coerceAtLeast(0) }
        val edgeConf = listOfNotNull(first?.takeIf { it.bpm != null }?.bpmConfidence, last?.takeIf { it.bpm != null }?.bpmConfidence).minOrNull() ?: if (lead != null) 1.0 else 0.0
        val featureMap = mapOf("loudness" to avg(live) { it.loudness }, "loudness_range" to avg(live) { it.loudnessRange }, "spectral_flux" to avg(live) { it.flux },
            "onset_density" to avg(live) { it.onsetDensity }, "low_frequency" to avg(live) { it.lowFrequency })
        return TrackFeatures(VERSION, calibration.version, bpm, bpmConf, alt, k.key, k.minor, keyConf, agreeKeys, tuning,
            energy, energyConf, variation, avg(live) { it.brightnessHz }, avg(live) { it.beatStrength.takeIf { b -> it.bpm != null && b > 0 } },
            lead, activity, fb, lb, trail, edgeConf, ws.map { it.nearFullScale }.average(), clipping, featureMap, ws)
    }

    private fun featuresOf(w: WindowResult) = mapOf("loudness" to w.loudness, "spectral_flux" to w.flux, "onset_density" to w.onsetDensity, "low_frequency" to w.lowFrequency, "loudness_range" to w.loudnessRange)
    private fun avg(ws: List<WindowResult>, f: (WindowResult) -> Double?): Double? = ws.mapNotNull(f).takeIf { it.isNotEmpty() }?.average()

    private fun dbfs(x: FloatArray, from: Int = 0, len: Int = x.size): Double {
        if (len <= 0) return -200.0
        var s = 0.0; for (i in from until from + len) s += x[i].toDouble() * x[i]
        return 10 * StrictMath.log10(maxOf(s / len, 1e-20))
    }

    private fun flux(spec: Array<DoubleArray>): Double? {
        if (spec.size < 2) return null
        var total = 0.0
        for (t in 1 until spec.size) {
            var s = 0.0
            for (k in spec[t].indices) { val d = StrictMath.log1p(100 * spec[t][k]) - StrictMath.log1p(100 * spec[t - 1][k]); if (d > 0) s += d }
            total += s / spec[t].size
        }
        return total / (spec.size - 1)
    }

    private fun lowShare(spec: Array<DoubleArray>, rate: Int, n: Int): Double? {
        val cut = (150.0 * n / rate).toInt()
        var lo = 0.0; var all = 0.0
        for (m in spec) for (k in 1 until m.size) { val p = m[k] * m[k]; all += p; if (k <= cut) lo += p }
        return if (all > 1e-12) lo / all else null
    }

    private fun centroid(spec: Array<DoubleArray>, rate: Int, n: Int): Double? {
        var num = 0.0; var den = 0.0
        for (m in spec) for (k in 1 until m.size) { val p = m[k] * m[k]; num += p * k.toDouble() * rate / n; den += p }
        return if (den > 1e-12) num / den else null
    }

    /** Beat positions (frames) where the onset envelope agrees with the grid (≥ half the mean beat strength). */
    private fun alignedBeats(env: DoubleArray, period: Double, phase: Double): List<Double> {
        if (period <= 0) return emptyList()
        val at = ArrayList<Pair<Double, Double>>()
        var t = phase
        while (t < env.size) { val c = t.toInt(); at += t to (maxOf(0, c - 1)..minOf(env.size - 1, c + 1)).maxOf { env[it] }; t += period }
        if (at.isEmpty()) return emptyList()
        val mean = at.sumOf { it.second } / at.size
        // A stable beat: this one and the next three are all on the grid.
        val ok = at.map { it.second >= 0.5 * mean }
        val stable = at.indices.filter { i -> (i until minOf(at.size, i + 4)).all { ok[it] } && i + 3 < at.size || (i >= 3 && (i - 3..i).all { ok[it] }) }
        return stable.map { at[it].first }
    }
}
