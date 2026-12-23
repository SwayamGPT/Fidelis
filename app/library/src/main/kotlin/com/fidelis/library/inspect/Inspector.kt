package com.fidelis.library.inspect

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.FlacDecoder
import com.fidelis.codec.flac.FlacFormatException
import com.fidelis.codec.flac.Md5Status
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** How sure a finding is. Confirmed = exact (checksums, bit patterns); the rest are measurements. */
enum class Confidence(val label: String) { CONFIRMED("Confirmed"), STRONG("Strong evidence"), WEAK("Weak evidence"), UNKNOWN("Unknown") }

/**
 * One property of a file. Properties are independent: a file can be intact, use all its bits
 * and still be band-limited, and a band-limited file is not "fake" on that ground alone.
 */
data class Finding(
    val property: String,
    val verdict: String,
    val confidence: Confidence,
    /** True when the finding is a problem (integrity failure, padding, likely lossy or upscaled history). */
    val problem: Boolean,
    val evidence: List<String> = emptyList(),
)

data class InspectionReport(
    val format: String,
    val integrity: Finding,
    val bitDepth: Finding,
    val bandwidth: Finding,
    val upscaled: Finding,
    val lossy: Finding,
    /** What no software can establish from the file alone. */
    val cannotEstablish: List<String>,
    /** Average spectrum for display: (Hz, dB relative to the 1–5 kHz level). */
    val spectrum: List<Pair<Double, Double>> = emptyList(),
    /** The raw indicator values, for calibration and the report. */
    val metrics: Map<String, Double> = emptyMap(),
    /** The decoder's MD5 result (null when the file could not be decoded). */
    val md5: Md5Status? = null,
) {
    val findings get() = listOf(integrity, bitDepth, bandwidth, upscaled, lossy)

    /** A short label for lists: the worst finding, or "Verified" when nothing is wrong. */
    val chip: String get() = when {
        integrity.problem -> "Damaged"
        lossy.problem && lossy.confidence == Confidence.STRONG -> "Likely lossy source"
        upscaled.problem && upscaled.confidence == Confidence.STRONG -> "Likely upscaled"
        bitDepth.problem -> bitDepth.verdict.substringBefore(" (")
        lossy.problem || upscaled.problem -> "Check: weak signs"
        else -> "Verified $format"
    }

    /** Compact form stored with the file (audio_files.suspicious_transcode). */
    val code: String get() = "INSPECT1;" + listOf("int" to integrity, "bits" to bitDepth, "bw" to bandwidth, "up" to upscaled, "lossy" to lossy)
        .joinToString(";") { (k, f) -> "$k=${if (f.problem) "PROBLEM" else "OK"}:${f.confidence.name}" } + ";chip=${chip.replace(';', ',')}"

    fun toText(): String = buildString {
        appendLine("File: $format")
        for (f in findings) {
            appendLine("${f.property}: ${f.verdict} [${f.confidence.label}]")
            f.evidence.forEach { appendLine("  · $it") }
        }
        if (cannotEstablish.isNotEmpty()) appendLine("Cannot be established: " + cannotEstablish.joinToString("; "))
    }
}

/**
 * Evidence-based file inspection. Thresholds are calibrated on a fixture corpus (see
 * InspectorTest): genuine band-limited, dithered, noisy and high-rate masters must not reach
 * "Strong" for lossy or upscaled history. Measured false-positive rate on that corpus: 0 Strong.
 * A lossy history that left no trace (e.g. a high-bitrate encode) reads "Not detected", which
 * is not a guarantee.
 */
object Inspector {
    const val WINDOW = 8192
    const val MAX_WINDOWS = 96
    /** Thresholds (see the calibration test). */
    const val HOLE_RATE = 0.02
    const val GRID_SCORE = 1.35
    const val STEEP_DB = 25.0
    const val MDCT_RATIO = 4.0

