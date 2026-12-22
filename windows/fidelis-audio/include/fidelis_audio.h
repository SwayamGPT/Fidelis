/*
 * fidelis_audio.h: C ABI of the Fidelis exclusive-mode audio engine (ABI version 4).
 *
 * Threading model
 *   - One producer thread (the decoder) calls fa_acquire_buffer / fa_submit_buffer /
 *     fa_release_buffer. The engine's render thread is the only consumer.
 *   - Control calls (open/close/generation/status) may come from any one control thread.
 *
 * PCM buffer contract
 *   - Every submitted buffer carries the generation it was decoded for. fa_begin_generation
 *     (seek, track change, stop) makes all older audio stale: queued or half-played buffers
 *     of an older generation are dropped unplayed, never mixed with new audio.
 *   - Gaps are filled with digital silence and counted as underruns only while a generation
 *     is actively playing and has not been marked end-of-stream.
 *   - PCM is little-endian interleaved integer, exactly the opened format: no conversion,
 *     no resampling, no dither, no volume. Valid bits are left-justified in the container.
 *
 * Strings returned through (buf, len) pairs: the return value is bytes written (no NUL
 * terminator), or -(required size) when buf is NULL or too small.
 */
#ifndef FIDELIS_AUDIO_H
#define FIDELIS_AUDIO_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define FA_ABI_VERSION 4
#define FA_UNKNOWN 0xFFFFFFFFu  /* ABI 3 processing fields: not observable */

#define FA_OK                      0
#define FA_NO_BUFFER               1  /* backpressure: every buffer is in flight */
#define FA_ERR_INVALID_ARG        -1
#define FA_ERR_BAD_STATE          -2
#define FA_ERR_NOT_OWNED          -3
#define FA_ERR_FORMAT_UNSUPPORTED -4  /* the device refused this exact format in exclusive mode */
#define FA_ERR_DEVICE             -5
#define FA_ERR_TOO_LARGE          -6
#define FA_ERR_BUFFER_TOO_SMALL   -7

#define FA_STATE_CLOSED             0
#define FA_STATE_RUNNING            1
#define FA_STATE_DEVICE_INVALIDATED 2
#define FA_STATE_ERROR              3

typedef struct FaEngine FaEngine;

typedef struct FaBuffer {
    uint32_t buffer_id;
    uint32_t capacity_bytes;
    uint8_t *data;
} FaBuffer;

typedef struct FaStatus {
    uint32_t state;              /* FA_STATE_* */
    uint32_t exclusive;          /* 1 only while an exclusive stream is really running */
    uint32_t device_invalidated; /* device unplugged / reconfigured */
    uint32_t sample_rate;
    uint32_t container_bits;
    uint32_t valid_bits;
    uint32_t channels;
    uint32_t period_frames;
    uint64_t generation;
    uint64_t frames_rendered;
    uint64_t silent_frames;
    uint64_t underrun_events;    /* starvation episodes */
    uint64_t underrun_frames;
    uint64_t stale_buffers_dropped;
    uint64_t discarded_buffers;
    uint64_t buffers_played;
    uint32_t buffers_free;       /* census: always sums to the pool size */
    uint32_t buffers_producer;
    uint32_t buffers_queued;
    uint32_t buffers_rendering;
    uint32_t last_hresult;       /* Windows HRESULT of the last device error, 0 otherwise */
    /* ABI 2 */
    uint32_t paused;
    uint64_t audio_frames;            /* real audio frames delivered, all generations */
    uint64_t generation_audio_frames; /* real audio frames delivered for audio_generation: the position */
    uint64_t audio_generation;
    /* ABI 3: what Windows granted about its own signal processing (0/1 or a count; FA_UNKNOWN) */
    uint32_t raw_supported;   /* endpoint advertises raw mode */
    uint32_t raw_applied;     /* stream opened with AUDCLNT_STREAMOPTIONS_RAW */
    uint32_t sysfx_disabled;  /* "Disable all enhancements" set on the endpoint */
    uint32_t active_effects;  /* effects Windows reports ON for this stream (Windows 11+) */
    /* ABI 4 */
    uint32_t shared;          /* 1 = shared mode: Windows mixes and converts (never bit-perfect) */
    uint32_t mix_rate;        /* shared mode: the Windows mixer's format, else 0 */
    uint32_t mix_bits;
    uint32_t mix_channels;
    uint64_t clock_frames;    /* device position from IAudioClock, in frames */
    uint64_t device_events;   /* device notifications while open: removed, disabled, default changed */
} FaStatus;

uint32_t fa_abi_version(void);

/* buffer_count 2..256, buffer_bytes 256..16 MiB. */
int32_t fa_engine_create(uint32_t buffer_count, uint32_t buffer_bytes, FaEngine **out);
void    fa_engine_destroy(FaEngine *e);

/* JSON array: [{"id","name","default","backend"}]. */
int32_t fa_list_devices(char *buf, uint32_t len);

/* device_id: UTF-8 endpoint id, NULL = default output, "null" = simulated device. */
int32_t fa_open(FaEngine *e, const char *device_id, uint32_t sample_rate,
                uint32_t container_bits, uint32_t valid_bits, uint32_t channels);
int32_t fa_close(FaEngine *e);
int32_t fa_last_message(FaEngine *e, char *buf, uint32_t len);

uint64_t fa_begin_generation(FaEngine *e);
uint64_t fa_current_generation(FaEngine *e);
int32_t  fa_mark_end_of_stream(FaEngine *e, uint64_t generation);

/* FA_OK fills *out; FA_NO_BUFFER means try again later. */
int32_t fa_acquire_buffer(FaEngine *e, FaBuffer *out);
int32_t fa_submit_buffer(FaEngine *e, uint32_t buffer_id, uint64_t generation, uint32_t frame_count);
/* Give back an acquired buffer without playing it. */
int32_t fa_release_buffer(FaEngine *e, uint32_t buffer_id);
int32_t fa_get_status(FaEngine *e, FaStatus *out);

/* ABI 2: 1 = pause (device gets silence, queue is kept, no underruns), 0 = resume. */
int32_t fa_set_paused(FaEngine *e, uint32_t paused);

/* Test hook: the null backend reports device loss on its next period. */
void fa_debug_simulate_device_loss(void);

/* ABI 4: flags bit 0 = shared mode (explicit fallback); buffer_ms 0 = driver default. */
int32_t fa_open2(FaEngine *e, const char *device_id, uint32_t sample_rate, uint32_t container_bits,
                 uint32_t valid_bits, uint32_t channels, uint32_t flags, uint32_t buffer_ms);
/* ABI 4: 1 = accepted exclusively, 0 = refused, negative = error. Does not open the device. */
int32_t fa_probe(const char *device_id, uint32_t sample_rate, uint32_t container_bits,
                 uint32_t valid_bits, uint32_t channels, uint32_t is_float);
/* ABI 4: endpoint master volume, read only. */
int32_t fa_endpoint_volume(const char *device_id, float *db, float *scalar, uint32_t *muted);
/* ABI 4 test hook: this engine's null stream reports one device event. */
int32_t fa_debug_simulate_device_event(FaEngine *e);

#ifdef __cplusplus
}
#endif
#endif /* FIDELIS_AUDIO_H */
