package com.fidelis.cast

import com.fidelis.codec.flac.ByteSource
import com.fidelis.codec.flac.Decoders
import com.fidelis.codec.flac.TrackDecoder
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Random-access bytes served to a renderer. */
interface Media {
    val length: Long
    val mime: String
    fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int
    fun close() {}
}

/** The original file, byte for byte. */
class FileMedia(private val src: ByteSource, override val mime: String) : Media {
    override val length = src.length
    @Synchronized override fun read(position: Long, dst: ByteArray, off: Int, len: Int) = src.read(position, dst, off, len)
    override fun close() = src.close()
}

/**
 * Decoded PCM, unchanged sample values, as WAV (little-endian, packed) or raw L16 (big-endian).
 * Random access re-seeks the decoder (sample-exact for FLAC); sequential reads just continue.
 */
class PcmMedia(private val open: () -> ByteSource, private val wav: Boolean) : Media {
    private var dec: TrackDecoder = Decoders.open(open())
    private val info = dec.info
    private val bps = (info.bitsPerSample + 7) / 8
    private val frameBytes = bps * info.channels
    private val header = if (wav) wavHeader() else ByteArray(0)
    override val length = header.size + info.totalSamples * frameBytes
    override val mime = if (wav) "audio/wav" else "audio/L16;rate=${info.sampleRate};channels=${info.channels}"
    private var cursor = -1L // byte offset (within PCM) the decoder output continues at
    private var pending = ByteArray(0); private var pendingOff = 0

    private fun wavHeader(): ByteArray {
        val data = info.totalSamples * frameBytes
        val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt((36 + data).coerceAtMost(0xFFFFFFFFL).toInt()).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(info.channels.toShort()).putInt(info.sampleRate)
            .putInt(info.sampleRate * frameBytes).putShort(frameBytes.toShort()).putShort((bps * 8).toShort())
        b.put("data".toByteArray()).putInt(data.coerceAtMost(0xFFFFFFFFL).toInt())
        return b.array()
    }

    @Synchronized override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (position >= length) return -1
        var done = 0; var pos = position
        while (done < len && pos < header.size) { dst[off + done++] = header[pos.toInt()]; pos++ }
        if (done == len) return done
        val pcmPos = pos - header.size
        if (pcmPos != cursor) seekTo(pcmPos)
        while (done < len) {
            if (pendingOff >= pending.size && !decodeMore()) break
            val n = minOf(len - done, pending.size - pendingOff)
            System.arraycopy(pending, pendingOff, dst, off + done, n)
            pendingOff += n; done += n; cursor += n
        }
        return if (done == 0) -1 else done
    }

    private fun seekTo(pcmPos: Long) {
        val frame = pcmPos / frameBytes
        dec.close(); dec = Decoders.open(open())
        val start = dec.seek(frame)
        pending = ByteArray(0); pendingOff = 0; cursor = start * frameBytes
        // Skip to the exact byte.
        while (cursor < pcmPos) {
            if (pendingOff >= pending.size && !decodeMore()) return
            val skip = minOf(pcmPos - cursor, (pending.size - pendingOff).toLong()).toInt()
            pendingOff += skip; cursor += skip
        }
    }

    private fun decodeMore(): Boolean {
        val f = dec.decodeFrame() ?: return false
        val out = ByteArray(f.blockSize * frameBytes)
        var p = 0
        for (i in 0 until f.blockSize) for (c in 0 until f.channels) {
            val v = f.samples[c][i]
            if (wav) for (k in 0 until bps) out[p++] = (v shr (8 * k)).toByte()
            else for (k in bps - 1 downTo 0) out[p++] = (v shr (8 * k)).toByte()
        }
        pending = out; pendingOff = 0
        return true
    }

    override fun close() = dec.close()
}

