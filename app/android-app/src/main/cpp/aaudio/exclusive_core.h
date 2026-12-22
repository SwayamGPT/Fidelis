/* The platform-independent half of the AAudio exclusive output: a lock-free ring fed by the
 * engine, a render callback that never allocates, locks or blocks, and the accounting that
 * separates source frames from silence the callback had to insert. Host-tested. */
#ifndef FIDELIS_EXCLUSIVE_CORE_H
#define FIDELIS_EXCLUSIVE_CORE_H
#include <stdint.h>
#include <stdatomic.h>
#include "../audio/audio_ring_buffer.h"

#define EX_HISTORY 128

typedef struct {
    audio_ring ring;
    uint8_t *storage;
    int frame_bytes;
    _Atomic int playing, eos;
    _Atomic uint32_t flush_req, flush_done;
    uint32_t gen;                                /* callback side */
    _Atomic int64_t queued;                      /* source frames written since start/flush */
    _Atomic int64_t consumed;                    /* source frames rendered since start/flush */
    _Atomic int64_t silence;                     /* frames of silence inserted while playing */
    _Atomic int64_t underruns;
    int starving;
    int64_t stream_frames;                       /* frames rendered by the callback, ever (stream clock) */
    _Atomic int64_t segment_stream_start;        /* stream frame at which this segment began */
    /* One entry per callback: [start, start+frames) rendered `audio` source frames first, then silence. */
    _Atomic int64_t h_start[EX_HISTORY], h_audio[EX_HISTORY], h_before[EX_HISTORY];
    _Atomic uint64_t h_count;
} ex_core;

int ex_init(ex_core *c, int frame_bytes, int capacity_frames);
void ex_free(ex_core *c);
/* Producer (engine thread). Returns bytes accepted (whole frames). */
int ex_write(ex_core *c, const uint8_t *data, int len);
/* Real-time callback: fills [frames] frames into [out]. */
void ex_render(ex_core *c, uint8_t *out, int frames);
/* Flush: [callback_running] = 0 when the stream is stopped (then the ring is dropped here). */
void ex_flush(ex_core *c, int callback_running);
/* Source frames heard at stream frame [hw] (a hardware timestamp's position), excluding silence. */
int64_t ex_source_position(ex_core *c, int64_t hw);
#endif
