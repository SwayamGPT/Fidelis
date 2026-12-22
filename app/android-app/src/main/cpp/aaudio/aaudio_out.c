/* AAudio exclusive output (Android NDK, API 26+; the features used here need 31-32, minSdk 34).
 * Opens EXCLUSIVE at the source rate, channels and format with spatialisation off, then checks
 * what Android actually granted: Exclusive is a request, and Android may return Shared or a
 * different format. A mismatch closes the stream and reports why. The data callback only calls
 * ex_render (no allocation, locks or I/O). Disconnects are recorded, never handled by
 * rerouting: the Kotlin side pauses playback. */
#include <aaudio/AAudio.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "exclusive_core.h"

typedef struct {
    AAudioStream *stream;
    ex_core core;
    _Atomic int disconnected;
    _Atomic int error;
    int started;
} ex_out;

static aaudio_data_callback_result_t on_data(AAudioStream *s, void *user, void *audio, int32_t frames) {
    (void)s;
    ex_render(&((ex_out *)user)->core, audio, frames);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void on_error(AAudioStream *s, void *user, aaudio_result_t err) {
    (void)s;
    ex_out *o = user;
    atomic_store(&o->error, err);
    if (err == AAUDIO_ERROR_DISCONNECTED) atomic_store(&o->disconnected, 1);
}

/* format: 1 = I16, 2 = I24 packed, 3 = I32, 4 = float. Returns a handle or a negative AAudio error.
 * granted[0..6] = sharing (1 exclusive, 0 shared), rate, channels, format code, device id, burst, capacity. */
JNIEXPORT jlong JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_open(JNIEnv *env, jclass cls,
        jint deviceId, jint rate, jint channels, jint format, jint bufferMs, jintArray granted) {
    (void)cls;
    aaudio_format_t f = format == 1 ? AAUDIO_FORMAT_PCM_I16 : format == 2 ? AAUDIO_FORMAT_PCM_I24_PACKED
                      : format == 3 ? AAUDIO_FORMAT_PCM_I32 : AAUDIO_FORMAT_PCM_FLOAT;
    int bps = format == 1 ? 2 : format == 2 ? 3 : 4;
    ex_out *o = calloc(1, sizeof *o);
    if (!o) return AAUDIO_ERROR_NO_MEMORY;
    if (ex_init(&o->core, bps * channels, rate * (bufferMs > 0 ? bufferMs : 200) / 1000) != 0) { free(o); return AAUDIO_ERROR_NO_MEMORY; }
    AAudioStreamBuilder *b = NULL;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    if (r != AAUDIO_OK) { ex_free(&o->core); free(o); return r; }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_MUSIC);
    AAudioStreamBuilder_setSpatializationBehavior(b, AAUDIO_SPATIALIZATION_BEHAVIOR_NEVER);
    AAudioStreamBuilder_setSampleRate(b, rate);
    AAudioStreamBuilder_setChannelCount(b, channels);
    AAudioStreamBuilder_setFormat(b, f);
    if (deviceId > 0) AAudioStreamBuilder_setDeviceId(b, deviceId);
    AAudioStreamBuilder_setDataCallback(b, on_data, o);
    AAudioStreamBuilder_setErrorCallback(b, on_error, o);
    r = AAudioStreamBuilder_openStream(b, &o->stream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) { ex_free(&o->core); free(o); return r; }
    jint g[7] = {
        AAudioStream_getSharingMode(o->stream) == AAUDIO_SHARING_MODE_EXCLUSIVE ? 1 : 0,
        AAudioStream_getSampleRate(o->stream), AAudioStream_getChannelCount(o->stream),
        AAudioStream_getFormat(o->stream) == AAUDIO_FORMAT_PCM_I16 ? 1 : AAudioStream_getFormat(o->stream) == AAUDIO_FORMAT_PCM_I24_PACKED ? 2
            : AAudioStream_getFormat(o->stream) == AAUDIO_FORMAT_PCM_I32 ? 3 : AAudioStream_getFormat(o->stream) == AAUDIO_FORMAT_PCM_FLOAT ? 4 : 0,
        AAudioStream_getDeviceId(o->stream), AAudioStream_getFramesPerBurst(o->stream), AAudioStream_getBufferCapacityInFrames(o->stream),
    };
    (*env)->SetIntArrayRegion(env, granted, 0, 7, g);
    return (jlong)(intptr_t)o;
}

