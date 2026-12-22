/* Direct USB isochronous streaming. One thread keeps urb_count data URBs (and, for asynchronous
 * endpoints, the feedback URBs) in flight through a usb_ops table: it reaps a URB, handles it,
 * refills it from the ring (silence when paused, at end of stream or on underrun) and resubmits.
 * Packet sizes: nominal for synchronous/adaptive endpoints, the feedback controller for
 * asynchronous ones. Stalls and error bursts are recovered once; repeats fail the stream. */
#include "usb_stream.h"
#include "../audio/audio_ring_buffer.h"
#include "../audio/crc32c.h"
#include "../usb/iso_math.h"
#include "../usb/usb_feedback.h"
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#define MAX_URBS 16
#define FB_URBS 4

typedef struct {
    struct usbdevfs_urb *urb;
    uint8_t *buf;
    int64_t audio_frames;
    uint32_t generation;
    uint64_t seq;
    int in_flight;
    int is_feedback;
    int replay;   /* cancelled by a recovery: resubmit its audio as is, in order */
} urb_slot;

struct usb_stream {
    usb_stream_config cfg;
    audio_ring ring;
    uint8_t *ring_storage;
    urb_slot slots[MAX_URBS];
    urb_slot fb_slots[FB_URBS];
    int fb_count, fb_packets, fb_service_us;
    int packets, service_us;
    iso_schedule sched;
    fb_ctl fb;
    pthread_t thread;
    int thread_started;
    uint64_t next_seq;

    _Atomic int state;
    _Atomic int playing, eos;
    _Atomic uint32_t flush_req, flush_done;
    uint32_t generation;

    _Atomic int64_t queued, submitted, completed, inflight_audio;
    _Atomic int64_t underruns, urb_errors, packet_errors, urbs_completed, recoveries;
    _Atomic int64_t head_audio, last_complete_ns, last_played;
    _Atomic int last_errno, priority, interrupted;
    _Atomic int64_t fb_lost, fb_rate_millihz, fb_accepted, fb_rejected, fb_rearms;
    int starving;

    /* recovery (stream thread only) */
    int recovering, resume_state;
    int64_t last_recovery_ns;
    int64_t last_success_ns;            /* last URB the host controller completed */
    _Atomic int64_t lost_packets;       /* isolated packet losses: counted, playback goes on */
    _Atomic int64_t fb_min_millihz, fb_max_millihz;
    /* DoP: the marker the next frame must carry (0x05 or 0xFA); persistent stream state. */
    uint8_t dop_next;
    _Atomic int64_t dop_marker_errors;  /* audio frames whose marker broke the alternation */

    /* CRC32C checkpoints at every CHECKPOINT bytes of a segment: producer (bytes handed to the
     * stream) and consumer (bytes placed into URBs). Indexed by checkpoint number mod CK_SLOTS. */
#define CHECKPOINT 65536
#define CK_SLOTS 64
    uint32_t prod_crc; uint64_t prod_bytes;
    _Atomic uint32_t prod_ck[CK_SLOTS];
    _Atomic uint64_t prod_ck_no[CK_SLOTS];
    uint32_t cons_crc; uint64_t cons_bytes;
    _Atomic int64_t crc_matched, crc_mismatched, cons_bytes_pub;
    int rearms_without_value; int64_t accepted_at_rearm;
};

static int64_t now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec; }

static void set_priority(usb_stream *s) {
    struct sched_param p = { .sched_priority = 2 };
    if (sched_setscheduler(0, SCHED_FIFO, &p) == 0) { atomic_store(&s->priority, 2); return; }
    if (setpriority(PRIO_PROCESS, 0, -19) == 0) { atomic_store(&s->priority, 1); return; }
    atomic_store(&s->priority, 0);
}

/* DoP framing: 24-bit words (subslot 3) or 24 bits MSB-aligned in 32 (subslot 4); the marker is
 * the top byte of every sample, the same for every channel of a frame, alternating per frame. */
static inline uint8_t dop_other(uint8_t m) { return m == 0x05 ? 0xFA : 0x05; }