    fun inspect(src: ByteSource): InspectionReport {
        val dec = try { com.fidelis.codec.flac.Decoders.open(src) } catch (e: FlacFormatException) {
            return damaged("not a valid audio file: ${e.message}")
        }
        dec.use { d ->
            if (d is com.fidelis.codec.dsd.DsdDecoder) return damaged("DSD is not inspected as PCM")
            val s = Session(d.info, d is com.fidelis.codec.pcm.PcmTrack)
            try {
                while (true) { val f = d.decodeFrame() ?: break; s.add(f) }
            } catch (e: FlacFormatException) {
                return damaged("decoding failed at sample ${s.decoded}: ${e.message}", s.fmt)
            } catch (e: com.fidelis.codec.pcm.PcmFormatException) {
                return damaged("decoding failed at sample ${s.decoded}: ${e.message}", s.fmt)
            }
            return s.finish(d.md5Status, (d as? com.fidelis.codec.pcm.PcmTrack)?.problems.orEmpty())
        }
    }

    /**
     * One pass of the inspection, fed frame by frame, so a verifier can run it during the same
     * decode that computes the canonical identity. [containerOnly] = WAV/AIFF (no embedded checksum).
     */
    class Session(info: com.fidelis.codec.flac.StreamInfo, private val containerOnly: Boolean) {
        private val rate = info.sampleRate; private val bits = info.bitsPerSample; private val ch = info.channels
        val fmt = "$bits-bit / ${"%.1f".format(java.util.Locale.ROOT, rate / 1000.0).removeSuffix(".0")} kHz"
        private val total = info.totalSamples
        private val k = if (total > 0) minOf(MAX_WINDOWS.toLong(), total / WINDOW).toInt().coerceAtLeast(1) else 1
        private val starts = LongArray(k) { i -> if (total > 0) ((i + 0.5) * total / k - WINDOW / 2).toLong().coerceAtLeast(0) / 16 * 16 else 0L }
        private val acc = SpectrumAccumulator(rate)
        // One contiguous stretch of the first channel from the middle of the file, for the MDCT signature.
        private val segLen = minOf(65536L, total.coerceAtLeast(0)).toInt()
        private val segStart = if (total > segLen) (total - segLen) / 2 else 0L
        private val seg = DoubleArray(segLen); private var segFill = 0
        private val win = DoubleArray(WINDOW)
        private var wi = 0; private var filled = 0
        private var orAll = 0; private var peak = 0
        var decoded = 0L; private set
        private val scale = 1.0 / (1L shl (bits - 1))

        fun add(f: com.fidelis.codec.flac.Frame) {
            for (i in 0 until f.blockSize) {
                var sum = 0.0
                for (c in 0 until ch) { val v = f.samples[c][i]; orAll = orAll or v; val a = abs(v); if (a > peak) peak = a; sum += v }
                val pos = decoded + i
                if (segFill < segLen && pos >= segStart) seg[segFill++] = f.samples[0][i] * scale
                if (wi < k && pos >= starts[wi]) {
                    win[filled++] = sum / ch * scale
                    if (filled == WINDOW) { acc.add(win, starts[wi]); filled = 0; wi++ }
                }
            }
            decoded += f.blockSize
        }

        fun finish(md5: Md5Status, problems: List<String> = emptyList()): InspectionReport {
            val integrity = when {
                md5 == Md5Status.MISMATCH -> Finding("Integrity", "Decoded audio does not match the file's MD5", Confidence.CONFIRMED, true, listOf("STREAMINFO MD5 mismatch"))
                problems.isNotEmpty() -> Finding("Integrity", "Damaged", Confidence.CONFIRMED, true, problems)
                total > 0 && decoded != total -> Finding("Integrity", "Length differs from the declared length", Confidence.CONFIRMED, true, listOf("declared $total samples, decoded $decoded"))
                containerOnly -> Finding("Integrity", "Complete decode and structural checks passed; no embedded checksum available", Confidence.CONFIRMED, false,
                    listOf("container structure valid", "length as declared", "WAV and AIFF carry no checksum"))
                md5 == Md5Status.VERIFIED -> Finding("Integrity", "Intact", Confidence.CONFIRMED, false, listOf("every frame CRC passed", "decoded audio matches the MD5", "length as declared"))
                else -> Finding("Integrity", "Frames intact (the file has no MD5)", Confidence.CONFIRMED, false, listOf("every frame CRC passed", "no MD5 stored by the encoder"))
            }
            val tz = if (orAll == 0) 0 else Integer.numberOfTrailingZeros(orAll)
            val used = bits - tz
            val bitDepth = when {
                orAll == 0 -> Finding("Bit depth", "Digital silence", Confidence.CONFIRMED, false)
                tz > 0 -> Finding("Bit depth", "$used-bit audio in a $bits-bit file (padded)", Confidence.CONFIRMED, true,
                    listOf("the lowest $tz bit(s) are zero in every sample: the extra depth carries nothing"))
                else -> Finding("Bit depth", "All $bits bits are used", Confidence.CONFIRMED, false,
                    listOf("no sample has unused low bits", "peak ${"%.1f".format(java.util.Locale.ROOT, 20 * log10(peak.toDouble().coerceAtLeast(1.0) * scale))} dBFS"))
            }
            return analyse(fmt, rate, acc, integrity, bitDepth, seg.copyOf(segFill)).copy(md5 = md5)
        }
    }

