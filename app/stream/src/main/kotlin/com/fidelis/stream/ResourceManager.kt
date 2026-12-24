package com.fidelis.stream

/**
 * One per app (spec §4, C6, C7): who gets the network and spare CPU while audio plays.
 * - Active streams are never throttled. Among them, the one with the least headroom (buffered ÷
 *   target) gets weight 3 and the others weight 1 in a weighted round-robin; no stream is starved.
 * - Background traffic runs at its configured limits while every stream is healthy. When any stream
 *   is under its target, it drops to [degradedDown]/[degradedUp] (`backgroundTrafficDegradedLimit`: an
 *   application limit, not a network guarantee) and ramps back after 10 s of healthy buffers.
 * - Analysis and model work run only when playback is stable.
 */
class ResourceManager(
    private val clock: () -> Long = System::nanoTime,
    val degradedDown: Long = 64 * 1024,
    val degradedUp: Long = 32 * 1024,
) {
    enum class Work { ANALYSIS, MODEL }
    data class BackgroundLimit(val downBytesPerSecond: Long?, val upBytesPerSecond: Long?) {
        val degraded get() = downBytesPerSecond != null
    }

    private val streams = LinkedHashMap<String, () -> Double>()
    private var unhealthySince: Long? = null
    private var healthySince: Long = -1
    private var degraded = false
    @Volatile private var playbackUnstable = false
    private val credit = HashMap<String, Int>()

    @Synchronized fun register(id: String, headroom: () -> Double) { streams[id] = headroom }
    @Synchronized fun unregister(id: String) { streams.remove(id); credit.remove(id) }

    /** The engine's watchdog: playback is struggling (CPU, memory, thermal). */
    fun setPlaybackUnstable(unstable: Boolean) { playbackUnstable = unstable }

    private fun headrooms(): Map<String, Double> = streams.mapValues { (_, f) -> runCatching { f() }.getOrDefault(0.0) }

    /** Request weights between active streams (C7). */
    @Synchronized fun weights(): Map<String, Int> {
        val h = headrooms()
        if (h.isEmpty()) return emptyMap()
        val low = h.minByOrNull { it.value }!!.key
        return h.mapValues { if (it.key == low && h.size > 1) 3 else 1 }
    }

    /** Weighted round-robin: which stream gets the next request turn. */
    @Synchronized fun nextTurn(): String? {
        val w = weights()
        if (w.isEmpty()) return null
        for (k in w.keys) credit.putIfAbsent(k, 0)
        credit.keys.retainAll(w.keys)
        for ((k, v) in w) credit[k] = credit[k]!! + v
        val pick = credit.maxByOrNull { it.value }!!.key
        credit[pick] = credit[pick]!! - w.values.sum()
        return pick
    }

    /** The background limit now (C6 section 4). */
    @Synchronized fun backgroundLimit(): BackgroundLimit {
        val now = clock()
        val anyLow = headrooms().values.any { it < 1.0 }
        if (anyLow) { degraded = true; healthySince = -1 }
        else if (degraded) {
            if (healthySince < 0) healthySince = now
            if (now - healthySince >= 10_000_000_000L) degraded = false
        }
        return if (degraded) BackgroundLimit(degradedDown, degradedUp) else BackgroundLimit(null, null)
    }

    /** Whether optional work may run now: never while playback or a stream is struggling. */
    @Synchronized fun allow(work: Work): Boolean = !playbackUnstable && !backgroundLimit().degraded
}
