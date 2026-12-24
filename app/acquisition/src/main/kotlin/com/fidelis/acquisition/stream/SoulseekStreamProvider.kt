package com.fidelis.acquisition.stream

import com.fidelis.codec.flac.ByteSource
import com.fidelis.soulseek.Download
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.soulseek.StreamReceiver
import com.fidelis.soulseek.TransferState
import com.fidelis.stream.BlockWriter
import com.fidelis.stream.SourceDescription
import com.fidelis.stream.SourceKey
import com.fidelis.stream.StreamProvider
import com.fidelis.stream.StreamUnavailableException
import com.fidelis.stream.Transfer
import com.fidelis.stream.TransferInfo

/**
 * Soulseek streaming (spec §6, gate 3): a normal Soulseek transfer, but bytes go into the stream cache
 * as whole blocks. Identity is best-effort (C3): user + path + size + the search result's metadata.
 *
 * - **Seeking ahead** restarts the transfer at the aimed block (the protocol's resume offset). A restart
 *   can cost the upload slot, so a seek first waits when the data would arrive within [waitAheadSeconds]
 *   at the current rate, and the note warns when a restart re-queues.
 * - **Gaps** left by restarts are fetched afterwards (Save to library needs the whole file, including
 *   the prefix before a seek).
 * - **A queued sender** shows "Waiting for the sender (#n in queue)".
 * - **A lost peer** makes the source unavailable (Retry, or other peers offered as separate sources).
 * - **Completion** needs a full decode check: Soulseek has no source checksum (C4).
 */
