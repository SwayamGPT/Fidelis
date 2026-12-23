package com.fidelis.torrent.discovery

/**
 * Reads only the file list of a `.torrent`, with a bounded bencode parser (depth, elements, sizes),
 * for the relevance filter. The engine validates the torrent again, fully, when it is added.
 */
object TorrentFiles {
    class BadTorrent(message: String) : Exception(message)

    private class P(val b: ByteArray) {
        var i = 0; var elements = 0
        fun value(depth: Int): Any {
            if (depth > 32) throw BadTorrent("nesting too deep")
            if (++elements > 500_000) throw BadTorrent("too many elements")
            if (i >= b.size) throw BadTorrent("truncated")
            return when (val c = b[i].toInt().toChar()) {
                'i' -> { val e = idx('e'); val v = String(b, i + 1, e - i - 1).toLongOrNull() ?: throw BadTorrent("bad integer"); i = e + 1; v }
                'l' -> { i++; val l = ArrayList<Any>(); while (peek() != 'e') l += value(depth + 1); i++; l }
                'd' -> { i++; val m = LinkedHashMap<String, Any>(); while (peek() != 'e') { val k = bytes(); m[String(k, Charsets.UTF_8)] = value(depth + 1) }; i++; m }
                in '0'..'9' -> bytes()
                else -> throw BadTorrent("bad bencode at $i ($c)")
            }
        }
        fun peek(): Char { if (i >= b.size) throw BadTorrent("truncated"); return b[i].toInt().toChar() }
        fun idx(c: Char): Int { var j = i; while (j < b.size && b[j].toInt().toChar() != c) j++; if (j >= b.size || j - i > 24) throw BadTorrent("truncated"); return j }
        fun bytes(): ByteArray {
            val colon = idx(':')
            val n = String(b, i, colon - i).toIntOrNull() ?: throw BadTorrent("bad length")
            if (n < 0 || colon + 1 + n > b.size) throw BadTorrent("truncated string")
            i = colon + 1 + n
            return b.copyOfRange(colon + 1, i)
        }
    }

    /** Paths ("dir/name") of every file; the single-file form gives its name. */
    fun list(torrent: ByteArray): List<String> {
        if (torrent.size > 2 * 1024 * 1024) throw BadTorrent("larger than 2 MB")
        val root = P(torrent).value(0) as? Map<*, *> ?: throw BadTorrent("not a dictionary")
        val info = root["info"] as? Map<*, *> ?: throw BadTorrent("no info dictionary")
        fun str(x: Any?) = (x as? ByteArray)?.toString(Charsets.UTF_8)
        val files = info["files"] as? List<*>
        if (files == null) return listOfNotNull(str(info["name.utf-8"] ?: info["name"]))
        if (files.size > 10_000) throw BadTorrent("more than 10,000 files")
        return files.map { f ->
            val m = f as? Map<*, *> ?: throw BadTorrent("bad file entry")
            ((m["path.utf-8"] ?: m["path"]) as? List<*> ?: throw BadTorrent("bad path")).joinToString("/") { str(it) ?: throw BadTorrent("bad path") }
        }
    }
}
