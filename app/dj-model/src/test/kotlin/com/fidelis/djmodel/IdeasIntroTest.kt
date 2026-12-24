package com.fidelis.djmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Gate 9: ideas (stages, budget, spacing, nothing sent when off) and intros (exclusive outputs, never waits). */
class IdeasIntroTest {
    private class FakeSearch(override val name: String, override val spacingMs: Long, val hits: Map<String, IdeaSearch.Found>) : IdeaSearch {
        val queries = ArrayList<String>()
        override fun search(query: String): IdeaSearch.Found? { queries += query; return hits.entries.firstOrNull { query.startsWith(it.key) }?.value }
    }

    @Test fun fifty_hallucinated_ideas_cost_at_most_five_spaced_searches() {
        var now = 0L
        val slsk = FakeSearch("soulseek", 5_000, mapOf("Real Band" to IdeaSearch.Found(canStream = true, canDownload = true, where = "Soulseek")))
        val checker = IdeaChecker(listOf(slsk), clock = { now }, sleep = { now += it })
        val ideas = (0 until 50).map { Suggestion(if (it == 0) "Real Band" else "Hallucinated $it", "Song $it", null) }
        val out = checker.check(ideas, online = true)
        assertEquals(5, slsk.queries.size)
        assertTrue(now >= 4 * 5_000, "spaced 5 s apart: $now ms")
        assertEquals(IdeaStage.SOURCE_AVAILABLE, out[0].stage); assertTrue(out[0].canPlay && out[0].canDownload)
        assertEquals(45, out.count { it.stage == IdeaStage.SUGGESTED_NOT_CHECKED }, "beyond the budget: not checked")
        assertEquals(4, out.count { it.stage == IdeaStage.SEARCHED_NOT_FOUND }, "searched and not found is said as such")
        assertTrue(out.drop(1).none { it.stage == IdeaStage.SOURCE_AVAILABLE }, "only stages actually reached")
        // A repeat within the day uses the earlier result (no new search).
        checker.check(ideas.take(1), online = true); assertEquals(5, slsk.queries.size)
    }

    @Test fun nothing_is_sent_with_online_ideas_off_and_found_is_not_available() {
        val s = FakeSearch("archive", 1_000, mapOf("Live Act" to IdeaSearch.Found(canStream = false, canDownload = false, where = "Internet Archive")))
        val c = IdeaChecker(listOf(s), clock = { 0 }, sleep = {})
        val off = c.check(listOf(Suggestion("Live Act", null, null)), online = false)
        assertEquals(0, s.queries.size); assertEquals(IdeaStage.SUGGESTED_NOT_CHECKED, off.single().stage)
        val on = c.check(listOf(Suggestion("Live Act", null, null)), online = true)
        assertEquals(IdeaStage.FOUND_IN_SEARCH, on.single().stage); assertTrue(!on.single().canPlay && !on.single().canDownload)
    }

    @Test fun spoken_intros_are_refused_on_exclusive_outputs_with_the_reason() {
        for (m in listOf("BIT_PERFECT", "DIRECT_USB", "EXCLUSIVE")) assertEquals(IntroPolicy.Decision.TextOnly(IntroPolicy.EXCLUSIVE_REASON), IntroPolicy.decide(m, true))
        assertEquals(IntroPolicy.Decision.TextOnly(IntroPolicy.NO_OFFLINE_VOICE), IntroPolicy.decide("MIXER", false))
        assertEquals(IntroPolicy.Decision.Speak, IntroPolicy.decide("MIXER", true))
    }

    @Test fun an_intro_not_ready_at_the_transition_is_skipped() {
        val slot = IntroSlot<ByteArray>()
        assertNull(slot.take("next"), "not synthesised yet: skipped, no wait")
        slot.prepared("other", ByteArray(1)); assertNull(slot.take("next"), "an intro for another track is never played")
        slot.prepared("next", ByteArray(3)); assertEquals(3, slot.take("next")!!.size); assertNull(slot.take("next"))
    }
}
