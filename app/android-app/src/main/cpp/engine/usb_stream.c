/* Direct USB isochronous streaming over usbfs (synchronous and adaptive endpoints; asynchronous
 * endpoints with feedback are refused by the capability layer until a DAC needs them).
 * One stream thread keeps urb_count URBs in flight: it reaps one, fills it from the ring
 * (silence when paused, at end of stream, or on underrun), and resubmits it. */
#include "usb_stream.h"
#include "../audio/audio_ring_buffer.h"
#include "../usb/iso_math.h"
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#define MAX_URBS 16

typedef struct {
    struct usbdevfs_urb *urb;
    uint8_t *buf;
    int64_t audio_frames;   /* audio (not silence) frames in this URB */
    uint32_t generation;    /* flush generation it was filled in */
    int in_flight;
} urb_slot;

struct usb_stream {
    usb_stream_config cfg;
    audio_ring ring;
    uint8_t *ring_storage;
    urb_slot slots[MAX_URBS];
    int packets;
    int service_us;
    iso_schedule sched;
    pthread_t thread;
    int thread_started;

    _Atomic int state;
    _Atomic int playing;
    _Atomic int eos;
    _Atomic uint32_t flush_req;      /* producer increments */
    _Atomic uint32_t flush_done;     /* consumer acknowledges */
    uint32_t generation;             /* consumer-side current generation */

    _Atomic int64_t queued, submitted, completed, inflight_audio;
    _Atomic int64_t underruns, urb_errors, packet_errors, urbs_completed;
    _Atomic int last_errno;
    _Atomic int priority;            /* 2 SCHED_FIFO, 1 nice -19, 0 none */
    _Atomic int interrupted;
    int starving;                    /* consumer: currently in an underrun */
};

static void set_priority(usb_stream *s) {
    struct sched_param p = { .sched_priority = 2 };
    if (sched_setscheduler(0, SCHED_FIFO, &p) == 0) { atomic_store(&s->priority, 2); return; }
    if (setpriority(PRIO_PROCESS, 0, -19) == 0) { atomic_store(&s->priority, 1); return; }
    atomic_store(&s->priority, 0);
}

/* Fills one URB: packet sizes from the nominal schedule, audio from the ring when playing. */
static void fill(usb_stream *s, urb_slot *sl) {
    uint32_t req = atomic_load_explicit(&s->flush_req, memory_order_acquire);
    if (req != s->generation) {
        ring_drop_all(&s->ring);
        s->generation = req;
        s->starving = 0;
        atomic_store_explicit(&s->flush_done, req, memory_order_release);
    }
    int fb = s->cfg.frame_bytes;
    int playing = atomic_load_explicit(&s->playing, memory_order_acquire);
    int eos = atomic_load_explicit(&s->eos, memory_order_acquire);
    int64_t audio = 0;
    int off = 0, short_fill = 0;
    for (int i = 0; i < s->packets; i++) {
        int frames = iso_next_frames(&s->sched);
        int bytes = frames * fb;
        if (bytes > s->cfg.max_packet_bytes) bytes = s->cfg.max_packet_bytes / fb * fb;
        int got = 0;
        if (playing) {
            got = (int)ring_read(&s->ring, sl->buf + off, (size_t)bytes);
            got = got / fb * fb;
            if (got < bytes) short_fill = 1;
        }
        if (got < bytes) memset(sl->buf + off + got, 0, (size_t)(bytes - got));
        audio += got / fb;
        sl->urb->iso_frame_desc[i].length = (unsigned)bytes;
        off += bytes;
    }
    if (playing && short_fill && !eos) {
        if (!s->starving) { atomic_fetch_add(&s->underruns, 1); atomic_store(&s->interrupted, 1); }
        s->starving = 1;
    } else if (!short_fill) {
        s->starving = 0;
    }
    sl->urb->buffer_length = off;
    sl->urb->actual_length = 0;
    sl->urb->status = 0;
    sl->audio_frames = audio;
    sl->generation = s->generation;
    atomic_fetch_add(&s->submitted, audio);
    atomic_fetch_add(&s->inflight_audio, audio);
}

static int submit(usb_stream *s, urb_slot *sl) {
    for (;;) {
        if (ioctl(s->cfg.fd, USBDEVFS_SUBMITURB, sl->urb) == 0) { sl->in_flight = 1; return 0; }
        if (errno != EINTR) return errno;
    }
}

static int classify_fatal(int e) {
    if (e == ENODEV || e == ESHUTDOWN) return US_DISCONNECTED;
    return US_FAILED;
}

