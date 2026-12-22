#include "fake_usb.h"
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static long long now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (long long)t.tv_sec * 1000000000LL + t.tv_nsec; }

void fake_init(fake_usb *f, int data_ep, int fb_ep, int frame_bytes, int max_packet) {
    memset(f, 0, sizeof *f);
    pthread_mutex_init(&f->m, NULL); pthread_cond_init(&f->c, NULL);
    f->data_ep = data_ep; f->fb_ep = fb_ep; f->frame_bytes = frame_bytes; f->max_packet = max_packet;
    f->cap_size = 16u << 20; f->cap = malloc(f->cap_size);
    if (!f->cap) abort();
    f->data_service_us = 125; f->fb_service_us = 1000;
}

void fake_free(fake_usb *f) { free(f->cap); }

static int f_submit(void *ctx, struct usbdevfs_urb *u) {
    fake_usb *f = ctx;
    pthread_mutex_lock(&f->m);
    if (f->gone) { pthread_mutex_unlock(&f->m); return -ENODEV; }
    long long due;
    if (u->endpoint == f->data_ep) { f->data_tail = (f->data_tail > f->vnow ? f->data_tail : f->vnow) + (long long)u->number_of_packets * f->data_service_us; due = f->data_tail; }
    else { f->fb_tail = (f->fb_tail > f->vnow ? f->fb_tail : f->vnow) + (long long)u->number_of_packets * f->fb_service_us; due = f->fb_tail; }
    f->q[f->n].u = u; f->q[f->n].discarded = 0; f->q[f->n].due = due; f->n++; f->submits++;
    pthread_cond_signal(&f->c);
    pthread_mutex_unlock(&f->m);
    return 0;
}

static int f_discard(void *ctx, struct usbdevfs_urb *u) {
    fake_usb *f = ctx; int r = -EINVAL;
    pthread_mutex_lock(&f->m);
    for (int i = 0; i < f->n; i++) if (f->q[i].u == u && !f->q[i].discarded) { f->q[i].discarded = 1; r = 0; }
    pthread_mutex_unlock(&f->m);
    return r;
}

static int f_clear_halt(void *ctx, unsigned ep) { fake_usb *f = ctx; (void)ep; pthread_mutex_lock(&f->m); f->clear_halts++; pthread_mutex_unlock(&f->m); return 0; }

