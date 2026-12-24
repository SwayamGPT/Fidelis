package com.fidelis.stream

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** How the fake network behaves for one source (spec §5). */
data class FakeBehavior(
    /** Bytes per second; null = as fast as possible. */
    val bytesPerSecond: Long? = null,
    val jitterMs: Int = 0,
    /** Every [stallEveryBlocks] blocks, pause [stallMs]. */
    val stallEveryBlocks: Int = 0,
    val stallMs: Long = 0,
    /** Deliver blocks in a shuffled order inside windows of this many blocks. */
    val outOfOrderWindow: Int = 1,
    /** Probability a block is skipped on a pass (it is fetched again later). */
    val missingProbability: Double = 0.0,
    /** Probability a delivered block is corrupt (refused when the source has an integrity check). */
    val corruptProbability: Double = 0.0,
    /** After this many delivered blocks the peer disconnects. */
    val disconnectAfterBlocks: Int? = null,
    /** True: the source is gone for good (SourceUnavailable). False: it reconnects after [stallMs]. */
    val disconnectPermanent: Boolean = true,
    /** After this many blocks, the resource changes (different bytes, new metadata). */
    val changeAfterBlocks: Int? = null,
    /** The source has a block-level integrity check (like torrent pieces). */
    val integrity: Boolean = false,
    val seed: Long = 1,
)

/**
 * A deterministic fake provider for the streaming contract tests. Content of a ref is a pure function
 * of (ref, version), so tests can check every delivered byte.
 */