static void *run(void *arg) {
    usb_stream *s = arg;
    set_priority(s);
    int inflight = 0;
    for (int k = 0; k < s->cfg.urb_count; k++) {
        fill(s, &s->slots[k]);
        int e = submit(s, &s->slots[k]);
        if (e) { atomic_store(&s->last_errno, e); atomic_store(&s->state, classify_fatal(e)); break; }
        inflight++;
    }
    while (inflight > 0) {
        void *got = NULL;
        if (ioctl(s->cfg.fd, USBDEVFS_REAPURB, &got) != 0) {
            if (errno == EINTR) continue;
            int e = errno;
            atomic_store(&s->last_errno, e);
            if (atomic_load(&s->state) != US_STOPPING) atomic_store(&s->state, classify_fatal(e));
            break;   /* the device is gone: the kernel has already cancelled everything */
        }
        struct usbdevfs_urb *u = got;
        urb_slot *sl = NULL;
        for (int k = 0; k < s->cfg.urb_count; k++) if (s->slots[k].urb == u) { sl = &s->slots[k]; break; }
        if (!sl) continue;
        sl->in_flight = 0; inflight--;
        atomic_fetch_sub(&s->inflight_audio, sl->audio_frames);
        int st = u->status;
        if (st == 0) {
            int bad = 0;
            for (int i = 0; i < u->number_of_packets; i++) if (u->iso_frame_desc[i].status) bad++;
            if (bad) { atomic_fetch_add(&s->packet_errors, bad); atomic_store(&s->interrupted, 1); }
            if (sl->generation == s->generation) atomic_fetch_add(&s->completed, sl->audio_frames);
            atomic_fetch_add(&s->urbs_completed, 1);
        } else if (st == -ENOENT || st == -ECONNRESET) {
            /* discarded by stop */
        } else if (st == -ESHUTDOWN || st == -ENODEV) {
            atomic_store(&s->last_errno, -st);
            atomic_store(&s->state, US_DISCONNECTED);
        } else {
            atomic_fetch_add(&s->urb_errors, 1);
            atomic_store(&s->last_errno, -st);
            atomic_store(&s->interrupted, 1);
        }
        int state = atomic_load(&s->state);
        if (state == US_STOPPING || state == US_DISCONNECTED || state == US_FAILED) continue;  /* drain */
        fill(s, sl);
        int e = submit(s, sl);
        if (e) {
            atomic_store(&s->last_errno, e);
            atomic_store(&s->state, classify_fatal(e));
            continue;   /* reap the rest */
        }
        inflight++;
    }
    int state = atomic_load(&s->state);
    if (state == US_STOPPING) atomic_store(&s->state, US_STOPPED);
    return NULL;
}

usb_stream *usb_stream_create(const usb_stream_config *cfg, int *err) {
    *err = 0;
    if (cfg->frame_bytes <= 0 || cfg->rate <= 0 || cfg->max_packet_bytes < cfg->frame_bytes || cfg->urb_count < 2 || cfg->urb_count > MAX_URBS) { *err = EINVAL; return NULL; }
    usb_stream *s = calloc(1, sizeof *s);
    if (!s) { *err = ENOMEM; return NULL; }
    s->cfg = *cfg;
    int ms = cfg->buffer_ms;
    if (ms != 50 && ms != 100 && ms != 200 && ms != 300) ms = 200;
    size_t cap = (size_t)cfg->rate * (size_t)ms / 1000 * (size_t)cfg->frame_bytes;
    s->ring_storage = malloc(cap);
    if (!s->ring_storage) { free(s); *err = ENOMEM; return NULL; }
    ring_init(&s->ring, s->ring_storage, cap);
    s->service_us = iso_service_us(cfg->b_interval, cfg->high_speed);
    s->packets = iso_packets_per_urb(s->service_us, cfg->urb_target_us > 0 ? cfg->urb_target_us : 8000);
    iso_init(&s->sched, cfg->rate, s->service_us);
    size_t per_urb = (size_t)s->packets * (size_t)cfg->max_packet_bytes;
    for (int k = 0; k < cfg->urb_count; k++) {
        urb_slot *sl = &s->slots[k];
        sl->buf = calloc(1, per_urb);
        sl->urb = calloc(1, sizeof(struct usbdevfs_urb) + (size_t)s->packets * sizeof(struct usbdevfs_iso_packet_desc));
        if (!sl->buf || !sl->urb) { *err = ENOMEM; usb_stream_destroy(s); return NULL; }
        sl->urb->type = USBDEVFS_URB_TYPE_ISO;
        sl->urb->endpoint = (unsigned char)cfg->endpoint;
        sl->urb->flags = USBDEVFS_URB_ISO_ASAP;
        sl->urb->buffer = sl->buf;
        sl->urb->number_of_packets = s->packets;
    }
    atomic_store(&s->state, US_PREPARED);
    if (pthread_create(&s->thread, NULL, run, s) != 0) { *err = EAGAIN; usb_stream_destroy(s); return NULL; }
    s->thread_started = 1;
    return s;
}

static int alive(usb_stream *s) {
    int st = atomic_load(&s->state);
    return st == US_PREPARED || st == US_STREAMING || st == US_PAUSED;
}

