/* The real stream loop (engine/usb_stream.c) against the simulated device (fake_usb.c). */
#include "usb_stream.h"
#include "usb_feedback.h"
#include "fake_usb.h"
#include <errno.h>
#include <pthread.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __func__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static void stats(usb_stream *s, int64_t v[ST_COUNT]) { usb_stream_stats(s, v); }

/* Frame k: every byte non-zero and k-dependent, so silence (zeros) can be told apart. */
static void frame(uint8_t *dst, int fb, long k) { for (int i = 0; i < fb; i++) dst[i] = (uint8_t)(1 + (k * 31 + i * 7) % 255); }

/* Writes n frames (prefilling before play), signals end of stream, waits until all completed. */
static long feed(usb_stream *s, int fb, long n, int wait_complete) {
    uint8_t buf[4096]; long k = 0; int played = 0;
    while (k < n) {
        int frames = (int)(sizeof buf / (size_t)fb); if (frames > n - k) frames = (int)(n - k);
        for (int i = 0; i < frames; i++) frame(buf + i * fb, fb, k + i);
        int off = 0;
        while (off < frames * fb) {
            int w = usb_stream_write(s, buf + off, frames * fb - off, 5);
            if (w < 0) return k;
            if (w == 0 && !played) { usb_stream_play(s); played = 1; }
            off += w;
        }
        k += frames;
    }
    if (!played) usb_stream_play(s);
    usb_stream_end_of_stream(s);
    if (wait_complete) {
        int64_t v[ST_COUNT];
        for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_COMPLETED] >= n || (v[ST_STATE] >= US_STOPPING && v[ST_STATE] != US_RECOVERING)) break; usleep(1000); }
    }
    return k;
}

/* Checks that the non-silent frames sent are frames 0..n-1 in order, allowing one gap. Returns frames missing. */
static long verify(fake_usb *f, int fb, long n, int allow_gap) {
    long k = 0, missing = 0; int gaps = 0; uint8_t want[64];
    for (size_t off = 0; off + (size_t)fb <= f->cap_len; off += (size_t)fb) {
        const uint8_t *p = f->cap + off; int zero = 1;
        for (int i = 0; i < fb; i++) if (p[i]) { zero = 0; break; }
        if (zero) continue;
        frame(want, fb, k);
        if (memcmp(p, want, (size_t)fb) != 0) {
            /* find where we are */
            long j = k + 1; for (; j < n; j++) { frame(want, fb, j); if (!memcmp(p, want, (size_t)fb)) break; }
            if (j >= n || !allow_gap || gaps) { CHECK(0, "frame %ld out of order or corrupted", k); return -1; }
            gaps++; missing += j - k; k = j;
        }
        k++;
    }
    CHECK(!f->overflow, "capture buffer overflow");
    CHECK(k == n, "only %ld of %ld frames arrived", k, n);
    return missing;
}

static usb_stream_config cfg(fake_usb *f, int rate, int fb, int max, int interval, int hs) {
    usb_stream_config c = { fake_ops(f), 0x01, max, interval, hs, fb, rate, 200, 8, 8000, 0, 0, 0, 0, 0, 0, 0, 2 };
    return c;
}

