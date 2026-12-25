package com.fidelis.djmodel

import java.text.Normalizer

/** C13: the only three things the model produces. All are untrusted data. */
data class RequestConstraints(
    val bpmMin: Double? = null, val bpmMax: Double? = null,
    val energyMin: Double? = null, val energyMax: Double? = null,
    /** 0–1 of the normalised brightness range. */
    val brightness: Double? = null,
    /** 0–11 (C = 0). */
    val key: Int? = null,
    val minor: Boolean? = null,
)

data class DisplayText(val text: String)

data class Suggestion(val artist: String, val title: String?, val reason: String?)
data class DiscoverySuggestions(val items: List<Suggestion>)

class Rejected(why: String) : Exception(why)

/**
 * The strict parser (C13). Rejects: duplicate keys, nesting deeper than 3, unknown fields, NaN and Infinity,
 * numbers out of range, control characters other than the newline, text over its limit. Text is NFC-normalised.
 * Strings are never run, interpreted, or put into SQL, file paths or URLs (a search uses them only as a quoted
 * query parameter).
 */
object StrictParser {
    const val MAX_DEPTH = 3
    const val MAX_INPUT = 16 * 1024

    private fun parse(s: String): Map<String, Any?> {
        if (s.length > MAX_INPUT) throw Rejected("output too long")
        val v = try { com.fidelis.analysis.MiniJson.parse(s.trim()) } catch (e: Exception) { throw Rejected("not valid JSON: ${e.message}") }
        if (depth(v) > MAX_DEPTH) throw Rejected("nested too deeply")
        @Suppress("UNCHECKED_CAST")
        return v as? Map<String, Any?> ?: throw Rejected("not an object")
    }

    private fun depth(v: Any?): Int = when (v) {
        is Map<*, *> -> 1 + (v.values.maxOfOrNull { depth(it) } ?: 0)
        is List<*> -> 1 + (v.maxOfOrNull { depth(it) } ?: 0)
        else -> 0
    }

    private fun only(m: Map<String, Any?>, allowed: Set<String>) {
        val extra = m.keys - allowed
        if (extra.isNotEmpty()) throw Rejected("unknown fields: $extra")
    }

    private fun num(m: Map<String, Any?>, k: String, range: ClosedFloatingPointRange<Double>): Double? {
        val v = m[k] ?: return null
        val d = (v as? Number)?.toDouble() ?: throw Rejected("$k is not a number")
        if (!d.isFinite() || d !in range) throw Rejected("$k out of range: $d")
        return d
    }

    /** NFC; only the newline among control characters; at most [max] characters; null/blank → null. */
    fun text(v: Any?, field: String, max: Int): String? {
        if (v == null) return null
        val s = v as? String ?: throw Rejected("$field is not text")
        val n = Normalizer.normalize(s, Normalizer.Form.NFC)
        for (c in n) {
            if ((c.code < 0x20 && c != '\n') || c.code == 0x7f || c.code in 0x80..0x9f) throw Rejected("$field contains a control character")
            // Bidirectional overrides and invisible format characters could disguise what is shown.
            if (c.code in 0x200b..0x200f || c.code in 0x202a..0x202e || c.code in 0x2066..0x2069 || c.code == 0xfeff) throw Rejected("$field contains an invisible formatting character")
        }
        if (n.codePointCount(0, n.length) > max) throw Rejected("$field longer than $max")
        return n.trim().ifEmpty { null }
    }

    fun constraints(s: String): RequestConstraints {
        val m = parse(s)
        only(m, setOf("bpm_min", "bpm_max", "energy_min", "energy_max", "brightness", "key", "mode"))
        val key = m["key"]?.let { k ->
            val t = text(k, "key", 3) ?: return@let null
            KEYS.indexOf(t.uppercase()).takeIf { it >= 0 } ?: FLATS[t.uppercase()] ?: throw Rejected("unknown key $t")
        }
        val mode = text(m["mode"], "mode", 5)?.lowercase()?.also { if (it != "major" && it != "minor") throw Rejected("unknown mode $it") }
        val c = RequestConstraints(num(m, "bpm_min", 30.0..300.0), num(m, "bpm_max", 30.0..300.0), num(m, "energy_min", 0.0..100.0), num(m, "energy_max", 0.0..100.0),
            num(m, "brightness", 0.0..1.0), key, mode?.let { it == "minor" })
        if (c.bpmMin != null && c.bpmMax != null && c.bpmMin > c.bpmMax) throw Rejected("bpm_min above bpm_max")
        if (c.energyMin != null && c.energyMax != null && c.energyMin > c.energyMax) throw Rejected("energy_min above energy_max")
        return c
    }

