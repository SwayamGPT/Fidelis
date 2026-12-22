/* CRC32C (Castagnoli), table-driven, no allocation: used to check that the bytes entering USB
 * transfers equal the bytes handed to the stream. Same values as java.util.zip.CRC32C. */
#ifndef FIDELIS_CRC32C_H
#define FIDELIS_CRC32C_H
#include <stddef.h>
#include <stdint.h>

static uint32_t crc32c_table[256];
static int crc32c_ready = 0;

static inline void crc32c_init(void) {
    if (crc32c_ready) return;
    for (uint32_t i = 0; i < 256; i++) {
        uint32_t c = i;
        for (int k = 0; k < 8; k++) c = (c & 1) ? (c >> 1) ^ 0x82F63B78u : c >> 1;
        crc32c_table[i] = c;
    }
    crc32c_ready = 1;
}

/* Running form: start with 0, feed bytes, the value is the CRC32C of everything fed. */
static inline uint32_t crc32c_update(uint32_t crc, const uint8_t *p, size_t n) {
    uint32_t c = ~crc;
    while (n--) c = crc32c_table[(c ^ *p++) & 0xFF] ^ (c >> 8);
    return ~c;
}
#endif
