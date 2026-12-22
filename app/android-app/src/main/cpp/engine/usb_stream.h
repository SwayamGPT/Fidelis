#ifndef FIDELIS_USB_STREAM_H
#define FIDELIS_USB_STREAM_H
#include <stdint.h>
#include "../usb/usb_ops.h"

/* Stream states and the operations each permits:
 *  PREPARED     write ok, play/pause ok (stream thread running, sending silence)
 *  STREAMING    write ok, audio is consumed from the ring
 *  PAUSED       write ok, silence is sent, the ring is kept
 *  RECOVERING   write ok (the ring is kept, so the position survives); URBs are drained, the
 *               endpoint halt is cleared and streaming resumes. A second failure within 2 s fails.
 *  STOPPING     every operation is rejected; URBs are being discarded and reaped
 *  STOPPED      only destroy
 *  DISCONNECTED the device went away (ENODEV/ESHUTDOWN); only destroy
 *  FAILED       unrecoverable (repeated stalls/errors, or feedback lost for good); only destroy */
enum usb_stream_state { US_PREPARED = 1, US_STREAMING, US_PAUSED, US_STOPPING, US_STOPPED, US_DISCONNECTED, US_FAILED, US_RECOVERING };

typedef struct {
    usb_ops ops;
    int endpoint, max_packet_bytes, b_interval, high_speed;
    int frame_bytes, rate;
    int buffer_ms;          /* ring capacity: 50, 100, 200, 300, 400 or 500 */
    int urb_count;          /* data URBs in flight, e.g. 8 */
    int urb_target_us;      /* per URB, e.g. 8000 */
    /* Feedback (asynchronous endpoints). kind: 0 none, 1 explicit, 2 implicit (an IN data endpoint). */
    int fb_kind, fb_endpoint, fb_max_bytes, fb_interval;
    int fb_frame_bytes;     /* implicit: bytes per frame on the IN endpoint */
    int quirk1616;          /* profile quirk: 16.16 feedback at full speed */
    /* DoP stream: silence is DSD idle (0x69) under alternating 05/FA markers, never PCM zeros.
     * The marker phase lives in the stream and survives URBs, underruns, pause and recovery. */
    int dop;
    int channels;           /* needed for DoP framing (frame_bytes / channels = subslot) */
} usb_stream_config;

/* Counters (frames unless noted). Their meaning:
 *  queued      written into the ring since start/flush
 *  submitted   audio frames placed into URBs (silence is not counted)
 *  completed   audio frames in URBs the host controller completed successfully: a TRANSPORT metric
 *  played      ESTIMATE of frames the DAC has consumed: completed, plus the part of the oldest
 *              in-flight URB already on the wire (elapsed time × rate), minus one packet assumed
 *              to sit in the DAC's input FIFO. Monotonic between flushes. Never exact. */
enum {
    ST_STATE, ST_QUEUED, ST_SUBMITTED, ST_COMPLETED, ST_PLAYED, ST_RING_FRAMES, ST_RING_CAPACITY,
    ST_UNDERRUNS, ST_URB_ERRORS, ST_PACKET_ERRORS, ST_URBS_COMPLETED, ST_LAST_ERRNO, ST_PRIORITY,
    ST_INTERRUPTED, ST_SERVICE_US, ST_PACKETS_PER_URB,
    ST_RECOVERIES, ST_FB_KIND, ST_FB_LOST, ST_FB_RATE_MILLIHZ, ST_FB_ACCEPTED, ST_FB_REJECTED, ST_FB_REARMS,
    ST_FB_MIN_MILLIHZ, ST_FB_MAX_MILLIHZ, ST_LOST_PACKETS, ST_DOP_MARKER_FIXES,
    /* Host submission integrity: CRC32C checkpoints every 64 KiB of audio, producer vs URBs. */
    ST_CRC_MATCHED, ST_CRC_MISMATCHED, ST_CRC_CONSUMED_BYTES,
    ST_COUNT
};

typedef struct usb_stream usb_stream;

usb_stream *usb_stream_create(const usb_stream_config *cfg, int *err);
int usb_stream_write(usb_stream *s, const uint8_t *data, int len, int max_wait_ms);
int usb_stream_play(usb_stream *s);
int usb_stream_pause(usb_stream *s);
int usb_stream_flush(usb_stream *s);
void usb_stream_end_of_stream(usb_stream *s);
void usb_stream_stats(usb_stream *s, int64_t out[ST_COUNT]);
void usb_stream_stop(usb_stream *s);
void usb_stream_destroy(usb_stream *s);
#endif