static void test_sync_exact(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    usb_stream_config c = cfg(&f, 44100, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    long n = 44100 * 3;
    feed(s, 6, n, 1);
    int64_t v[ST_COUNT]; stats(s, v);
    CHECK(v[ST_COMPLETED] == n, "completed %lld of %ld", (long long)v[ST_COMPLETED], n);
    CHECK(v[ST_PLAYED] <= v[ST_COMPLETED], "played beyond completed");
    CHECK(v[ST_CRC_MATCHED] >= 12 && v[ST_CRC_MISMATCHED] == 0, "host submission checkpoints: %lld matched, %lld mismatched",
        (long long)v[ST_CRC_MATCHED], (long long)v[ST_CRC_MISMATCHED]);
    usb_stream_stop(s); usb_stream_stop(s);   /* idempotent */
    stats(s, v); CHECK(v[ST_STATE] == US_STOPPED, "state %lld", (long long)v[ST_STATE]);
    CHECK(verify(&f, 6, n, 0) == 0, "not exact");
    CHECK(f.oversize == 0, "oversize packets");
    /* Nominal schedule: 44100 frames per 8000 microframes. */
    CHECK(llabs(f.frames - f.packets * 44100 / 8000) <= 6, "frames %lld for %lld packets", f.frames, f.packets);
    usb_stream_destroy(s); fake_free(&f);
}

static void test_32_384(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 8, 384);
    usb_stream_config c = cfg(&f, 384000, 8, 384, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    long n = 384000;
    feed(s, 8, n, 1);
    usb_stream_stop(s);
    CHECK(verify(&f, 8, n, 0) == 0, "32/384 not exact");
    CHECK(f.oversize == 0, "packets above 384 bytes");
    CHECK(f.frames == f.packets * 48, "not exactly 48 frames per microframe: %lld / %lld", f.frames, f.packets);
    usb_stream_destroy(s); fake_free(&f);
}

static void put32(uint8_t *b, uint32_t v) { b[0] = (uint8_t)v; b[1] = (uint8_t)(v >> 8); b[2] = (uint8_t)(v >> 16); b[3] = (uint8_t)(v >> 24); }

static void test_async_explicit(void) {
    fake_usb f; fake_init(&f, 0x01, 0x81, 6, 288);
    double per_uf = 48000.0 * 1.0005 / 8000;              /* the DAC's clock runs 0.05 % fast */
    put32(f.fb_bytes, (uint32_t)(per_uf * 65536)); f.fb_len = 4; f.fb_enabled = 1;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1);
    c.fb_kind = FB_EXPLICIT; c.fb_endpoint = 0x81; c.fb_max_bytes = 4; c.fb_interval = 4;
    int err; usb_stream *s = usb_stream_create(&c, &err);
    CHECK(s != NULL, "create %d", err);
    long n = 48000 * 2;
    feed(s, 6, n, 1);
    int64_t v[ST_COUNT]; stats(s, v);
    CHECK(v[ST_FB_ACCEPTED] > 10, "feedback accepted %lld", (long long)v[ST_FB_ACCEPTED]);
    CHECK(fabs(v[ST_FB_RATE_MILLIHZ] / 1000.0 - 48024.0) < 2, "rate %f", v[ST_FB_RATE_MILLIHZ] / 1000.0);
    CHECK(v[ST_FB_LOST] == 0, "lost (accepted %lld rejected %lld rearms %lld)", (long long)v[ST_FB_ACCEPTED], (long long)v[ST_FB_REJECTED], (long long)v[ST_FB_REARMS]);
    /* An outlier is rejected and does not move the rate (wait up to 1 s: sanitizers slow the loop). */
    long long rej = v[ST_FB_REJECTED];
    f.outlier_once = 1;
    for (int i = 0; i < 100; i++) { usleep(10000); stats(s, v); if (v[ST_FB_REJECTED] > rej) break; }
    CHECK(v[ST_FB_REJECTED] > rej, "outlier not rejected");
    CHECK(fabs(v[ST_FB_RATE_MILLIHZ] / 1000.0 - 48024.0) < 2, "outlier moved the rate");
    usb_stream_stop(s);   /* joins the reaper: the fake's counters are stable from here */
    CHECK(fabs((double)f.frames / f.packets - per_uf) < 0.01, "frames per packet %f, want %f", (double)f.frames / f.packets, per_uf);
    CHECK(verify(&f, 6, n, 0) == 0, "async not exact");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_feedback_loss(void) {
    fake_usb f; fake_init(&f, 0x01, 0x81, 6, 288);
    double per_uf = 48000.0 * 0.999 / 8000;
    put32(f.fb_bytes, (uint32_t)(per_uf * 65536)); f.fb_len = 4; f.fb_enabled = 1;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1);
    c.fb_kind = FB_EXPLICIT; c.fb_endpoint = 0x81; c.fb_max_bytes = 4; c.fb_interval = 4;
    int err; usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    usleep(20000);
    int64_t v[ST_COUNT]; stats(s, v);
    double before = v[ST_FB_RATE_MILLIHZ] / 1000.0;
    CHECK(fabs(before - 47952) < 2, "rate before %f", before);
    f.fb_enabled = 0;                                     /* the DAC stops answering */
    for (int i = 0; i < 500; i++) { stats(s, v); if (v[ST_FB_LOST]) break; usleep(1000); }
    CHECK(v[ST_FB_LOST] == 1, "loss not reported");
    CHECK(v[ST_INTERRUPTED] == 1, "loss did not withdraw integrity");
    CHECK(fabs(v[ST_FB_RATE_MILLIHZ] / 1000.0 - before) < 0.5, "did not hold the last value (%f)", v[ST_FB_RATE_MILLIHZ] / 1000.0);
    for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_FB_REARMS] >= 1) break; usleep(1000); }
    CHECK(v[ST_FB_REARMS] >= 1, "feedback not re-armed");
    f.fb_enabled = 1;                                     /* it comes back */
    for (int i = 0; i < 500; i++) { stats(s, v); if (!v[ST_FB_LOST]) break; usleep(1000); }
    CHECK(v[ST_FB_LOST] == 0, "loss flag did not clear");
    f.fb_enabled = 0;                                     /* gone for good: fails cleanly */
    for (int i = 0; i < 8000; i++) { stats(s, v); if (v[ST_STATE] == US_FAILED) break; usleep(1000); }
    CHECK(v[ST_STATE] == US_FAILED && v[ST_LAST_ERRNO] == ETIMEDOUT, "state %lld errno %lld", (long long)v[ST_STATE], (long long)v[ST_LAST_ERRNO]);
    CHECK(usb_stream_write(s, (const uint8_t *)"abcdef", 6, 0) < 0, "write accepted after failure");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_implicit(void) {
    fake_usb f; fake_init(&f, 0x01, 0x82, 6, 288);
    f.fb_service_us = 125;
    f.fb_implicit = 1; f.fb_frame_bytes = 4; f.implicit_base = 6; f.implicit_period = 80; f.implicit_extra = 1;  /* 6.0125 frames/µframe */
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1);
    c.fb_kind = FB_IMPLICIT; c.fb_endpoint = 0x82; c.fb_max_bytes = 200; c.fb_interval = 1; c.fb_frame_bytes = 4;
    int err; usb_stream *s = usb_stream_create(&c, &err);
    CHECK(s != NULL, "create %d", err);
    long n = 48000 * 2;
    feed(s, 6, n, 1);
    int64_t v[ST_COUNT]; stats(s, v);
    CHECK(fabs(v[ST_FB_RATE_MILLIHZ] / 1000.0 - 48100) < 15, "implicit rate %f (accepted %lld rejected %lld, submits %d)", v[ST_FB_RATE_MILLIHZ] / 1000.0, (long long)v[ST_FB_ACCEPTED], (long long)v[ST_FB_REJECTED], f.submits);
    usb_stream_stop(s);
    CHECK(fabs((double)f.frames / f.packets - 6.0125) < 0.01, "frames per packet %f", (double)f.frames / f.packets);
    CHECK(verify(&f, 6, n, 0) == 0, "implicit not exact");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_stall_recovers_keeping_order(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.stall_at[0] = 40; f.stalls = 1;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    long n = 48000 * 2;
    feed(s, 6, n, 0);
    int64_t v[ST_COUNT];
    for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_COMPLETED] + 3000 >= n && v[ST_RING_FRAMES] == 0 && v[ST_STATE] != US_RECOVERING) break; usleep(1000); }
    usleep(50000);
    stats(s, v);
    CHECK(v[ST_RECOVERIES] == 1, "recoveries %lld", (long long)v[ST_RECOVERIES]);
    CHECK(v[ST_CRC_MISMATCHED] == 0 && v[ST_CRC_MATCHED] > 0, "checkpoints across a recovery: %lld/%lld", (long long)v[ST_CRC_MATCHED], (long long)v[ST_CRC_MISMATCHED]);
    CHECK(v[ST_STATE] == US_STREAMING, "state after recovery %lld", (long long)v[ST_STATE]);
    CHECK(v[ST_INTERRUPTED] == 1, "integrity not withdrawn");
    CHECK(f.clear_halts >= 1, "halt not cleared");
    usb_stream_stop(s);
    long missing = verify(&f, 6, n, 1);
    /* Only the stalled URB's audio is lost (64 packets of ~6 frames); everything else in order. */
    CHECK(missing >= 0 && missing <= 64 * 7, "missing %ld frames", missing);
    CHECK(v[ST_COMPLETED] == n - missing, "completed %lld, sent %ld", (long long)v[ST_COMPLETED], n - missing);
    usb_stream_destroy(s); fake_free(&f);
}

