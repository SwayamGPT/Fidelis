package com.fidelis.library.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LrcTest {
    @Test fun parsesTimesMultipleTagsOffsetAndMetadata() {
        val l = Lrc.parse("""
            [ar:Artist]
            [ti:Song]
            [offset:+500]
            [00:12.00]First line
            [00:17.20][01:02.5]Chorus
            [00:21.123]Third
        """.trimIndent())
        assertTrue(l.synced)
        assertEquals(listOf(11500L, 16700L, 20623L, 62000L), l.lines.map { it.startMs })
        assertEquals(listOf("First line", "Chorus", "Third", "Chorus"), l.lines.map { it.text })
    }

    @Test fun lineLookupFollowsThePosition() {
        val l = Lrc.parse("[00:01.00]a\n[00:03.00]b\n[00:05.00]c")
        assertEquals(-1, l.lineAt(500)); assertEquals(0, l.lineAt(1000)); assertEquals(0, l.lineAt(2999))
        assertEquals(1, l.lineAt(3000)); assertEquals(2, l.lineAt(99_000))
    }

    @Test fun enhancedWordTiming() {
        val l = Lrc.parse("[00:10.00]<00:10.00>Hello <00:10.50>bright <00:11.20>world")
        val line = l.lines.single()
        assertEquals("Hello bright world", line.text)
        assertEquals(listOf(10000L, 10500L, 11200L), line.words.map { it.startMs })
        assertEquals(1, l.wordAt(0, 10_900)); assertEquals(2, l.wordAt(0, 12_000))
    }

    @Test fun unsyncedTextAndEmbeddedTags() {
        val l = Lrc.parse("Just words\nNo times")
        assertFalse(l.synced); assertEquals(2, l.lines.size); assertEquals(-1, l.lineAt(5000))
        val f = LyricsFinder(null)
        assertEquals("embedded", f.embedded(mapOf("LYRICS" to listOf("[00:01.00]x")))!!.source)
        assertNull(f.embedded(emptyMap()))
        assertNull(f.lrclib("A", "B", null, null), "online lookup is off unless enabled")
    }

    @Test fun readsLrclibJson() {
        val f = LyricsFinder(null)
        assertEquals("[00:01.00]Hi \"there\"\n[00:02.00]é", f.jsonString("""{"id":1,"syncedLyrics":"[00:01.00]Hi \"there\"\n[00:02.00]\u00e9","plainLyrics":null}""", "syncedLyrics"))
        assertNull(f.jsonString("""{"syncedLyrics":null}""", "syncedLyrics"))
    }
}

class LyricsTimingTest {
    @org.junit.Test fun progressThroughLinesAndBreaks() {
        val l = Lrc.parse("[00:10.00]One\n[00:14.00]\n[00:30.00]Two <00:30.00>wo<00:31.00>rds")
        kotlin.test.assertEquals(0.5f, LyricsTiming.lineProgress(l, 0, 12_000), 0.001f)
        kotlin.test.assertEquals(0.5f, LyricsTiming.breakProgress(l, 1, 22_000), 0.001f)
        kotlin.test.assertEquals(1f, LyricsTiming.lineProgress(l, 2, 40_000), 0.001f)
        kotlin.test.assertEquals(0f, LyricsTiming.lineProgress(l, 0, 5_000), 0.001f)
        val w = Lrc.parse("[00:20.00]Word <00:21.00>by <00:22.00>word").lines.single().words
        kotlin.test.assertEquals(listOf("Word", "by", "word"), w.map { it.text }); kotlin.test.assertEquals(20_000L, w.first().startMs)
    }

    /** Extended LRC singer markers ("v1:") are not shown as lyrics. */
    @Test fun voiceMarkersAreStripped() {
        val l = Lrc.parse("[00:01.00]v1:Man, it's a crisis\n[00:02.00]v2: I'm a loser, babe\n[00:03.00]Plain line")
        kotlin.test.assertEquals(listOf("Man, it's a crisis", "I'm a loser, babe", "Plain line"), l.lines.map { it.text })
        kotlin.test.assertEquals(listOf("Only words"), Lrc.parse("v1:Only words").lines.map { it.text })
    }
}
