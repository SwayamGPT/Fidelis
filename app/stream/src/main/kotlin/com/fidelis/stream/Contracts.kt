package com.fidelis.stream

import java.util.concurrent.CopyOnWriteArrayList

/*
 * The R1 streaming contracts (spec Part C, C1–C3). These types are frozen once gate 1 passes:
 * later gates extend implementations, never these signatures.
 */

/** Identifies a remote resource (C3). Two different keys are never merged, even if their audio is equal. */
data class SourceKey(val provider: String, val id: String) {
    /** Stable file-system name for the entry's folder. */
    val fileName: String get() = sha256Hex("$provider\u0000$id").take(32)
}

/**
 * What a provider reports about a source before and during transfer. Compared on every attempt:
 * a mismatch invalidates the entry (C3).
 */
data class SourceDescription(
    val key: SourceKey,
    val size: Long,
    /** Metadata that must stay equal for reuse (bitrate, length, ETag, md5, info-hash...). */
    val metadata: Map<String, String> = emptyMap(),
    /** Average audio bitrate in bits per second, if known. */
    val bitrateBps: Long? = null,
) {
    fun sameResourceAs(o: SourceDescription) = key == o.key && size == o.size && metadata == o.metadata
}

/** Cancellation scope (C1). Thread-safe and idempotent; children are cancelled with their parent. */
class CancellationToken private constructor(private val parent: CancellationToken?) {
    @Volatile private var cancelled = false
    private val callbacks = CopyOnWriteArrayList<() -> Unit>()
    private val children = CopyOnWriteArrayList<CancellationToken>()

    val isCancelled: Boolean get() = cancelled || (parent?.isCancelled ?: false)

    fun child(): CancellationToken {
        val c = CancellationToken(this)
        children += c
        if (isCancelled) c.cancel()
        return c
    }

    /** Registers [cb], run once on cancellation (immediately if already cancelled), outside any lock. */
    fun onCancel(cb: () -> Unit): AutoCloseable {
        callbacks += cb
        // Whoever removes the callback runs it: this call or cancel(), never both.
        if (isCancelled && callbacks.remove(cb)) cb()
        return AutoCloseable { callbacks.remove(cb) }
    }

    /**
     * Idempotent. Callbacks run on the caller's thread; they must not block. The list is iterated through its
     * own snapshot (never size-then-get, which raced with a read unregistering) and each callback is claimed
     * by removing it, so it runs exactly once.
     */
    fun cancel() {
        if (cancelled) return
        cancelled = true
        for (cb in callbacks) if (callbacks.remove(cb)) runCatching(cb)
        for (c in children) c.cancel()
    }

    companion object { fun root() = CancellationToken(null) }
}

/** Every read carries the lifetimes it belongs to (C1). */
class ReadContext(val sourceGeneration: Long, val readGeneration: Long, val cancellation: CancellationToken)

sealed interface ReadResult {
    /** [n] ≥ 1, except for a zero-length request (C1). */
    data class Bytes(val n: Int) : ReadResult
    data object Eof : ReadResult
    data object Cancelled : ReadResult
    /** This read exceeded its waiting budget (C2). Not a lost source. */
    data object Stalled : ReadResult
    /** The provider knows the resource has gone (C2). */
    data class Unavailable(val why: String) : ReadResult
    data class Integrity(val why: String) : ReadResult
}

/** A file that is still arriving (C1/C2). */
interface ProgressiveSource {
    val length: Long
    fun read(offset: Long, buf: ByteArray, off: Int, len: Int, ctx: ReadContext): ReadResult
}

enum class CloseMode { CANCEL_TRANSFER, KEEP_TRANSFER }

/** Controller-level stream state the engine shows (C2, C7). */
enum class SourceState { ACTIVE, RETRY_REQUIRED, SOURCE_UNAVAILABLE, INTEGRITY_FAILURE, COMPLETE }

data class StreamStatus(
    val key: SourceKey,
    val size: Long,
    /** Committed ranges as [start, endExclusive) byte pairs. */
    val bufferedRanges: List<LongRange>,
    /** Bytes ahead of the read position until the first missing byte (C6). */
    val bufferedAheadBytes: Long,
    /** Seconds of audio ahead of the playhead, when the bitrate is known (C6). */
    val bufferedAheadSeconds: Double?,
    val state: SourceState,
    val ring: Boolean,
    /** For a ring: the actual window it can hold, in seconds ahead/behind (C5). */
    val ringWindowSeconds: Pair<Double, Double>?,
    /** The playback position the "ahead" figures are measured from. */
    val playhead: Long = 0,
    /** What the provider is doing, for the UI ("Waiting for the sender (#3 in queue)"). */
    val note: String? = null,
) {
    /** Every byte from the playhead to the end of the file is here. */
    val bufferedToEnd: Boolean get() = playhead + bufferedAheadBytes >= size
}

/** One stream as the player sees it (spec §1). Obtained from [StreamController.open]. */
interface StreamHandle {
    val sourceGeneration: Long
    fun source(): ProgressiveSource
    /** The current read context; [newReadGeneration] invalidates it. */
    fun readContext(): ReadContext
    /** Abandons all reads of the current generation; the transfer continues (C1). */
    fun newReadGeneration(): ReadContext
    fun status(): StreamStatus
    /** Re-aims the transfer; an aim with an older epoch than the last applied one is ignored. */
    fun aim(offset: Long, seekEpoch: Long)
    /** Tells the cache where playback is (ring windows and "buffered ahead" are measured from here). */
    fun playhead(offset: Long)
    fun cancelTransfer()
    fun close(mode: CloseMode)
}