    fun displayText(s: String): DisplayText {
        val m = parse(s)
        only(m, setOf("text"))
        return DisplayText(text(m["text"], "text", 280) ?: throw Rejected("empty text"))
    }

    fun suggestions(s: String): DiscoverySuggestions {
        val m = parse(s)
        only(m, setOf("items"))
        val items = m["items"] as? List<*> ?: throw Rejected("items is not a list")
        if (items.size > 10) throw Rejected("more than 10 items")
        return DiscoverySuggestions(items.map { i ->
            @Suppress("UNCHECKED_CAST") val o = i as? Map<String, Any?> ?: throw Rejected("an item is not an object")
            only(o, setOf("artist", "title", "reason"))
            Suggestion(text(o["artist"], "artist", 100) ?: throw Rejected("an item has no artist"), text(o["title"], "title", 150), text(o["reason"], "reason", 140))
        })
    }

    val KEYS = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    private val FLATS = mapOf("DB" to 1, "EB" to 3, "GB" to 6, "AB" to 8, "BB" to 10)
}

/** GBNF grammars forcing each schema (bounded, so even a weak model cannot run past the token limit). */
object Grammars {
    private const val WS = "ws ::= [ ]?\n"
    private const val NUM3 = "[0-9] | [1-9] [0-9] | [1-9] [0-9] [0-9]"

    /**
     * Any subset of the constraint fields, each at most once, in a fixed order (generated: after field k only
     * later fields may follow). A real model looped on a grammar that allowed repeats.
     */
    val constraints: String = run {
        val fields = listOf(
            "bpmmin" to "\"\\\"bpm_min\\\":\" ws n3", "bpmmax" to "\"\\\"bpm_max\\\":\" ws n3",
            "emin" to "\"\\\"energy_min\\\":\" ws n3", "emax" to "\"\\\"energy_max\\\":\" ws n3",
            "bright" to "\"\\\"brightness\\\":\" ws ( \"0\" | \"0.\" [0-9] [0-9]? | \"1\" )",
            "key" to "\"\\\"key\\\":\" ws \"\\\"\" [A-G] ( \"#\" | \"b\" )? \"\\\"\"",
            "mode" to "\"\\\"mode\\\":\" ws ( \"\\\"major\\\"\" | \"\\\"minor\\\"\" )")
        val b = StringBuilder()
        b.append("root ::= \"{\" ws ( ${fields.indices.joinToString(" | ") { "s$it" }} )? ws \"}\"\n")
        for ((i, f) in fields.withIndex()) {
            val later = (i + 1 until fields.size).joinToString(" | ") { "s$it" }
            b.append("s$i ::= ${f.first}" + (if (later.isEmpty()) "" else " ( ws \",\" ws ( $later ) )?") + "\n")
            b.append("${f.first} ::= ${f.second}\n")
        }
        b.append("n3 ::= $NUM3\n").append(WS)
        b.toString()
    }

    /** A short plain sentence (letters, digits, common punctuation; no markup characters). */
    val displayText: String = """
root ::= "{" ws "\"text\":" ws "\"" chars "\"" ws "}"
chars ::= char{1,240}
char ::= [A-Za-z0-9 ,.'!?;:()\-]
""".trimIndent() + "\n" + WS

    val suggestions: String = """
root ::= "{" ws "\"items\":" ws "[" ws ( item ( ws "," ws item ){0,9} )? ws "]" ws "}"
item ::= "{" ws "\"artist\":" ws str60 ( ws "," ws "\"title\":" ws str60 )? ( ws "," ws "\"reason\":" ws str60 )? ws "}"
str60 ::= "\"" char{1,60} "\""
char ::= [A-Za-z0-9 ,.'&!?()\-]
""".trimIndent() + "\n" + WS
}
