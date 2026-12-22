package com.fidelis.player.audio.aaudio

/** JNI bridge to the AAudio exclusive output (src/main/cpp/aaudio). */
object AAudioNative {
    val loaded: Boolean = runCatching { System.loadLibrary("fidelis_usb") }.isSuccess

    const val I16 = 1; const val I24_PACKED = 2; const val I32 = 3; const val FLOAT = 4
    const val ERROR_DISCONNECTED = -899

    /** A handle, or a negative AAudio error. [granted]: sharing (1 = exclusive), rate, channels, format, device id, burst, capacity. */
    external fun open(deviceId: Int, rate: Int, channels: Int, format: Int, bufferMs: Int, granted: IntArray): Long
    /** Bytes accepted, or a negative AAudio error (e.g. [ERROR_DISCONNECTED]). */
    external fun write(h: Long, data: ByteArray, off: Int, len: Int): Int
    external fun play(h: Long): Int
    external fun pause(h: Long): Int
    external fun flush(h: Long)
    external fun endOfStream(h: Long)
    /** queued, consumed, silence, underruns, played, xruns, disconnected, error, state, timestamp ok. */
    external fun stats(h: Long, out: LongArray)
    external fun close(h: Long)

    fun isError(h: Long) = h == 0L || h in -4095L..-1L
}
