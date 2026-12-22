package com.fidelis.player.audio.usb

/** JNI bridge to the native direct-USB code (src/main/cpp). */
object UsbNative {
    val loaded: Boolean = runCatching { System.loadLibrary("fidelis_usb") }.isSuccess

    /** USBDEVFS_SETINTERFACE: 0 or -errno. */
    external fun setInterface(fd: Int, iface: Int, alt: Int): Int
    /** USBDEVFS_GET_SPEED: 1 low, 2 full, 3 high, 5 super; -errno. */
    external fun speed(fd: Int): Int
    /** Submits/reaps silence and one feedback URB; one "stage|ok|errno|micros|detail" line per stage. */
    external fun probeStream(fd: Int, iface: Int, alt: Int, dataEp: Int, dataMax: Int, dataInterval: Int,
                             fbEp: Int, fbMax: Int, fbInterval: Int, frameBytes: Int, rate: Int): String
}
