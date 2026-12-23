package com.fidelis.library.lyrics

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/** One timed word (enhanced LRC `<mm:ss.xx>`), start in ms. */
data class LyricWord(val startMs: Long, val text: String)

/** One line; [startMs] null for unsynced lyrics. */
data class LyricLine(val startMs: Long?, val text: String, val words: List<LyricWord> = emptyList())

data class Lyrics(val lines: List<LyricLine>, val source: String) {
    val synced: Boolean get() = lines.any { it.startMs != null }

    /** Index of the line playing at [positionMs] (the last line started), or -1 before the first. */
    fun lineAt(positionMs: Long): Int {
        if (!synced) return -1
        var lo = 0; var hi = lines.size - 1; var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val t = lines[mid].startMs ?: Long.MIN_VALUE
            if (t <= positionMs) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }

    /** Index of the word playing at [positionMs] within line [line], or -1. */
    fun wordAt(line: Int, positionMs: Long): Int = lines.getOrNull(line)?.words?.indexOfLast { it.startMs <= positionMs } ?: -1
}

/**
 * LRC parser: `[mm:ss.xx]` (several tags per line allowed), `[offset:±ms]`, metadata tags
 * ignored, enhanced word timing `<mm:ss.xx>`. Text without any time tag is unsynced lyrics.
 */
object Lrc {
    private val timeTag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val wordTag = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val metaTag = Regex("""^\[([a-zA-Z]+):(.*)]\s*$""")
    /** A singer marker of extended LRC ("v1:", "v2:" at the start of the text): not part of the lyrics. */
    private val voice = Regex("^\\s*v\\d{1,2}:\\s*", RegexOption.IGNORE_CASE)

    private fun ms(m: MatchResult): Long {
        val min = m.groupValues[1].toLong(); val sec = m.groupValues[2].toLong()
        val frac = m.groupValues[3]
        val f = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
        return (min * 60 + sec) * 1000 + f
    }

    fun parse(text: String, source: String = "lrc"): Lyrics {
        var offset = 0L
        val timed = ArrayList<LyricLine>()
        val plain = ArrayList<LyricLine>()
        for (raw in text.lines()) {
            val line = raw.trimEnd()
            val meta = metaTag.matchEntire(line.trim())
            if (meta != null && !timeTag.containsMatchIn(line)) {
                if (meta.groupValues[1].equals("offset", true)) offset = meta.groupValues[2].trim().toLongOrNull() ?: 0
                continue
            }
            val tags = generateSequence(timeTag.find(line)) { m -> if (m.range.first == m.range.last + 1) null else timeTag.find(line, m.range.last + 1)?.takeIf { it.range.first == m.range.last + 1 } }.toList()
            if (tags.isEmpty()) { if (line.isNotBlank() && !line.trim().startsWith("[")) plain += LyricLine(null, line.trim().replaceFirst(voice, "")); continue }
            val body = line.substring(tags.last().range.last + 1).replaceFirst(voice, "")
            val words = wordTag.findAll(body).toList()
            val cleanText = body.replace(wordTag, "").trim()
            val wordList = words.mapIndexed { i, m ->
                val end = if (i + 1 < words.size) words[i + 1].range.first else body.length
                LyricWord(ms(m), body.substring(m.range.last + 1, end).trim())
            }.filter { it.text.isNotEmpty() }
            for (t in tags) {
                // Text before the first word tag is sung from the line's start.
                val lead = if (words.isNotEmpty()) body.substring(0, words.first().range.first).trim() else ""
                timed += LyricLine(ms(t), cleanText, if (lead.isNotEmpty()) listOf(LyricWord(ms(t), lead)) + wordList else wordList)
            }
        }
        // [offset:+n] means the lyrics come n ms earlier (LRC convention).
        val lines = if (timed.isNotEmpty()) timed.map { l -> l.copy(startMs = (l.startMs!! - offset).coerceAtLeast(0), words = l.words.map { it.copy(startMs = (it.startMs - offset).coerceAtLeast(0)) }) }
            .sortedBy { it.startMs } else plain
        return Lyrics(lines, source)
    }
}

