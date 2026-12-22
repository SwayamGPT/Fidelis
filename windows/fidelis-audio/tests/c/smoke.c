/* Header/ABI smoke test: compiles against include/fidelis_audio.h, links the built library,
 * plays 0.3 s of silence-valued PCM on the null device. Exit 0 = OK. */
#if !defined(_WIN32)
#define _POSIX_C_SOURCE 199309L
#endif
#include "fidelis_audio.h"
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#ifdef _WIN32
#include <windows.h>
static void sleep_ms(int ms) { Sleep(ms); }
#else
#include <time.h>
static void sleep_ms(int ms) { struct timespec t = {ms / 1000, (ms % 1000) * 1000000L}; nanosleep(&t, NULL); }
#endif

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, #c); return 1; } } while (0)

int main(void) {
    _Static_assert(sizeof(FaStatus) == 8 * 4 + 8 * 8 + 6 * 4 + 3 * 8 + 4 * 4 + 4 * 4 + 2 * 8, "FaStatus layout (ABI 4)");
    _Static_assert(offsetof(FaStatus, clock_frames) == 176, "FaStatus.clock_frames offset");
    _Static_assert(offsetof(FaStatus, generation) == 32, "FaStatus.generation offset");
    CHECK(fa_abi_version() == FA_ABI_VERSION);
    FaEngine *e = NULL;
    CHECK(fa_engine_create(4, 4096, &e) == FA_OK && e);
    CHECK(fa_probe("null", 48000, 16, 16, 2, 0) == 1);
    CHECK(fa_open(e, "null", 48000, 16, 16, 2) == FA_OK);
    uint64_t gen = fa_begin_generation(e);
    FaBuffer b;
    int submitted = 0;
    for (int i = 0; i < 200 && submitted < 20; i++) {
        int rc = fa_acquire_buffer(e, &b);
        if (rc == FA_NO_BUFFER) { sleep_ms(2); continue; }
        CHECK(rc == FA_OK && b.capacity_bytes == 4096 && b.data);
        memset(b.data, 0, b.capacity_bytes);
        CHECK(fa_submit_buffer(e, b.buffer_id, gen, b.capacity_bytes / 4) == FA_OK);
        submitted++;
    }
    CHECK(submitted == 20);
    sleep_ms(300);
    FaStatus s;
    CHECK(fa_get_status(e, &s) == FA_OK);
    CHECK(s.state == FA_STATE_RUNNING && s.exclusive == 1 && s.sample_rate == 48000);
    CHECK(s.buffers_free + s.buffers_producer + s.buffers_queued + s.buffers_rendering == 4);
    CHECK(s.buffers_played >= 15);
    CHECK(s.audio_generation == gen && s.generation_audio_frames > 0 && s.audio_frames >= s.generation_audio_frames);
    /* The simulated device has no Windows audio path: processing is unknown, never claimed. */
    CHECK(s.raw_supported == FA_UNKNOWN && s.raw_applied == FA_UNKNOWN && s.sysfx_disabled == FA_UNKNOWN && s.active_effects == FA_UNKNOWN);
    CHECK(fa_set_paused(e, 1) == FA_OK);
    CHECK(fa_get_status(e, &s) == FA_OK && s.paused == 1);
    CHECK(fa_set_paused(e, 0) == FA_OK);
    char msg[256];
    CHECK(fa_last_message(e, msg, sizeof msg) > 0);
    CHECK(fa_close(e) == FA_OK);
    fa_engine_destroy(e);
    printf("C ABI smoke OK: played=%llu frames=%llu\n", (unsigned long long)s.buffers_played,
           (unsigned long long)s.frames_rendered);
    return 0;
}
