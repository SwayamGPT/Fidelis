package com.fidelis.library

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.FlacDecoder
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * R128 results for players without the library database (the Windows folder library): one line
 * per file in a text file, keyed by path, size and modification time.
 */
class LoudnessCache(private val file: File) {
    data class Entry(val lufs: Double, val truePeak: Double)
    private val map = ConcurrentHashMap<String, Entry>()

    init {
        if (file.isFile) file.readLines().forEach { l ->
            val p = l.split('\t'); if (p.size == 3) runCatching { map[p[0]] = Entry(p[1].toDouble(), p[2].toDouble()) }
        }
    }

    private fun key(path: String, size: Long, mtime: Long) = "$path|$size|$mtime"

    fun get(path: String, size: Long, mtime: Long): Entry? = map[key(path, size, mtime)]

    /** Measures (full decode) and stores; null for DSD or unreadable files. */
    fun measure(path: String, size: Long, mtime: Long, open: () -> ByteSource): Entry? {
        get(path, size, mtime)?.let { return it }
        val r = runCatching {
            open().use { src ->
                if (Decoders.sniff(src) !in Decoders.PCM_KINDS) return@use null
                Decoders.open(src).use { d ->
                    val sc = com.fidelis.dsp.LoudnessScanner(d.info.sampleRate, d.info.channels, d.info.bitsPerSample)
                    while (true) { val fr = d.decodeFrame() ?: break; sc.add(fr.samples, fr.blockSize) }
                    sc.result()
                }
            }
        }.getOrNull()?.takeIf { it.integratedLufs.isFinite() } ?: return null
        val e = Entry(r.integratedLufs, r.truePeakDb)
        map[key(path, size, mtime)] = e
        synchronized(this) { file.parentFile?.mkdirs(); file.appendText("${key(path, size, mtime)}\t${e.lufs}\t${e.truePeak}\n") }
        return e
    }

    companion object {
        /** Gain to -18 LUFS capped at -1 dBTP; for an album, the energy mean of its tracks. */
        fun gain(tracks: List<Entry>): Double? {
            if (tracks.isEmpty()) return null
            val e = tracks.map { Math.pow(10.0, (it.lufs + 0.691) / 10) }.average()
            val lufs = -0.691 + 10 * kotlin.math.log10(e)
            return minOf(com.fidelis.dsp.LoudnessResult.TARGET_LUFS - lufs, -1.0 - tracks.maxOf { it.truePeak })
        }
    }
}
