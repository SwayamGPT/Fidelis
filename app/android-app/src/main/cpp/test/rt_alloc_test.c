/*
 * Real-time paths allocate nothing: malloc/calloc/realloc are wrapped (-Wl,--wrap) and counted.
 * After the stream (USB reap/submit thread) and the AAudio callback core are set up and warm,
 * seconds of steady streaming and callbacks must not allocate at all, on any thread.
 */
#include "usb_stream.h"
#include "fake_usb.h"
#include "exclusive_core.h"
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static atomic_long allocs;
void *__real_malloc(size_t n); void *__real_calloc(size_t a, size_t b); void *__real_realloc(void *p, size_t n);
void *__wrap_malloc(size_t n) { atomic_fetch_add(&allocs, 1); return __real_malloc(n); }
void *__wrap_calloc(size_t a, size_t b) { atomic_fetch_add(&allocs, 1); return __real_calloc(a, b); }
void *__wrap_realloc(void *p, size_t n) { atomic_fetch_add(&allocs, 1); return __real_realloc(p, n); }

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __func__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static void usb_stream_steady_state(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    usb_stream_config c = { fake_ops(&f), 0x01, 288, 1, 1, 6, 44100, 200, 8, 8000, 0, 0, 0, 0, 0, 0, 0, 2 };
    int err; usb_stream *s = usb_stream_create(&c, &err);
    static uint8_t buf[6 * 512];
    for (int i = 0; i < (int)sizeof buf; i++) buf[i] = (uint8_t)(1 + i % 251);
    /* Warm up: prefill, start, run a while. */
    for (int i = 0; i < 20; i++) usb_stream_write(s, buf, sizeof buf, 5);
    usb_stream_play(s);
    for (int i = 0; i < 200; i++) { usb_stream_write(s, buf, sizeof buf, 5); }
    long before = atomic_load(&allocs);
    /* Steady state: ~2 s of audio written and streamed. */
    for (int i = 0; i < 400; i++) { usb_stream_write(s, buf, sizeof buf, 5); }
    int64_t v[ST_COUNT]; usb_stream_stats(s, v);
    long during = atomic_load(&allocs) - before;
    CHECK(v[ST_COMPLETED] > 44100, "streamed only %lld frames", (long long)v[ST_COMPLETED]);
    CHECK(during == 0, "%ld allocation(s) while streaming", during);
    usb_stream_stop(s); usb_stream_destroy(s); fake_free(&f);
}

static void exclusive_callback_steady_state(void) {
    ex_core c; ex_init(&c, 8, 48000 / 2);
    static uint8_t in[8 * 480], out[8 * 192];
    memset(in, 7, sizeof in);
    ex_write(&c, in, sizeof in); ex_render(&c, out, 192);
    long before = atomic_load(&allocs);
    for (int i = 0; i < 20000; i++) { ex_write(&c, in, 8 * 192); ex_render(&c, out, 192); }
    ex_flush(&c, 1); ex_render(&c, out, 192);
    CHECK(atomic_load(&allocs) - before == 0, "the callback core allocated");
    ex_free(&c);
}

int main(void) {
    usb_stream_steady_state();
    exclusive_callback_steady_state();
    if (fails) { printf("%d failure(s)\n", fails); return 1; }
    printf("rt_alloc: no allocation in steady-state streaming or callbacks\n");
    return 0;
}
