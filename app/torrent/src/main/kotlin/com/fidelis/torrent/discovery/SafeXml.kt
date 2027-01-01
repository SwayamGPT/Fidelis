package com.fidelis.torrent.discovery

/**
 * A minimal streaming XML reader for untrusted indexer responses. It refuses any DOCTYPE (so no
 * entity can be declared, external or internal), resolves only the five predefined entities and
 * numeric references, and enforces hard limits before allocating: nesting depth, element count,
 * text per node and total input. Platform-independent (Android has no StAX).
 */
class SafeXml(input: String, private val limits: Limits = Limits()) {
    /** A leading byte-order mark (written by .NET servers such as Prowlarr and Jackett) is not content. */
    private val s = input.removePrefix("\uFEFF")
    data class Limits(val maxDepth: Int = 32, val maxElements: Int = 50_000, val maxText: Int = 64 * 1024, val maxInput: Int = 5 * 1024 * 1024)

    sealed interface Event {
        data class Start(val name: String, val attrs: Map<String, String>, val selfClosing: Boolean) : Event
        data class End(val name: String) : Event
        data class Text(val text: String) : Event
    }

    class XmlRejected(message: String) : Exception(message)

    private var i = 0
    private var depth = 0
    private var elements = 0
    private val stack = ArrayDeque<String>()

    init { if (s.length > limits.maxInput) throw XmlRejected("response larger than ${limits.maxInput} bytes") }

    /** Calls [f] for each event, in document order. */
    fun read(f: (Event) -> Unit) {
        while (i < s.length) {
            if (s[i] == '<') tag(f) else text(f)
        }
        if (stack.isNotEmpty()) throw XmlRejected("unclosed element <${stack.last()}>")
    }

    private fun text(f: (Event) -> Unit) {
        val end = s.indexOf('<', i).let { if (it < 0) s.length else it }
        if (end - i > limits.maxText) throw XmlRejected("text node longer than ${limits.maxText}")
        val raw = s.substring(i, end)
        i = end
        if (raw.isNotBlank()) { if (stack.isEmpty()) throw XmlRejected("text outside the root element"); f(Event.Text(decode(raw))) }
    }

    private fun tag(f: (Event) -> Unit) {
        when {
            s.startsWith("<!--", i) -> { val e = s.indexOf("-->", i + 4); if (e < 0) throw XmlRejected("unterminated comment"); i = e + 3 }
            s.startsWith("<![CDATA[", i) -> {
                val e = s.indexOf("]]>", i + 9); if (e < 0) throw XmlRejected("unterminated CDATA")
                if (e - (i + 9) > limits.maxText) throw XmlRejected("CDATA longer than ${limits.maxText}")
                if (stack.isEmpty()) throw XmlRejected("CDATA outside the root element")
                f(Event.Text(s.substring(i + 9, e))); i = e + 3
            }
            s.startsWith("<!", i) -> throw XmlRejected(
                if (s.regionMatches(i, "<!DOCTYPE html", 0, 14, ignoreCase = true)) "the address answered with a web page, not a Torznab feed: use the indexer's feed (for Prowlarr, http://<host>:9696/<id>/api, or Import from Prowlarr)"
                else "DOCTYPE and declarations are not accepted")
            s.startsWith("<?", i) -> { val e = s.indexOf("?>", i + 2); if (e < 0) throw XmlRejected("unterminated processing instruction"); i = e + 2 }
            s.startsWith("</", i) -> {
                val e = s.indexOf('>', i); if (e < 0) throw XmlRejected("unterminated end tag")
                val name = s.substring(i + 2, e).trim()
                if (stack.removeLastOrNull() != name) throw XmlRejected("mismatched </$name>")
                depth--; i = e + 1
                f(Event.End(name))
            }
            else -> start(f)
        }
    }

    private fun start(f: (Event) -> Unit) {
        var j = i + 1
        while (j < s.length && !s[j].isWhitespace() && s[j] != '>' && s[j] != '/') j++
        val name = s.substring(i + 1, j)
        if (name.isEmpty()) throw XmlRejected("empty element name")
        val attrs = LinkedHashMap<String, String>()
        while (true) {
            while (j < s.length && s[j].isWhitespace()) j++
            if (j >= s.length) throw XmlRejected("unterminated start tag")
            if (s[j] == '>') { j++; break }
            if (s.startsWith("/>", j)) { j += 2; break }
            val eq = s.indexOf('=', j); if (eq < 0) throw XmlRejected("bad attribute")
            val an = s.substring(j, eq).trim()
            var k = eq + 1
            while (k < s.length && s[k].isWhitespace()) k++
            val quote = s.getOrNull(k); if (quote != '"' && quote != '\'') throw XmlRejected("unquoted attribute")
            val close = s.indexOf(quote, k + 1); if (close < 0) throw XmlRejected("unterminated attribute")
            if (close - k > limits.maxText) throw XmlRejected("attribute longer than ${limits.maxText}")
            attrs[an] = decode(s.substring(k + 1, close))
            j = close + 1
            if (attrs.size > 256) throw XmlRejected("too many attributes")
        }
        val self = s[j - 2] == '/' && s[j - 1] == '>'
        if (++elements > limits.maxElements) throw XmlRejected("more than ${limits.maxElements} elements")
        if (!self) { if (++depth > limits.maxDepth) throw XmlRejected("nesting deeper than ${limits.maxDepth}"); stack.addLast(name) }
        i = j
        f(Event.Start(name, attrs, self))
        if (self) f(Event.End(name))
    }

    private fun decode(t: String): String {
        if ('&' !in t) return t
        val b = StringBuilder(t.length)
        var k = 0
        while (k < t.length) {
            val c = t[k]
            if (c != '&') { b.append(c); k++; continue }
            val semi = t.indexOf(';', k); if (semi < 0 || semi - k > 12) throw XmlRejected("bad entity")
            val ent = t.substring(k + 1, semi)
            when {
                ent == "amp" -> b.append('&'); ent == "lt" -> b.append('<'); ent == "gt" -> b.append('>')
                ent == "quot" -> b.append('"'); ent == "apos" -> b.append('\'')
                ent.startsWith("#x") -> b.appendCodePoint(ent.substring(2).toInt(16))
                ent.startsWith("#") -> b.appendCodePoint(ent.substring(1).toInt())
                else -> throw XmlRejected("undeclared entity &$ent;")
            }
            k = semi + 1
        }
        return b.toString()
    }
}
