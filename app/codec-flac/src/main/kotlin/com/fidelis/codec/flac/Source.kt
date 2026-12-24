package com.fidelis.codec.flac

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Random-access byte source. Implementations: files (desktop), FileChannel from a ParcelFileDescriptor (Android). */
interface ByteSource : AutoCloseable {
    val length: Long
    /** Reads up to [len] bytes at absolute [position]; returns bytes read, or -1 at end. */
    fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int
}

/**
 * Marks a [ByteSource] whose bytes come over a network (a stream): random jumps are expensive, so
 * decoders seek with an estimate and a forward scan instead of a bisection (streaming spec, remote
 * seeking).
 */
interface RemoteByteSource : ByteSource

class ChannelSource(private val ch: FileChannel, private val onClose: () -> Unit = { ch.close() }) : ByteSource {
    override val length: Long get() = ch.size()
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(dst, off, len), position)
    override fun close() = onClose()

    companion object {
        fun open(f: File): ChannelSource {
            val raf = RandomAccessFile(f, "r")
            return ChannelSource(raf.channel) { raf.close() }
        }
    }
}

class ByteArraySource(private val data: ByteArray) : ByteSource {
    override val length: Long get() = data.size.toLong()
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
        if (position >= data.size) return -1
        val n = minOf(len.toLong(), data.size - position).toInt()
        System.arraycopy(data, position.toInt(), dst, off, n)
        return n
    }
    override fun close() {}
}

class FlacFormatException(message: String) : Exception(message)
