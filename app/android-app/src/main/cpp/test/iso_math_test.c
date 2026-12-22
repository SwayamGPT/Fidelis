#include "iso_math.h"
#include <stdio.h>

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL: "); printf(__VA_ARGS__); printf("\n"); } } while (0)

int main(void) {
    const int rates[] = { 44100, 48000, 88200, 96000, 176400, 192000 };
    const int cfg[][2] = { { 1, 1 }, { 2, 1 }, { 4, 1 }, { 1, 0 } };   /* bInterval, high speed */
    for (unsigned r = 0; r < sizeof rates / sizeof *rates; r++) for (unsigned c = 0; c < 4; c++) {
        int us = iso_service_us(cfg[c][0], cfg[c][1]);
        iso_schedule s; iso_init(&s, rates[r], us);
        long long total = 0; int per_second = 1000000 / us;
        for (int i = 0; i < per_second * 10; i++) total += iso_next_frames(&s);
        CHECK(total == (long long)rates[r] * 10, "rate %d interval %d hs %d: %lld frames in 10 s", rates[r], cfg[c][0], cfg[c][1], total);
    }
    CHECK(iso_service_us(1, 1) == 125, "hs interval 1"); CHECK(iso_service_us(4, 1) == 1000, "hs interval 4");
    CHECK(iso_service_us(1, 0) == 1000, "fs interval 1"); CHECK(iso_packets_per_urb(125, 8000) == 64, "64 packets");
    CHECK(iso_packets_per_urb(16000, 8000) == 1, "at least one packet");
    printf(fails ? "%d failure(s)\n" : "iso_math: all passed\n", fails);
    return fails ? 1 : 0;
}