/**
 * A minimal HTTP/1.1 server for renderers (works on Android and Windows alike): GET and HEAD
 * with byte ranges, one thread per connection. It records which byte ranges were delivered, so
 * the session can state "original file delivered" only when every byte went out.
 */
class MediaServer(bind: InetAddress? = null, port: Int = 0) : AutoCloseable {
    private val socket = ServerSocket(port, 16, bind)
    private val media = ConcurrentHashMap<String, Media>()
    private val delivered = ConcurrentHashMap<String, Coverage>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fidelis-cast-http").apply { isDaemon = true } }
    @Volatile private var running = true
    val port: Int get() = socket.localPort

    init { Thread({ accept() }, "fidelis-cast-accept").apply { isDaemon = true; start() } }

    fun register(name: String, m: Media) { media.put(name, m)?.close(); delivered[name] = Coverage(m.length) }
    fun unregister(name: String) { media.remove(name)?.close(); delivered.remove(name) }
    fun coverage(name: String): Coverage? = delivered[name]

    private fun accept() {
        while (running) {
            val s = try { socket.accept() } catch (_: Exception) { break }
            pool.execute { runCatching { s.use { handle(it) } } }
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 30_000
        val ins = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        while (true) {
            val request = readLine(ins) ?: return
            val parts = request.split(' ')
            if (parts.size < 2) return
            val headers = HashMap<String, String>()
            while (true) { val l = readLine(ins) ?: return; if (l.isEmpty()) break; l.indexOf(':').takeIf { it > 0 }?.let { headers[l.substring(0, it).trim().lowercase()] = l.substring(it + 1).trim() } }
            val name = parts[1].substringAfter("/media/", "").substringBefore('?')
            val m = media[name]
            if (m == null) { write(out, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"); continue }
            val range = headers["range"]?.removePrefix("bytes=")?.split('-')
            val from = range?.getOrNull(0)?.toLongOrNull() ?: 0L
            val to = (range?.getOrNull(1)?.toLongOrNull() ?: (m.length - 1)).coerceAtMost(m.length - 1)
            if (from >= m.length) { write(out, "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${m.length}\r\n\r\n"); continue }
            val len = to - from + 1
            val head = buildString {
                append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${m.mime}\r\nAccept-Ranges: bytes\r\nContent-Length: $len\r\n")
                if (range != null) append("Content-Range: bytes $from-$to/${m.length}\r\n")
                append("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n\r\n")
            }
            write(out, head)
            if (parts[0] == "HEAD") continue
            val buf = ByteArray(64 * 1024)
            var pos = from
            while (pos <= to) {
                val n = m.read(pos, buf, 0, minOf(buf.size.toLong(), to - pos + 1).toInt())
                if (n <= 0) return
                out.write(buf, 0, n)
                delivered[name]?.add(pos, pos + n)
                pos += n
            }
            out.flush()
        }
    }

    private fun write(o: OutputStream, s: String) { o.write(s.toByteArray(Charsets.ISO_8859_1)); o.flush() }

    private fun readLine(i: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar()); if (sb.length > 8192) return null
        }
    }

    override fun close() { running = false; runCatching { socket.close() }; media.values.forEach { it.close() }; pool.shutdownNow() }
}

/** Union of delivered byte ranges [from, to). */
class Coverage(val length: Long) {
    private val ranges = java.util.TreeMap<Long, Long>()
    @Volatile var bytesSent = 0L; private set
    @Synchronized fun add(from: Long, to: Long) {
        bytesSent += to - from
        var s = from; var e = to
        ranges.floorEntry(s)?.let { if (it.value >= s) { s = it.key; e = maxOf(e, it.value) } }
        while (true) { val n = ranges.ceilingEntry(s) ?: break; if (n.key > e) break; e = maxOf(e, n.value); ranges.remove(n.key) }
        ranges[s] = e
    }
    @Synchronized fun covered(): Long = ranges.entries.sumOf { it.value - it.key }
    val complete: Boolean get() = covered() >= length
}