    private fun damaged(why: String, fmt: String = "FLAC"): InspectionReport {
        val u = { p: String -> Finding(p, "Not assessed (the file is damaged)", Confidence.UNKNOWN, false) }
        return InspectionReport(fmt, Finding("Integrity", "Damaged", Confidence.CONFIRMED, true, listOf(why)),
            u("Bit depth"), u("Bandwidth"), u("Upscaled"), u("Lossy history"), listOf("anything about the audio, until the file is intact"))
    }

    private fun analyse(fmt: String, rate: Int, acc: SpectrumAccumulator, integrity: Finding, bitDepth: Finding, seg: DoubleArray): InspectionReport {
        val nyq = rate / 2.0
        val s = acc.averageDb()
        val hz = { bin: Int -> bin * rate.toDouble() / WINDOW }
        val bin = { f: Double -> (f * WINDOW / rate).toInt().coerceIn(0, s.size - 1) }
        val smooth = smooth(s, bin(200.0).coerceAtLeast(2))
        val ref = (bin(1000.0)..bin(5000.0)).map { smooth[it] }.average()
        val top = (bin(nyq * 0.95)..bin(nyq * 0.995)).map { smooth[it] }.sorted().let { it[it.size / 2] }
        val metrics = linkedMapOf<String, Double>("windows" to acc.count.toDouble(), "refDb" to ref, "topDb" to top)
        if (acc.count == 0 || ref < -200) {
            val u = { p: String -> Finding(p, "Not assessed (too short or silent)", Confidence.UNKNOWN, false) }
            return InspectionReport(fmt, integrity, bitDepth, u("Bandwidth"), u("Upscaled"), u("Lossy history"), listOf("the original recording's bit depth and source"))
        }
        // Bandwidth: wideband if the top of the band is within 30 dB of the midrange.
        var cutoff: Double? = null; var steep = 0.0; var floorFlat = false; var floorDrop = 0.0
        if (ref - top >= 30) {
            val mid = top + (ref - top) / 2
            var b = bin(nyq * 0.995)
            while (b > bin(1000.0) && smooth[b] < mid) b--
            cutoff = hz(b)
            steep = smooth[bin(cutoff - 1000)] - smooth[bin(minOf(cutoff + 1000, nyq * 0.995))]
            val above = (bin(cutoff + 1500)..bin(nyq * 0.995)).map { smooth[it] }
            if (above.size > 4) {
                val m = above.average(); floorFlat = sqrt(above.sumOf { (it - m) * (it - m) } / above.size) < 6
                floorDrop = smooth[bin(cutoff - 1500)] - m
            }
        }
        metrics["cutoffHz"] = cutoff ?: nyq; metrics["steepDb"] = steep; metrics["floorDropDb"] = floorDrop
        val bandwidth = if (cutoff == null) Finding("Bandwidth", "Wideband (content up to ${"%.1f".format(java.util.Locale.ROOT, nyq / 1000)} kHz)", Confidence.STRONG, false)
            else Finding("Bandwidth", "Band-limited at ${"%.1f".format(java.util.Locale.ROOT, cutoff / 1000)} kHz" + if (steep > STEEP_DB) " (steep)" else " (gradual roll-off)",
                Confidence.STRONG, false, listOf("level drops ${steep.toInt()} dB across 2 kHz at the edge", "a band limit alone does not mean a file is fake"))

        // Upscaled: high-rate files whose content stops at an old Nyquist.
        val upscaled = if (rate < 88200) Finding("Upscaled", "Not assessed at this rate", Confidence.UNKNOWN, false) else {
            val ev = mutableListOf<String>()
            val oldNyq = listOf(22050.0, 24000.0, 44100.0, 48000.0).firstOrNull { cutoff != null && abs(cutoff - it) / it < 0.05 }
            if (oldNyq != null && steep > STEEP_DB) ev += "content ends abruptly at ${"%.2f".format(java.util.Locale.ROOT, cutoff!! / 1000)} kHz, the Nyquist frequency of ${(oldNyq * 2 / 1000).toInt().let { if (oldNyq == 22050.0) "44.1" else if (oldNyq == 44100.0) "88.2" else "$it" }} kHz"
            if (cutoff != null && floorDrop > 50 && floorFlat) ev += "nothing above it: a flat floor ${floorDrop.toInt()} dB down, not the noise of a high-rate recording"
            val img = cutoff?.let { imageCorrelation(smooth, bin, it, nyq) } ?: 0.0
            metrics["imageCorr"] = img
            if (img > 0.8) ev += "mirror images of the audio above the edge (an interpolating upsampler)"
            when {
                ev.size >= 2 -> Finding("Upscaled", "Likely upscaled from a lower rate", Confidence.STRONG, true, ev)
                ev.size == 1 -> Finding("Upscaled", "Possibly upscaled", Confidence.WEAK, true, ev)
                else -> Finding("Upscaled", "Not detected", Confidence.UNKNOWN, false, listOf("content or noise continues above the lower rates' Nyquist frequencies"))
            }
        }

        // Lossy history: shelf + spectral holes + codec block grid; Strong needs two.
        val ev = mutableListOf<String>()
        if (cutoff != null && cutoff in 15000.0..20500.0 && steep > STEEP_DB && floorFlat) ev += "a steep shelf at ${"%.1f".format(java.util.Locale.ROOT, cutoff / 1000)} kHz, typical of encoder low-pass filters"
        val holes = acc.holeRate(minOf(cutoff ?: nyq, 20000.0)); metrics["holeRate"] = holes
        if (holes > HOLE_RATE) ev += "${"%.1f".format(java.util.Locale.ROOT, holes * 100)}% of high-frequency bands drop out between strong neighbours (codec band zeroing)"
        val sig = MdctSignature.analyse(seg, rate, minOf(cutoff ?: nyq, 20000.0))
        metrics["mdctRatio"] = sig.ratio; metrics["mdctEmpty"] = sig.emptyFraction; metrics["mdctHop"] = sig.hop.toDouble()
        if (sig.ratio > MDCT_RATIO && sig.emptyFraction > 0.03) ev += "re-analysed with a ${sig.hop}-sample lapped transform at offset ${sig.offset}, " +
            "${"%.0f".format(java.util.Locale.ROOT, sig.emptyFraction * 100)}% of bands are empty (×${"%.0f".format(java.util.Locale.ROOT, sig.ratio)} any other alignment): a codec's dropped bands"
        val grid = acc.gridScore(); metrics["gridScore"] = grid.first; metrics["gridPeriod"] = grid.second.toDouble()
        if (grid.first > GRID_SCORE) ev += "energy changes line up on a ${grid.second}-sample block grid (a transform codec's frames)"
        val lossy = when {
            ev.size >= 2 -> Finding("Lossy history", "Likely decoded from a lossy file", Confidence.STRONG, true, ev)
            ev.size == 1 -> Finding("Lossy history", "One sign of lossy history (not enough on its own)", Confidence.WEAK, true, ev)
            else -> Finding("Lossy history", "Not detected", Confidence.UNKNOWN, false, listOf("no shelf, band dropouts or block grid; a high-bitrate encode can leave none"))
        }
        val spectrum = (0 until 256).map { i -> val f = (i + 0.5) * nyq / 256; f to smooth[bin(f)] - ref }
        return InspectionReport(fmt, integrity, bitDepth, bandwidth, upscaled, lossy,
            listOf("the original recording's bit depth and sample rate", "whether the master itself was processed"), spectrum, metrics)
    }

