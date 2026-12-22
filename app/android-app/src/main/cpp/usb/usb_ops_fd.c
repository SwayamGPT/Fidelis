#include "usb_ops.h"
#include <errno.h>
#include <stdint.h>
#include <sys/ioctl.h>

static int fd_of(void *ctx) { return (int)(intptr_t)ctx; }

static int op_submit(void *ctx, struct usbdevfs_urb *u) {
    for (;;) { if (ioctl(fd_of(ctx), USBDEVFS_SUBMITURB, u) == 0) return 0; if (errno != EINTR) return -errno; }
}
static int op_reap(void *ctx, struct usbdevfs_urb **out) {
    for (;;) { void *p = 0; if (ioctl(fd_of(ctx), USBDEVFS_REAPURB, &p) == 0) { *out = p; return 0; } if (errno != EINTR) return -errno; }
}
static int op_discard(void *ctx, struct usbdevfs_urb *u) { return ioctl(fd_of(ctx), USBDEVFS_DISCARDURB, u) == 0 ? 0 : -errno; }
static int op_clear_halt(void *ctx, unsigned ep) { return ioctl(fd_of(ctx), USBDEVFS_CLEAR_HALT, &ep) == 0 ? 0 : -errno; }

usb_ops usb_ops_fd(int fd) {
    usb_ops o = { (void *)(intptr_t)fd, op_submit, op_reap, op_discard, op_clear_halt };
    return o;
}
