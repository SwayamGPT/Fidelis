package com.fidelis.torrent.stream

import com.fidelis.codec.flac.ByteSource
import com.fidelis.stream.BlockWriter
import com.fidelis.stream.SourceDescription
import com.fidelis.stream.SourceKey
import com.fidelis.stream.StreamProvider
import com.fidelis.stream.Transfer
import com.fidelis.stream.TransferInfo
import com.fidelis.torrent.discovery.SafeHttp
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.InetAddress

/**
 * Internet Archive streaming (spec §6 Archive, C9): the item's original file over HTTP, reusing the
 * Archive's documented download URLs and Fidelis' safe HTTP client (pinned DNS, manual redirects).
 *
 * | Response | Action |
 * |---|---|
 * | 206 whose Content-Range starts at the request and totals the known size | random access |
 * | 206 with a wrong start, total or length | rejected; the source is treated as changed |
 * | 200 to a Range request | sequential mode: the body is read **from byte 0**; bytes already cached are compared, never rewritten |
 * | 416 | the size is checked again; changed → invalid, else the range is clamped and tried once more |
 * | ETag or Last-Modified changed | the source is invalid |
 * | connection dropped mid-block | the partial block is discarded; retry from its start |
 * | any Content-Encoding but identity | rejected (every request asks for identity) |
 *
 * Integrity: the MD5 the item's metadata lists ("integrity checked"); without one, "unverified".
 */