static void test_repeated_stall_fails(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.stall_at[0] = 20; f.stall_at[1] = 60; f.stalls = 2;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    int64_t v[ST_COUNT];
    for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_STATE] == US_FAILED) break; usleep(1000); }
    CHECK(v[ST_STATE] == US_FAILED && v[ST_LAST_ERRNO] == EPIPE, "state %lld errno %lld", (long long)v[ST_STATE], (long long)v[ST_LAST_ERRNO]);
    usb_stream_destroy(s); fake_free(&f);
}

static void test_disconnect(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.disconnect_at = 30;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    int64_t v[ST_COUNT];
    for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_STATE] == US_DISCONNECTED) break; usleep(1000); }
    CHECK(v[ST_STATE] == US_DISCONNECTED && v[ST_LAST_ERRNO] == ENODEV, "state %lld", (long long)v[ST_STATE]);
    CHECK(usb_stream_write(s, (const uint8_t *)"abcdef", 6, 0) == -ENODEV, "write after disconnect");
    CHECK(usb_stream_play(s) < 0, "play after disconnect");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_flush(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    uint8_t junk[6000]; memset(junk, 0x55, sizeof junk);
    usb_stream_write(s, junk, sizeof junk, 0);
    CHECK(usb_stream_flush(s) == 0, "flush timed out");
    int64_t v[ST_COUNT]; stats(s, v);
    CHECK(v[ST_QUEUED] == 0 && v[ST_COMPLETED] == 0 && v[ST_PLAYED] == 0, "counters not reset");
    size_t before = f.cap_len;
    long n = 48000;
    feed(s, 6, n, 1);
    usb_stream_stop(s);
    int junk_frames = 0;
    for (size_t i = before; i + 6 <= f.cap_len; i += 6) if (!memcmp(f.cap + i, junk, 6)) junk_frames++;
    CHECK(junk_frames == 0, "%d flushed frames were sent", junk_frames);
    CHECK(verify(&f, 6, n, 0) == 0, "after flush not exact");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_position_paced(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 4, 200);
    f.pace_us_per_packet = 1000;                                       /* full speed, real time */
    f.data_service_us = 1000;
    usb_stream_config c = cfg(&f, 48000, 4, 200, 1, 0); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    uint8_t buf[4 * 9600]; for (int i = 0; i < 9600; i++) frame(buf + 4 * i, 4, i);
    usb_stream_write(s, buf, sizeof buf, 0);                          /* 200 ms */
    usb_stream_play(s);
    int64_t v[ST_COUNT]; int64_t last = 0; int mono = 1;
    /* Audio starts after the silence already in flight (up to 8 URBs = 64 ms): wait for it to move. */
    for (int i = 0; i < 200; i++) { stats(s, v); if (v[ST_PLAYED] > 0) break; usleep(1000); }
    struct timespec a, b; clock_gettime(CLOCK_MONOTONIC, &a);
    int64_t start = v[ST_PLAYED]; last = start;
    for (int i = 0; i < 20; i++) { usleep(5000); stats(s, v); if (v[ST_PLAYED] < last) mono = 0; last = v[ST_PLAYED]; }
    clock_gettime(CLOCK_MONOTONIC, &b);
    double elapsed = (b.tv_sec - a.tv_sec) + (b.tv_nsec - a.tv_nsec) / 1e9;
    double want = 48000 * elapsed, got = (double)(v[ST_PLAYED] - start);
    /* The estimate follows real time between 8 ms URB completions (within ~1.5 URBs). */
    CHECK(fabs(got - want) < 48000 * 0.012, "advanced %.0f frames in %.3f s (want %.0f)", got, elapsed, want);
    CHECK(mono, "position went backwards");
    CHECK(v[ST_PLAYED] <= v[ST_SUBMITTED], "played beyond submitted");
    usb_stream_destroy(s); fake_free(&f);
}