/** Writes blocks into a cache entry; refuses them once its ticket is revoked (C1). */
interface BlockWriter {
    /** Commits whole block [index]. Returns false if refused (revoked ticket, outside a ring window, bad block). */
    fun commit(index: Int, bytes: ByteArray): Boolean
    /**
     * The next block to fetch at or after [from], or null when nothing can be stored **right now**: the
     * file is complete, or a ring window is full until the reader moves on. Use [finished] to tell them
     * apart; never stop a transfer on null alone.
     */
    fun missingFrom(from: Int): Int?
    /** Every block is stored (never true for a ring, which ends only when its stream closes). */
    val finished: Boolean
    fun unavailable(why: String)
    /** The source changed (C3): never mixed, never completed; fetched again from scratch next time. */
    fun invalidate(why: String) = unavailable(why)
    fun integrityFailure(why: String)
    val blockSize: Int
    val blockCount: Int
}

/** Optional: a transfer that can describe what it is doing (queue position, restarts). */
interface TransferInfo { fun note(): String? }

/** A running transfer, owned by the controller (or a TransferOwner after KEEP_TRANSFER). */
interface Transfer {
    fun aim(offset: Long)
    fun cancel()
    /** Waits for the writer thread to stop (bounded by the caller). */
    fun join(timeoutMs: Long): Boolean
}

/**
 * A streaming provider (Soulseek, BitTorrent, Internet Archive; spec §1, §6). The controller turns a
 * provider's transfer into a [StreamHandle]; providers never touch the cache directly.
 */
interface StreamProvider {
    val name: String
    /** Describes [ref] now (size, metadata). Throws when the source is unreachable. */
    fun describe(ref: String): SourceDescription
    /** Starts fetching from [fromOffset] into [writer]. */
    fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer
    /** Source-level check for a complete block (torrent piece hash...), or null when there is none. */
    fun verifyBlock(index: Int, bytes: ByteArray): Boolean? = null
    /**
     * The completion rule for a full entry (C4 table): Archive md5, a Soulseek full decode check; true
     * for providers whose blocks were each verified (torrent pieces) or that have no check.
     */
    fun verifyComplete(content: com.fidelis.codec.flac.ByteSource): Boolean = true
    /** As [verifyComplete], for the source being completed (an Archive file's listed MD5). */
    fun verifyComplete(content: com.fidelis.codec.flac.ByteSource, desc: SourceDescription): Boolean = verifyComplete(content)
    /** Whether this provider can stream through a bounded ring (BitTorrent cannot: C5). */
    val supportsRing: Boolean get() = true
    /** The label for a complete entry (C4 table). */
    fun completionLabel(): String
    /** The label for one complete source, when it depends on the source (an Archive file with or without an MD5). */
    fun completionLabel(desc: SourceDescription): String = completionLabel()
}

class StreamRefusedException(message: String) : Exception(message)
class ReadCancelledException : java.io.InterruptedIOException("read cancelled (generation changed)")
class StreamStalledException : java.io.IOException("stream stalled")
class StreamUnavailableException(why: String) : java.io.IOException(why)
class StreamIntegrityException(why: String) : java.io.IOException(why)

internal fun sha256Hex(s: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun crc32c(b: ByteArray, off: Int = 0, len: Int = b.size): Int {
    val c = java.util.zip.CRC32C(); c.update(b, off, len); return c.value.toInt()
}

/**
 * A provider whose payload is owned elsewhere (BitTorrent: librqbit owns the bytes, C5). Reads go
 * straight to the owner and nothing is copied into the stream cache; the controller still accounts for
 * its size, leases it and evicts it (through [DirectGroup.remove], never by deleting files itself).
 * [StreamProvider.start] is not used for it.
 */
interface DirectStreamProvider : StreamProvider {
    /** Opens (or re-opens) the owned payload of [ref]. May block on the engine; never on the UI thread. */
    fun openGroup(ref: String, desc: SourceDescription): DirectGroup
}

/** The owned payload of one source (one torrent file). */
interface DirectGroup {
    fun openStream(): DirectStream
    /** Byte ranges that are present and verified (C7 labels: "pieces verified so far"). */
    fun ranges(): List<LongRange>
    val finished: Boolean
    /** Why the source is gone (removed, lost), or null. */
    fun lost(): String?
    /** A reader of the complete file for import, or null when not complete. */
    fun completedSource(): com.fidelis.codec.flac.ByteSource?
    /** Removes the payload through its owner (C8); deleted once no stream holds it. */
    fun remove()
}

interface DirectStream {
    /** Waits at most [timeoutMs]; a cancelled read copies nothing. */
    fun read(offset: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int, readId: Long): DirectRead
    fun cancelRead(readId: Long)
    /** Cancels pending reads first, then frees the stream (C8). */
    fun close()
}

sealed interface DirectRead {
    data class Bytes(val n: Int) : DirectRead
    data object Eof : DirectRead
    data object Timeout : DirectRead
    data object Cancelled : DirectRead
    data object Removed : DirectRead
}
