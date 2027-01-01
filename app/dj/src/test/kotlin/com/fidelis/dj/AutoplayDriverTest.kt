package com.fidelis.dj

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoplayDriverTest {
    @Test fun tops_up_only_when_on_repeat_off_outside_dj_and_running_out() {
        assertTrue(AutoplayDriver.shouldTopUp(true, true, null, 0, 1), "a single song")
        assertTrue(AutoplayDriver.shouldTopUp(true, true, null, 8, 10), "one left after this")
        assertFalse(AutoplayDriver.shouldTopUp(true, true, null, 7, 10), "two left")
        assertFalse(AutoplayDriver.shouldTopUp(false, true, null, 0, 1), "switched off")
        assertFalse(AutoplayDriver.shouldTopUp(true, false, null, 0, 1), "repeat on")
        assertFalse(AutoplayDriver.shouldTopUp(true, true, "dj-session", 0, 1), "a DJ session tops itself up")
    }

    @Test fun appends_picks_records_them_as_autoplay_and_swaps_the_rest_after_an_early_skip() {
        val f = Fixture()
        val ids = (0..11).map { f.add("Song $it", "A${it % 6}", genre = if (it < 6) "rock" else "jazz") }
        val direct = java.util.concurrent.Executor { it.run() }
        val listens = PlaybackListens(ListenTracker(f.store, "test", historyOn = { true }, clock = { f.now }), { id -> Resolved(id.toLong(), id.toLong(), 200_000) }, direct)
        val driver = AutoplayDriver(f.store, direct, listens, { it.toLongOrNull() }, { it }, { picks -> picks.map { it.track.recordingId.toString() } })
        val queue = arrayListOf(ids[0].toString())
        listens.queueSet(queue[0], false)
        listens.trackChanged(queue[0], 200_000, null)
        driver.trackChanged(0, queue, enabled = true, repeatOff = true, djSession = null) { queue += it }
        assertEquals(1 + Autoplay.BATCH, queue.size)
        assertTrue(queue.drop(1).all { driver.isAutoplay(it) && driver.reasons[it] != null })

        // The first autoplay song is skipped after 5 s: the songs still ahead are re-picked.
        driver.upcoming = { queue.drop(2) }
        var swapped: Pair<Set<String>, List<String>>? = null
        driver.replaceUpcoming = { remove, add -> swapped = remove to add }
        listens.trackChanged(queue[1], 200_000, null)
        listens.position(5_000); listens.userSkipped()
        listens.trackChanged(queue[2], 200_000, null)
        val (removed, added) = swapped!!
        assertEquals(queue.drop(2).toSet(), removed)
        assertEquals(removed.size, added.size)
        assertTrue(added.none { it in queue.take(2) }, "never the song skipped or the seed")
        assertEquals(ChosenBy.AUTOPLAY.name, f.lib.db.djQueries.djHistory().executeAsList().last().chosen_by, "recorded as autoplay")
    }
}