static void test_controller(void) {
    fb_ctl c; fb_init(&c, FB_EXPLICIT, 44100, 1000, 0, 0, 100);
    uint8_t b[4] = { 0 };
    uint32_t v = (uint32_t)(44.1 * 16384); b[0] = (uint8_t)v; b[1] = (uint8_t)(v >> 8); b[2] = (uint8_t)(v >> 16);
    CHECK(fb_offer_raw(&c, b, 3) == 1, "10.14 at full speed");
    CHECK(fb_offer_raw(&c, b, 2) == 0, "short value accepted");
    uint32_t q = (uint32_t)(44.1 * 65536); uint8_t b4[4] = { (uint8_t)q, (uint8_t)(q >> 8), (uint8_t)(q >> 16), (uint8_t)(q >> 24) };
    CHECK(fb_offer_raw(&c, b4, 4) == 0, "16.16 at full speed accepted without the quirk");
    fb_ctl k; fb_init(&k, FB_EXPLICIT, 44100, 1000, 0, 1, 100);
    CHECK(fb_offer_raw(&k, b4, 4) == 1, "quirk");
    long sum = 0; for (int i = 0; i < 1000; i++) sum += fb_next_frames(&c);
    CHECK(labs(sum - 44100) <= 1, "1000 ms gave %ld frames", sum);
    for (int i = 0; i < 2000; i++) { int n = fb_next_frames(&c); if (n < 43 || n > 46) { CHECK(0, "unbounded packet %d", n); break; } }
}


