/* Isochronous packet arithmetic shared by the probe, the streaming engine and the host tests.
 * Mirrors IsoSchedule in audio-api (UsbCapabilities.kt). No allocation, no system calls. */
#ifndef FIDELIS_ISO_MATH_H
#define FIDELIS_ISO_MATH_H
#include <stdint.h>

typedef struct {
    int64_t num;   /* rate * service interval (us); frames per packet = num / 1e6 */
    int64_t acc;
} iso_schedule;

/* Service interval in microseconds: 2^(bInterval-1) units of 125 us (high speed) or 1 ms. */
static inline int iso_service_us(int b_interval, int high_speed) {
    int e = b_interval < 1 ? 0 : (b_interval > 16 ? 15 : b_interval - 1);
    return (high_speed ? 125 : 1000) << e;
}

static inline void iso_init(iso_schedule *s, int rate, int service_us) { s->num = (int64_t)rate * service_us; s->acc = 0; }

/* Frames for the next packet at the nominal clock (fractional accumulator, exact over time). */
static inline int iso_next_frames(iso_schedule *s) {
    s->acc += s->num;
    int64_t n = s->acc / 1000000;
    s->acc -= n * 1000000;
    return (int)n;
}

/* Packets in one URB of about target_us (at least 1). */
static inline int iso_packets_per_urb(int service_us, int target_us) { int n = target_us / service_us; return n < 1 ? 1 : n; }
#endif