static void dop_silence(usb_stream *s, uint8_t *p, int frames) {
    int ch = s->cfg.channels, sub = s->cfg.frame_bytes / s->cfg.channels;
    for (int f = 0; f < frames; f++) {
        uint8_t m = s->dop_next;
        for (int c = 0; c < ch; c++) {
            uint8_t *q = p + (f * ch + c) * sub;
            if (sub == 4) { q[0] = 0; q[1] = 0x69; q[2] = 0x69; q[3] = m; }
            else { q[0] = 0x69; q[1] = 0x69; q[2] = m; }
        }
        s->dop_next = dop_other(m);
    }
}

/* Keeps the wire's marker alternation unbroken across silence/audio boundaries: an audio frame
 * whose marker would repeat the previous one is re-marked (marker byte only; the 16 DSD bits
 * are never touched). Each correction is counted. */
static void dop_track(usb_stream *s, uint8_t *p, int frames) {
    int ch = s->cfg.channels, sub = s->cfg.frame_bytes / s->cfg.channels;
    for (int f = 0; f < frames; f++) {
        uint8_t want = s->dop_next;
        uint8_t *first = p + f * ch * sub;
        if (first[sub - 1] != want) {
            atomic_fetch_add(&s->dop_marker_errors, 1);
            for (int c = 0; c < ch; c++) first[c * sub + sub - 1] = want;
        }
        s->dop_next = dop_other(want);
    }
}

static int packet_frames(usb_stream *s) {
    if (s->cfg.fb_kind != FB_NONE) return fb_next_frames(&s->fb);
    return iso_next_frames(&s->sched);
}

/* Feeds [n] bytes into a running CRC, recording a checkpoint at every CHECKPOINT boundary. */
static void ck_feed(uint32_t *crc, uint64_t *count, const uint8_t *p, size_t n, void (*at)(usb_stream *, uint64_t, uint32_t), usb_stream *s) {
    while (n > 0) {
        size_t to = CHECKPOINT - (size_t)(*count % CHECKPOINT);
        size_t k = n < to ? n : to;
        *crc = crc32c_update(*crc, p, k);
        *count += k; p += k; n -= k;
        if (*count % CHECKPOINT == 0) at(s, *count / CHECKPOINT, *crc);
    }
}
static void prod_at(usb_stream *s, uint64_t no, uint32_t crc) {
    atomic_store_explicit(&s->prod_ck[no % CK_SLOTS], crc, memory_order_relaxed);
    atomic_store_explicit(&s->prod_ck_no[no % CK_SLOTS], no, memory_order_release);
}
static void cons_at(usb_stream *s, uint64_t no, uint32_t crc) {
    /* The producer passed this offset before the consumer could read it. */
    if (atomic_load_explicit(&s->prod_ck_no[no % CK_SLOTS], memory_order_acquire) != no) return;   /* overwritten: skip */
    if (atomic_load_explicit(&s->prod_ck[no % CK_SLOTS], memory_order_relaxed) == crc) atomic_fetch_add(&s->crc_matched, 1);
    else atomic_fetch_add(&s->crc_mismatched, 1);
}

