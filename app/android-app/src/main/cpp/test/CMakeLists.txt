# Host-side tests of the native packet arithmetic: cmake -S test -B build && cmake --build build && ctest --test-dir build
cmake_minimum_required(VERSION 3.16)
project(fidelis_usb_tests C)
enable_testing()
add_executable(iso_math_test iso_math_test.c)
target_include_directories(iso_math_test PRIVATE ../usb)
target_compile_options(iso_math_test PRIVATE -Wall -Wextra -Werror)
add_test(NAME iso_math COMMAND iso_math_test)
