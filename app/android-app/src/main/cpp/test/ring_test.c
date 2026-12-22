#include "audio_ring_buffer.h"
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL: "); printf(__VA_ARGS__); printf("\n"); } } while (0)

static audio_ring R;
#define TOTAL (6 * 1000 * 1000)

static void *producer(void *a) {
    (void)a; uint8_t buf[997]; uint32_t v = 0; size_t sent = 0;
    while (sent < TOTAL) {
        size_t n = sizeof buf; if (n > TOTAL - sent) n = TOTAL - sent;
        for (size_t i = 0; i < n; i++) buf[i] = (uint8_t)(v + i);
        size_t done = 0;
        while (done < n) done += ring_write(&R, buf + done, n - done);
        v += (uint32_t)n; sent += n;
    }
    return NULL;
}

int main(void) {
    /* Wrap-around and capacity limits. */
    uint8_t store[12]; ring_init(&R, store, sizeof store);
    uint8_t in[10] = { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 }, out[12];
    CHECK(ring_write(&R, in, 10) == 10, "write 10");
    CHECK(ring_write(&R, in, 10) == 2, "only 2 free");
    CHECK(ring_read(&R, out, 8) == 8 && out[7] == 8, "read 8");
    CHECK(ring_write(&R, in, 6) == 6, "wrapped write");
    CHECK(ring_readable(&R) == 10, "10 readable");
    ring_read(&R, out, 10);
    CHECK(out[0] == 9 && out[1] == 10 && out[2] == 1 && out[3] == 2 && out[4] == 1 && out[9] == 6, "order across the wrap");
    ring_write(&R, in, 5); ring_drop_all(&R);
    CHECK(ring_readable(&R) == 0 && ring_writable(&R) == 12, "drop all");

    /* Concurrent producer/consumer: every byte arrives once, in order. */
    uint8_t *big = malloc(4099); ring_init(&R, big, 4099);
    pthread_t t; pthread_create(&t, NULL, producer, NULL);
    size_t got = 0; uint32_t expect = 0; int bad = 0; uint8_t chunk[577];
    while (got < TOTAL) {
        size_t n = ring_read(&R, chunk, sizeof chunk);
        for (size_t i = 0; i < n; i++) if (chunk[i] != (uint8_t)(expect + i)) bad++;
        expect += (uint32_t)n; got += n;
    }
    pthread_join(t, NULL);
    CHECK(bad == 0, "%d corrupted bytes under concurrency", bad);
    free(big);
    printf(fails ? "%d failure(s)\n" : "ring: all passed\n", fails);
    return fails ? 1 : 0;
}