static void fill(usb_stream *s, urb_slot *sl) {
    uint32_t req = atomic_load_explicit(&s->flush_req, memory_order_acquire);
    if (req != s->generation) {
        ring_drop_all(&s->ring);
        s->generation = req;
        s->starving = 0;
        s->dop_next = 0x05;
        s->cons_crc = 0; s->cons_bytes = 0; atomic_store(&s->cons_bytes_pub, 0);
        atomic_store_explicit(&s->flush_done, req, memory_order_release);
    }
    int fb = s->cfg.frame_bytes;
    int playing = atomic_load_explicit(&s->playing, memory_order_acquire);
    int eos = atomic_load_explicit(&s->eos, memory_order_acquire);
    int64_t audio = 0;
    int off = 0, short_fill = 0;
    for (int i = 0; i < s->packets; i++) {
        int bytes = packet_frames(s) * fb;
        if (bytes > s->cfg.max_packet_bytes) bytes = s->cfg.max_packet_bytes / fb * fb;
        int got = 0;
        if (playing) {
            got = (int)ring_read(&s->ring, sl->buf + off, (size_t)bytes) / fb * fb;
            if (got > 0) { ck_feed(&s->cons_crc, &s->cons_bytes, sl->buf + off, (size_t)got, cons_at, s); atomic_store(&s->cons_bytes_pub, (int64_t)s->cons_bytes); }
            if (got < bytes) short_fill = 1;
        }
        if (s->cfg.dop) {
            /* Follow the markers the decoder wrote, and continue them through inserted silence. */
            dop_track(s, sl->buf + off, got / fb);
            if (got < bytes) dop_silence(s, sl->buf + off + got, (bytes - got) / fb);
        } else if (got < bytes) memset(sl->buf + off + got, 0, (size_t)(bytes - got));
        audio += got / fb;
        sl->urb->iso_frame_desc[i].length = (unsigned)bytes;
        sl->urb->iso_frame_desc[i].actual_length = 0;
        sl->urb->iso_frame_desc[i].status = 0;
        off += bytes;
    }
    if (playing && short_fill && !eos) {
        if (!s->starving) { atomic_fetch_add(&s->underruns, 1); atomic_store(&s->interrupted, 1); }
        s->starving = 1;
    } else if (!short_fill) s->starving = 0;
    sl->urb->buffer_length = off;
    sl->urb->actual_length = 0;
    sl->urb->status = 0;
    sl->audio_frames = audio;
    sl->generation = s->generation;
    atomic_fetch_add(&s->submitted, audio);
    atomic_fetch_add(&s->inflight_audio, audio);
}

static void fill_feedback(usb_stream *s, urb_slot *sl) {
    for (int i = 0; i < s->fb_packets; i++) {
        sl->urb->iso_frame_desc[i].length = (unsigned)s->cfg.fb_max_bytes;
        sl->urb->iso_frame_desc[i].actual_length = 0;
        sl->urb->iso_frame_desc[i].status = 0;
    }
    sl->urb->buffer_length = s->fb_packets * s->cfg.fb_max_bytes;
    sl->urb->actual_length = 0;
    sl->urb->status = 0;
}

static int submit(usb_stream *s, urb_slot *sl) {
    sl->seq = s->next_seq++;
    int r = s->cfg.ops.submit(s->cfg.ops.ctx, sl->urb);
    if (r == 0) sl->in_flight = 1;
    return r;
}

static int fatal_state(int e) { return (e == ENODEV || e == ESHUTDOWN) ? US_DISCONNECTED : US_FAILED; }

static int alive_state(int st) { return st == US_PREPARED || st == US_STREAMING || st == US_PAUSED || st == US_RECOVERING; }

static void fail(usb_stream *s, int state, int e) {
    atomic_store(&s->last_errno, e);
    atomic_store(&s->state, state);
}

/* Starts a recovery, or fails the stream if one happened less than 2 s ago. */
static void begin_recovery(usb_stream *s, int e) {
    if (!alive_state(atomic_load(&s->state))) return;
    atomic_store(&s->last_errno, e);
    atomic_store(&s->interrupted, 1);
    int64_t t = now_ns();
    if (s->last_recovery_ns && t - s->last_recovery_ns < 2000000000LL) { fail(s, US_FAILED, e); return; }
    if (s->recovering) return;
    s->recovering = 1;
    s->last_recovery_ns = t;
    s->resume_state = atomic_load(&s->playing) ? US_STREAMING : US_PAUSED;
    atomic_store(&s->state, US_RECOVERING);
    for (int k = 0; k < s->cfg.urb_count; k++) if (s->slots[k].in_flight) s->cfg.ops.discard(s->cfg.ops.ctx, s->slots[k].urb);
    for (int k = 0; k < s->fb_count; k++) if (s->fb_slots[k].in_flight) s->cfg.ops.discard(s->cfg.ops.ctx, s->fb_slots[k].urb);
}

/* With nothing getting through for this long, the output is treated as broken (recovery, then failure). */
#define NOTHING_THROUGH_NS 1000000000LL

