#ifndef FIDELIS_USB_PROBE_H
#define FIDELIS_USB_PROBE_H
#include <stddef.h>

typedef struct {
    int fd;
    int iface, alt;
    int data_ep, data_max_bytes, data_interval;
    int fb_ep, fb_max_bytes, fb_interval;   /* fb_ep 0 = no feedback endpoint */
    int frame_bytes, rate;
} probe_params;

/* Writes one line per stage into out: "stage|ok|errno|micros|detail". Returns 0 if all passed. */
int usb_probe_stream(const probe_params *p, char *out, size_t out_len);
/* USBDEVFS_SETINTERFACE; returns 0 or -errno. */
int usb_set_interface(int fd, int iface, int alt);
/* USBDEVFS_GET_SPEED: 1 low, 2 full, 3 high, 5 super; -errno on failure. */
int usb_get_speed(int fd);
#endif
