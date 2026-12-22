package com.fidelis.playback

import kotlin.random.Random

/**
 * Shuffle and queue edits as pure list operations (the engine applies them with
 * [PlaybackEngine.replaceQueue], keeping the playing track). Shuffle keeps the original order so
 * it can be restored when shuffle is turned off.
 */
object QueueOrder {
    /** [items] shuffled with [current] first (it keeps playing); everything else in random order. */
    fun shuffled(items: List<QueueItem>, current: Int, random: Random = Random.Default): List<QueueItem> {
        if (items.isEmpty()) return items
        val cur = items.getOrNull(current)
        val rest = items.filterIndexed { i, _ -> i != current }.shuffled(random)
        return listOfNotNull(cur) + rest
    }

    /** Back to [original] order, keeping items added or removed meanwhile. */
    fun unshuffled(original: List<QueueItem>, now: List<QueueItem>): List<QueueItem> {
        val present = now.map { it.id }.toSet()
        val kept = original.filter { it.id in present }
        val added = now.filter { n -> original.none { it.id == n.id } }
        return kept + added
    }

    fun move(items: List<QueueItem>, from: Int, to: Int): List<QueueItem> {
        if (from !in items.indices || to !in items.indices || from == to) return items
        val m = items.toMutableList(); val x = m.removeAt(from); m.add(to, x); return m
    }

    fun remove(items: List<QueueItem>, index: Int): List<QueueItem> = items.filterIndexed { i, _ -> i != index }

    /** Inserts [add] right after [current] ("Play next"). */
    fun playNext(items: List<QueueItem>, current: Int, add: List<QueueItem>): List<QueueItem> {
        val at = (current + 1).coerceIn(0, items.size)
        return items.take(at) + add + items.drop(at)
    }

    fun append(items: List<QueueItem>, add: List<QueueItem>): List<QueueItem> = items + add
}