int usb_stream_write(usb_stream *s, const uint8_t *data, int len, int max_wait_ms) {
    if (!alive(s)) return -(atomic_load(&s->last_errno) ? atomic_load(&s->last_errno) : ENODEV);
    int fb = s->cfg.frame_bytes;
    len = len / fb * fb;
    int waited = 0;
    for (;;) {
        size_t free_b = ring_writable(&s->ring) / (size_t)fb * (size_t)fb;
        if (free_b > 0 || waited >= max_wait_ms || len == 0) {
            size_t n = ring_write(&s->ring, data, (size_t)len < free_b ? (size_t)len : free_b);
            atomic_fetch_add(&s->queued, (int64_t)(n / (size_t)fb));
            if (n > 0) atomic_store(&s->eos, 0);
            return (int)n;
        }
        usleep(1000); waited++;
        if (!alive(s)) return -ENODEV;
    }
}

int usb_stream_play(usb_stream *s) {
    if (!alive(s)) return -EINVAL;
    atomic_store(&s->playing, 1); atomic_store(&s->state, US_STREAMING); return 0;
}

int usb_stream_pause(usb_stream *s) {
    if (!alive(s)) return -EINVAL;
    atomic_store(&s->playing, 0); atomic_store(&s->state, US_PAUSED); return 0;
}

int usb_stream_flush(usb_stream *s) {
    uint32_t want = atomic_fetch_add(&s->flush_req, 1) + 1;
    if (alive(s)) {
        /* The consumer applies the flush at its next URB (within ~1 URB period). */
        for (int i = 0; i < 100 && atomic_load_explicit(&s->flush_done, memory_order_acquire) != want; i++) usleep(1000);
    }
    atomic_store(&s->queued, 0); atomic_store(&s->submitted, 0); atomic_store(&s->completed, 0);
    atomic_store(&s->interrupted, 0); atomic_store(&s->eos, 0);
    return atomic_load(&s->flush_done) == want ? 0 : -ETIMEDOUT;
}

void usb_stream_end_of_stream(usb_stream *s) { atomic_store(&s->eos, 1); }

void usb_stream_stats(usb_stream *s, int64_t out[ST_COUNT]) {
    int64_t completed = atomic_load(&s->completed);
    int64_t ring_frames = (int64_t)(ring_readable(&s->ring) / (size_t)s->cfg.frame_bytes);
    int64_t backlog = 0;
    if (atomic_load(&s->inflight_audio) > 0 || ring_frames > 0)
        backlog = (int64_t)s->cfg.rate * s->service_us / 1000000;
    int64_t played = completed - backlog;
    out[ST_STATE] = atomic_load(&s->state);
    out[ST_QUEUED] = atomic_load(&s->queued);
    out[ST_SUBMITTED] = atomic_load(&s->submitted);
    out[ST_COMPLETED] = completed;
    out[ST_PLAYED] = played < 0 ? 0 : played;
    out[ST_RING_FRAMES] = ring_frames;
    out[ST_RING_CAPACITY] = (int64_t)(s->ring.capacity / (size_t)s->cfg.frame_bytes);
    out[ST_UNDERRUNS] = atomic_load(&s->underruns);
    out[ST_URB_ERRORS] = atomic_load(&s->urb_errors);
    out[ST_PACKET_ERRORS] = atomic_load(&s->packet_errors);
    out[ST_URBS_COMPLETED] = atomic_load(&s->urbs_completed);
    out[ST_LAST_ERRNO] = atomic_load(&s->last_errno);
    out[ST_PRIORITY] = atomic_load(&s->priority);
    out[ST_INTERRUPTED] = atomic_load(&s->interrupted);
    out[ST_SERVICE_US] = s->service_us;
    out[ST_PACKETS_PER_URB] = s->packets;
}

void usb_stream_stop(usb_stream *s) {
    if (!s || !s->thread_started) return;
    int st = atomic_load(&s->state);
    if (st == US_PREPARED || st == US_STREAMING || st == US_PAUSED) atomic_store(&s->state, US_STOPPING);
    atomic_store(&s->playing, 0);
    /* Discard everything in flight; the thread reaps the cancelled URBs and exits. A URB the
     * thread resubmits during this race completes normally within one URB period. */
    for (int round = 0; round < 3; round++) {
        for (int k = 0; k < s->cfg.urb_count; k++)
            if (s->slots[k].urb) ioctl(s->cfg.fd, USBDEVFS_DISCARDURB, s->slots[k].urb);
        usleep(2000);
    }
    pthread_join(s->thread, NULL);
    s->thread_started = 0;
}

void usb_stream_destroy(usb_stream *s) {
    if (!s) return;
    usb_stream_stop(s);
    for (int k = 0; k < MAX_URBS; k++) { free(s->slots[k].urb); free(s->slots[k].buf); }
    free(s->ring_storage);
    free(s);
}