class SoulseekStreamProvider(
    private val client: () -> SoulseekClient?,
    private val waitAheadSeconds: Double = 10.0,
    private val maxRestartsPerMinute: Int = 6,
    /** After a failure, how long a retry may go unanswered before the sender counts as gone. */
    private val retryAnswerMs: Long = 30_000,
) : StreamProvider {
    override val name = "soulseek"
    /** Peer transfers started (first starts and restarts), and bytes received: for tests and the stream info. */
    val transfersStarted = java.util.concurrent.atomic.AtomicInteger()
    val bytesReceived = java.util.concurrent.atomic.AtomicLong()
    /** Why each peer transfer started (diagnostics for the stream info and tests). */
    val startLog = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** A Soulseek file as found in a search result. */
    data class Ref(val user: String, val path: String, val size: Long, val bitrateKbps: Int? = null, val durationSec: Int? = null) {
        fun encode() = listOf(user, path, size.toString(), bitrateKbps?.toString() ?: "", durationSec?.toString() ?: "").joinToString("\u001F")
        companion object {
            fun decode(s: String): Ref {
                val p = s.split('\u001F')
                require(p.size == 5) { "not a Soulseek stream reference" }
                return Ref(p[0], p[1], p[2].toLong(), p[3].toIntOrNull(), p[4].toIntOrNull())
            }
        }
    }

    override fun describe(ref: String): SourceDescription {
        val r = Ref.decode(ref)
        val meta = buildMap { r.bitrateKbps?.let { put("bitrate", it.toString()) }; r.durationSec?.let { put("duration", it.toString()) } }
        val bps = r.bitrateKbps?.let { it * 1000L } ?: r.durationSec?.takeIf { it > 0 }?.let { r.size * 8 / it }
        return SourceDescription(SourceKey(name, "${r.user}\u0000${r.path}"), r.size, meta, bps)
    }

    override fun completionLabel() = "decode checked · source not verified"

    /** Soulseek has no source checksum: a complete file must decode fully (and match its own MD5, if FLAC). */
    override fun verifyComplete(content: ByteSource): Boolean = runCatching {
        val dec = com.fidelis.codec.flac.Decoders.open(content)
        dec.use { while (it.decodeFrame() != null) { /* every frame decodes */ }; it.md5Status != com.fidelis.codec.flac.Md5Status.MISMATCH }
    }.getOrDefault(false)

    override fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer {
        val c = client() ?: throw StreamUnavailableException("Soulseek is not connected")
        return SlskTransfer(c, Ref.decode(ref), writer, fromOffset)
    }

    private inner class SlskTransfer(private val c: SoulseekClient, private val r: Ref, private val w: BlockWriter, from: Long) : Transfer, TransferInfo {
        private val lock = Any()
        @Volatile private var cancelled = false
        @Volatile private var dl: Download? = null
        @Volatile private var aimBlock = (from / w.blockSize).toInt()
        @Volatile private var position = from
        @Volatile private var lastNote: String? = null
        @Volatile private var warning: Pair<String, Long>? = null
        @Volatile private var retryStartedAt = 0L
        @Volatile private var begunAt = 0L
        @Volatile private var requeues = 0
        /** Set by the receiver when it reached cached blocks: the next run starts here. */
        @Volatile private var skipTo: Int? = null
        private val restarts = ArrayDeque<Long>()
        private var rateStart = System.nanoTime(); private var rateBytes = 0L
        private val watcher = Thread({ watch() }, "slsk-stream-watch").apply { isDaemon = true }

        /** Assembles incoming bytes into whole blocks. */
        private inner class Receiver(private val start: Long) : StreamReceiver {
            private var block = (start / w.blockSize).toInt()
            private val startBlock = block
            private var buf = ByteArray(w.blockSize)
            private var filled = 0
            override fun startOffset() = start
            override fun accept(offset: Long, buf0: ByteArray, len: Int): Boolean {
                if (cancelled) return false
                var i = 0
                while (i < len) {
                    if (filled == 0 && block > startBlock) {
                        // Reached cached blocks: if a long stretch is already here, stop and restart after it
                        // rather than downloading it again (resuming a save, gaps after seeks).
                        val next = w.missingFrom(block)
                        if (next == null && w.finished) return false
                        if (next != null && next >= block + 4) { skipTo = next; return false }
                    }
                    val blockLen = blockLength(block)
                    val n = minOf(len - i, blockLen - filled)
                    System.arraycopy(buf0, i, buf, filled, n)
                    filled += n; i += n
                    if (filled == blockLen) {
                        w.commit(block, if (blockLen == buf.size) buf.copyOf() else buf.copyOf(blockLen))
                        block++; filled = 0
                    }
                }
                position = offset + len
                bytesReceived.addAndGet(len.toLong())
                synchronized(lock) { rateBytes += len }
                return !cancelled
            }
        }

        private fun blockLength(b: Int): Int = if (b == w.blockCount - 1) (r.size - b.toLong() * w.blockSize).toInt() else w.blockSize

        init { begin(aimBlock, "start"); watcher.start() }

        /** Starts (or restarts) the peer transfer at block [b]. */
        private fun begin(b: Int, why: String) {
            synchronized(lock) {
                if (cancelled) return
                val now = System.nanoTime()
                while (restarts.isNotEmpty() && now - restarts.first() > 60_000_000_000L) restarts.removeFirst()
                restarts.addLast(now)
                position = b.toLong() * w.blockSize
                rateStart = now; rateBytes = 0
                begunAt = System.currentTimeMillis(); requeues = 0; skipTo = null
                transfersStarted.incrementAndGet(); startLog += "block $b: $why"
                dl = c.stream(r.user, r.path, r.size, Receiver(position))
            }
        }

        /**
         * Bytes per second since this run started; 0 (unknown) during the first second, when socket
         * buffers make the first chunks look much faster than the link.
         */
        private fun rate(): Double = synchronized(lock) { val s = (System.nanoTime() - rateStart) / 1e9; if (s < 1.0 || rateBytes == 0L) 0.0 else rateBytes / s }

        override fun aim(offset: Long) {
            val b = (offset / w.blockSize).toInt()
            aimBlock = b
            val first = w.missingFrom(b) ?: return
            if (first != b) return // the aimed block is here already; the gap after it is fetched in order
            val pos = position
            val d = dl
            val active = d != null && !d.state.terminal
            // Arriving soon in order: wait rather than risk losing the slot (spec §6).
            if (active && offset >= pos && d!!.state == TransferState.TRANSFERRING) {
                val r = rate()
                if (r > 0 && (offset - pos) / r <= waitAheadSeconds) return
            }
            restartAt(b)
        }

        private fun restartAt(b: Int) {
            val tooMany = synchronized(lock) { restarts.size >= maxRestartsPerMinute }
            if (tooMany) { warn("Seeking is limited: too many restarts with this sender"); return }
            val wasTransferring = dl?.state == TransferState.TRANSFERRING
            dl?.cancel()
            begin(b, "seek")
            if (wasTransferring) warn("Seeking here may put you back in the sender's queue")
        }

        /** Follows the peer transfer: queue notes, the end of a run (fetch gaps), loss. */
        private fun watch() {
            var lostCount = 0
            while (!cancelled) {
                try { Thread.sleep(200) } catch (_: InterruptedException) { return }
                val d = dl ?: continue
                when (d.state) {
                    TransferState.QUEUED_REMOTELY, TransferState.REQUESTED, TransferState.CONNECTING -> {
                        lastNote = if (d.state == TransferState.CONNECTING) "Connecting to the sender"
                            else d.placeInQueue?.let { "Waiting for the sender (#$it in queue)" } ?: "Waiting for the sender"
                        // A request the sender dropped (not in its queue, or no answer for 5 s): ask again.
                        val notQueued = d.placeInQueue == 0xFFFFFFFFL || (d.placeInQueue == null && System.currentTimeMillis() - begunAt > 5_000L * (requeues + 1))
                        if (d.state == TransferState.QUEUED_REMOTELY && notQueued && requeues < 3) { requeues++; c.requeue(d) }
                        // A retry after a failure that nobody answers: the sender is gone.
                        if (retryStartedAt > 0 && (d.placeInQueue == null || d.placeInQueue == 0xFFFFFFFFL) && System.currentTimeMillis() - retryStartedAt > retryAnswerMs) {
                            w.unavailable("The sender is not responding"); return
                        }
                    }
                    TransferState.TRANSFERRING -> { retryStartedAt = 0; lostCount = 0; if (lastNote?.startsWith("Waiting") == true || lastNote == "Connecting to the sender") lastNote = null }
                    TransferState.COMPLETED -> {
                        // This run reached the end of the file: fetch whatever is still missing (gaps).
                        val gap = w.missingFrom(0)
                        if (gap == null || w.finished) return
                        Thread.sleep(500) // let the sender finish its side of the last upload first
                        begin(gap, "gap")
                    }
                    TransferState.FAILED -> {
                        val why = d.error ?: "transfer failed"
                        if (why.startsWith("the file changed")) { w.unavailable(why); return }
                        // A stall or a dropped connection: try again a few times, then the source is gone.
                        if (++lostCount > 2 || why.contains("could not reach") || why.contains("offline")) { w.unavailable("The sender is unavailable: $why"); return }
                        retryStartedAt = System.currentTimeMillis()
                        w.missingFrom(aimBlock)?.let { begin(it, "retry after: $why") } ?: return
                    }
                    TransferState.CANCELLED -> skipTo?.let { b -> skipTo = null; begin(b, "skip cached blocks") }
                }
            }
        }

        private fun warn(text: String) { warning = text to System.currentTimeMillis() }

        /** A recent warning (10 s) wins over the queue status. */
        override fun note(): String? = warning?.takeIf { System.currentTimeMillis() - it.second < 10_000 }?.first ?: lastNote

        override fun cancel() { cancelled = true; dl?.cancel(); watcher.interrupt() }

        override fun join(timeoutMs: Long): Boolean {
            watcher.join(timeoutMs)
            return !watcher.isAlive
        }
    }
}
