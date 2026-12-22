package com.fidelis.player.audio.usb

import android.content.Context

/** Direct-USB settings and the per-DAC clock-rate cache (keyed by descriptor fingerprint). */
class DirectUsbPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("direct_usb", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) { p.edit().putBoolean("enabled", v).apply() }
    /** Ring buffer: 50, 100, 200 or 300 ms. */
    var bufferMs: Int
        get() = p.getInt("buffer_ms", 200).takeIf { it in BUFFERS } ?: 200
        set(v) { p.edit().putInt("buffer_ms", v).apply() }
    /** The level a DAC starts at the first time (dB). */
    var initialDb: Float
        get() = p.getFloat("initial_db", -40f)
        set(v) { p.edit().putFloat("initial_db", v).apply() }

    /** The user says this DAC decodes DoP (descriptors never announce it). Per device identity. */
    fun dopEnabled(fingerprint: String): Boolean = p.getBoolean("dop_$fingerprint", false)
    fun setDopEnabled(fingerprint: String, on: Boolean) { p.edit().putBoolean("dop_$fingerprint", on).apply() }

    /** Clock id → rate ranges, as answered by GET RANGE ("9=8000-8000,44100-44100;…"). */
    fun clockRanges(fingerprint: String): Map<Int, List<IntRange>>? = p.getString("clk_$fingerprint", null)?.let { s ->
        runCatching {
            s.split(';').filter { it.isNotBlank() }.associate { e ->
                val (id, rs) = e.split('=', limit = 2)
                id.toInt() to rs.split(',').filter { it.isNotBlank() }.map { r -> r.split('-').let { (a, b) -> a.toInt()..b.toInt() } }
            }
        }.getOrNull()
    }
    fun setClockRanges(fingerprint: String, m: Map<Int, List<IntRange>>) {
        p.edit().putString("clk_$fingerprint", m.entries.joinToString(";") { (id, rs) -> "$id=" + rs.joinToString(",") { "${it.first}-${it.last}" } }).apply()
    }

    companion object { val BUFFERS = listOf(50, 100, 200, 300, 400, 500) }
}
