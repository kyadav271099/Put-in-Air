#ifndef PUTAIR_RUST_H
#define PUTAIR_RUST_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Callback invoked by Rust to emit compact JSON events (telemetry ticks,
 * status transitions, CAPTCHA challenges, and JS response replays) to C++20.
 */
typedef void (*PutAirEventCallback)(const char* event_json);

/**
 * Callback invoked by Rust to read up to `len` bytes from an Android
 * ParcelFileDescriptor at `offset` via the C++20 64 KB aligned FdStreamer.
 * Returns bytes read (>0), 0 on EOF, or <0 on I/O error.
 */
typedef int64_t (*PutAirFdReadCallback)(
    int32_t fd,
    uint64_t offset,
    uint8_t* dst,
    uint64_t len
);

/**
 * Callback invoked by Rust when an upload completes or is cancelled so C++20
 * closes and releases the duplicated Android file descriptor cleanly.
 */
typedef void (*PutAirFdCloseCallback)(int32_t fd);

/**
 * Action constants for rust_putair_control_upload.
 */
enum PutAirControlAction {
    PUTAIR_ACTION_PAUSE  = 0,
    PUTAIR_ACTION_RESUME = 1,
    PUTAIR_ACTION_CANCEL = 2
};

int32_t rust_putair_init(
    const char* db_path,
    const char* adblock_dir,
    PutAirEventCallback event_cb,
    PutAirFdReadCallback fd_read_cb,
    PutAirFdCloseCallback fd_close_cb
);

char* rust_putair_start_upload(const char* request_json, int32_t fd);
int32_t rust_putair_control_upload(const char* upload_id, int32_t action);
int32_t rust_putair_resume_after_captcha(const char* upload_id, const char* fresh_cookies);
int32_t rust_putair_set_tor_mode(int32_t enabled, const char* socks_host, uint16_t socks_port);

char* rust_putair_adblock_check(
    const char* url,
    const char* source_url,
    const char* request_type
);

char* rust_putair_adblock_cosmetic(const char* url);
int32_t rust_putair_update_adblock_lists(int32_t force);

char* rust_putair_get_history_json(const char* section_filter);
int32_t rust_putair_delete_history(const char* upload_id);

void rust_putair_free_string(char* ptr);
void rust_putair_shutdown(void);

#ifdef __cplusplus
}
#endif

#endif // PUTAIR_RUST_H
