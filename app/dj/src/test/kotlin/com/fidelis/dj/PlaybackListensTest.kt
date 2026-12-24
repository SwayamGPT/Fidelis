package com.fidelis.dj

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackListensTest {
    @Test fun player_events_become_listens_with_the_right_signals() {
        val x = Fixture()
        val ids = (0 until 4).map { x.add("T$it", "A$it") }
        val p = PlaybackListens(ListenTracker(x.store, "phone", { true }, { x.now }), { id -> id.toLong().let { Resolved(it, it, null) } }, { it.run() })
        p.queueSet(startId = "${ids[1]}", shuffle = false, context = "album:9")
        p.trackChanged("${ids[1]}", 200_000, "BIT_PERFECT")   // the user's pick
        p.trackChanged("${ids[2]}", 200_000, null)            // played to its end, the queue continues
        p.position(20_000); p.userSkipped()
        p.trackChanged("${ids[3]}", 200_000, null)            // skipped at 20 s
        p.position(90_000); p.interrupted()                   // headphones unplugged
        p.queueSet(startId = "${ids[0]}", shuffle = true, djSession = "s9")
        p.trackChanged("${ids[0]}", 200_000, null); p.trackChanged("${ids[1]}", 200_000, null); p.position(30_000); p.userStopped()
        val h = x.store.history()
        assertEquals(listOf(ids[1], ids[2], ids[3], ids[0], ids[1]), h.map { it.recordingId })
        assertEquals(listOf(Ended.COMPLETED_NATURAL, Ended.SKIPPED, Ended.INTERRUPTED, Ended.COMPLETED_NATURAL, Ended.STOPPED_BY_USER), h.map { it.ended })
        assertEquals(listOf(ChosenBy.USER, ChosenBy.QUEUE, ChosenBy.QUEUE, ChosenBy.USER, ChosenBy.DJ), h.map { it.chosenBy })
        assertEquals(listOf(200_000L, 20_000L, 90_000L, 200_000L, 30_000L), h.map { it.msPlayed })
    }
}
