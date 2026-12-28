package com.fidelis.dj

import java.util.concurrent.Executor

/**
 * The bridge from a player to [ListenTracker] (spec §9), shared by both apps. The app reports what the user
 * did and what the engine did; this decides `chosen_by` and `ended`:
 * - the track the user started a queue on is USER; the rest are QUEUE, SHUFFLE (shuffle on) or DJ (a DJ queue);
 * - a track change after the user pressed next/previous/jump ends the old track as SKIPPED; otherwise it
 *   played to its end (COMPLETED_NATURAL);
 * - stop or a new queue by the user ends it as STOPPED_BY_USER; a decoder error as ERROR; losing the output,
 *   audio focus or the app as INTERRUPTED (never feedback).
 * Library lookups and writes run on [io].
 */
data class Resolved(val recordingId: Long, val fileId: Long, val durationMs: Long?)

class PlaybackListens(
    private val tracker: ListenTracker,
    /** The library recording, file and length of a queue item id, or null for tracks outside the library (streams). */
    private val resolve: (String) -> Resolved?,
    private val io: Executor,
) {
    private var userStart: String? = null
    private var shuffle = false
    private var djSession: String? = null
    private var context: String? = null
    private var pending: Ended? = null
    private var positionMs = 0L
    private var current: String? = null

    /** A new queue: [startId] is the track the user chose (null when the queue just continues, e.g. restore). */
    @Synchronized fun queueSet(startId: String?, shuffle: Boolean, djSession: String? = null, context: String? = null) {
        if (current != null) end(Ended.STOPPED_BY_USER)
        userStart = startId; this.shuffle = shuffle; this.djSession = djSession; this.context = context ?: djSession?.let { "dj:$it" }
    }

    /** A DJ session that starts after the song playing now: that song's listen goes on untouched. */
    @Synchronized fun sessionAfterCurrent(djSession: String) { this.djSession = djSession; this.context = "dj:$djSession" }
    @Synchronized fun userSkipped() { pending = Ended.SKIPPED }
    @Synchronized fun userStopped() { if (current != null) end(Ended.STOPPED_BY_USER) }
    @Synchronized fun position(ms: Long) { positionMs = ms }
    @Synchronized fun userSought(fromMs: Long, toMs: Long) { io.execute { tracker.sought(fromMs, toMs) } }
    @Synchronized fun error() { if (current != null) end(Ended.ERROR) }
    @Synchronized fun interrupted() { if (current != null) end(Ended.INTERRUPTED) }
    /** The queue played to its end. */
    @Synchronized fun queueEnded(durationMs: Long?) { if (current != null) { positionMs = durationMs ?: positionMs; end(Ended.COMPLETED_NATURAL) } }

    @Synchronized fun trackChanged(id: String, durationMs: Long?, outputMode: String?) {
        if (current != null) end(pending ?: Ended.COMPLETED_NATURAL, finalPosition = if (pending == null) Long.MAX_VALUE else positionMs)
        pending = null; positionMs = 0
        current = id
        val chosen = when {
            id == userStart -> ChosenBy.USER.also { userStart = null }
            djSession != null -> ChosenBy.DJ
            shuffle -> ChosenBy.SHUFFLE
            else -> ChosenBy.QUEUE
        }
        val ctx = context
        io.execute { resolve(id)?.let { r -> tracker.started(r.recordingId, r.fileId, durationMs ?: r.durationMs, chosen, ctx, outputMode) } }
    }

    private fun end(reason: Ended, finalPosition: Long = positionMs) {
        val pos = finalPosition
        current = null; pending = null
        io.execute { tracker.finished(reason, if (pos == Long.MAX_VALUE) Long.MAX_VALUE else pos) }
    }
}
