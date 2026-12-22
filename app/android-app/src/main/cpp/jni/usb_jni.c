/* Thin JNI layer for the direct-USB probe (P0). */
#include <jni.h>
#include <unistd.h>
#include "../usb/usb_probe.h"

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_setInterface(JNIEnv *env, jclass cls, jint fd, jint iface, jint alt) {
    (void)env; (void)cls; return usb_set_interface(fd, iface, alt);
}

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_speed(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls; return usb_get_speed(fd);
}

JNIEXPORT jstring JNICALL Java_com_fidelis_player_audio_usb_UsbNative_probeStream(JNIEnv *env, jclass cls, jint fd, jint iface, jint alt,
        jint dataEp, jint dataMax, jint dataInterval, jint fbEp, jint fbMax, jint fbInterval, jint frameBytes, jint rate) {
    (void)cls;
    probe_params p = { fd, iface, alt, dataEp, dataMax, dataInterval, fbEp, fbMax, fbInterval, frameBytes, rate };
    static char out[4096];
    usb_probe_stream(&p, out, sizeof out);
    return (*env)->NewStringUTF(env, out);
}

/* ---- streaming (P3) ---------------------------------------------------------------------- */
#include <stdint.h>
#include <string.h>
#include <errno.h>
#include "../engine/usb_stream.h"
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

/* USBDEVFS_RESET: the device re-enumerates as if replugged, so Android's audio stack finds it
 * again and moves playing streams to it. Used only when Fidelis hands the DAC back. 0 or -errno. */
JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_resetDevice(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    return ioctl(fd, USBDEVFS_RESET, 0) == 0 ? 0 : -errno;
}

#define STREAM(h) ((usb_stream *)(intptr_t)(h))

/* Returns a handle, or -errno. fbKind: 0 none, 1 explicit, 2 implicit. */
JNIEXPORT jlong JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamCreate(JNIEnv *env, jclass cls, jint fd, jint ep, jint maxPacket,
        jint bInterval, jboolean highSpeed, jint frameBytes, jint rate, jint bufferMs,
        jint fbKind, jint fbEp, jint fbMax, jint fbInterval, jint fbFrameBytes, jboolean quirk1616, jboolean dop, jint channels) {
    (void)env; (void)cls;
    /* URBs in flight (8 ms each): a deeper queue rides out longer scheduling stalls of the stream
     * thread on a busy phone (16 = 128 ms already on its way to the DAC). Small buffers keep 8. */
    int urbs = bufferMs >= 200 ? 16 : bufferMs >= 100 ? 12 : 8;
    usb_stream_config c = { usb_ops_fd(fd), ep, maxPacket, bInterval, highSpeed ? 1 : 0, frameBytes, rate, bufferMs, urbs, 8000,
                            fbKind, fbEp, fbMax, fbInterval, fbFrameBytes, quirk1616 ? 1 : 0, dop ? 1 : 0, channels };
    int err = 0;
    usb_stream *s = usb_stream_create(&c, &err);
    return s ? (jlong)(intptr_t)s : -(jlong)err;
}

/* Copies straight from the Java array into the ring: no allocation. */
JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamWrite(JNIEnv *env, jclass cls, jlong h, jbyteArray data, jint off, jint len, jint maxWaitMs) {
    (void)cls;
    jbyte *p = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (!p) return -ENOMEM;
    int n = usb_stream_write(STREAM(h), (const uint8_t *)p + off, len, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, data, p, JNI_ABORT);
    if (n == 0 && maxWaitMs > 0) {
        /* Wait outside the critical section, then try once more. */
        for (int i = 0; i < maxWaitMs && n == 0; i++) {
            usleep(1000);
            p = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
            if (!p) return -ENOMEM;
            n = usb_stream_write(STREAM(h), (const uint8_t *)p + off, len, 0);
            (*env)->ReleasePrimitiveArrayCritical(env, data, p, JNI_ABORT);
        }
    }
    return n;
}

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamPlay(JNIEnv *env, jclass cls, jlong h) { (void)env; (void)cls; return usb_stream_play(STREAM(h)); }
JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamPause(JNIEnv *env, jclass cls, jlong h) { (void)env; (void)cls; return usb_stream_pause(STREAM(h)); }
JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamFlush(JNIEnv *env, jclass cls, jlong h) { (void)env; (void)cls; return usb_stream_flush(STREAM(h)); }
JNIEXPORT void JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamEndOfStream(JNIEnv *env, jclass cls, jlong h) { (void)env; (void)cls; usb_stream_end_of_stream(STREAM(h)); }

JNIEXPORT void JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamStats(JNIEnv *env, jclass cls, jlong h, jlongArray out) {
    (void)cls;
    int64_t v[ST_COUNT];
    usb_stream_stats(STREAM(h), v);
    jsize n = (*env)->GetArrayLength(env, out);
    (*env)->SetLongArrayRegion(env, out, 0, n < ST_COUNT ? n : ST_COUNT, (const jlong *)v);
}

JNIEXPORT void JNICALL Java_com_fidelis_player_audio_usb_UsbNative_streamDestroy(JNIEnv *env, jclass cls, jlong h) { (void)env; (void)cls; usb_stream_destroy(STREAM(h)); }