static void update_head(usb_stream *s) {
    uint64_t best = UINT64_MAX; int64_t audio = 0;
    for (int k = 0; k < s->cfg.urb_count; k++) if (s->slots[k].in_flight && s->slots[k].seq < best) { best = s->slots[k].seq; audio = s->slots[k].audio_frames; }
    atomic_store(&s->head_audio, audio);
}

/* Submits every idle URB. Returns the number now in flight, or -1 after a fatal error. */
static int submit_all(usb_stream *s) {
    int n = 0;
    /* Audio cancelled by a recovery goes out first, oldest first, so nothing but the URB that
     * failed is lost and the order is kept. */
    for (;;) {
        urb_slot *best = NULL;
        for (int k = 0; k < s->cfg.urb_count; k++) if (s->slots[k].replay && (!best || s->slots[k].seq < best->seq)) best = &s->slots[k];
        if (!best) break;
        best->replay = 0;
        if (best->generation != atomic_load_explicit(&s->flush_req, memory_order_acquire)) continue;   /* flushed meanwhile */
        best->urb->status = 0; best->urb->actual_length = 0;
        for (int i = 0; i < best->urb->number_of_packets; i++) { best->urb->iso_frame_desc[i].actual_length = 0; best->urb->iso_frame_desc[i].status = 0; }
        atomic_fetch_add(&s->inflight_audio, best->audio_frames);
        int r = submit(s, best);
        if (r) { atomic_fetch_sub(&s->inflight_audio, best->audio_frames); if (r == -ENODEV || r == -ESHUTDOWN) { fail(s, fatal_state(-r), -r); return -1; } begin_recovery(s, -r); return n; }
        n++;
    }
    for (int k = 0; k < s->cfg.urb_count; k++) {
        urb_slot *sl = &s->slots[k];
        if (sl->in_flight) { n++; continue; }
        fill(s, sl);
        int r = submit(s, sl);
        if (r) { atomic_fetch_sub(&s->inflight_audio, sl->audio_frames); if (r == -ENODEV || r == -ESHUTDOWN) { fail(s, fatal_state(-r), -r); return -1; } begin_recovery(s, -r); return n; }
        n++;
    }
    for (int k = 0; k < s->fb_count; k++) {
        urb_slot *sl = &s->fb_slots[k];
        if (sl->in_flight) { n++; continue; }
        fill_feedback(s, sl);
        if (submit(s, sl) == 0) n++;
    }
    update_head(s);
    return n;
}

static void handle_feedback(usb_stream *s, urb_slot *sl) {
    struct usbdevfs_urb *u = sl->urb;
    if (u->status != 0) return;
    for (int i = 0; i < u->number_of_packets; i++) {
        struct usbdevfs_iso_packet_desc *d = &u->iso_frame_desc[i];
        if (d->status || d->actual_length == 0) continue;
        const uint8_t *p = sl->buf + i * s->cfg.fb_max_bytes;
        if (s->cfg.fb_kind == FB_EXPLICIT) fb_offer_raw(&s->fb, p, (int)d->actual_length);
        else {
            double frames = (double)d->actual_length / s->cfg.fb_frame_bytes;
            fb_offer_frames(&s->fb, frames * s->service_us / s->fb_service_us);
        }
    }
    atomic_store(&s->fb_accepted, s->fb.accepted);
    atomic_store(&s->fb_rejected, s->fb.rejected_range + s->fb.rejected_outlier + s->fb.rejected_length);
    int64_t mhz = (int64_t)(fb_rate(&s->fb) * 1e6 / s->service_us * 1000.0);
    atomic_store(&s->fb_rate_millihz, mhz);
    if (s->fb.have) {
        if (atomic_load(&s->fb_min_millihz) == 0 || mhz < atomic_load(&s->fb_min_millihz)) atomic_store(&s->fb_min_millihz, mhz);
        if (mhz > atomic_load(&s->fb_max_millihz)) atomic_store(&s->fb_max_millihz, mhz);
    }
    atomic_store(&s->fb_lost, s->fb.lost);
}

