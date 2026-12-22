/* Thin JNI layer for the direct-USB probe (P0). */
#include <jni.h>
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