class ArchiveStreamProvider(
    private val base: HttpUrl = "https://archive.org".toHttpUrl(),
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Tests only: a local fixture server counts as the configured host. */
    testLocal: Boolean = false,
    private val maxReconnects: Int = 5,
) : StreamProvider {
    override val name = "archive"
    private val http = SafeHttp(base.host, testLocal, resolver, timeoutSeconds = 30, userAgent = "Fidelis (+https://github.com/SwayamGPT/Fidelis)")
    /** Requests made (for tests and the stream info). */
    val requests = java.util.concurrent.atomic.AtomicInteger()

    /** One file of an Archive item, as its metadata lists it. */
    data class Ref(val identifier: String, val file: String, val size: Long, val md5: String?, val bitrateBps: Long? = null) {
        fun encode() = listOf(identifier, file, size.toString(), md5 ?: "", bitrateBps?.toString() ?: "").joinToString("\u001F")
        companion object {
            fun decode(s: String): Ref {
                val p = s.split('\u001F'); require(p.size == 5) { "not an Archive stream reference" }
                return Ref(p[0], p[1], p[2].toLong(), p[3].ifEmpty { null }, p[4].toLongOrNull())
            }
        }
    }

    fun url(r: Ref): HttpUrl = base.newBuilder().addPathSegment("download").addPathSegment(r.identifier).addPathSegments(r.file).build()

    override fun describe(ref: String): SourceDescription {
        val r = Ref.decode(ref)
        return SourceDescription(SourceKey(name, "${r.identifier}/${r.file}"), r.size, buildMap { put("size", r.size.toString()); r.md5?.let { put("md5", it) } }, r.bitrateBps)
    }

    override fun completionLabel() = "integrity checked (matches the Archive's listed MD5)"
    override fun completionLabel(desc: SourceDescription) =
        if (desc.metadata["md5"] != null) completionLabel() else "unverified (the Archive lists no checksum for this file)"

    /** The complete file must match the MD5 the Archive lists; without one it completes unverified. */
    override fun verifyComplete(content: ByteSource, desc: SourceDescription): Boolean {
        val want = desc.metadata["md5"] ?: return true
        val md = java.security.MessageDigest.getInstance("MD5")
        val buf = ByteArray(64 * 1024); var pos = 0L
        while (pos < content.length) {
            val n = content.read(pos, buf, 0, minOf(buf.size.toLong(), content.length - pos).toInt())
            if (n <= 0) return false
            md.update(buf, 0, n); pos += n
        }
        return md.digest().joinToString("") { "%02x".format(it) }.equals(want, ignoreCase = true)
    }
    override fun start(ref: String, desc: SourceDescription, writer: BlockWriter, fromOffset: Long): Transfer {
        return HttpTransfer(Ref.decode(ref), writer, (fromOffset / writer.blockSize).toInt())
    }

    private inner class HttpTransfer(private val r: Ref, private val w: BlockWriter, start: Int) : Transfer, TransferInfo {
        @Volatile private var cancelled = false
        @Volatile private var aimBlock = start
        @Volatile private var reaim = false
        @Volatile private var current: SafeHttp.Streamed? = null
        @Volatile private var sequential = false
        @Volatile private var note: String? = null
        private var etag: String? = null
        private var lastModified: String? = null
        private val thread = Thread({ run() }, "archive-stream").apply { isDaemon = true; start() }

        override fun note(): String? = note

        override fun aim(offset: Long) {
            aimBlock = (offset / w.blockSize).toInt()
            if (sequential) { note = "This server doesn't allow seeking ahead"; return }
            reaim = true
            current?.close() // the running request stops; the loop starts again at the aim
        }

        override fun cancel() { cancelled = true; current?.close(); thread.interrupt() }
        override fun join(timeoutMs: Long): Boolean { thread.join(timeoutMs); return !thread.isAlive }

        private fun invalid(why: String) { w.unavailable(why); cancelled = true }

        private fun blockLength(b: Int): Int = if (b == w.blockCount - 1) (r.size - b.toLong() * w.blockSize).toInt() else w.blockSize

        private fun run() {
            var failures = 0
            var clamped = false
            while (!cancelled) {
                val first = w.missingFrom(aimBlock) ?: if (w.finished) { note = null; return } else { sleep(20); continue }
                reaim = false
                val from = if (sequential) 0L else first.toLong() * w.blockSize
                val before = w.missingFrom(0)
                try {
                    requests.incrementAndGet()
                    val headers = buildMap {
                        put("Accept-Encoding", "identity")
                        if (from > 0 || !sequential) put("Range", "bytes=$from-")
                    }
                    val resp = http.open(url(r), headers)
                    current = resp
                    when (resp.use { handle(it, from, clamped) }) {
                        false -> return
                        null -> clamped = true // a 416: one more try
                        true -> { clamped = false; failures = 0 }
                    }
                } catch (e: IOException) {
                    if (cancelled) return
                    if (reaim) continue // a seek closed the request on purpose
                    // A dropped connection: the partial block was never committed; retry from its start.
                    val progressed = w.missingFrom(0) != before
                    if (!progressed && ++failures > maxReconnects) { note = "The Archive is not responding: ${e.message}"; sleep(2_000); failures = 0 }
                    else sleep(minOf(2_000L, 100L * failures))
                } finally { current = null }
            }
        }

        /**
         * Handles one response. Returns true to continue the loop, false to stop the transfer, or null
         * when a 416 was answered by clamping (one more try).
         */
        private fun handle(s: SafeHttp.Streamed, from: Long, alreadyClamped: Boolean): Boolean? {
            val enc = s.header("Content-Encoding")
            if (enc != null && !enc.equals("identity", ignoreCase = true)) { invalid("The Archive sent compressed bytes (Content-Encoding: $enc)"); return false }
            when (s.code) {
                404, 410 -> { invalid("This file is no longer on the Internet Archive"); return false }
                416 -> {
                    // The range is outside the resource: the size changed, or our offset was off by one.
                    if (alreadyClamped) { invalid("The Archive refused the range twice (416)"); return false }
                    return null
                }
            }
            if (!checkValidators(s)) return false
            when (s.code) {
                206 -> {
                    val cr = s.header("Content-Range") ?: run { invalid("206 without Content-Range"); return false }
                    val m = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""").find(cr) ?: run { invalid("bad Content-Range: $cr"); return false }
                    val start = m.groupValues[1].toLong(); val total = m.groupValues[3].toLongOrNull()
                    val len = s.header("Content-Length")?.toLongOrNull()
                    if (start != from || (total != null && total != r.size) || (len != null && m.groupValues[2].toLong() - start + 1 != len)) {
                        invalid("The Archive answered a different range or size ($cr): the file changed"); return false
                    }
                    read(s.body, from)
                }
                200 -> {
                    // Range ignored: sequential mode, the body starts at byte 0 (never written at the asked offset).
                    val len = s.header("Content-Length")?.toLongOrNull()
                    if (len != null && len != r.size) { invalid("The Archive's file has another size ($len, expected ${r.size})"); return false }
                    if (!sequential) { sequential = true; note = "This server doesn't allow seeking ahead" }
                    read(s.body, 0)
                }
                else -> throw IOException("HTTP ${s.code}")
            }
            return true
        }

        /** ETag and Last-Modified must stay the same for the whole stream (C9). */
        private fun checkValidators(s: SafeHttp.Streamed): Boolean {
            val e = s.header("ETag"); val lm = s.header("Last-Modified")
            if (etag == null && lastModified == null) { etag = e; lastModified = lm; return true }
            if ((etag != null && e != null && e != etag) || (lastModified != null && lm != null && lm != lastModified)) {
                invalid("The file changed on the Internet Archive (ETag or Last-Modified)"); return false
            }
            return true
        }

        /** Reads whole blocks from [offset]; a partial block at a drop is discarded (never committed). */
        private fun read(input: java.io.InputStream, offset: Long) {
            var b = (offset / w.blockSize).toInt()
            var buf = ByteArray(blockLength(b)); var filled = 0
            val chunk = ByteArray(64 * 1024)
            while (!cancelled && !reaim && b < w.blockCount) {
                val n = input.read(chunk, 0, minOf(chunk.size, buf.size - filled))
                if (n < 0) { if (b < w.blockCount) throw IOException("connection closed in block $b"); return }
                System.arraycopy(chunk, 0, buf, filled, n); filled += n
                if (filled == buf.size) {
                    // Already cached blocks (sequential mode, gaps) are compared by the cache, never rewritten.
                    if (!w.commit(b, buf) && w.missingFrom(b) == b) {
                        // Refused and still missing: the cache found the source changed (C3). Stop.
                        cancelled = true; return
                    }
                    b++
                    if (b < w.blockCount) { buf = ByteArray(blockLength(b)); filled = 0 }
                    if (!sequential && w.missingFrom(b) != b) return // reached cached data: the loop jumps to the next gap
                }
            }
        }

        private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }
    }
}
