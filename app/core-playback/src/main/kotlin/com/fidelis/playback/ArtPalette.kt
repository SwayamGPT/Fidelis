package com.fidelis.playback

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The accent colour of a cover: k-means over the pixels, then the most prominent cluster that is
 * vivid enough and readable on a near-black background. Pure Kotlin over ARGB ints, shared by the
 * phone and the Windows player.
 */
object ArtPalette {
    /** Warm amber: used when the cover has no usable colour (or there is no cover). */
    const val FALLBACK = 0xFFE0A050.toInt()

    data class Swatch(val argb: Int, val population: Int)

    fun accent(pixels: IntArray, k: Int = 6): Int {
        val sw = swatches(pixels, k)
        val pick = sw.filter { sat(it.argb) >= 0.25 && lum(it.argb) in 0.12..0.92 }
            .maxByOrNull { it.population * (0.5 + sat(it.argb)) }
            ?: return FALLBACK
        return readableOnDark(pick.argb)
    }

    /** Darkened cover tone for backgrounds. */
    fun backdrop(pixels: IntArray): Int {
        val sw = swatches(pixels, 4).maxByOrNull { it.population }?.argb ?: return 0xFF101014.toInt()
        val (h, s, _) = hsl(sw)
        return fromHsl(h, min(s, 0.45), 0.14)
    }

    fun swatches(pixels: IntArray, k: Int): List<Swatch> {
        val step = max(1, pixels.size / 4096)
        val pts = ArrayList<IntArray>()
        var i = 0
        while (i < pixels.size) { val p = pixels[i]; if ((p ushr 24) >= 128) pts += intArrayOf((p shr 16) and 255, (p shr 8) and 255, p and 255); i += step }
        if (pts.isEmpty()) return emptyList()
        val kk = min(k, pts.size)
        // Deterministic seeds: spread over the sorted-by-brightness points.
        val sorted = pts.sortedBy { it[0] + it[1] + it[2] }
        val centers = Array(kk) { j -> sorted[(j * (sorted.size - 1)) / max(1, kk - 1)].map { it.toDouble() }.toDoubleArray() }
        val assign = IntArray(pts.size)
        repeat(12) {
            for ((n, p) in pts.withIndex()) {
                var best = 0; var bd = Double.MAX_VALUE
                for (c in centers.indices) { val d = dist(p, centers[c]); if (d < bd) { bd = d; best = c } }
                assign[n] = best
            }
            val sums = Array(kk) { DoubleArray(4) }
            for ((n, p) in pts.withIndex()) { val s = sums[assign[n]]; s[0] += p[0]; s[1] += p[1]; s[2] += p[2]; s[3]++ }
            for (c in centers.indices) if (sums[c][3] > 0) centers[c] = doubleArrayOf(sums[c][0] / sums[c][3], sums[c][1] / sums[c][3], sums[c][2] / sums[c][3])
        }
        val counts = IntArray(kk); assign.forEach { counts[it]++ }
        return centers.indices.filter { counts[it] > 0 }.map { c ->
            Swatch((0xFF shl 24) or (centers[c][0].toInt() shl 16) or (centers[c][1].toInt() shl 8) or centers[c][2].toInt(), counts[c])
        }.sortedByDescending { it.population }
    }

    /** Lifts lightness so the colour reads on near-black (contrast ≥ ~4.5 against #0B0B0D). */
    fun readableOnDark(argb: Int): Int {
        val (h, s, l) = hsl(argb)
        var ll = max(l, 0.55); var c = fromHsl(h, max(s, 0.45), ll)
        while (contrast(c, 0xFF0B0B0D.toInt()) < 4.5 && ll < 0.9) { ll += 0.04; c = fromHsl(h, max(s, 0.45), ll) }
        return c
    }

    fun contrast(a: Int, b: Int): Double { val la = relLum(a); val lb = relLum(b); return (max(la, lb) + 0.05) / (min(la, lb) + 0.05) }

    private fun relLum(c: Int): Double {
        fun ch(v: Int): Double { val x = v / 255.0; return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch((c shr 16) and 255) + 0.7152 * ch((c shr 8) and 255) + 0.0722 * ch(c and 255)
    }

    private fun dist(p: IntArray, c: DoubleArray): Double { val a = p[0] - c[0]; val b = p[1] - c[1]; val d = p[2] - c[2]; return a * a + b * b + d * d }
    fun sat(c: Int) = hsl(c).second
    fun lum(c: Int) = hsl(c).third

    fun hsl(c: Int): Triple<Double, Double, Double> {
        val r = ((c shr 16) and 255) / 255.0; val g = ((c shr 8) and 255) / 255.0; val b = (c and 255) / 255.0
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val l = (mx + mn) / 2
        if (mx == mn) return Triple(0.0, 0.0, l)
        val d = mx - mn
        val s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        val h = when (mx) { r -> ((g - b) / d + (if (g < b) 6 else 0)); g -> ((b - r) / d + 2); else -> ((r - g) / d + 4) } / 6
        return Triple(h, s, l)
    }

    fun fromHsl(h: Double, s: Double, l: Double): Int {
        val c = (1 - abs(2 * l - 1)) * s
        val x = c * (1 - abs((h * 6) % 2 - 1)); val m = l - c / 2
        val (r, g, b) = when ((h * 6).toInt().coerceIn(0, 5)) { 0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x); 3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x) }
        fun v(t: Double) = ((t + m) * 255).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (v(r) shl 16) or (v(g) shl 8) or v(b)
    }

    @Suppress("unused") private fun sq(x: Double) = sqrt(x)
}