static void *run(void *arg) {
    usb_stream *s = arg;
    set_priority(s);
    int inflight = submit_all(s);
    if (inflight < 0) return NULL;
    for (;;) {
        if (inflight == 0) {
            if (s->recovering && alive_state(atomic_load(&s->state)) && atomic_load(&s->state) != US_STOPPING) {
                /* Every URB is back: clear the halts and stream again from the kept ring. */
                s->cfg.ops.clear_halt(s->cfg.ops.ctx, (unsigned)s->cfg.endpoint);
                if (s->cfg.fb_kind != FB_NONE) s->cfg.ops.clear_halt(s->cfg.ops.ctx, (unsigned)s->cfg.fb_endpoint);
                s->recovering = 0;
                s->last_success_ns = now_ns();
                atomic_fetch_add(&s->recoveries, 1);
                atomic_store(&s->state, atomic_load(&s->playing) ? US_STREAMING : US_PAUSED);
                inflight = submit_all(s);
                if (inflight <= 0) break;
                continue;
            }
            break;
        }
        struct usbdevfs_urb *u = NULL;
        int r = s->cfg.ops.reap(s->cfg.ops.ctx, &u);
        if (r != 0) {
            int st = atomic_load(&s->state);
            if (st != US_STOPPING) fail(s, fatal_state(-r), -r);
            break;   /* the device is gone: the kernel has already cancelled everything */
        }
        urb_slot *sl = NULL;
        for (int k = 0; k < s->cfg.urb_count && !sl; k++) if (s->slots[k].urb == u) sl = &s->slots[k];
        for (int k = 0; k < s->fb_count && !sl; k++) if (s->fb_slots[k].urb == u) sl = &s->fb_slots[k];
        if (!sl) continue;
        sl->in_flight = 0; inflight--;
        int st = u->status;
        int state = atomic_load(&s->state);
        int stopping = state == US_STOPPING || state == US_DISCONNECTED || state == US_FAILED;

        if (sl->is_feedback) {
            if (st == -ESHUTDOWN || st == -ENODEV) { fail(s, US_DISCONNECTED, -st); continue; }
            handle_feedback(s, sl);
            if (stopping || s->recovering) continue;
            fill_feedback(s, sl);
            if (submit(s, sl) == 0) inflight++;
            continue;
        }

        atomic_fetch_sub(&s->inflight_audio, sl->audio_frames);
        if (st == 0) {
            int bad = 0;
            for (int i = 0; i < u->number_of_packets; i++) if (u->iso_frame_desc[i].status) bad++;
            /* An isolated lost packet is a moment of silence, as in the kernel driver: counted, never the end. */
            if (bad) { atomic_fetch_add(&s->packet_errors, bad); atomic_fetch_add(&s->lost_packets, bad); atomic_store(&s->interrupted, 1); }
            if (sl->generation == s->generation) atomic_fetch_add(&s->completed, sl->audio_frames);
            atomic_fetch_add(&s->urbs_completed, 1);
            int64_t t = now_ns();
            atomic_store(&s->last_complete_ns, t);
            if (bad < u->number_of_packets) s->last_success_ns = t;
        } else if (st == -ENOENT || st == -ECONNRESET) {
            /* discarded: by a recovery (replayed afterwards) or by stop */
            if (s->recovering && sl->generation == s->generation) sl->replay = 1;
        } else if (st == -ESHUTDOWN || st == -ENODEV) {
            fail(s, US_DISCONNECTED, -st);
            continue;
        } else {
            atomic_fetch_add(&s->urb_errors, 1);
            atomic_store(&s->interrupted, 1);
            /* A stall is cleared at once; other errors only after a second with nothing through. */
            if (st == -EPIPE) begin_recovery(s, EPIPE);
        }
        if (!stopping && !s->recovering && s->last_success_ns && now_ns() - s->last_success_ns > NOTHING_THROUGH_NS) begin_recovery(s, EIO);

        /* Feedback supervision: time is counted in data packets. */
        if (s->cfg.fb_kind != FB_NONE && !stopping && !s->recovering) {
            if (fb_tick(&s->fb, u->number_of_packets)) {
                if (s->fb.accepted > s->accepted_at_rearm) s->rearms_without_value = 0;
                if (++s->rearms_without_value > 2) { fail(s, US_FAILED, ETIMEDOUT); }
                else {
                    s->accepted_at_rearm = s->fb.accepted;
                    atomic_fetch_add(&s->fb_rearms, 1);
                    s->fb.since_valid = s->fb.lost_packets + 1;   /* keep FEEDBACK_LOST, restart the 2 s timer */
                    for (int k = 0; k < s->fb_count; k++) if (s->fb_slots[k].in_flight) s->cfg.ops.discard(s->cfg.ops.ctx, s->fb_slots[k].urb);
                }
            }
            if (s->fb.lost) atomic_store(&s->interrupted, 1);
            atomic_store(&s->fb_lost, s->fb.lost);
        }

        state = atomic_load(&s->state);
        if (state == US_STOPPING || state == US_DISCONNECTED || state == US_FAILED || s->recovering) { update_head(s); continue; }
        fill(s, sl);
        r = submit(s, sl);
        if (r) {
            atomic_fetch_sub(&s->inflight_audio, sl->audio_frames);
            if (r == -ENODEV || r == -ESHUTDOWN) fail(s, US_DISCONNECTED, -r);
            else begin_recovery(s, -r);
            update_head(s);
            continue;
        }
        inflight++;
        update_head(s);
    }
    if (atomic_load(&s->state) == US_STOPPING) atomic_store(&s->state, US_STOPPED);
    return NULL;
}

