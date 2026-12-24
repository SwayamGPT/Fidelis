package com.fidelis.analysis

import java.security.MessageDigest

/**
 * The analysis resampler (C10): a fixed windowed-sinc low-pass (Kaiser β = 8.6, 64 taps per phase, cutoff
 * 0.45 of the target rate), polyphase, with integer phase stepping. Output is rounded to float32 once.
 *
 * The coefficients come from one closed formula evaluated with `StrictMath` (bit-identical on every JVM);
 * each supported rate pair's coefficient table is also checked against a SHA-256 checked in at
 * `resampler-v1.sha256`, so a platform that computed different coefficients is refused, never silently used.
 */
class Resampler(val inRate: Int, val outRate: Int) {
    val up: Int
    val down: Int
    val taps = TAPS_PER_PHASE
    /** Prototype filter at the upsampled rate (length taps × up), gain [up]. */
    val coefficients: DoubleArray

    init {
        require(inRate > 0 && outRate > 0)
        val g = gcd(inRate, outRate)
        up = outRate / g; down = inRate / g
        coefficients = design(up, down, inRate, outRate)
        CHECKSUMS["$inRate:$outRate"]?.let { want ->
            check(checksum(coefficients) == want) { "resampler coefficients for $inRate → $outRate differ from the checked-in table" }
        }
    }

    /** Output length for [n] input samples. */
    fun outputLength(n: Int): Int = ((n.toLong() * up + down - 1) / down).toInt()

    fun process(x: DoubleArray): FloatArray {
        val n = outputLength(x.size)
        val out = FloatArray(n)
        val h = coefficients
        val len = h.size
        val delay = len / 2 // centres the filter (integer, in upsampled samples)
        for (m in 0 until n) {
            val t = m.toLong() * down + delay // position in the upsampled stream
            val p = (t % up).toInt()
            val i0 = t / up
            var acc = 0.0
            var j = 0
            while (j < taps) {
                val i = i0 - j
                if (i >= 0 && i < x.size) acc += h[p + j * up] * x[i.toInt()]
                j++
            }
            out[m] = acc.toFloat()
        }
        return out
    }

    /** A streaming form of [process]: chunks in, the same samples out as on the whole input. */
    inner class Stream {
        private var hist = DoubleArray(0)    // input from index histStart
        private var histStart = 0L
        private var received = 0L
        private var m = 0L                   // next output index
        private val out = ArrayList<FloatArray>()
        private var outCount = 0

        fun feed(x: DoubleArray) { append(x); emit(final = false) }

        /** Ends the input; returns every output sample. */
        fun finish(): FloatArray {
            emit(final = true)
            val r = FloatArray(outCount); var o = 0
            for (c in out) { System.arraycopy(c, 0, r, o, c.size); o += c.size }
            return r
        }

        private fun append(x: DoubleArray) {
            // Keep the last TAPS samples before the newest input (all a future output can reach back to).
            val keepFrom = maxOf(histStart, received - taps)
            val drop = (keepFrom - histStart).toInt()
            val n = DoubleArray(hist.size - drop + x.size)
            System.arraycopy(hist, drop, n, 0, hist.size - drop)
            System.arraycopy(x, 0, n, hist.size - drop, x.size)
            hist = n; histStart = keepFrom; received += x.size
        }

        private fun emit(final: Boolean) {
            val total = if (final) outputLength(received.toInt()).toLong() else Long.MAX_VALUE
            val h = coefficients; val delay = h.size / 2
            val buf = ArrayList<Float>()
            while (m < total) {
                val t = m * down + delay
                val p = (t % up).toInt(); val i0 = t / up
                if (!final && i0 >= received) break // its newest input has not arrived yet
                var acc = 0.0
                var j = 0
                while (j < taps) {
                    val i = i0 - j
                    if (i >= 0 && i < received) acc += h[p + j * up] * hist[(i - histStart).toInt()]
                    j++
                }
                buf += acc.toFloat(); m++
            }
            if (buf.isNotEmpty()) { out += buf.toFloatArray(); outCount += buf.size }
        }
    }

    companion object {
        const val TAPS_PER_PHASE = 64
        const val BETA = 8.6
        const val CUTOFF = 0.45

        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        /** The prototype low-pass (C10). Public so the reference script's output can be compared with it. */
        fun design(up: Int, down: Int, inRate: Int, outRate: Int): DoubleArray {
            val n = TAPS_PER_PHASE * up
            // Cut-off: 0.45 of the lower of the two rates, in cycles per upsampled sample.
            val fc = CUTOFF * minOf(inRate, outRate).toDouble() / (up.toDouble() * inRate)
            val i0b = besselI0(BETA)
            val mid = (n - 1) / 2.0
            return DoubleArray(n) { k ->
                val x = k - mid
                val sinc = if (x == 0.0) 1.0 else StrictMath.sin(Math.PI * 2 * fc * x) / (Math.PI * 2 * fc * x)
                val r = 2.0 * k / (n - 1) - 1.0
                val w = besselI0(BETA * StrictMath.sqrt(maxOf(0.0, 1.0 - r * r))) / i0b
                up * 2 * fc * sinc * w
            }
        }

        /** Modified Bessel function I0, by its series with a fixed number of terms (deterministic). */
        fun besselI0(x: Double): Double {
            var sum = 1.0; var term = 1.0
            val q = x * x / 4.0
            for (k in 1..60) { term *= q / (k.toDouble() * k); sum += term }
            return sum
        }

        fun checksum(c: DoubleArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            val b = java.nio.ByteBuffer.allocate(8 * c.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (v in c) b.putLong(java.lang.Double.doubleToRawLongBits(v))
            return md.digest(b.array()).joinToString("") { "%02x".format(it) }
        }

        /** Rates analysis accepts as input; targets are 11 025 Hz (BPM, onsets, key) and 22 050 Hz (brightness, energy). */
        val INPUT_RATES = listOf(8000, 11025, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000)
        val TARGETS = listOf(11025, 22050)

        private val CHECKSUMS: Map<String, String> by lazy {
            Resampler::class.java.getResourceAsStream("resampler-v1.sha256")?.bufferedReader()?.readLines().orEmpty()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .associate { l -> l.substringBefore(' ') to l.substringAfter(' ').trim() }
        }

        private val cache = java.util.concurrent.ConcurrentHashMap<String, Resampler>()
        fun of(inRate: Int, outRate: Int): Resampler = cache.getOrPut("$inRate:$outRate") { Resampler(inRate, outRate) }
    }
}