static int f_reap(void *ctx, struct usbdevfs_urb **out) {
    fake_usb *f = ctx;
    pthread_mutex_lock(&f->m);
    struct timespec dl; clock_gettime(CLOCK_REALTIME, &dl); dl.tv_sec += 3;
    while (f->n == 0 && !f->gone) if (pthread_cond_timedwait(&f->c, &f->m, &dl) == ETIMEDOUT) { pthread_mutex_unlock(&f->m); return -ETIMEDOUT; }
    if (f->gone && f->n == 0) { pthread_mutex_unlock(&f->m); return -ENODEV; }
    /* Cancelled URBs come back first; otherwise the earliest on the virtual bus. */
    int pick = 0;
    for (int i = 0; i < f->n; i++) {
        if (f->q[i].discarded) { pick = i; break; }
        if (f->q[i].due < f->q[pick].due) pick = i;
    }
    struct usbdevfs_urb *u = f->q[pick].u; int discarded = f->q[pick].discarded;
    if (!discarded && f->q[pick].due > f->vnow) f->vnow = f->q[pick].due;
    memmove(&f->q[pick], &f->q[pick + 1], sizeof(f->q[0]) * (size_t)(f->n - 1 - pick)); f->n--;
    int is_data = u->endpoint == f->data_ep;
    if (is_data && !discarded && f->pace_us_per_packet) {
        long long due = (f->next_due_ns ? f->next_due_ns : now_ns()) + (long long)f->pace_us_per_packet * 1000 * u->number_of_packets;
        f->next_due_ns = due;
        pthread_mutex_unlock(&f->m);
        long long w = due - now_ns(); if (w > 0) usleep((useconds_t)(w / 1000));
        pthread_mutex_lock(&f->m);
    }
    if (discarded) { u->status = -ENOENT; *out = u; pthread_mutex_unlock(&f->m); return 0; }
    if (is_data) {
        f->data_completions++;
        if (f->disconnect_at && f->data_completions >= f->disconnect_at) { f->gone = 1; pthread_mutex_unlock(&f->m); return -ENODEV; }
        for (int k = 0; k < f->stalls; k++) if (f->stall_at[k] == f->data_completions) { u->status = -EPIPE; *out = u; pthread_mutex_unlock(&f->m); return 0; }
        if (atomic_load(&f->fail_all)) { u->status = -EPROTO; *out = u; pthread_mutex_unlock(&f->m); return 0; }
        size_t off = 0;
        for (int i = 0; i < u->number_of_packets; i++) {
            unsigned len = u->iso_frame_desc[i].length;
            if ((int)len > f->max_packet) f->oversize++;
            f->packet_counter++;
            if (f->packet_error_every && f->packet_counter % f->packet_error_every == 0) {
                u->iso_frame_desc[i].actual_length = 0; u->iso_frame_desc[i].status = -EXDEV;
                off += len; f->packets++; continue;
            }
            if (f->record_all) {
                if (f->cap_len + len <= f->cap_size) { memcpy(f->cap + f->cap_len, (uint8_t *)u->buffer + off, len); f->cap_len += len; } else f->overflow = 1;
            } else
            for (unsigned fo = 0; fo + (unsigned)f->frame_bytes <= len; fo += (unsigned)f->frame_bytes) {
                const uint8_t *fr = (uint8_t *)u->buffer + off + fo; int silent = 1;
                for (int bi = 0; bi < f->frame_bytes; bi++) if (fr[bi]) { silent = 0; break; }
                if (silent) continue;
                if (f->cap_len + (size_t)f->frame_bytes > f->cap_size) { f->overflow = 1; continue; }
                memcpy(f->cap + f->cap_len, fr, (size_t)f->frame_bytes); f->cap_len += (size_t)f->frame_bytes;
            }
            u->iso_frame_desc[i].actual_length = len; u->iso_frame_desc[i].status = 0;
            off += len; f->packets++; f->frames += len / (unsigned)f->frame_bytes;
        }
        u->actual_length = (int)off; u->status = 0;
    } else {
        for (int i = 0; i < u->number_of_packets; i++) {
            uint8_t *p = (uint8_t *)u->buffer + (size_t)i * u->iso_frame_desc[i].length;
            unsigned n = 0;
            if (f->fb_implicit) {
                long long k = ++f->implicit_count;
                int frames = f->implicit_base + (f->implicit_period && k % f->implicit_period == 0 ? f->implicit_extra : 0);
                n = (unsigned)(frames * f->fb_frame_bytes);
            } else if (f->fb_enabled) {
                memcpy(p, f->fb_bytes, (size_t)f->fb_len); n = (unsigned)f->fb_len;
                if (f->outlier_once) {
                    uint32_t v = (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
                    v = (uint32_t)(v * 1.008); p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); p[2] = (uint8_t)(v >> 16); p[3] = (uint8_t)(v >> 24);
                    f->outlier_once = 0;
                }
            }
            u->iso_frame_desc[i].actual_length = n; u->iso_frame_desc[i].status = 0;
        }
        u->status = 0;
        if (!f->pace_us_per_packet) { pthread_mutex_unlock(&f->m); usleep(20); pthread_mutex_lock(&f->m); }
    }
    *out = u;
    pthread_mutex_unlock(&f->m);
    return 0;
}

usb_ops fake_ops(fake_usb *f) { usb_ops o = { f, f_submit, f_reap, f_discard, f_clear_halt }; return o; }
