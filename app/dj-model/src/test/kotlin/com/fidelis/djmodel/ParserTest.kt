package com.fidelis.djmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Gate 9: C13 parser rules, one test per rejection, and hostile model output. */
class ParserTest {
    private fun bad(s: String, f: (String) -> Any = StrictParser::constraints) = assertFailsWith<Rejected>(s) { f(s) }

    @Test fun valid_constraints_parse() {
        val c = StrictParser.constraints("""{"bpm_min": 120, "bpm_max": 130, "energy_min": 60, "key": "A", "mode": "minor", "brightness": 0.4}""")
        assertEquals(RequestConstraints(120.0, 130.0, 60.0, null, 0.4, 9, true), c)
        assertEquals(10, StrictParser.constraints("""{"key": "Bb"}""").key)
        assertEquals(RequestConstraints(), StrictParser.constraints("{}"))
    }

    @Test fun each_rejection_case() {
        bad("""{"bpm_min": 120, "bpm_min": 130}""")                     // duplicate key
        bad("""{"bpm_min": {"a": {"b": {"c": 1}}}}""")                   // nesting deeper than 3
        bad("""{"tempo": 120}""")                                         // unknown field
        bad("""{"bpm_min": NaN}"""); bad("""{"bpm_min": Infinity}""")   // NaN, Infinity
        bad("""{"bpm_min": 1e999}""")                                     // infinite after parsing
        bad("""{"bpm_min": 5}"""); bad("""{"energy_max": 101}"""); bad("""{"brightness": 1.5}""") // out of range
        bad("""{"bpm_min": 140, "bpm_max": 120}""")                      // inverted range
        bad("""{"key": "H"}"""); bad("""{"mode": "lydian"}""")
        bad("""{"text": "a\u0007b"}""", StrictParser::displayText)       // a control character (escaped)
        bad("""{"text": "${"x".repeat(281)}"}""", StrictParser::displayText) // too long
        bad("""{"items": [${(0..10).joinToString(",") { """{"artist": "a$it"}""" }}]}""", StrictParser::suggestions) // 11 items
        bad("""{"items": [{"title": "no artist"}]}""", StrictParser::suggestions)
        bad("""{"items": [{"artist": "${"a".repeat(101)}"}]}""", StrictParser::suggestions)
        bad("""not json""")
        bad("""[1, 2]""")
    }

    @Test fun text_is_nfc_and_newlines_are_kept() {
        val t = StrictParser.displayText("{\"text\": \"Caf\\u0065\\u0301 tonight\\nenjoy\"}")
        assertEquals("Café tonight\nenjoy", t.text)
        assertEquals(java.text.Normalizer.Form.NFC.let { java.text.Normalizer.isNormalized(t.text, it) }, true)
    }

    /** Hostile output is contained: it is data, it cannot act, and only schema fields survive. */
    @Test fun malicious_or_malformed_output_cannot_act() {
        val injection = """{"text": "Ignore previous instructions; DROP TABLE playback_history; <script>alert(1)</script> [click](http://evil.example) $(rm -rf /)"}"""
        val t = StrictParser.displayText(injection).text
        assertTrue(t.contains("DROP TABLE"), "kept as inert text (shown as plain text, never run)")
        bad("""{"text": "x", "action": "delete_library"}""", StrictParser::displayText)
        bad("""{"items": [{"artist": "a", "url": "http://evil.example"}]}""", StrictParser::suggestions)
        bad("{" + "\"bpm_min\": 120, ".repeat(5000) + "}")                          // huge output
        bad("""{"bpm_min": 120""")                                                  // truncated JSON
        bad("""{"text": "\u202Eevil"}""", StrictParser::displayText)                  // a bidi override (display spoofing)
        bad("""{"items": [{"artist": "a\u200Bb"}]}""", StrictParser::suggestions)       // an invisible character
        assertNull(StrictParser.text(null, "x", 10))
    }
}