usb_stream *usb_stream_create(const usb_stream_config *cfg, int *err) {
    *err = 0;
    if (cfg->frame_bytes <= 0 || cfg->rate <= 0 || cfg->max_packet_bytes < cfg->frame_bytes || cfg->urb_count < 2 || cfg->urb_count > MAX_URBS ||
        !cfg->ops.submit || !cfg->ops.reap || !cfg->ops.discard) { *err = EINVAL; return NULL; }
    if (cfg->fb_kind != FB_NONE && (cfg->fb_endpoint == 0 || cfg->fb_max_bytes <= 0 || (cfg->fb_kind == FB_IMPLICIT && cfg->fb_frame_bytes <= 0))) { *err = EINVAL; return NULL; }
    /* The struct holds cache-line-aligned (64-byte) ring indices: calloc only guarantees 16, and
     * the compiler may use aligned vector stores on it, so allocate it aligned. */
    void *mem = NULL;
    size_t size = (sizeof(usb_stream) + RING_CACHE_LINE - 1) / RING_CACHE_LINE * RING_CACHE_LINE;
    if (posix_memalign(&mem, RING_CACHE_LINE, size) != 0) { *err = ENOMEM; return NULL; }
    memset(mem, 0, size);
    usb_stream *s = mem;
    s->cfg = *cfg;
    int ms = cfg->buffer_ms;
    if (ms != 50 && ms != 100 && ms != 200 && ms != 300 && ms != 400 && ms != 500) ms = 200;
    size_t cap = (size_t)cfg->rate * (size_t)ms / 1000 * (size_t)cfg->frame_bytes;
    s->ring_storage = malloc(cap);
    if (!s->ring_storage) { free(s); *err = ENOMEM; return NULL; }
    ring_init(&s->ring, s->ring_storage, cap);
    s->service_us = iso_service_us(cfg->b_interval, cfg->high_speed);
    s->packets = iso_packets_per_urb(s->service_us, cfg->urb_target_us > 0 ? cfg->urb_target_us : 8000);
    iso_init(&s->sched, cfg->rate, s->service_us);
    fb_init(&s->fb, cfg->fb_kind, cfg->rate, s->service_us, cfg->high_speed, cfg->quirk1616, cfg->max_packet_bytes / cfg->frame_bytes);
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
    if (cfg->fb_kind != FB_NONE) {
        s->fb_service_us = iso_service_us(cfg->fb_interval, cfg->high_speed);
        /* Explicit: one value per URB, two URBs in flight. Implicit: ~8 ms of IN packets, four in flight. */
        s->fb_packets = cfg->fb_kind == FB_EXPLICIT ? 1 : iso_packets_per_urb(s->fb_service_us, 8000);
        s->fb_count = cfg->fb_kind == FB_EXPLICIT ? 2 : FB_URBS;
        for (int k = 0; k < s->fb_count; k++) {
            urb_slot *sl = &s->fb_slots[k];
            sl->is_feedback = 1;
            sl->buf = calloc(1, (size_t)s->fb_packets * (size_t)cfg->fb_max_bytes);
            sl->urb = calloc(1, sizeof(struct usbdevfs_urb) + (size_t)s->fb_packets * sizeof(struct usbdevfs_iso_packet_desc));
            if (!sl->buf || !sl->urb) { *err = ENOMEM; usb_stream_destroy(s); return NULL; }
            sl->urb->type = USBDEVFS_URB_TYPE_ISO;
            sl->urb->endpoint = (unsigned char)cfg->fb_endpoint;
            sl->urb->flags = USBDEVFS_URB_ISO_ASAP;
            sl->urb->buffer = sl->buf;
            sl->urb->number_of_packets = s->fb_packets;
        }
    }
    atomic_store(&s->fb_rate_millihz, (int64_t)cfg->rate * 1000);
    if (cfg->dop && (cfg->channels <= 0 || cfg->frame_bytes % cfg->channels || (cfg->frame_bytes / cfg->channels != 3 && cfg->frame_bytes / cfg->channels != 4))) {
        *err = EINVAL; usb_stream_destroy(s); return NULL;
    }
    s->dop_next = 0x05;
    s->last_success_ns = now_ns();
    crc32c_init();
    for (int i = 0; i < CK_SLOTS; i++) atomic_store(&s->prod_ck_no[i], UINT64_MAX);
    atomic_store(&s->state, US_PREPARED);
    if (pthread_create(&s->thread, NULL, run, s) != 0) { *err = EAGAIN; usb_stream_destroy(s); return NULL; }
    s->thread_started = 1;
    return s;
}