class FakeStreamProvider(
    override val name: String = "fake",
    override val supportsRing: Boolean = true,
    private val label: String = "test",
) : StreamProvider {
    data class Source(val size: Long, val behavior: FakeBehavior = FakeBehavior(), val bitrateBps: Long? = 1_411_200, val content: ByteArray? = null)

    val sources = ConcurrentHashMap<String, Source>()
    private val versions = ConcurrentHashMap<String, Int>()
    val starts = AtomicInteger()
    val transfers = ConcurrentHashMap.newKeySet<FakeTransfer>()
    /** Blocks committed per ref (for "no network on replay" checks). */
    val delivered = ConcurrentHashMap<String, AtomicInteger>()

    fun add(ref: String, size: Long, behavior: FakeBehavior = FakeBehavior(), bitrateBps: Long? = 1_411_200) {
        sources[ref] = Source(size, behavior, bitrateBps)
    }

    fun version(ref: String) = versions[ref] ?: 0

    /** A source serving exactly [content] (a real audio file for playback tests). */
    fun addContent(ref: String, content: ByteArray, behavior: FakeBehavior = FakeBehavior(), bitrateBps: Long? = 1_411_200) {
        sources[ref] = Source(content.size.toLong(), behavior, bitrateBps, content)
    }

    /** The true content byte at [pos] of [ref] in [version]. */
    fun byteAt(ref: String, pos: Long, version: Int = version(ref)): Byte {
        sources[ref]?.content?.let { return it[pos.toInt()] }
        var x = pos * 0x9E3779B97F4A7C15uL.toLong() + ref.hashCode() * 31L + version * 0x632BE59BD9B4E019L
        x = x xor (x ushr 29); x *= -0x4b47d5b1b8d4c3a5L; x = x xor (x ushr 32)
        return x.toByte()
    }

    fun blockOf(ref: String, index: Int, blockSize: Int, size: Long, version: Int = version(ref)): ByteArray {
        val start = index.toLong() * blockSize
        val n = minOf(blockSize.toLong(), size - start).toInt()
        return ByteArray(n) { byteAt(ref, start + it, version) }
    }

    override fun describe(ref: String): SourceDescription {
        val s = sources[ref] ?: throw StreamUnavailableException("no such source $ref")
        return SourceDescription(SourceKey(name, ref), s.size, mapOf("v" to version(ref).toString()), s.bitrateBps)
    }

    private val integrityRefs = ConcurrentHashMap<String, Boolean>()
    @Volatile private var lastRefForVerify: String? = null

    override fun verifyBlock(index: Int, bytes: ByteArray): Boolean? {
        // One integrity-checked ref at a time is enough for the tests that use it.
        val ref = lastRefForVerify ?: return null
        val s = sources[ref] ?: return null
        if (!s.behavior.integrity) return null
        return bytes.contentEquals(blockOf(ref, index, blockSizeFor[ref] ?: return null, s.size))
    }
    private val blockSizeFor = ConcurrentHashMap<String, Int>()

    override fun completionLabel() = label

    override fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer {
        val s = sources[ref] ?: throw StreamUnavailableException("no such source $ref")
        starts.incrementAndGet()
        blockSizeFor[ref] = writer.blockSize
        if (s.behavior.integrity) lastRefForVerify = ref
        val t = FakeTransfer(ref, s, writer, (fromOffset / writer.blockSize).toInt(), desc.metadata["v"]?.toInt() ?: 0)
        transfers += t
        t.thread.start()
        return t
    }

    inner class FakeTransfer(val ref: String, val s: Source, val w: BlockWriter, startBlock: Int, val version: Int) : Transfer {
        @Volatile var cancelled = false
        @Volatile var aimBlock = startBlock
        private val rnd = Random(s.behavior.seed xor ref.hashCode().toLong())
        var deliveredCount = 0
        val thread = Thread({ run() }, "fake-transfer-$ref").apply { isDaemon = true }

        override fun aim(offset: Long) { aimBlock = (offset / w.blockSize).toInt() }
        override fun cancel() { cancelled = true; thread.interrupt() }
        override fun join(timeoutMs: Long): Boolean { thread.join(timeoutMs); return !thread.isAlive }

        private fun sleep(ms: Long): Boolean = try { if (ms > 0) Thread.sleep(ms); !cancelled } catch (e: InterruptedException) { false }

        private fun run() {
            val b = s.behavior
            var v = version
            try {
                while (!cancelled) {
                    val first = w.missingFrom(aimBlock)
                    if (first == null) {
                        if (w.finished) return
                        if (!sleep(5)) return // a full ring window: wait for the reader to move on
                        continue
                    }
                    val window = (0 until b.outOfOrderWindow).map { first + it }.filter { it < w.blockCount }.shuffled(rnd)
                    for (i in window) {
                        if (cancelled) return
                        if (b.missingProbability > 0 && rnd.nextDouble() < b.missingProbability) continue
                        if (b.disconnectAfterBlocks != null && deliveredCount >= b.disconnectAfterBlocks) {
                            if (b.disconnectPermanent) { w.unavailable("peer disconnected"); return }
                            if (!sleep(b.stallMs)) return
                            deliveredCount = 0
                        }
                        if (b.changeAfterBlocks != null && deliveredCount >= b.changeAfterBlocks && v == version) {
                            versions[ref] = version + 1; v = version + 1
                            w.unavailable("the source changed") // the provider detects it on its next attempt (C3)
                            return
                        }
                        var bytes = blockOf(ref, i, w.blockSize, s.size, v)
                        if (b.corruptProbability > 0 && rnd.nextDouble() < b.corruptProbability) bytes = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
                        b.bytesPerSecond?.let { if (!sleep(bytes.size * 1000L / it)) return }
                        if (b.jitterMs > 0 && !sleep(rnd.nextLong(b.jitterMs.toLong() + 1))) return
                        if (w.commit(i, bytes)) { delivered.getOrPut(ref) { AtomicInteger() }.incrementAndGet(); deliveredCount++ }
                        if (b.stallEveryBlocks > 0 && deliveredCount > 0 && deliveredCount % b.stallEveryBlocks == 0 && !sleep(b.stallMs)) return
                    }
                }
            } finally { transfers -= this }
        }
    }
}
