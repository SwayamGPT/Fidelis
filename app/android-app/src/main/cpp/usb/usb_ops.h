/* The usbfs operations the stream needs, as a table: the real device (ioctl on the fd Android
 * grants) or a simulated device in the host tests. */
#ifndef FIDELIS_USB_OPS_H
#define FIDELIS_USB_OPS_H
#include <linux/usbdevice_fs.h>

typedef struct usb_ops {
    void *ctx;
    /* Each returns 0 or -errno. reap blocks until a URB completes. */
    int (*submit)(void *ctx, struct usbdevfs_urb *u);
    int (*reap)(void *ctx, struct usbdevfs_urb **out);
    int (*discard)(void *ctx, struct usbdevfs_urb *u);
    int (*clear_halt)(void *ctx, unsigned endpoint);
} usb_ops;

/* The real thing: ctx is the fd (cast through intptr_t). */
usb_ops usb_ops_fd(int fd);
#endif
