#include "exclusive_core.h"
#include <stdio.h>
#include <string.h>

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %d: ", __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

int main(void) {
    ex_core c; ex_init(&c, 4, 1000);                       /* s16 stereo */
    uint8_t buf[4 * 2000], out[4 * 256];
    for (int i = 0; i < 2000; i++) { uint16_t v = (uint16_t)(i + 1); memcpy(buf + 4 * i, &v, 2); memcpy(buf + 4 * i + 2, &v, 2); }
    CHECK(ex_write(&c, buf, 4 * 2000) == 4 * 1000, "ring capacity respected");
    atomic_store(&c.playing, 1);
    ex_render(&c, out, 256);
    uint16_t first; memcpy(&first, out, 2);
    CHECK(first == 1, "first frame %u", first);
    for (int i = 0; i < 3; i++) ex_render(&c, out, 256);  /* 1024 frames asked, 1000 available */
    CHECK(atomic_load(&c.consumed) == 1000, "consumed %lld", (long long)atomic_load(&c.consumed));
    CHECK(atomic_load(&c.silence) == 24, "silence %lld", (long long)atomic_load(&c.silence));
    CHECK(atomic_load(&c.underruns) == 1, "underruns %lld", (long long)atomic_load(&c.underruns));
    /* Position: hw frames 0..1023 rendered 1000 source frames then 24 of silence. */
    CHECK(ex_source_position(&c, 0) == 0 && ex_source_position(&c, 300) == 300, "early positions");
    CHECK(ex_source_position(&c, 1010) == 1000, "silence does not advance the source position (%lld)", (long long)ex_source_position(&c, 1010));
    /* End of stream: running out is not an underrun. */
    atomic_store(&c.eos, 1); ex_render(&c, out, 256);
    CHECK(atomic_load(&c.underruns) == 1, "eos counted as underrun");
    /* Flush while stopped: dropped at once, counters reset, positions restart. */
    ex_write(&c, buf, 4 * 100);
    ex_flush(&c, 0);
    CHECK(atomic_load(&c.queued) == 0 && ring_readable(&c.ring) == 0, "flush dropped the ring");
    ex_write(&c, buf, 4 * 300); ex_render(&c, out, 256);
    CHECK(atomic_load(&c.consumed) == 256, "after flush consumed %lld", (long long)atomic_load(&c.consumed));
    CHECK(ex_source_position(&c, c.stream_frames - 1) == 255, "position after flush %lld", (long long)ex_source_position(&c, c.stream_frames - 1));
    /* Paused: silence is not counted against the source. */
    atomic_store(&c.playing, 0); int64_t s0 = atomic_load(&c.silence); ex_render(&c, out, 256);
    CHECK(atomic_load(&c.silence) == s0 && atomic_load(&c.consumed) == 256, "paused render consumed nothing");
    ex_free(&c);
    printf(fails ? "%d failure(s)\n" : "exclusive core: all passed\n", fails);
    return fails ? 1 : 0;
}