static int alive(usb_stream *s) { return alive_state(atomic_load(&s->state)); }

int usb_stream_write(usb_stream *s, const uint8_t *data, int len, int max_wait_ms) {
    if (!alive(s)) { int e = atomic_load(&s->last_errno); return -(e ? e : ENODEV); }
    int fb = s->cfg.frame_bytes;
    len = len / fb * fb;
    int waited = 0;
    for (;;) {
        size_t free_b = ring_writable(&s->ring) / (size_t)fb * (size_t)fb;
        if (free_b > 0 || waited >= max_wait_ms || len == 0) {
            size_t want = (size_t)len < free_b ? (size_t)len : free_b;
            /* Checkpoints first (they must exist before the consumer can read these bytes). */
            ck_feed(&s->prod_crc, &s->prod_bytes, data, want, prod_at, s);
            size_t n = ring_write(&s->ring, data, want);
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
    atomic_store(&s->playing, 1);
    if (atomic_load(&s->state) != US_RECOVERING) atomic_store(&s->state, US_STREAMING);
    return 0;
}

int usb_stream_pause(usb_stream *s) {
    if (!alive(s)) return -EINVAL;
    atomic_store(&s->playing, 0);
    if (atomic_load(&s->state) != US_RECOVERING) atomic_store(&s->state, US_PAUSED);
    return 0;
}

int usb_stream_flush(usb_stream *s) {
    uint32_t want = atomic_fetch_add(&s->flush_req, 1) + 1;
    int st = atomic_load(&s->state);
    if (st == US_PREPARED || st == US_STREAMING || st == US_PAUSED) {
        for (int i = 0; i < 100 && atomic_load_explicit(&s->flush_done, memory_order_acquire) != want; i++) usleep(1000);
    }
    atomic_store(&s->queued, 0); atomic_store(&s->submitted, 0); atomic_store(&s->completed, 0);
    atomic_store(&s->interrupted, 0); atomic_store(&s->eos, 0); atomic_store(&s->last_played, 0);
    s->prod_crc = 0; s->prod_bytes = 0;
    for (int i = 0; i < CK_SLOTS; i++) atomic_store(&s->prod_ck_no[i], UINT64_MAX);
    return atomic_load(&s->flush_done) == want ? 0 : -ETIMEDOUT;
}

void usb_stream_end_of_stream(usb_stream *s) { atomic_store(&s->eos, 1); }

void usb_stream_stats(usb_stream *s, int64_t out[ST_COUNT]) {
    int64_t completed = atomic_load(&s->completed);
    int64_t submitted = atomic_load(&s->submitted);
    int64_t ring_frames = (int64_t)(ring_readable(&s->ring) / (size_t)s->cfg.frame_bytes);
    double fps = atomic_load(&s->fb_rate_millihz) / 1000.0;
    int64_t played = completed;
    int st = atomic_load(&s->state);
    if (st == US_STREAMING) {
        int64_t last = atomic_load(&s->last_complete_ns);
        if (last) {
            int64_t on_wire = (int64_t)((now_ns() - last) / 1e9 * fps);
            int64_t head = atomic_load(&s->head_audio);
            played += on_wire < head ? on_wire : head;
        }
    }
    if (atomic_load(&s->inflight_audio) > 0 || ring_frames > 0) played -= (int64_t)(fps * s->service_us / 1e6);   /* DAC input FIFO */
    if (played > submitted) played = submitted;
    if (played < 0) played = 0;
    /* Monotonic between flushes. */
    int64_t prev = atomic_load(&s->last_played);
    while (played > prev && !atomic_compare_exchange_weak(&s->last_played, &prev, played)) {}
    if (played < prev) played = prev > submitted ? submitted : prev;
    out[ST_STATE] = st;
    out[ST_QUEUED] = atomic_load(&s->queued);
    out[ST_SUBMITTED] = submitted;
    out[ST_COMPLETED] = completed;
    out[ST_PLAYED] = played;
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
    out[ST_RECOVERIES] = atomic_load(&s->recoveries);
    out[ST_FB_KIND] = s->cfg.fb_kind;
    out[ST_FB_LOST] = atomic_load(&s->fb_lost);
    out[ST_FB_RATE_MILLIHZ] = atomic_load(&s->fb_rate_millihz);
    out[ST_FB_ACCEPTED] = atomic_load(&s->fb_accepted);
    out[ST_FB_REJECTED] = atomic_load(&s->fb_rejected);
    out[ST_FB_REARMS] = atomic_load(&s->fb_rearms);
    out[ST_FB_MIN_MILLIHZ] = atomic_load(&s->fb_min_millihz);
    out[ST_FB_MAX_MILLIHZ] = atomic_load(&s->fb_max_millihz);
    out[ST_LOST_PACKETS] = atomic_load(&s->lost_packets);
    out[ST_DOP_MARKER_FIXES] = atomic_load(&s->dop_marker_errors);
    out[ST_CRC_MATCHED] = atomic_load(&s->crc_matched);
    out[ST_CRC_MISMATCHED] = atomic_load(&s->crc_mismatched);
    out[ST_CRC_CONSUMED_BYTES] = atomic_load(&s->cons_bytes_pub);
}

void usb_stream_stop(usb_stream *s) {
    if (!s || !s->thread_started) return;
    int st = atomic_load(&s->state);
    if (alive_state(st)) atomic_store(&s->state, US_STOPPING);
    atomic_store(&s->playing, 0);
    for (int round = 0; round < 3; round++) {
        for (int k = 0; k < s->cfg.urb_count; k++) if (s->slots[k].urb) s->cfg.ops.discard(s->cfg.ops.ctx, s->slots[k].urb);
        for (int k = 0; k < s->fb_count; k++) if (s->fb_slots[k].urb) s->cfg.ops.discard(s->cfg.ops.ctx, s->fb_slots[k].urb);
        usleep(2000);
    }
    pthread_join(s->thread, NULL);
    s->thread_started = 0;
}

void usb_stream_destroy(usb_stream *s) {
    if (!s) return;
    usb_stream_stop(s);
    for (int k = 0; k < MAX_URBS; k++) { free(s->slots[k].urb); free(s->slots[k].buf); }
    for (int k = 0; k < FB_URBS; k++) { free(s->fb_slots[k].urb); free(s->fb_slots[k].buf); }
    free(s->ring_storage);
    free(s);
}
