package com.fidelis.player.audio.usb

/** JNI bridge to the native direct-USB code (src/main/cpp). */
object UsbNative {
    val loaded: Boolean = runCatching { System.loadLibrary("fidelis_usb") }.isSuccess

    /** USBDEVFS_SETINTERFACE: 0 or -errno. */
    external fun setInterface(fd: Int, iface: Int, alt: Int): Int
    /** Re-enumerates the device (a software replug): 0 or -errno. */
    external fun resetDevice(fd: Int): Int
    /** USBDEVFS_GET_SPEED: 1 low, 2 full, 3 high, 5 super; -errno. */
    external fun speed(fd: Int): Int
    /** Submits/reaps silence and one feedback URB; one "stage|ok|errno|micros|detail" line per stage. */
    external fun probeStream(fd: Int, iface: Int, alt: Int, dataEp: Int, dataMax: Int, dataInterval: Int,
                             fbEp: Int, fbMax: Int, fbInterval: Int, frameBytes: Int, rate: Int): String

    // ---- streaming (P3) ---------------------------------------------------------------------
    /**
     * streamCreate returns a native pointer or -errno. On arm64, Android tags heap pointers in
     * the top byte (0xB4…), so a valid handle is often NEGATIVE as a Long: only -4095..-1 are
     * errors (the kernel's errno range), and 0 is never a handle.
     */
    fun isError(h: Long) = h == 0L || h in -4095L..-1L

    /** fbKind: 0 none, 1 explicit, 2 implicit; fbFrameBytes for implicit; quirk1616 from a DAC profile. */
    external fun streamCreate(fd: Int, ep: Int, maxPacket: Int, bInterval: Int, highSpeed: Boolean, frameBytes: Int, rate: Int, bufferMs: Int,
                              fbKind: Int, fbEp: Int, fbMax: Int, fbInterval: Int, fbFrameBytes: Int, quirk1616: Boolean,
                              dop: Boolean, channels: Int): Long
    /** Bytes accepted (whole frames), waiting at most [maxWaitMs]; negative = -errno (stream gone). */
    external fun streamWrite(h: Long, data: ByteArray, off: Int, len: Int, maxWaitMs: Int): Int
    external fun streamPlay(h: Long): Int
    external fun streamPause(h: Long): Int
    external fun streamFlush(h: Long): Int
    external fun streamEndOfStream(h: Long)
    external fun streamStats(h: Long, out: LongArray)
    external fun streamDestroy(h: Long)
    const val STATS = com.fidelis.audio.api.UsbStreamStats.SIZE
}
