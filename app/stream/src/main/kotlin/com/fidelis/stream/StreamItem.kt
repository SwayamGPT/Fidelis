package com.fidelis.stream

import com.fidelis.playback.QueueItem
import com.fidelis.playback.StreamCondition
import com.fidelis.playback.StreamingSource
import java.util.concurrent.Executors

/**
 * A streamed track as the playback engine sees it (spec §4, C6, C7). Opening the source (a network
 * `describe`) runs on a background thread, so the engine's calls never block: until it is open,
 * [canOpen] is false and the engine waits in BUFFERING.
 */
class StreamItem(
    private val controller: StreamController,
    val provider: String,
    val ref: String,
    private val resources: ResourceManager? = null,
    /** The header region that must be here before the decoder opens (C9: no wait for trailing tags). */
    private val headerBytes: Long = 256 * 1024,
) : StreamingSource {
    private val lock = Any()
    @Volatile private var handle: StreamHandle? = null
    @Volatile private var adaptive: AdaptiveBuffer? = null
    @Volatile private var opening = false
    @Volatile private var failure: String? = null
    private val id = "$provider:$ref#${System.identityHashCode(this)}"

    fun queueItem(id: String, title: String, artist: String = "", album: String = "") =
        QueueItem(id, title, artist, album, stream = this) {
            val h = handle ?: throw StreamUnavailableException("the stream is not open yet")
            ProgressiveByteSource(h, onStall = { adaptive?.stalled() })
        }

    /** The open handle, if any (for status and Save to library). */
    fun handleOrNull(): StreamHandle? = handle

    private fun ensureOpening() {
        synchronized(lock) {
            if (handle != null || opening || failure != null) return
            opening = true
        }
        OPENER.execute {
            try {
                val h = controller.open(provider, ref, Role.CURRENT_OR_NEXT)
                synchronized(lock) {
                    handle = h
                    adaptive = AdaptiveBuffer(h.status().let { controller.entry(it.key)?.desc?.bitrateBps })
                }
                resources?.register(id) { headroom() }
            } catch (t: Throwable) {
                failure = t.message ?: t.toString()
            } finally { opening = false }
        }
    }

    @Volatile private var headerNeeded: Long? = null

    /** The header is here (C9: only what decoding needs, found from the container's own structure). */
    override fun canOpen(): Boolean {
        ensureOpening()
        val h = handle ?: return false
        val st = h.status()
        if (st.state == SourceState.COMPLETE) return true
        val first = st.bufferedRanges.firstOrNull()?.takeIf { it.first == 0L } ?: return false
        val have = first.last + 1
        val need = headerNeeded ?: HeaderProbe.needed(have, st.size, headerBytes) { off, len -> readPrefix(h, off, len) }
            ?.also { headerNeeded = it }
        return need != null && have >= need
    }

    /** Reads bytes that are already committed (never waits: the probe only asks for present bytes). */
    private fun readPrefix(h: StreamHandle, off: Long, len: Int): ByteArray {
        val b = ByteArray(len)
        var got = 0
        while (got < len) {
            when (val r = h.source().read(off + got, b, got, len - got, h.readContext())) {
                is ReadResult.Bytes -> got += r.n
                else -> throw StreamUnavailableException("header bytes not readable: $r")
            }
        }
        return b
    }

    override fun headroom(engineSeconds: Double): Double {
        val h = handle ?: return 0.0
        val st = h.status()
        if (st.state == SourceState.COMPLETE) return Double.POSITIVE_INFINITY
        val a = adaptive ?: return 0.0
        noteProgress(st)
        if (st.bufferedToEnd) return Double.POSITIVE_INFINITY // up to the end of the file is as ready as it gets
        val r = st.bufferedAheadSeconds?.let { (it + engineSeconds) / a.targetSeconds() }
            ?: ((st.bufferedAheadBytes.toDouble() / a.targetBytes()) + engineSeconds / a.targetSeconds())
        if (r >= 1.0) { if (!playing) { playing = true; a.started() } }
        else if (playing && st.bufferedAheadBytes == 0L) { playing = false; a.rebuffered() } // ran dry: a rebuffer
        return r
    }

    private var lastTotal = -1L
    @Volatile private var lastProgressNs = System.nanoTime()

    /** Feeds the adaptive buffer and notes when bytes last arrived. */
    private fun noteProgress(st: StreamStatus) {
        val total = st.bufferedRanges.sumOf { it.last - it.first + 1 }
        adaptive?.sample(total)
        if (total != lastTotal) { lastTotal = total; lastProgressNs = System.nanoTime() }
    }

    override fun condition(): StreamCondition {
        if (failure != null) return StreamCondition.UNAVAILABLE
        val h = handle ?: return StreamCondition.ACTIVE
        val st = h.status()
        noteProgress(st)
        return when (st.state) {
            // No bytes for 3 × the progress timeout: the same as three stalls (C2), even when no read is
            // waiting (e.g. before playback starts). The transfer keeps going.
            SourceState.ACTIVE -> if (!st.bufferedToEnd && System.nanoTime() - lastProgressNs > 3 * controller.policy.progressTimeoutNanos)
                StreamCondition.RETRY_REQUIRED else StreamCondition.ACTIVE
            SourceState.RETRY_REQUIRED -> StreamCondition.RETRY_REQUIRED
            SourceState.SOURCE_UNAVAILABLE -> StreamCondition.UNAVAILABLE
            SourceState.INTEGRITY_FAILURE -> StreamCondition.INTEGRITY_FAILURE
            SourceState.COMPLETE -> StreamCondition.COMPLETE
        }
    }

    @Volatile private var playing = false

    override fun abandonReads() { handle?.newReadGeneration(); playing = false; adaptive?.seeked() }

    override fun prefetch() = ensureOpening()

    override fun retry() {
        closeHandle()
        headerNeeded = null
        failure = null
        ensureOpening()
    }

    override fun release() { closeHandle() }

    private fun closeHandle() {
        val h = synchronized(lock) { handle.also { handle = null; adaptive = null } }
        resources?.unregister(id)
        h?.close(CloseMode.CANCEL_TRANSFER)
    }

    companion object {
        private val OPENER = Executors.newCachedThreadPool { r -> Thread(r, "fidelis-stream-open").apply { isDaemon = true } }
    }
}
