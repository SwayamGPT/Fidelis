package com.fidelis.netsource

import com.fidelis.codec.flac.ByteSource
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Disk cache of fixed-size blocks per remote file, each stored with its SHA-256: a block whose
 * hash no longer matches (a damaged cache) is discarded and fetched again. Keys are the file's
 * identity (source + path + size + modification time), so a changed file is never served stale.
 */
class BlockCache(private val dir: File, val blockSize: Int = 256 * 1024, private val maxBytes: Long = 2L shl 30) {
    @Volatile var hits = 0L; private set
    @Volatile var corruptDiscarded = 0L; private set

    private fun base(key: String, index: Long) = File(dir, "${MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(12).joinToString("") { "%02x".format(it) }}.$index")

    fun get(key: String, index: Long): ByteArray? {
        val f = base(key, index); val h = File(f.path + ".sha256")
        if (!f.isFile || !h.isFile) return null
        val b = f.readBytes()
        if (sha(b) != h.readText()) { f.delete(); h.delete(); corruptDiscarded++; return null }
        hits++
        f.setLastModified(System.currentTimeMillis())
        return b
    }

    fun put(key: String, index: Long, data: ByteArray) {
        dir.mkdirs()
        val f = base(key, index)
        val tmp = File(f.path + ".tmp")
        tmp.writeBytes(data)
        File(f.path + ".sha256").writeText(sha(data))
        tmp.renameTo(f)
        trim()
    }

    private fun trim() {
        val files = dir.listFiles { x -> !x.name.endsWith(".sha256") && !x.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) { total -= f.length(); f.delete(); File(f.path + ".sha256").delete(); if (total <= maxBytes * 9 / 10) break }
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}

/**
 * A remote file as a [ByteSource]: block reads through the cache, retries with backoff after
 * network errors (an interrupted transfer resumes at the block it stopped in), and one re-login
 * when the server says the credentials expired.
 */
class RemoteByteSource(
    private val key: String,
    override val length: Long,
    private val cache: BlockCache?,
    private val retries: Int = 4,
    private val backoffMs: Long = 200,
    private val reauth: (() -> Unit)? = null,
    /** Reads [len] bytes at [from]; may return fewer only at the end of the file. */
    private val fetch: (from: Long, len: Int) -> ByteArray,
) : ByteSource {
    /** Blocks fetched over the network (retries not counted). */
    @Volatile var networkReads = 0L; private set
    @Volatile var retried = 0L; private set
    private val bs = cache?.blockSize ?: 256 * 1024
    private var lastIndex = -1L
    private var lastBlock: ByteArray? = null

    private fun block(index: Long): ByteArray {
        if (index == lastIndex) lastBlock?.let { return it }
        cache?.get(key, index)?.let { lastIndex = index; lastBlock = it; return it }
        val from = index * bs
        val want = minOf(bs.toLong(), length - from).toInt()
        var attempt = 0; var reauthed = false
        while (true) {
            try {
                val b = fetch(from, want)
                if (b.size != want) throw IOException("short read: ${b.size} of $want bytes at $from")
                networkReads++
                cache?.put(key, index, b)
                lastIndex = index; lastBlock = b
                return b
            } catch (e: AuthException) {
                if (reauthed || reauth == null) throw e
                reauthed = true; reauth.invoke()
            } catch (e: IOException) {
                if (++attempt > retries) throw IOException("giving up after $retries retries: ${e.message}", e)
                retried++
                Thread.sleep(backoffMs * (1L shl (attempt - 1)))
            }
        }
    }

    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (position >= length) return -1
        var done = 0
        var pos = position
        while (done < len && pos < length) {
            val b = block(pos / bs)
            val inBlock = (pos % bs).toInt()
            val n = minOf(len - done, b.size - inBlock)
            if (n <= 0) break
            System.arraycopy(b, inBlock, dst, off + done, n)
            done += n; pos += n
        }
        return done
    }

    override fun close() {}
}
