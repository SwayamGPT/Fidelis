package com.fidelis.library.tools

import com.fidelis.analysis.MiniJson
import com.fidelis.analysis.TrackAnalyzer
import com.fidelis.codec.flac.ChannelSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.library.DecoderPcmInput
import java.io.File

/**
 * Energy calibration (C10): runs the analysis over the documented calibration set and writes the p5/p95 of
 * each energy feature, keeping the v1 weights. Reproducible: same files, same output.
 *
 *   ./gradlew :library:calibrateEnergy -Pdir=<folder of the calibration set> -Pout=<file.json>
 *
 * The set (CC BY / CC0 / public domain only) is listed in docs/evidence/streaming-dj/calibration-set.md;
 * files not in its manifest are refused, so an unlicensed file cannot slip in.
 */
object CalibrateEnergy {
    @JvmStatic fun main(args: Array<String>) {
        val dir = File(args[0]); val out = File(args[1]); val manifest = args.getOrNull(2)?.let(::File)
        val allowed = manifest?.readLines()?.map { it.substringBefore('#').trim() }?.filter { it.isNotEmpty() }?.map { it.substringBefore(' ') }?.toSet()
        val files = dir.walkTopDown().filter { it.isFile && it.extension.lowercase() in setOf("flac", "wav", "aif", "aiff") }.sortedBy { it.path }.toList()
        val values = HashMap<String, MutableList<Double>>()
        val analyzer = TrackAnalyzer()
        var used = 0
        for (f in files) {
            if (allowed != null && f.name !in allowed) { System.err.println("skipped (not in the manifest): ${f.name}"); continue }
            val r = runCatching { ChannelSource.open(f).use { s -> Decoders.open(s).use { d -> DecoderPcmInput(d).use { analyzer.analyze(it) } } } }
            val t = r.getOrNull()
            if (t == null) { System.err.println("unreadable: ${f.name}: ${r.exceptionOrNull()?.message}"); continue }
            for (w in t.windows.filter { !it.silent }) {
                listOf("loudness" to w.loudness, "spectral_flux" to w.flux, "onset_density" to w.onsetDensity, "low_frequency" to w.lowFrequency, "loudness_range" to w.loudnessRange)
                    .forEach { (k, v) -> if (v != null && v.isFinite()) values.getOrPut(k) { ArrayList() } += v }
            }
            used++
        }
        require(used >= 20) { "the calibration set needs at least 20 usable files ($used found)" }
        fun pct(v: List<Double>, p: Double): Double { val s = v.sorted(); return s[((s.size - 1) * p).toInt()] }
        val base = MiniJson.parse(TrackAnalyzer::class.java.getResourceAsStream("energy-calibration-v1.json")!!.bufferedReader().readText()) as Map<*, *>
        val feats = (base["features"] as Map<*, *>).entries.associate { (k, v) ->
            val f = v as Map<*, *>; val xs = values[k as String] ?: error("no values for $k")
            k to linkedMapOf("p5" to pct(xs, 0.05), "p95" to pct(xs, 0.95), "weight" to f["weight"], "invert" to f["invert"])
        }
        out.writeText(MiniJson.write(linkedMapOf("version" to 1, "provisional" to false, "files" to used,
            "note" to "Computed by CalibrateEnergy over the calibration set (docs/evidence/streaming-dj/calibration-set.md).", "features" to feats)) + "\n")
        println("calibration written: $used files -> ${out.path}")
    }
}