/* DoP: markers alternate on the wire across start-up silence, underruns, pause/resume and URB
 * boundaries; silence is the DSD idle pattern; the 16 DSD bits of every audio frame arrive intact. */
static void test_dop_framing(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.record_all = 1; f.pace_us_per_packet = 125;     /* real time: silence is bounded */
    usb_stream_config c = cfg(&f, 176400, 6, 288, 1, 1); c.dop = 1; c.channels = 2;
    int err; usb_stream *s = usb_stream_create(&c, &err);
    CHECK(s != NULL, "create %d", err);
    usb_stream_play(s);                                   /* silence first: the decoder is late */
    usleep(5000);
    /* DoP audio as a decoder writes it: markers start at 05 regardless of the wire's phase. */
    long n = 30000; uint8_t buf[6 * 1000]; long k = 0; int paused = 0;
    while (k < n) {
        int frames = 1000; if (frames > n - k) frames = (int)(n - k);
        for (int i = 0; i < frames; i++) {
            long g = k + i; uint8_t m = (g % 2 == 0) ? 0x05 : 0xFA;
            for (int ch = 0; ch < 2; ch++) { uint8_t *p = buf + i * 6 + ch * 3; p[0] = (uint8_t)(g * 7 + ch); p[1] = (uint8_t)(g >> 3); p[2] = m; }
        }
        int off = 0;
        while (off < frames * 6) { int w = usb_stream_write(s, buf + off, frames * 6 - off, 5); if (w < 0) break; off += w; }
        k += frames;
        if (k == 10000) usleep(4000);                     /* an underrun mid-stream */
        if (k == 20000 && !paused) { usb_stream_pause(s); usleep(3000); usb_stream_play(s); paused = 1; }
    }
    usb_stream_end_of_stream(s);
    int64_t v[ST_COUNT];
    for (int i = 0; i < 3000; i++) { stats(s, v); if (v[ST_COMPLETED] >= n) break; usleep(1000); }
    usleep(3000);
    usb_stream_stop(s);
    CHECK(!f.overflow, "capture overflow");
    /* Every captured frame: markers alternate without a single break; payload is idle or the source. */
    long frames = (long)(f.cap_len / 6), breaks = 0, idle = 0, audio = 0, wrong = 0;
    uint8_t prev = 0; long next_audio = 0;
    for (long i = 0; i < frames; i++) {
        const uint8_t *p = f.cap + i * 6;
        if (p[2] != 0x05 && p[2] != 0xFA) { breaks++; continue; }
        if (p[5] != p[2]) breaks++;                       /* both channels carry the frame's marker */
        if (i > 0 && p[2] == prev) breaks++;
        prev = p[2];
        if (p[0] == 0x69 && p[1] == 0x69 && p[3] == 0x69 && p[4] == 0x69) { idle++; continue; }
        if (p[0] != (uint8_t)(next_audio * 7) || p[1] != (uint8_t)(next_audio >> 3) || p[3] != (uint8_t)(next_audio * 7 + 1)) wrong++;
        next_audio++; audio++;
    }
    CHECK(breaks == 0, "%ld marker breaks in %ld frames", breaks, frames);
    CHECK(audio == n, "%ld of %ld audio frames", audio, n);
    CHECK(wrong == 0, "%ld audio frames with altered DSD bits", wrong);
    CHECK(idle > 0, "no DSD idle silence was inserted");
    usb_stream_destroy(s); fake_free(&f);
}

/* Isolated packet losses are counted and the stream goes on. */
static void test_isolated_losses_continue(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.packet_error_every = 997;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    usleep(150000);
    int64_t v[ST_COUNT]; stats(s, v);
    CHECK(v[ST_STATE] == US_STREAMING, "state %lld", (long long)v[ST_STATE]);
    CHECK(v[ST_LOST_PACKETS] > 0, "no losses counted");
    CHECK(v[ST_RECOVERIES] == 0, "isolated losses started a recovery");
    usb_stream_destroy(s); fake_free(&f);
}

