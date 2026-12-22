#include "exclusive_core.h"
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int ex_init(ex_core *c, int frame_bytes, int capacity_frames) {
    memset(c, 0, sizeof *c);
    size_t cap = (size_t)capacity_frames * (size_t)frame_bytes;
    c->storage = malloc(cap);
    if (!c->storage) return -1;
    ring_init(&c->ring, c->storage, cap);
    c->frame_bytes = frame_bytes;
    return 0;
}

void ex_free(ex_core *c) { free(c->storage); c->storage = NULL; }

int ex_write(ex_core *c, const uint8_t *data, int len) {
    int fb = c->frame_bytes;
    size_t free_b = ring_writable(&c->ring) / (size_t)fb * (size_t)fb;
    size_t n = (size_t)len / (size_t)fb * (size_t)fb;
    if (n > free_b) n = free_b;
    n = ring_write(&c->ring, data, n);
    atomic_fetch_add(&c->queued, (int64_t)(n / (size_t)fb));
    if (n > 0) atomic_store(&c->eos, 0);
    return (int)n;
}

void ex_render(ex_core *c, uint8_t *out, int frames) {
    uint32_t req = atomic_load_explicit(&c->flush_req, memory_order_acquire);
    if (req != c->gen) {
        ring_drop_all(&c->ring);
        c->gen = req;
        c->starving = 0;
        atomic_store(&c->segment_stream_start, c->stream_frames);
        atomic_store(&c->h_count, 0);
        atomic_store_explicit(&c->flush_done, req, memory_order_release);
    }
    int fb = c->frame_bytes;
    int audio = 0;
    if (atomic_load_explicit(&c->playing, memory_order_acquire))
        audio = (int)(ring_read(&c->ring, out, (size_t)frames * (size_t)fb) / (size_t)fb);
    if (audio < frames) {
        memset(out + (size_t)audio * (size_t)fb, 0, (size_t)(frames - audio) * (size_t)fb);
        if (atomic_load(&c->playing)) {
            atomic_fetch_add(&c->silence, frames - audio);
            if (!atomic_load(&c->eos)) { if (!c->starving) atomic_fetch_add(&c->underruns, 1); c->starving = 1; }
        }
    } else c->starving = 0;
    uint64_t i = atomic_load(&c->h_count);
    int k = (int)(i % EX_HISTORY);
    atomic_store(&c->h_start[k], c->stream_frames);
    atomic_store(&c->h_audio[k], audio);
    atomic_store(&c->h_before[k], atomic_load(&c->consumed));
    atomic_store(&c->h_count, i + 1);
    atomic_fetch_add(&c->consumed, audio);
    c->stream_frames += frames;
}

void ex_flush(ex_core *c, int callback_running) {
    uint32_t want = atomic_fetch_add(&c->flush_req, 1) + 1;
    if (callback_running) {
        for (int i = 0; i < 200 && atomic_load_explicit(&c->flush_done, memory_order_acquire) != want; i++) usleep(1000);
    } else {
        /* No callback runs: apply it here. */
        ring_drop_all(&c->ring);
        c->gen = want;
        atomic_store(&c->segment_stream_start, c->stream_frames);
        atomic_store(&c->h_count, 0);
        atomic_store(&c->flush_done, want);
    }
    atomic_store(&c->queued, 0); atomic_store(&c->consumed, 0); atomic_store(&c->silence, 0); atomic_store(&c->eos, 0);
}

int64_t ex_source_position(ex_core *c, int64_t hw) {
    uint64_t n = atomic_load(&c->h_count);
    if (n == 0) return 0;
    uint64_t first = n > EX_HISTORY ? n - EX_HISTORY : 0;
    /* Newest callback that started at or before hw. */
    for (uint64_t i = n; i-- > first;) {
        int k = (int)(i % EX_HISTORY);
        int64_t start = atomic_load(&c->h_start[k]);
        if (start <= hw) {
            int64_t into = hw - start;
            int64_t audio = atomic_load(&c->h_audio[k]);
            return atomic_load(&c->h_before[k]) + (into < audio ? into : audio);
        }
    }
    int k = (int)(first % EX_HISTORY);
    return atomic_load(&c->h_before[k]);
}
