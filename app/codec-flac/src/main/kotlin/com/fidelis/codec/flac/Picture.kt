package com.fidelis.codec.flac

import java.nio.ByteBuffer

/** METADATA_BLOCK_PICTURE (embedded cover art). */
class Picture(val type: Int, val mimeType: String, val description: String, val width: Int, val height: Int, val data: ByteArray) {
    val isFrontCover get() = type == 3

    companion object {
        fun parse(b: ByteArray): Picture {
            val bb = ByteBuffer.wrap(b) // big-endian
            val type = bb.int
            fun str(): String { val n = bb.int; val s = String(b, bb.position(), n, Charsets.UTF_8); bb.position(bb.position() + n); return s }
            val mime = str(); val desc = str()
            val w = bb.int; val h = bb.int; bb.int; bb.int // depth, colors
            val len = bb.int
            return Picture(type, mime, desc, w, h, b.copyOfRange(bb.position(), bb.position() + len))
        }
    }
}
