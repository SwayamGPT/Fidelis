package com.fidelis.library

import com.fidelis.analysis.PcmInput
import com.fidelis.analysis.TrackAnalyzer
import com.fidelis.analysis.TrackFeatures
import com.fidelis.analysis.WindowResult
import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.TrackDecoder
import com.fidelis.library.db.Audio_features
import com.fidelis.library.db.Audio_files

/**
 * Background music analysis of the library (spec §11, C10): queued per file, resumable per window, with no
 * duplicate work (files sharing an `analysis_key` are analysed once). Lossless files are keyed by their
 * Canonical PCM hash (`pcm:`), others by their bytes (`bytes:`). A version change queues re-analysis; until
 * then the older features are treated as unknown for scoring ([current]).
 *
 * Callers decide when it may run (Android: idle or charging, and the resource manager allows background work).
 */
class LibraryAnalysis(private val lib: Library, private val analyzer: TrackAnalyzer = TrackAnalyzer(), private val clock: () -> Long = System::currentTimeMillis) {
    private val q get() = lib.db.djQueries

    /** Queues every catalogued file without an analysis row, and re-queues results from older versions. */
    fun enqueueAll(): Int {
        val ids = q.filesWithoutAnalysis().executeAsList()
        lib.db.transaction {
            ids.forEach { q.queueAnalysis(it, 0, clock()) }
            q.requeueOutdated(clock(), TrackAnalyzer.VERSION.toLong(), analyzer.calibration.version.toLong())
        }
        return ids.size
    }

    /** A DJ session's candidates go first (spec §12, cold start). */
    fun prioritise(fileIds: Collection<Long>, priority: Long = 10) = lib.db.transaction { fileIds.forEach { q.prioritise(priority, it) } }

    /** Counts by state (QUEUED, RUNNING, DONE, FAILED, UNSUPPORTED). */
    fun counts(): Map<String, Long> = q.analysisCounts().executeAsList().associate { it.state to it.n }

    /**
     * Analyses up to [limit] queued files; stops early when [allowed] turns false (the window in progress is
     * abandoned; finished windows are kept). Returns the number of files finished.
     */
    fun runOnce(limit: Long, allowed: () -> Boolean = { true }, open: (Audio_files) -> ByteSource): Int {
        q.resetRunning()
        var done = 0
        for (row in q.nextQueued(limit).executeAsList()) {
            if (!allowed()) break
            val file = lib.db.filesQueries.fileById(row.file_id).executeAsOneOrNull() ?: continue
            if (file.codec == "DSD") { q.setAnalysisState("UNSUPPORTED", null, "DSD is not analysed", clock(), file.id); continue }
            val key = keyFor(file, open) ?: run { q.setAnalysisState("FAILED", null, "no content identity", clock(), file.id); null } ?: continue
            // Already analysed through another file with the same content: link, no rework.
            if (q.featuresByKey(key).executeAsOneOrNull()?.let(::current) == true) {
                q.setAnalysisState("DONE", key, null, clock(), file.id); done++; continue
            }
            q.setAnalysisState("RUNNING", key, null, clock(), file.id)
            try {
                q.deleteStaleWindows(key, TrackAnalyzer.VERSION.toLong())
                val saved = q.windowsByKey(key).executeAsList().associate { it.window_index.toInt() to WindowResult.fromJson(it.result_json) }
                val f = open(file).use { src ->
                    Decoders.open(src).use { d ->
                        DecoderPcmInput(d).use { input ->
                            analyzer.analyze(input, saved, checkpoint = { w -> saveWindow(key, w) }, cancelled = { !allowed() })
                        }
                    }
                }
                lib.db.transaction { store(key, f); q.setAnalysisState("DONE", key, null, clock(), file.id) }
                done++
            } catch (e: TrackAnalyzer.Cancelled) {
                q.setAnalysisState("QUEUED", key, null, clock(), file.id); break
            } catch (e: Exception) {
                q.setAnalysisState("FAILED", key, (e.message ?: e.javaClass.simpleName).take(200), clock(), file.id)
            }
        }
        return done
    }