    private fun imageCorrelation(s: DoubleArray, bin: (Double) -> Int, fc: Double, nyq: Double): Double {
        val span = minOf(fc * 0.3, nyq - fc - 500)
        if (span < 2000) return 0.0
        val a = ArrayList<Double>(); val b = ArrayList<Double>()
        var d = 300.0
        while (d < span) { a += s[bin(fc - d)]; b += s[bin(fc + d)]; d += 100 }
        val ma = a.average(); val mb = b.average()
        var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (i in a.indices) { sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma) * (a[i] - ma); sbb += (b[i] - mb) * (b[i] - mb) }
        // Images also have to be audible above the floor, not just shaped alike.
        return if (saa == 0.0 || sbb == 0.0 || mb < ma - 60) 0.0 else sab / sqrt(saa * sbb)
    }

    private fun smooth(x: DoubleArray, w: Int): DoubleArray {
        val out = DoubleArray(x.size)
        val lin = DoubleArray(x.size) { Math.pow(10.0, x[it] / 10) }
        var sum = 0.0
        for (i in x.indices) {
            sum += lin[i]; if (i >= w) sum -= lin[i - w]
            out[i] = 10 * log10(sum / minOf(i + 1, w) + 1e-30)
        }
        // centre the moving average
        return DoubleArray(x.size) { out[(it + w / 2).coerceAtMost(x.size - 1)] }
    }
}

