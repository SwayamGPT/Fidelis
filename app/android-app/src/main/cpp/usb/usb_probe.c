/* P0: proves that Android's granted USB file descriptor allows the usbfs operations a direct
 * USB audio transport needs. Streams ~16 ms of silence: SETINTERFACE (done by the caller),
 * SUBMITURB / REAPURB for two ISO OUT URBs, one feedback ISO IN URB, then DISCARDURB for
 * anything still pending. Every step is reported with errno and timing. Completion means the
 * host controller finished the transfer, not that the DAC played it. */
#include "usb_probe.h"
#include "iso_math.h"
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

static long long now_us(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (long long)t.tv_sec * 1000000 + t.tv_nsec / 1000; }

typedef struct { char *buf; size_t len, used; int failed; } report;

static void stage(report *r, const char *name, int ok, int err, long long us, const char *fmt, ...) {
    char detail[256]; va_list ap; va_start(ap, fmt); vsnprintf(detail, sizeof detail, fmt, ap); va_end(ap);
    for (char *c = detail; *c; c++) if (*c == '|' || *c == '\n') *c = ' ';
    if (r->used < r->len) {
        int n = snprintf(r->buf + r->used, r->len - r->used, "%s|%d|%d|%lld|%s\n", name, ok ? 1 : 0, err, us, detail);
        if (n > 0) r->used += (size_t)n;
    }
    if (!ok) r->failed = 1;
}

int usb_set_interface(int fd, int iface, int alt) {
    struct usbdevfs_setinterface si = { .interface = (unsigned)iface, .altsetting = (unsigned)alt };
    return ioctl(fd, USBDEVFS_SETINTERFACE, &si) < 0 ? -errno : 0;
}

int usb_get_speed(int fd) { int s = ioctl(fd, USBDEVFS_GET_SPEED); return s < 0 ? -errno : s; }

static struct usbdevfs_urb *iso_urb(int ep, int packets, const int *lengths, unsigned char *buf, int buf_len) {
    struct usbdevfs_urb *u = calloc(1, sizeof(struct usbdevfs_urb) + (size_t)packets * sizeof(struct usbdevfs_iso_packet_desc));
    if (!u) return NULL;
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char)ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->buffer = buf;
    u->buffer_length = buf_len;
    u->number_of_packets = packets;
    for (int i = 0; i < packets; i++) u->iso_frame_desc[i].length = (unsigned)lengths[i];
    return u;
}

/* Reaps one URB, waiting up to timeout_ms. Returns the URB or NULL with *err set. */
static struct usbdevfs_urb *reap(int fd, int timeout_ms, int *err) {
    long long end = now_us() + (long long)timeout_ms * 1000;
    for (;;) {
        void *got = NULL;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &got) == 0) { *err = 0; return got; }
        if (errno != EAGAIN) { *err = errno; return NULL; }
        if (now_us() > end) { *err = ETIMEDOUT; return NULL; }
        usleep(1000);
    }
}

