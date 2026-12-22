cmake_minimum_required(VERSION 3.22.1)
project(fidelis_usb C)
# Direct USB audio transport (P0: usbfs probe). Plain usbfs ioctls on the fd Android grants.
add_library(fidelis_usb SHARED usb/usb_probe.c usb/usb_ops_fd.c usb/usb_feedback.c engine/usb_stream.c jni/usb_jni.c aaudio/exclusive_core.c aaudio/aaudio_out.c)
target_compile_options(fidelis_usb PRIVATE -Wall -Wextra -Werror -O2)
target_link_libraries(fidelis_usb log aaudio)
