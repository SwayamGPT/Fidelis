package com.fidelis.library

import java.util.Locale

/** How a catalogued file's format is shown. DSD files are catalogued at their own rate with 1 bit. */
object FormatLabel {
    private fun khz(rate: Int) = "%.1f".format(Locale.ROOT, rate / 1000.0).removeSuffix(".0")

    fun isDsd(bits: Int) = bits == 1

    /** "24/96" or "DSD64". */
    fun short(rate: Int, bits: Int): String = if (isDsd(bits)) "DSD${rate / 44100}" else "$bits/${khz(rate)}"

    /** "FLAC 24/96", "WAV 16/44.1" or "DSD64 · 2.8224 MHz". */
    fun long(rate: Int, bits: Int, codec: String = "FLAC"): String =
        if (isDsd(bits)) "DSD${rate / 44100} · ${"%.4f".format(Locale.ROOT, rate / 1e6)} MHz" else "$codec $bits/${khz(rate)}"
}
