package com.fidelis.library

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Who has a library file open (the player, the Soulseek uploader). A rewrite of a leased file is
 * deferred, because replacing an open file fails on Windows and would surprise a reader elsewhere.
 *
 * Leases never expire by time: a slow upload keeps its lease for as long as its owner lives.
 * [sweep] releases leases whose owner has ended without releasing (a bug, logged).
 */
class OpenFileRegistry(private val log: (String) -> Unit = {}) {
    /** Something that holds leases; [alive] is false once it has ended (a finished coroutine job, a closed session). */
    interface Owner { val name: String; val alive: Boolean }

    inner class Lease internal constructor(val id: Long, val path: String, val owner: Owner) : AutoCloseable {
        override fun close() { leases.remove(id) }
    }

    private val leases = ConcurrentHashMap<Long, Lease>()
    private val ids = AtomicLong()

    /** Use with `use { }` so the lease is released on success, error and cancellation alike. */
    fun acquire(path: String, owner: Owner): Lease = Lease(ids.incrementAndGet(), path, owner).also { leases[it.id] = it }

    fun isOpen(path: String): Boolean = leases.values.any { it.path == path }

    /** Releases every lease of [owner] (uploader shutdown, player release). */
    fun releaseAll(owner: Owner) { leases.values.removeIf { it.owner === owner } }

    /** Drops leases whose owner has ended without releasing them. */
    fun sweep(): Int {
        var n = 0
        leases.values.removeIf { l -> (!l.owner.alive).also { if (it) { n++; log("lease on ${l.path} by ${l.owner.name} was never released") } } }
        return n
    }

    val size: Int get() = leases.size
}
