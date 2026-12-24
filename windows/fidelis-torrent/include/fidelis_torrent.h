/* Fidelis torrent engine C ABI (windows/fidelis-torrent/src/ffi.rs). Codes are stable and never
 * renumbered; Kotlin mirrors them in FtError (a test compares the two). */
#ifndef FIDELIS_TORRENT_H
#define FIDELIS_TORRENT_H
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define FT_OK                 0
#define FT_E_INVALID_HANDLE  -1
#define FT_E_SHUT_DOWN       -2
#define FT_E_INVALID_ARG     -3
#define FT_E_PANIC           -4
#define FT_E_IO              -5
#define FT_E_NO_SPACE        -6
#define FT_E_BAD_TORRENT     -7
#define FT_E_DUPLICATE       -8
#define FT_E_UNSAFE_PATH     -9
#define FT_E_RESOURCE       -10
#define FT_E_NOT_FOUND      -11
#define FT_E_NOT_COMPLETE   -12
#define FT_E_TIMEOUT        -13
#define FT_E_CANCELLED      -14
#define FT_E_REMOVED        -15

typedef struct { uint8_t *ptr; size_t len; } FtBuf;  /* free with ft_buf_free; {NULL,0} = empty */
#ifdef _WIN32
typedef intptr_t FtFileHandle;                        /* HANDLE; failure value INVALID_HANDLE_VALUE (-1) */
#else
typedef int FtFileHandle;                             /* fd; failure value -1 (0 is a valid fd) */
#endif

int32_t ft_session_new(const char *state_dir, const char *payload_root, uint16_t listen_port,
                       const char *network_policy_json, uint64_t *out);
int32_t ft_shutdown(uint64_t session);                /* blocks; never on a UI thread */
int32_t ft_add_torrent(uint64_t session, const char *group, const uint8_t *bytes, size_t len,
                       const char *selected_json, int32_t mode, uint64_t *out_id);
int32_t ft_add_magnet(uint64_t session, const char *group, const char *magnet,
                      const char *selected_json, uint64_t *out_id);
int32_t ft_add_peer(uint64_t session, uint64_t id, const char *addr);
int32_t ft_status_json(uint64_t session, uint64_t id, FtBuf *out);
int32_t ft_metadata_json(uint64_t session, uint64_t id, FtBuf *out);
int32_t ft_list_groups_json(uint64_t session, FtBuf *out);
int32_t ft_select_files(uint64_t session, uint64_t id, const char *selected_json, uint64_t *out_id);
int32_t ft_pause(uint64_t session, uint64_t id);
int32_t ft_resume(uint64_t session, uint64_t id);
int32_t ft_remove(uint64_t session, uint64_t id, bool delete_payload);
int32_t ft_set_seeding(uint64_t session, uint64_t id, bool on);
int32_t ft_set_limits(uint64_t session, uint32_t down_bps, uint32_t up_bps);
int32_t ft_set_lan(uint64_t session, bool on);
int32_t ft_open_file(uint64_t session, uint64_t id, uint32_t index, FtFileHandle *out); /* caller owns */
FtBuf   ft_last_error_message(void);                  /* thread-local; UTF-8 + NUL (len excludes it) */
void    ft_buf_free(FtBuf buf);                       /* exactly once per buffer */

/* Streaming (C8). Stream ids are generation-tagged; reads carry a caller-chosen read id. */
int32_t ft_stream_open(uint64_t h, uint64_t id, uint32_t file, uint64_t *out);
int32_t ft_stream_read(uint64_t h, uint64_t stream, uint64_t read_id, uint64_t offset, uint8_t *buf, size_t len, uint32_t timeout_ms, size_t *out_n);
int32_t ft_stream_cancel_read(uint64_t h, uint64_t stream, uint64_t read_id);
int32_t ft_stream_cancel_reads(uint64_t h, uint64_t stream);
int32_t ft_stream_close(uint64_t h, uint64_t stream);
int32_t ft_stream_status_json(uint64_t h, uint64_t stream, FtBuf *out);
int32_t ft_file_status_json(uint64_t h, uint64_t id, uint32_t file, FtBuf *out);
int32_t ft_group_remove(uint64_t h, uint64_t id, bool delete_payload);
int32_t ft_group_state(uint64_t h, uint64_t id, int32_t *out);

#endif
