package com.fidelis.acquisition

import java.io.File
import java.nio.file.Files

/**
 * Free space, by volume, for peak simultaneous allocation (plan step 9).
 *
 * - **Library volume:** each selected track's final size rounded to the cluster size (the copies that
 *   stay) + the largest selected track (the one transient `.part`: tag rewrites are serialised
 *   globally) + 1 MB (journal, database) + the reserve + a 1 % margin.
 * - **Payload volume** (torrent payload, Soulseek downloads): the not-yet-downloaded bytes + measured
 *   engine overhead + the reserve + 1 %.
 * - The same volume for both: the requirements add up. Reservations are held per key (a download)
 *   so two transfers checked at once cannot both count the same free space; each is released when
 *   its file is promoted, fails or is cancelled.
 */
class SpaceLedger(
    private val freeOf: (File) -> Long = { existing(it).usableSpace },
    private val volumeOf: (File) -> String = { runCatching { Files.getFileStore(existing(it).toPath()).toString() }.getOrDefault(existing(it).absolutePath) },
    /** Bytes kept free per volume (default 2 GB); configurable per volume. */
    private val reserveOf: (String) -> Long = { DEFAULT_RESERVE },
    private val cluster: Long = 4096,
) {
    data class Need(val dir: File, val bytes: Long)
    class InsufficientSpace(message: String) : Exception(message)

    private data class Held(val volume: String, val bytes: Long)
    private val held = HashMap<String, List<Held>>()

    fun rounded(n: Long) = (n + cluster - 1) / cluster * cluster

    /** What one download adds: its library copy, and its not-yet-downloaded payload bytes. */
    fun needsOf(libraryDir: File, finalSize: Long, payloadDir: File?, payloadRemaining: Long, engineOverhead: Long = 0): List<Need> =
        listOfNotNull(Need(libraryDir, rounded(finalSize)), payloadDir?.let { Need(it, payloadRemaining + engineOverhead) })

    /** Reserves every need of [key] at once, or nothing (with the volume that is short). */
    @Synchronized fun reserve(key: String, needs: List<Need>, transient: Long = 0) {
        val byVolume = needs.groupBy { volumeOf(it.dir) }.mapValues { (_, n) -> n.sumOf { it.bytes } }
        val sample = needs.associateBy { volumeOf(it.dir) }
        for ((vol, add) in byVolume) {
            val dir = sample.getValue(vol).dir
            val free = freeOf(dir)
            val already = held.values.flatten().filter { it.volume == vol }.sumOf { it.bytes }
            val required = already + add + transient + ONE_MB + reserveOf(vol) + (free / 100)
            if (required > free) throw InsufficientSpace("not enough space on ${dir.absolutePath}: needs ${mb(already + add + transient + ONE_MB + reserveOf(vol))} with the reserve, ${mb(free)} free")
        }
        held[key] = byVolume.map { Held(it.key, it.value) }
    }

    /** Recheck before copy, tag rewrite and promotion: true while [bytes] more still fit on [dir]'s volume. */
    @Synchronized fun stillFits(dir: File, bytes: Long): Boolean {
        val vol = volumeOf(dir)
        return freeOf(dir) - bytes - reserveOf(vol) / 2 > 0
    }

    @Synchronized fun release(key: String) { held.remove(key) }
    @Synchronized fun reserved(): Map<String, Long> = held.values.flatten().groupBy { it.volume }.mapValues { (_, v) -> v.sumOf { it.bytes } }

    companion object {
        const val DEFAULT_RESERVE = 2L * 1024 * 1024 * 1024
        const val ONE_MB = 1024L * 1024
        private fun mb(n: Long) = "${n / ONE_MB} MB"
        private fun existing(f: File): File { var x: File? = f.absoluteFile; while (x != null && !x.exists()) x = x.parentFile; return x ?: File(".") }
    }
}