    /** `pcm:<canonical PCM sha256>` for lossless files (verified first if needed), else `bytes:<file sha256>`. */
    private fun keyFor(f: Audio_files, open: (Audio_files) -> ByteSource): String? {
        if (f.codec in LOSSLESS) {
            val pcm = f.pcm_sha256 ?: run { lib.verify(f.id, open); lib.db.filesQueries.fileById(f.id).executeAsOneOrNull()?.pcm_sha256 }
            return pcm?.let { "pcm:$it" }
        }
        return f.content_sha256?.let { "bytes:$it" }
    }

    private fun saveWindow(key: String, w: WindowResult) =
        q.upsertWindow(key, w.index.toLong(), w.startMs, w.lengthMs, if (w.silent) 1 else 0, if (w.phaseAnomaly) 1 else 0, w.energy, w.toJson(), TrackAnalyzer.VERSION.toLong())

    private fun store(key: String, f: TrackFeatures) = q.upsertFeatures(key, f.analysisVersion.toLong(), f.calibrationVersion.toLong(), 1,
        f.bpm, f.bpmConfidence, f.bpmAlt, f.key?.toLong(), f.minor?.let { if (it) "minor" else "major" }, f.keyConfidence,
        f.keyWindowsAgree?.let { if (it) 1L else 0L }, f.tuningCents, f.energy, f.energyConfidence, f.energyVariation, f.brightnessHz, f.beatStrength,
        f.leadSilenceMs, f.firstActivityMs, f.firstBeatMs, f.lastBeatMs, f.trailSilenceMs, f.edgesConfidence, f.nearFullScale, f.clipping,
        com.fidelis.analysis.MiniJson.write(f.features), clock())

    /** Features of [fileId] when analysed with the current versions; null otherwise (unknown for scoring, C10). */
    fun featuresFor(fileId: Long): Audio_features? = q.featuresForFile(fileId).executeAsOneOrNull()?.takeIf(::current)

    fun current(a: Audio_features) = a.analysis_version == TrackAnalyzer.VERSION.toLong() && a.energy_calibration_version == analyzer.calibration.version.toLong()

    /** Settings → DJ → clear analysis: every result and checkpoint; files are queued again. */
    fun clearAll() = lib.db.transaction { q.deleteAllFeatures(); q.deleteAllWindows(); q.deleteAllTrackAnalysis() }

    companion object { val LOSSLESS = setOf("FLAC", "WAV", "AIFF") }
}

/** A [TrackDecoder] as analysis input: exact frame positioning (decoders seek to a frame start, then skip). */
class DecoderPcmInput(private val d: TrackDecoder) : PcmInput {
    override val sampleRate get() = d.info.sampleRate
    override val channels get() = d.info.channels
    override val bits get() = d.info.bitsPerSample
    override val totalFrames get() = d.info.totalSamples
    private var pending: com.fidelis.codec.flac.Frame? = null
    private var pendingOff = 0
    private var skip = 0L

    override fun seek(frame: Long) {
        val at = d.seek(frame)
        skip = (frame - at).coerceAtLeast(0); pending = null; pendingOff = 0
    }

    override fun read(dst: IntArray, frames: Int): Int {
        var n = 0
        while (n < frames) {
            val f = pending ?: (d.decodeFrame() ?: break).also { pending = it; pendingOff = 0 }
            if (skip > 0) { val s = minOf(skip, (f.blockSize - pendingOff).toLong()).toInt(); pendingOff += s; skip -= s }
            val take = minOf(frames - n, f.blockSize - pendingOff)
            for (i in 0 until take) for (c in 0 until channels) dst[(n + i) * channels + c] = f.samples[c][pendingOff + i]
            n += take; pendingOff += take
            if (pendingOff >= f.blockSize) pending = null
        }
        return n
    }

    override fun close() {}
}
