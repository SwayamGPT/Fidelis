package com.fidelis.analysis

/**
 * A small strict JSON reader and writer for analysis results and calibration files (no dependency).
 * Objects become LinkedHashMap, arrays List, numbers Double (or Long when integral and exact).
 */
object MiniJson {
    fun parse(s: String): Any? {
        val p = P(s); p.ws(); val v = p.value(0); p.ws()
        require(p.i == s.length) { "trailing data at ${p.i}" }
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(depth: Int): Any? {
            require(depth < 64) { "too deep" }
            ws()
            require(i < s.length) { "unexpected end" }
            return when (val c = s[i]) {
                '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws(); if (s[i] == '}') { i++; return m }
                    while (true) { ws(); val k = str(); ws(); expect(':'); require(!m.containsKey(k)) { "duplicate key $k" }; m[k] = value(depth + 1); ws()
                        if (s[i] == ',') { i++; continue }; expect('}'); return m } ; @Suppress("UNREACHABLE_CODE") m }
                '[' -> { i++; val l = ArrayList<Any?>(); ws(); if (s[i] == ']') { i++; return l }
                    while (true) { l += value(depth + 1); ws(); if (s[i] == ',') { i++; continue }; expect(']'); return l } ; @Suppress("UNREACHABLE_CODE") l }
                '"' -> str()
                't' -> { lit("true"); true }
                'f' -> { lit("false"); false }
                'n' -> { lit("null"); null }
                else -> { require(c == '-' || c.isDigit()) { "unexpected '$c' at $i" }; num() }
            }
        }
        fun expect(c: Char) { require(i < s.length && s[i] == c) { "expected '$c' at $i" }; i++ }
        fun lit(w: String) { require(s.startsWith(w, i)) { "expected $w at $i" }; i += w.length }
        fun num(): Any {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLongOrNull() ?: t.toDouble()
        }
        fun str(): String {
            expect('"')
            val b = StringBuilder()
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> { val e = s[i++]; when (e) { 'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c'); '/' -> b.append('/'); '\\' -> b.append('\\'); '"' -> b.append('"')
                        'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }; else -> error("bad escape") } }
                    c < ' ' -> error("control character in string")
                    else -> b.append(c)
                }
            }
        }
    }

    fun write(v: Any?): String = StringBuilder().also { w(it, v) }.toString()
    private fun w(b: StringBuilder, v: Any?) {
        when (v) {
            null -> b.append("null")
            is Boolean -> b.append(v)
            is Int, is Long -> b.append(v)
            is Number -> { val d = v.toDouble(); require(d.isFinite()) { "not finite" }; b.append(if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()) }
            is String -> { b.append('"'); for (c in v) when { c == '"' -> b.append("\\\""); c == '\\' -> b.append("\\\\"); c == '\n' -> b.append("\\n"); c < ' ' -> b.append("\\u%04x".format(c.code)); else -> b.append(c) }; b.append('"') }
            is Map<*, *> -> { b.append('{'); var first = true; for ((k, x) in v) { if (!first) b.append(','); first = false; w(b, k.toString()); b.append(':'); w(b, x) }; b.append('}') }
            is Iterable<*> -> { b.append('['); var first = true; for (x in v) { if (!first) b.append(','); first = false; w(b, x) }; b.append(']') }
            is DoubleArray -> w(b, v.toList())
            else -> w(b, v.toString())
        }
    }
}