/**
 * Finds lyrics for a track, in order: embedded tags (LYRICS / UNSYNCEDLYRICS / SYNCEDLYRICS),
 * a sidecar `.lrc` next to the file, then (only when enabled) LRCLIB, cached on disk.
 */
class LyricsFinder(private val cacheDir: File?, private val online: () -> Boolean = { false }) {
    fun embedded(tags: Map<String, List<String>>): Lyrics? {
        for (k in listOf("SYNCEDLYRICS", "LYRICS", "UNSYNCEDLYRICS")) {
            val v = tags[k]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: continue
            return Lrc.parse(v, "embedded")
        }
        return null
    }

    fun sidecar(text: String?): Lyrics? = text?.takeIf { it.isNotBlank() }?.let { Lrc.parse(it, "sidecar .lrc") }

    /** LRCLIB (lrclib.net) lookup by artist/title/album/duration. Cached, including misses. */
    fun lrclib(artist: String, title: String, album: String?, durationSec: Long?): Lyrics? {
        if (!online() || artist.isBlank() || title.isBlank()) return null
        val key = listOf(artist, title, album.orEmpty(), durationSec?.toString().orEmpty()).joinToString("|").lowercase().hashCode().toUInt().toString(16)
        val cache = cacheDir?.let { File(it, "lrclib-$key.lrc") }
        if (cache != null && cache.isFile) return cache.readText().takeIf { it.isNotBlank() }?.let { Lrc.parse(it, "LRCLIB (cached)") }
        val q = buildString {
            append("artist_name=").append(enc(artist)).append("&track_name=").append(enc(title))
            album?.takeIf { it.isNotBlank() }?.let { append("&album_name=").append(enc(it)) }
            durationSec?.let { append("&duration=").append(it) }
        }
        val body = runCatching {
            (URI("https://lrclib.net/api/get?$q").toURL().openConnection() as HttpURLConnection).run {
                connectTimeout = 5000; readTimeout = 8000
                setRequestProperty("User-Agent", "Fidelis (https://github.com/SwayamGPT/Fidelis)")
                if (responseCode == 404) "" else inputStream.bufferedReader().readText()
            }
        }.getOrNull() ?: return null
        val synced = jsonString(body, "syncedLyrics"); val plain = jsonString(body, "plainLyrics")
        val text = synced ?: plain ?: ""
        cache?.let { it.parentFile?.mkdirs(); it.writeText(text) }
        return text.takeIf { it.isNotBlank() }?.let { Lrc.parse(it, "LRCLIB") }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Minimal JSON string field reader (the response is a flat object). */
    internal fun jsonString(json: String, field: String): String? {
        val i = json.indexOf("\"$field\""); if (i < 0) return null
        var j = json.indexOf(':', i) + 1
        while (j < json.length && json[j].isWhitespace()) j++
        if (j >= json.length || json[j] != '"') return null
        val sb = StringBuilder(); j++
        while (j < json.length) {
            val c = json[j]
            if (c == '\\' && j + 1 < json.length) {
                when (val e = json[j + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> {}; 'u' -> { sb.append(json.substring(j + 2, j + 6).toInt(16).toChar()); j += 4 }; else -> sb.append(e) }
                j += 2; continue
            }
            if (c == '"') break
            sb.append(c); j++
        }
        return sb.toString()
    }
}

/** Timing helpers for synced lyrics displays. */
object LyricsTiming {
    /** How far (0..1) the playback is through line [i] (until the next line starts; 4 s for the last). */
    fun lineProgress(l: Lyrics, i: Int, positionMs: Long): Float {
        val start = l.lines.getOrNull(i)?.startMs ?: return 0f
        val end = l.lines.drop(i + 1).firstNotNullOfOrNull { it.startMs }?.takeIf { it > start } ?: (start + 4000)
        return ((positionMs - start).toFloat() / (end - start)).coerceIn(0f, 1f)
    }

    /** Progress through an instrumental break (a blank line); same as [lineProgress]. */
    fun breakProgress(l: Lyrics, i: Int, positionMs: Long): Float = lineProgress(l, i, positionMs)
}
