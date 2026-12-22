/* Feedback controller for asynchronous endpoints: turns the DAC's rate reports (explicit
 * feedback values, or frame counts on an implicit-feedback IN data endpoint) into OUT packet
 * sizes. Mirrors UsbFeedback in audio-api. Pure arithmetic; time is counted in data packets so
 * behaviour is deterministic and testable.
 *
 * - Each value is validated: correct length for the bus speed (16.16 high speed, 10.14 full
 *   speed; 16.16 at full speed only with a profile quirk), within ±2 % of nominal.
 * - Implicit feedback arrives as whole frame counts per packet (6, 6, ..., 7): they are summed
 *   over blocks of 256 packets and each block average is one value.
 * - Moving average over 8 accepted values; after 4, values more than 0.5 % from the average
 *   are rejected as outliers.
 * - Packet sizes come from the average through a fractional accumulator, bounded to the
 *   nominal size ±1 frame.
 * - Loss: under LOST_PACKETS without a valid value the last validated average is kept; beyond
 *   it the controller reports FEEDBACK_LOST (still holding the last value, never nominal);
 *   beyond REARM_PACKETS the stream re-arms the feedback endpoint, and after FAIL_REARMS
 *   unsuccessful re-arms it fails. */
#ifndef FIDELIS_USB_FEEDBACK_H
#define FIDELIS_USB_FEEDBACK_H
#include <stdint.h>

enum fb_kind { FB_NONE = 0, FB_EXPLICIT = 1, FB_IMPLICIT = 2 };

typedef struct {
    int kind, high_speed, quirk1616;
    int data_service_us;
    double nominal;            /* frames per data packet */
    double hist[8]; int count, idx; double avg;
    int have;                  /* a validated value exists */
    double acc;
    int64_t since_valid;       /* data packets since the last accepted value */
    int64_t lost_packets, rearm_packets;
    int64_t accepted, rejected_range, rejected_outlier, rejected_length;
    int lost;                  /* FEEDBACK_LOST */
    int max_frames;            /* packet capacity */
    double blk_sum; int blk_n; /* implicit: whole-frame counts are averaged over blocks of 256 packets */
} fb_ctl;

void fb_init(fb_ctl *f, int kind, int rate, int data_service_us, int high_speed, int quirk1616, int max_frames);
/* Explicit feedback bytes; returns 1 if accepted. */
int fb_offer_raw(fb_ctl *f, const uint8_t *b, int len);
/* Implicit feedback: frames the DAC produced in one IN packet, scaled to one OUT data packet. */
int fb_offer_frames(fb_ctl *f, double frames);
/* Frames for the next OUT packet. */
int fb_next_frames(fb_ctl *f);
/* Advances packet time; returns 1 when the feedback endpoint should be re-armed now. */
int fb_tick(fb_ctl *f, int packets);
/* Current frames per data packet (the average, or nominal before the first value). */
double fb_rate(const fb_ctl *f);
#endif
