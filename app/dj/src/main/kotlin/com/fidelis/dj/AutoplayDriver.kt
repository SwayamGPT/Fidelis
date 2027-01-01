package com.fidelis.dj

import java.util.concurrent.Executor

/**
 * Autoplay in a player (shared by both apps): when the queue is about to run out, it appends songs picked by an
 * [Autoplay] run seeded by the queue's last songs; it learns from how each autoplay song ended, and after an early
 * skip it re-picks the autoplay songs still ahead. [T] is the app's queue item; [idOf] its id, which [resolve]
 * maps to a library recording (null for songs outside the library, such as streams).
 */
class AutoplayDriver<T>(
    private val store: DjStore,
    private val io: Executor,
    private val listens: PlaybackListens,
    private val resolve: (String) -> Long?,
    private val idOf: (T) -> String,
    /** The queue items for picks (songs that can no longer be found are left out). */
    private val itemsFor: (List<Pick>) -> List<T>,
    private val hour: () -> Int = { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) },
) {
    companion object {
        /** Top up when this many songs or fewer are left after the one playing. */
        const val LOW_WATER = 1
        const val EARLY_SKIP_MS = 30_000L

        /** Autoplay tops up only when it is on, repeat is off, the queue is not a DJ session, and it is running out. */
        fun shouldTopUp(enabled: Boolean, repeatOff: Boolean, djSession: String?, index: Int, size: Int): Boolean =
            enabled && repeatOff && djSession == null && index >= 0 && size - 1 - index <= LOW_WATER
    }

    private var run: Autoplay? = null
    /** Autoplay's items in the queue now: item id → recording. */
    private val added = LinkedHashMap<String, Long>()
    @Volatile private var busy = false
    @Volatile var reasons: Map<String, String> = emptyMap(); private set

    /** The user set a new queue: a new run starts from its end. */
    @Synchronized fun reset() { run = null; added.clear(); reasons = emptyMap() }

    fun isAutoplay(id: String) = id in reasons

    init {
        val previous = listens.onEnded
        listens.onEnded = { id, ended, pos -> previous?.invoke(id, ended, pos); ended(id, ended, pos) }
    }

    /** On each track change. [queue] is the queue's item ids now; [append] adds items to the player's queue. */
    fun trackChanged(index: Int, queue: List<String>, enabled: Boolean, repeatOff: Boolean, djSession: String?, append: (List<T>) -> Unit) {
        if (!shouldTopUp(enabled, repeatOff, djSession, index, queue.size) || busy) return
        busy = true
        io.execute {
            try {
                val items = synchronized(this) {
                    val r = run ?: store.autoplay(queue.takeLast(5).mapNotNull(resolve), queue.mapNotNull(resolve),
                        java.util.UUID.randomUUID().toString(), hour()).also { run = it }
                    toItems(r.next())
                }
                if (items.isNotEmpty()) append(items)
            } finally { busy = false }
        }
    }

    private fun toItems(picks: List<Pick>): List<T> {
        val items = itemsFor(picks)
        val byRecording = picks.associateBy { it.track.recordingId }
        val r = HashMap(reasons)
        for (item in items) {
            val id = idOf(item); val rec = resolve(id) ?: continue
            added[id] = rec
            byRecording[rec]?.reasons?.firstOrNull()?.let { r[id] = it.text }
        }
        reasons = r
        listens.autoplayAdded(items.map(idOf))
        return items
    }

    /** Set by the app: the queue's item ids after the one playing, and how to swap the autoplay songs among them. */
    @Volatile var upcoming: () -> List<String> = { emptyList() }
    @Volatile var replaceUpcoming: (remove: Set<String>, add: List<T>) -> Unit = { _, _ -> }

    private fun ended(id: String, how: Ended, positionMs: Long) {
        val rec = synchronized(this) { added[id] } ?: return
        val r = run ?: return
        when {
            how == Ended.COMPLETED_NATURAL -> synchronized(this) { r.completed(rec) }
            how == Ended.SKIPPED && positionMs < EARLY_SKIP_MS -> {
                val ahead = upcoming().filter { it in added }
                val swap = synchronized(this) {
                    r.skippedEarly(rec)
                    r.forget(ahead.mapNotNull { added[it] })
                    ahead.forEach { added.remove(it) }
                    reasons = reasons - ahead.toSet()
                    if (ahead.isEmpty()) emptyList() else toItems(r.next(ahead.size))
                }
                if (ahead.isNotEmpty()) replaceUpcoming(ahead.toSet(), swap)
            }
        }
    }
}