#define OUT(h) ((ex_out *)(intptr_t)(h))

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_write(JNIEnv *env, jclass cls, jlong h, jbyteArray data, jint off, jint len) {
    (void)cls;
    ex_out *o = OUT(h);
    if (atomic_load(&o->disconnected)) return AAUDIO_ERROR_DISCONNECTED;
    jbyte *p = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (!p) return AAUDIO_ERROR_NO_MEMORY;
    int n = ex_write(&o->core, (const uint8_t *)p + off, len);
    (*env)->ReleasePrimitiveArrayCritical(env, data, p, JNI_ABORT);
    return n;
}

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_play(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    ex_out *o = OUT(h);
    atomic_store(&o->core.playing, 1);
    if (o->started) return AAUDIO_OK;
    aaudio_result_t r = AAudioStream_requestStart(o->stream);
    if (r == AAUDIO_OK) o->started = 1;
    return r;
}

JNIEXPORT jint JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_pause(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    ex_out *o = OUT(h);
    atomic_store(&o->core.playing, 0);
    if (!o->started) return AAUDIO_OK;
    aaudio_result_t r = AAudioStream_requestPause(o->stream);
    if (r == AAUDIO_OK) {
        aaudio_stream_state_t next = AAUDIO_STREAM_STATE_UNINITIALIZED;
        AAudioStream_waitForStateChange(o->stream, AAUDIO_STREAM_STATE_PAUSING, &next, 200000000LL);
        o->started = 0;
    }
    return r;
}

JNIEXPORT void JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_flush(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    ex_out *o = OUT(h);
    ex_flush(&o->core, o->started);
}

JNIEXPORT void JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_endOfStream(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls; atomic_store(&OUT(h)->core.eos, 1);
}

/* out[0..9]: queued, consumed, silence, underruns, played (from the hardware timestamp), xruns,
 * disconnected, last error, state, timestamp ok. */
JNIEXPORT void JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_stats(JNIEnv *env, jclass cls, jlong h, jlongArray out) {
    (void)cls;
    ex_out *o = OUT(h);
    int64_t pos = 0, ns = 0, played;
    aaudio_result_t tr = AAudioStream_getTimestamp(o->stream, CLOCK_MONOTONIC, &pos, &ns);
    if (tr == AAUDIO_OK) {
        /* Extrapolate the hardware position to now; never past what was consumed. */
        struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
        int64_t now = (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
        if (o->started && now > ns) pos += (now - ns) * AAudioStream_getSampleRate(o->stream) / 1000000000LL;
        played = ex_source_position(&o->core, pos);
    } else played = atomic_load(&o->core.consumed);
    int64_t consumed = atomic_load(&o->core.consumed);
    if (played > consumed) played = consumed;
    jlong v[10] = { atomic_load(&o->core.queued), consumed, atomic_load(&o->core.silence), atomic_load(&o->core.underruns),
        played, AAudioStream_getXRunCount(o->stream), atomic_load(&o->disconnected), atomic_load(&o->error),
        AAudioStream_getState(o->stream), tr == AAUDIO_OK };
    (*env)->SetLongArrayRegion(env, out, 0, 10, v);
}

JNIEXPORT void JNICALL Java_com_fidelis_player_audio_aaudio_AAudioNative_close(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    ex_out *o = OUT(h);
    if (o->stream) { AAudioStream_requestStop(o->stream); AAudioStream_close(o->stream); }
    ex_free(&o->core);
    free(o);
}
