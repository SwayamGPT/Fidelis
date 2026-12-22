#ifndef FIDELIS_USB_STREAM_H
#define FIDELIS_USB_STREAM_H
#include <stdint.h>

/* Stream states and the operations each permits:
 *  PREPARED     write ok, play/pause ok (stream thread running, sending silence)
 *  STREAMING    write ok, audio is consumed from the ring
 *  PAUSED       write ok, silence is sent, the ring is kept
 *  STOPPING     every operation is rejected; URBs are being discarded and reaped
 *  STOPPED      only destroy
 *  DISCONNECTED the device went away (ENODEV/ESHUTDOWN); only destroy
 *  FAILED       an unrecoverable usbfs error; only destroy (the error is in stats) */
enum usb_stream_state { US_PREPARED = 1, US_STREAMING, US_PAUSED, US_STOPPING, US_STOPPED, US_DISCONNECTED, US_FAILED };

typedef struct {
    int fd;
    int endpoint, max_packet_bytes, b_interval, high_speed;
    int frame_bytes, rate;
    int buffer_ms;          /* ring capacity: 50, 100, 200 or 300 */
    int urb_count;          /* in flight, e.g. 8 */
    int urb_target_us;      /* per URB, e.g. 8000 */
} usb_stream_config;

/* Counters (frames unless noted). Their meaning:
 *  queued      written into the ring since start/flush
 *  submitted   audio frames placed into URBs (silence is not counted)
 *  completed   audio frames in URBs the host controller completed successfully: a TRANSPORT metric
 *  played      estimate of frames the DAC has consumed: completed minus an estimated DAC backlog
 *              (one service interval's worth while audio is flowing). Never exact. */
enum {
    ST_STATE, ST_QUEUED, ST_SUBMITTED, ST_COMPLETED, ST_PLAYED, ST_RING_FRAMES, ST_RING_CAPACITY,
    ST_UNDERRUNS, ST_URB_ERRORS, ST_PACKET_ERRORS, ST_URBS_COMPLETED, ST_LAST_ERRNO, ST_PRIORITY,
    ST_INTERRUPTED, ST_SERVICE_US, ST_PACKETS_PER_URB, ST_COUNT
};

typedef struct usb_stream usb_stream;

/* Allocates everything (ring, URBs) and starts the stream thread sending silence.
 * Returns NULL with *err set (positive errno) on failure. */
usb_stream *usb_stream_create(const usb_stream_config *cfg, int *err);
/* Producer: writes whole frames; waits at most max_wait_ms for space. Returns bytes accepted or -errno. */
int usb_stream_write(usb_stream *s, const uint8_t *data, int len, int max_wait_ms);
int usb_stream_play(usb_stream *s);
int usb_stream_pause(usb_stream *s);
/* Drops queued audio and resets the counters (and the interruption flag). */
int usb_stream_flush(usb_stream *s);
/* No more audio follows: running out is not an underrun. */
void usb_stream_end_of_stream(usb_stream *s);
void usb_stream_stats(usb_stream *s, int64_t out[ST_COUNT]);
/* Idempotent: discards URBs, joins the thread. */
void usb_stream_stop(usb_stream *s);
void usb_stream_destroy(usb_stream *s);
#endif
