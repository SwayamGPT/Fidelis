package com.fidelis.design

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Colours are 32-bit ARGB ints (0xAARRGGBB), the same layout Android and Compose use, so each
 * renderer converts with `Color(argb)`.
 */
object Colour {
    fun argb(v: Long): Int = v.toInt()
    fun alpha(c: Int) = (c ushr 24) and 0xFF
    fun red(c: Int) = (c shr 16) and 0xFF
    fun green(c: Int) = (c shr 8) and 0xFF
    fun blue(c: Int) = c and 0xFF
    fun of(r: Int, g: Int, b: Int, a: Int = 0xFF): Int = (a.coerceIn(0, 255) shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    fun withAlpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a * 255f + 0.5f).toInt().coerceIn(0, 255) shl 24)
    fun opaque(c: Int): Int = c or (0xFF shl 24)
    fun isOpaque(c: Int) = alpha(c) == 0xFF

    /** [fg] drawn over an opaque [bg] (source-over). */
    fun over(fg: Int, bg: Int): Int {
        val a = alpha(fg) / 255f
        if (a >= 1f) return fg
        fun ch(f: Int, b: Int) = (f * a + b * (1 - a) + 0.5f).toInt()
        return of(ch(red(fg), red(bg)), ch(green(fg), green(bg)), ch(blue(fg), blue(bg)))
    }

    fun lerp(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t + 0.5f).toInt()
        return of(ch(red(a), red(b)), ch(green(a), green(b)), ch(blue(a), blue(b)), ch(alpha(a), alpha(b)))
    }

    private fun lin(c: Int): Double { val s = c / 255.0; return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }

    /** WCAG 2 relative luminance of an opaque colour. */
    fun luminance(c: Int): Double = 0.2126 * lin(red(c)) + 0.7152 * lin(green(c)) + 0.0722 * lin(blue(c))

    /** WCAG 2 contrast ratio; a translucent [fg] is first composited over the opaque [bg]. */
    fun contrast(fg: Int, bg: Int): Double {
        val a = luminance(over(fg, bg)); val b = luminance(opaque(bg))
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    /** Black or white, whichever reads better on [bg]. Either always reaches at least 4.58:1. */
    fun onColour(bg: Int): Int = if (contrast(BLACK, bg) >= contrast(WHITE, bg)) BLACK else WHITE

    /**
     * [fg] moved towards white or black (keeping its hue as long as possible) until it reaches
     * [min] against every colour in [bgs]. Unchanged if it already does. When no shade satisfies
     * all backgrounds (they span light and dark), the shade with the best worst-case is returned.
     */
    fun ensureContrast(fg: Int, bgs: List<Int>, min: Double): Int {
        fun worst(c: Int) = bgs.minOf { contrast(c, it) }
        val solid = opaque(fg)
        if (worst(solid) >= min) return solid
        var best = solid; var bestScore = worst(solid)
        var pass: Int? = null; var passT = 2f
        for (target in listOf(WHITE, BLACK)) {
            var t = 0.02f
            while (t <= 1.0001f) {
                val c = lerp(solid, target, t); val w = worst(c)
                if (w >= min) { if (t < passT) { pass = c; passT = t }; break }
                if (w > bestScore) { best = c; bestScore = w }
                t += 0.02f
            }
        }
        return pass ?: best
    }

    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()

    fun hex(c: Int) = "#%08X".format(c)
}