int usb_probe_stream(const probe_params *p, char *out, size_t out_len) {
    report r = { out, out_len, 0, 0 };
    out[0] = 0;
    int speed = usb_get_speed(p->fd);
    int hs = speed >= 3;
    stage(&r, "speed", 1, speed < 0 ? -speed : 0, 0, "%s", speed == 3 ? "high speed" : speed == 2 ? "full speed" : speed >= 5 ? "super speed" : speed == 1 ? "low speed" : "unknown (assuming full speed)");
    if (speed < 0) hs = 0;  /* informational: older kernels lack GET_SPEED */

    int service_us = iso_service_us(p->data_interval, hs);
    iso_schedule sched; iso_init(&sched, p->rate, service_us);
    int packets = iso_packets_per_urb(service_us, 8000);
    const int nurb = 2;
    struct usbdevfs_urb *urbs[2] = { 0 }; unsigned char *bufs[2] = { 0 };
    int submitted[2] = { 0 }, reaped_ok = 0;
    struct usbdevfs_urb *fb = NULL; unsigned char *fbbuf = NULL; int fb_submitted = 0;

    /* Submit: two URBs of silence with correctly sized packets. */
    int *lens = calloc((size_t)packets, sizeof(int));
    for (int k = 0; k < nurb && lens; k++) {
        int total = 0;
        for (int i = 0; i < packets; i++) { int f = iso_next_frames(&sched); int b = f * p->frame_bytes; if (b > p->data_max_bytes) b = p->data_max_bytes; lens[i] = b; total += b; }
        bufs[k] = calloc(1, (size_t)total + 1);
        urbs[k] = bufs[k] ? iso_urb(p->data_ep, packets, lens, bufs[k], total) : NULL;
        if (!urbs[k]) { stage(&r, "submit", 0, ENOMEM, 0, "allocation failed"); goto cleanup; }
        long long t0 = now_us();
        if (ioctl(p->fd, USBDEVFS_SUBMITURB, urbs[k]) < 0) {
            int e = errno;
            stage(&r, "submit", 0, e, now_us() - t0, "SUBMITURB #%d on ep 0x%02x failed: %s", k + 1, p->data_ep, strerror(e));
            goto cleanup;
        }
        submitted[k] = 1;
        stage(&r, "submit", 1, 0, now_us() - t0, "URB #%d: %d packets, %d bytes (service %d us)", k + 1, packets, total, service_us);
    }

    /* Complete: reap both, with per-packet status. */
    for (int k = 0; k < nurb; k++) {
        long long t0 = now_us(); int e = 0;
        struct usbdevfs_urb *u = reap(p->fd, 1000, &e);
        if (!u) { stage(&r, "complete", 0, e, now_us() - t0, "REAPURB: %s", strerror(e)); goto cleanup; }
        int idx = u == urbs[0] ? 0 : 1;
        submitted[idx] = 0;
        int bad = 0, actual = 0;
        for (int i = 0; i < u->number_of_packets; i++) { if (u->iso_frame_desc[i].status) bad++; actual += (int)u->iso_frame_desc[i].actual_length; }
        int ok = u->status == 0 && bad == 0;
        stage(&r, "complete", ok, u->status < 0 ? -u->status : 0, now_us() - t0, "URB #%d status %d, %d/%d packets ok, %d bytes sent (host-controller completion)", idx + 1, u->status, u->number_of_packets - bad, u->number_of_packets, actual);
        if (!ok) goto cleanup;
        reaped_ok++;
    }

    /* Feedback: one ISO IN URB on the feedback endpoint. */
    if (p->fb_ep) {
        int fblen = p->fb_max_bytes > 0 ? p->fb_max_bytes : 4;
        fbbuf = calloc(1, (size_t)fblen);
        fb = fbbuf ? iso_urb(p->fb_ep, 1, &fblen, fbbuf, fblen) : NULL;
        long long t0 = now_us();
        if (!fb || ioctl(p->fd, USBDEVFS_SUBMITURB, fb) < 0) {
            int e = fb ? errno : ENOMEM;
            stage(&r, "feedback", 0, e, now_us() - t0, "SUBMITURB on feedback ep 0x%02x failed: %s", p->fb_ep, strerror(e));
            goto cleanup;
        }
        fb_submitted = 1;
        int e = 0;
        struct usbdevfs_urb *u = reap(p->fd, 1000, &e);
        if (!u) { stage(&r, "feedback", 0, e, now_us() - t0, "REAPURB on feedback: %s", strerror(e)); goto cleanup; }
        fb_submitted = 0;
        int n = (int)u->iso_frame_desc[0].actual_length;
        char hex[64] = { 0 }; for (int i = 0; i < n && i < 8; i++) snprintf(hex + i * 3, sizeof hex - (size_t)i * 3, "%02x ", fbbuf[i]);
        stage(&r, "feedback", u->status == 0 && n > 0, u->status < 0 ? -u->status : 0, now_us() - t0,
              "%d bytes: %s(fb interval %d, data interval %d)", n, hex, p->fb_interval, p->data_interval);
    } else {
        stage(&r, "feedback", 1, 0, 0, "no feedback endpoint (synchronous or adaptive)");
    }

cleanup:
    {
        int discarded = 0, discard_err = 0;
        for (int k = 0; k < nurb; k++) if (submitted[k]) {
            if (ioctl(p->fd, USBDEVFS_DISCARDURB, urbs[k]) < 0 && errno != EINVAL) discard_err = errno;
            int e; reap(p->fd, 200, &e); discarded++;
        }
        if (fb_submitted) { if (ioctl(p->fd, USBDEVFS_DISCARDURB, fb) < 0 && errno != EINVAL) discard_err = errno; int e; reap(p->fd, 200, &e); discarded++; }
        stage(&r, "discard", discard_err == 0, discard_err, 0, "%d pending URB(s) discarded and reaped", discarded);
    }
    for (int k = 0; k < nurb; k++) { free(urbs[k]); free(bufs[k]); }
    free(fb); free(fbbuf); free(lens);
    (void)reaped_ok;
    return r.failed ? -1 : 0;
}