/** Per-window spectra and time-domain block energies of the analysed windows. */
internal class SpectrumAccumulator(private val rate: Int) {
    private val n = Inspector.WINDOW
    private val power = DoubleArray(n / 2)
    var count = 0; private set
    private val hann = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
    private val re = DoubleArray(n); private val im = DoubleArray(n)
    /** Short-time (512-sample, ~12 ms) spectra: codec band dropouts last a frame or two. */
    private val shortN = 512
    private val shortHann = DoubleArray(shortN) { 0.5 - 0.5 * cos(2 * PI * it / shortN) }
    private val sre = DoubleArray(shortN); private val sim = DoubleArray(shortN)
    private val shortSpectra = ArrayList<FloatArray>()
    private val periods = intArrayOf(576, 1024)
    private val block = 16
    private val profiles = periods.map { DoubleArray(it / block) }
    private val profileCounts = periods.map { IntArray(it / block) }

    fun add(x: DoubleArray, start: Long) {
        for (i in 0 until n) { re[i] = x[i] * hann[i]; im[i] = 0.0 }
        Fft.transform(re, im)
        for (i in 0 until n / 2) power[i] += re[i] * re[i] + im[i] * im[i]
        count++
        var o = 0
        while (o + shortN <= n) {
            for (i in 0 until shortN) { sre[i] = x[o + i] * shortHann[i]; sim[i] = 0.0 }
            Fft.transform(sre, sim)
            shortSpectra += FloatArray(shortN / 2) { (sre[it] * sre[it] + sim[it] * sim[it]).toFloat() }
            o += shortN
        }
        // Codec block grid: changes of high-frequency energy between 16-sample blocks, folded by
        // their position within a 576- or 1024-sample frame.
        val nb = n / block
        val e = DoubleArray(nb)
        for (b in 0 until nb) {
            var s = 0.0
            for (i in b * block until (b + 1) * block) { if (i < 2) continue; val h = x[i] - 2 * x[i - 1] + x[i - 2]; s += h * h }
            e[b] = s
        }
        val floor = e.sorted()[nb / 2] * 1e-3 + 1e-20
        for ((pi, period) in periods.withIndex()) {
            for (b in 1 until nb) {
                if (e[b] < floor || e[b - 1] < floor) continue
                val d = abs(ln(e[b]) - ln(e[b - 1]))
                val phase = (((start + b.toLong() * block) % period) / block).toInt()
                profiles[pi][phase] += d; profileCounts[pi][phase]++
            }
        }
    }

