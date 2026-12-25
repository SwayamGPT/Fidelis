package com.fidelis.stream

import java.nio.file.Files
import kotlin.test.assertTrue
import kotlin.test.fail

/** Small blocks and short timers so contract tests run fast. */
fun testPolicy(quota: Long = 1L shl 20, reservedMin: Long = 256L shl 10) = CachePolicy(
    blockSize = 4096,
    quotaBytes = quota,
    reservedMinBytes = reservedMin,
    checkpointBytes = 16 * 1024,
    checkpointNanos = 20_000_000,
    compactionNanos = 50_000_000,
    progressTimeoutNanos = 300_000_000,
    readDeadlineNanos = 2_000_000_000,
    maxCopyBytes = 16 * 1024,
    ringAllowanceBytes = 128L * 1024,
    maxRingBytes = 64L * 1024,
    maxRings = 2,
    diskMarginBytes = 0,
    writerJoinMs = 5_000,
)

fun tempRoot(): String = Files.createTempDirectory("fidelis-stream").toString()

/** Reads [h] whole through its current context, retrying Stalled; fails on anything else. */
fun readAll(h: StreamHandle, chunk: Int = 3000, timeoutMs: Long = 20_000): ByteArray {
    val out = ByteArray(h.source().length.toInt())
    var pos = 0L
    val deadline = System.currentTimeMillis() + timeoutMs
    while (pos < out.size) {
        if (System.currentTimeMillis() > deadline) fail("readAll timed out at $pos/${out.size}")
        h.playhead(pos)
        when (val r = h.source().read(pos, out, pos.toInt(), minOf(chunk, out.size - pos.toInt()), h.readContext())) {
            is ReadResult.Bytes -> { assertTrue(r.n >= 1); pos += r.n }
            ReadResult.Stalled -> {}
            else -> fail("unexpected $r at $pos")
        }
    }
    return out
}

fun expected(p: FakeStreamProvider, ref: String, size: Long, version: Int = p.version(ref)) = ByteArray(size.toInt()) { p.byteAt(ref, it.toLong(), version) }

fun waitUntil(timeoutMs: Long = 10_000, what: String = "condition", state: () -> String = { "" }, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        if (System.currentTimeMillis() > end) {
            // A rare Windows-only start-up stall: say where every thread was, so the next one can be diagnosed.
            val dump = Thread.getAllStackTraces().entries.filter { it.key.isAlive }.sortedBy { it.key.name }.joinToString("\n") { (t, st) ->
                "  thread \"${t.name}\" ${t.state}" + st.take(14).joinToString("") { "\n      at $it" } }
            fail("timed out waiting for $what ${state()}\n$dump")
        }
        Thread.sleep(5)
    }
}

    /** Every thread with its locks where the JVM offers them (java.lang.management), stacks otherwise (Android). */
fun threadDump(): String = runCatching {
    val f = Class.forName("java.lang.management.ManagementFactory")
    val bean = f.getMethod("getThreadMXBean").invoke(null)
    val infos = bean.javaClass.getMethod("dumpAllThreads", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(bean, true, true) as Array<*>
    infos.joinToString("\n") { it.toString() }
}.getOrElse {
    Thread.getAllStackTraces().entries.joinToString("\n") { (t, st) -> "\"${t.name}\" ${t.state}" + st.joinToString("") { "\n    at $it" } }
}
