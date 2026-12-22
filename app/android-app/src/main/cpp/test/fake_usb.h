/* A simulated USB audio device behind usb_ops, for host tests of the stream loop. It completes
 * URBs in submission order (optionally paced in real time), records what the OUT endpoint was
 * sent, answers feedback (explicit values or implicit IN frame counts) and injects stalls,
 * packet errors and disconnects on request. */
#ifndef FAKE_USB_H
#define FAKE_USB_H
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stddef.h>
#include "usb_ops.h"

typedef struct {
    pthread_mutex_t m; pthread_cond_t c;
    struct { struct usbdevfs_urb *u; int discarded; long long due; } q[64]; int n;
    /* Virtual bus time (µs): URBs complete in the order they would on the wire. */
    int data_service_us, fb_service_us;
    long long vnow, data_tail, fb_tail;
    int data_ep, fb_ep;
    int pace_us_per_packet;     /* 0 = complete immediately */
    long long next_due_ns;
    /* recording: only non-silent frames are kept (silence before play() can be endless);
     * record_all keeps every byte (DoP silence is not zero), bounded by cap_size */
    int record_all;
    uint8_t *cap; size_t cap_len, cap_size;
    long long packets, frames; int frame_bytes, max_packet;
    int oversize;               /* packets larger than max_packet */
    int data_completions, clear_halts, submits;
    /* feedback */
    int fb_implicit; int fb_frame_bytes;
    uint8_t fb_bytes[4]; int fb_len;
    _Atomic int fb_enabled;     /* changed by the test while the stream runs */
    _Atomic int outlier_once;   /* next explicit answer is 0.8 % off */
    int overflow;               /* the capture buffer was too small */
    int implicit_period, implicit_extra;  /* every implicit_period-th packet carries +1 frame */
    long long implicit_count; int implicit_base;
    /* injections (data completion numbers, 1-based) */
    int stall_at[4]; int stalls;
    int disconnect_at; int gone;
    int packet_error_every;     /* every Nth data packet fails (isolated loss), 0 = never */
    _Atomic int fail_all;       /* every data URB completes with an error (nothing gets through) */
    long long packet_counter;
} fake_usb;

void fake_init(fake_usb *f, int data_ep, int fb_ep, int frame_bytes, int max_packet);
usb_ops fake_ops(fake_usb *f);
void fake_free(fake_usb *f);
#endif