    fun averageDb(): DoubleArray = DoubleArray(n / 2) { 10 * log10(power[it] / count.coerceAtLeast(1) + 1e-30) }

    /** Fraction of ~500 Hz bands above 4 kHz that drop 20 dB below both neighbours (in ~12 ms spectra) while those are strong. */
    fun holeRate(upTo: Double): Double {
        val sn = shortN
        val bw = (500.0 * sn / rate).toInt().coerceAtLeast(1)
        val lo = (4000.0 * sn / rate).toInt(); val hi = (upTo * sn / rate).toInt() - bw
        if (hi - lo < 3 * bw) return 0.0
        var holes = 0; var checks = 0
        for (spec in shortSpectra) {
            val bands = ArrayList<Double>()
            var b = lo
            while (b + bw <= hi) { var s = 0.0; for (i in b until b + bw) s += spec[i]; bands += s; b += bw }
            val total = bands.sum(); if (total <= 0) continue
            val strong = total / bands.size * 0.01
            for (i in 1 until bands.size - 1) {
                if (bands[i - 1] < strong || bands[i + 1] < strong) continue
                checks++
                if (bands[i] < 1e-2 * minOf(bands[i - 1], bands[i + 1])) holes++
            }
        }
        return if (checks < 20) 0.0 else holes.toDouble() / checks
    }

    /** max/median of the folded profile, and the period it was found at. */
    fun gridScore(): Pair<Double, Int> {
        var best = 0.0; var bestP = 0
        for ((pi, period) in periods.withIndex()) {
            val c = profileCounts[pi]
            if (c.any { it < 20 }) continue
            val prof = DoubleArray(c.size) { profiles[pi][it] / c[it] }
            val sorted = prof.sorted(); val med = sorted[sorted.size / 2]
            val score = if (med > 0) sorted.last() / med else 0.0
            if (score > best) { best = score; bestP = period }
        }
        return best to bestP
    }
}

/** In-place radix-2 FFT. */
internal object Fft {
    fun transform(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/** What acquisition does with an inspection. By default only confirmed damage is rejected. */
enum class InspectPolicy(val label: String) {
    DEFAULT("Reject only damaged files"),
    REJECT_STRONG_LOSSY("Also reject files with strong signs of a lossy source"),
    REJECT_STRONG_UPSCALED("Also reject files with strong signs of upscaling"),
    REJECT_STRONG_BOTH("Also reject strong signs of lossy source or upscaling"),
    TAG_ONLY("Keep everything intact; only tag");

    /** Why [r] is rejected under this policy, or null to keep it. */
    fun rejects(r: InspectionReport): String? = when {
        r.integrity.problem && r.integrity.confidence == Confidence.CONFIRMED -> "damaged: " + r.integrity.evidence.joinToString("; ")
        (this == REJECT_STRONG_LOSSY || this == REJECT_STRONG_BOTH) && r.lossy.problem && r.lossy.confidence == Confidence.STRONG -> "likely lossy source: " + r.lossy.evidence.joinToString("; ")
        (this == REJECT_STRONG_UPSCALED || this == REJECT_STRONG_BOTH) && r.upscaled.problem && r.upscaled.confidence == Confidence.STRONG -> "likely upscaled: " + r.upscaled.evidence.joinToString("; ")
        else -> null
    }
}

/** Reads the stored code (audio_files.suspicious_transcode) back into a chip and a problem flag. */
object InspectionCode {
    /** The chip text, or null when the file was not inspected yet. */
    fun chip(code: String?): String? = when {
        code == null -> null
        code.startsWith("INSPECT1;") -> code.substringAfter("chip=", "").ifBlank { null }
        code == "PADDED_BITS" -> "Padded bits"
        else -> null
    }
    fun problem(code: String?): Boolean = code != null && ("=PROBLEM:CONFIRMED" in code || "=PROBLEM:STRONG" in code || code == "PADDED_BITS")
}
