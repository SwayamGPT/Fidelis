/* Lock-free single-producer / single-consumer byte ring for PCM frames.
 * Producer: the playback engine thread (write). Consumer: the USB stream thread (read).
 * Positions are monotonic 64-bit byte counts; the indices sit on separate cache lines.
 * No allocation after init, no locks, no system calls: safe on the real-time thread. */
#ifndef FIDELIS_AUDIO_RING_BUFFER_H
#define FIDELIS_AUDIO_RING_BUFFER_H
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define RING_CACHE_LINE 64

typedef struct {
    _Alignas(RING_CACHE_LINE) _Atomic uint64_t write_pos;
    _Alignas(RING_CACHE_LINE) _Atomic uint64_t read_pos;
    _Alignas(RING_CACHE_LINE) uint8_t *data;
    size_t capacity;   /* bytes, a whole number of frames */
} audio_ring;

static inline void ring_init(audio_ring *r, uint8_t *storage, size_t capacity) {
    r->data = storage; r->capacity = capacity;
    atomic_store_explicit(&r->write_pos, 0, memory_order_relaxed);
    atomic_store_explicit(&r->read_pos, 0, memory_order_relaxed);
}

/* Bytes ready to read (consumer side). */
static inline size_t ring_readable(audio_ring *r) {
    uint64_t w = atomic_load_explicit(&r->write_pos, memory_order_acquire);
    uint64_t rd = atomic_load_explicit(&r->read_pos, memory_order_relaxed);
    return (size_t)(w - rd);
}

/* Bytes free to write (producer side). */
static inline size_t ring_writable(audio_ring *r) {
    uint64_t w = atomic_load_explicit(&r->write_pos, memory_order_relaxed);
    uint64_t rd = atomic_load_explicit(&r->read_pos, memory_order_acquire);
    return r->capacity - (size_t)(w - rd);
}

/* Producer: the two contiguous spans where n bytes can be written. */
static inline void ring_write_spans(audio_ring *r, size_t n, uint8_t **a, size_t *alen, uint8_t **b, size_t *blen) {
    uint64_t w = atomic_load_explicit(&r->write_pos, memory_order_relaxed);
    size_t off = (size_t)(w % r->capacity);
    size_t first = r->capacity - off < n ? r->capacity - off : n;
    *a = r->data + off; *alen = first; *b = r->data; *blen = n - first;
}

static inline void ring_commit_write(audio_ring *r, size_t n) {
    uint64_t w = atomic_load_explicit(&r->write_pos, memory_order_relaxed);
    atomic_store_explicit(&r->write_pos, w + n, memory_order_release);
}

static inline size_t ring_write(audio_ring *r, const uint8_t *src, size_t n) {
    size_t free_b = ring_writable(r);
    if (n > free_b) n = free_b;
    uint8_t *a, *b; size_t al, bl;
    ring_write_spans(r, n, &a, &al, &b, &bl);
    memcpy(a, src, al); if (bl) memcpy(b, src + al, bl);
    ring_commit_write(r, n);
    return n;
}

/* Consumer: copies up to n bytes into dst; returns bytes read. */
static inline size_t ring_read(audio_ring *r, uint8_t *dst, size_t n) {
    size_t avail = ring_readable(r);
    if (n > avail) n = avail;
    uint64_t rd = atomic_load_explicit(&r->read_pos, memory_order_relaxed);
    size_t off = (size_t)(rd % r->capacity);
    size_t first = r->capacity - off < n ? r->capacity - off : n;
    memcpy(dst, r->data + off, first); if (n > first) memcpy(dst + first, r->data, n - first);
    atomic_store_explicit(&r->read_pos, rd + n, memory_order_release);
    return n;
}

/* Consumer: drops everything readable (flush). */
static inline void ring_drop_all(audio_ring *r) {
    uint64_t w = atomic_load_explicit(&r->write_pos, memory_order_acquire);
    atomic_store_explicit(&r->read_pos, w, memory_order_release);
}
#endif