/* Nothing getting through for a second: one recovery, then failure (never silent forever). */
static void test_nothing_through_fails(void) {
    fake_usb f; fake_init(&f, 0x01, 0, 6, 288);
    f.pace_us_per_packet = 125;
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1); int err;
    usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    usleep(50000);
    atomic_store(&f.fail_all, 1);
    int64_t v[ST_COUNT];
    for (int i = 0; i < 6000; i++) { stats(s, v); if (v[ST_STATE] == US_FAILED) break; usleep(1000); }
    CHECK(v[ST_STATE] == US_FAILED, "state %lld after failing transfers", (long long)v[ST_STATE]);
    CHECK(v[ST_RECOVERIES] <= 1, "recoveries %lld", (long long)v[ST_RECOVERIES]);
    usb_stream_destroy(s); fake_free(&f);
}

/* A DAC clock ±500 ppm off nominal, followed for 30 virtual minutes: exactly the DAC's rate. */
static void drift(double ppm, double minutes) {
    fake_usb f; fake_init(&f, 0x01, 0x81, 6, 288);
    f.fb_service_us = 1000;
    double per_uf = 48000.0 * (1 + ppm * 1e-6) / 8000;
    put32(f.fb_bytes, (uint32_t)(per_uf * 65536 + 0.5)); f.fb_len = 4; atomic_store(&f.fb_enabled, 1);
    usb_stream_config c = cfg(&f, 48000, 6, 288, 1, 1);
    c.fb_kind = FB_EXPLICIT; c.fb_endpoint = 0x81; c.fb_max_bytes = 4; c.fb_interval = 4;
    int err; usb_stream *s = usb_stream_create(&c, &err);
    usb_stream_play(s);
    long long target = (long long)(minutes * 60 * 8000);
    for (;;) {   /* f.packets is written by the reaper under f.m */
        pthread_mutex_lock(&f.m); long long p = f.packets; pthread_mutex_unlock(&f.m);
        if (p >= target) break;
        usleep(2000);
    }
    int64_t v[ST_COUNT]; stats(s, v);
    usb_stream_stop(s);
    double want = (double)f.packets * per_uf / 65536.0 * 65536.0;
    double exact = (uint32_t)(per_uf * 65536 + 0.5) / 65536.0 * (double)f.packets;
    (void)want;
    CHECK(fabs((double)f.frames - exact) < 64, "%+.0f ppm: %lld frames in %lld packets, want %.0f", ppm, f.frames, f.packets, exact);
    CHECK(v[ST_FB_LOST] == 0, "feedback lost while following the drift");
    double hz = v[ST_FB_RATE_MILLIHZ] / 1000.0;
    CHECK(fabs((hz - 48000) / 48000 * 1e6 - ppm) < 2, "measured %.1f ppm", (hz - 48000) / 48000 * 1e6);
    usb_stream_destroy(s); fake_free(&f);
}
static void test_clock_drift(void) { drift(+500, 30); drift(-500, 5); }

#include <signal.h>
static const char *current = "start";
static void on_crash(int sig) {
    char m[160]; int n = snprintf(m, sizeof m, "CRASH (signal %d) in %s\n", sig, current);
    if (n > 0) { ssize_t w = write(2, m, (size_t)n); (void)w; }
    _exit(128 + sig);
}
#define RUN(t) do { current = #t; fprintf(stderr, "-- %s\n", #t); t(); } while (0)

int main(void) {
    signal(SIGSEGV, on_crash); signal(SIGBUS, on_crash); signal(SIGABRT, on_crash);
    setvbuf(stdout, NULL, _IONBF, 0);
    RUN(test_controller);
    RUN(test_sync_exact);
    RUN(test_32_384);
    RUN(test_async_explicit);
    RUN(test_feedback_loss);
    RUN(test_implicit);
    RUN(test_stall_recovers_keeping_order);
    RUN(test_repeated_stall_fails);
    RUN(test_disconnect);
    RUN(test_flush);
    RUN(test_position_paced);
    RUN(test_dop_framing);
    RUN(test_isolated_losses_continue);
    RUN(test_nothing_through_fails);
    RUN(test_clock_drift);
    printf(fails ? "%d failure(s)\n" : "stream: all passed\n", fails);
    return fails ? 1 : 0;
}
