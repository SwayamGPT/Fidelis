#include "usb_feedback.h"
#include <math.h>

void fb_init(fb_ctl *f, int kind, int rate, int data_service_us, int high_speed, int quirk1616, int max_frames) {
    *f = (fb_ctl){ 0 };
    f->kind = kind; f->high_speed = high_speed; f->quirk1616 = quirk1616;
    f->data_service_us = data_service_us;
    f->nominal = (double)rate * data_service_us / 1e6;
    f->avg = f->nominal;
    f->max_frames = max_frames;
    int64_t per_second = 1000000 / data_service_us;
    f->lost_packets = 50 > per_second / 20 ? 50 : per_second / 20;   /* >= 50 packets, ~50 ms */
    f->rearm_packets = per_second * 2;                                /* 2 s */
}

static int accept(fb_ctl *f, double v, int check_outlier) {
    double tol = f->nominal * 0.02;
    if (!(v > 0) || fabs(v - f->nominal) > tol) { f->rejected_range++; return 0; }
    if (check_outlier && f->count >= 4 && fabs(v - f->avg) > f->avg * 0.005) { f->rejected_outlier++; return 0; }
    f->hist[f->idx] = v; f->idx = (f->idx + 1) % 8; if (f->count < 8) f->count++;
    double s = 0; for (int i = 0; i < f->count; i++) s += f->hist[i];
    f->avg = s / f->count;
    f->have = 1; f->since_valid = 0; f->lost = 0; f->accepted++;
    return 1;
}

int fb_offer_raw(fb_ctl *f, const uint8_t *b, int len) {
    double per_unit;
    if (f->high_speed || f->quirk1616) {
        if (len < 4) { f->rejected_length++; return 0; }
        uint32_t v = (uint32_t)b[0] | ((uint32_t)b[1] << 8) | ((uint32_t)b[2] << 16) | ((uint32_t)b[3] << 24);
        per_unit = v / 65536.0;
    } else {
        if (len < 3) { f->rejected_length++; return 0; }
        uint32_t v = (uint32_t)b[0] | ((uint32_t)b[1] << 8) | ((uint32_t)b[2] << 16);
        per_unit = v / 16384.0;
    }
    double unit_us = f->high_speed ? 125.0 : 1000.0;
    return accept(f, per_unit * (f->data_service_us / unit_us), 1);
}

int fb_offer_frames(fb_ctl *f, double frames) {
    if (!(frames > 0) || fabs(frames - f->nominal) > f->nominal * 0.02 + 1.0) { f->rejected_range++; return 0; }
    if (f->have) { f->since_valid = 0; f->lost = 0; }   /* the DAC is alive */
    f->blk_sum += frames;
    if (++f->blk_n < 256) return 0;
    double v = f->blk_sum / f->blk_n;
    f->blk_sum = 0; f->blk_n = 0;
    return accept(f, v, 1);
}

int fb_next_frames(fb_ctl *f) {
    f->acc += fb_rate(f);
    int n = (int)f->acc;
    int lo = (int)floor(f->nominal) - 1, hi = (int)ceil(f->nominal) + 1;
    if (lo < 0) lo = 0;
    if (n < lo) n = lo;
    if (n > hi) n = hi;
    if (n > f->max_frames) n = f->max_frames;
    f->acc -= n;
    /* Keep the accumulator bounded if a clamp bit: never build up more than a packet of debt. */
    if (f->acc > f->nominal) f->acc = f->nominal;
    if (f->acc < -f->nominal) f->acc = -f->nominal;
    return n;
}

int fb_tick(fb_ctl *f, int packets) {
    if (f->kind == FB_NONE) return 0;
    f->since_valid += packets;
    if (f->since_valid > f->lost_packets && f->have) f->lost = 1;
    if (!f->have && f->since_valid > f->lost_packets) f->lost = 1;   /* never got any */
    return f->since_valid > f->rearm_packets;
}

double fb_rate(const fb_ctl *f) { return f->have ? f->avg : f->nominal; }
