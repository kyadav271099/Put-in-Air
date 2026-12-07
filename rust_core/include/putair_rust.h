#ifndef PUTAIR_RUST_H
#define PUTAIR_RUST_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Callback invoked by Rust to emit compact JSON events (telemetry ticks,
 * status transitions, CAPTCHA challenges, favicon updates, WEBVIEW_SESSION_DONE,
 * and JS response replays) to C++20.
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
 * Callback invoked by Rust on every 32 KB body slice yielded to the socket so
 * C++20 TelemetryEngine aggregates live in-flight bytes lock-free every 120ms.
 */
typedef void (*PutAirTelemetryAddInFlightCallback)(
    const char* session_id,
    uint64_t delta_bytes,
    uint64_t total_bytes,
    const char* webview_id,
    const char* request_id,
    uint64_t chunk_loaded,
    uint64_t chunk_total,
    bool is_parked,
    uint64_t parked_bytes,
    bool is_screen_off,
    uint64_t screen_off_bytes,
    uint64_t last_chunk_ts_ms
);

/**
 * Callback invoked by Rust when a chunk succeeds (2xx) to atomically move
 * its bytes from in_flight_bytes into committed_bytes in C++20 TelemetryEngine.
 */
typedef void (*PutAirTelemetryCommitChunkCallback)(
    const char* session_id,
    uint64_t clear_in_flight_bytes,
    uint64_t committed_delta_bytes,
    uint64_t total_bytes
);

/**
 * Callback invoked by Rust before retrying or failing a chunk so C++20
 * TelemetryEngine subtracts only that chunk's in_flight_bytes cleanly.
 */
typedef void (*PutAirTelemetryRollbackCallback)(
    const char* session_id,
    uint64_t rollback_bytes
);

/**
 * Callback invoked by Rust whenever active upload session count or pending
 * picked-file state changes so C++20 exposes lock-free std::atomic queries
 * (<0.01 ms, zero mutex contention) to Android lifecycle hooks.
 */
typedef void (*PutAirTelemetrySetActiveFlagsCallback)(
    uint32_t active_session_count,
    bool has_pending_picked_file
);

/**
 * Action constants for putair_control_upload.
 */
enum PutAirControlAction {
    PUTAIR_ACTION_PAUSE  = 0,
    PUTAIR_ACTION_RESUME = 1,
    PUTAIR_ACTION_CANCEL = 2
};

/**
 * Returns a heap-allocated Rust version/build signature string (free via putair_free_string).
 * Callable immediately after dlopen() without requiring putair_init() first.
 */
char* putair_rust_version(void);

int32_t putair_init(
    const char* db_path,
    const char* adblock_dir,
    PutAirEventCallback event_cb,
    PutAirFdReadCallback fd_read_cb,
    PutAirFdCloseCallback fd_close_cb,
    PutAirTelemetryAddInFlightCallback telemetry_add_cb,
    PutAirTelemetryCommitChunkCallback telemetry_commit_cb,
    PutAirTelemetryRollbackCallback telemetry_rollback_cb,
    PutAirTelemetrySetActiveFlagsCallback telemetry_set_active_flags_cb
);

char* putair_start_upload(const char* request_json, int32_t fd);
char* putair_report_external_upload_progress(
    const char* webview_id,
    const char* picked_file_id,
    const char* file_name,
    const char* target_url,
    uint64_t delta_bytes,
    uint64_t body_size,
    uint64_t expected_total_bytes,
    bool is_single_shot,
    bool is_done,
    bool is_failed
);
char* putair_observe_http_upload(
    const char* webview_id,
    const char* method,
    const char* url,
    int64_t content_length,
    const char* content_type,
    const char* content_range,
    int64_t upload_offset
);
char* putair_on_native_upload_observed(
    const char* webview_id,
    const char* url,
    const char* method,
    uint64_t content_length,
    const char* content_range
);
int32_t putair_register_picked_file(
    const char* webview_id,
    const char* picked_file_id,
    const char* file_name,
    uint64_t total_bytes
);
int32_t putair_clear_picked_file(const char* webview_id);
bool putair_has_pending_picked_file_for_webview(const char* webview_id);
int32_t putair_set_webview_host(const char* webview_id, const char* host);
int32_t putair_notify_session_heartbeat(
    const char* webview_id,
    const char* session_id,
    int32_t active_count
);
bool putair_has_active_js_session(const char* webview_id);
int32_t putair_mark_webview_parked(const char* webview_id, bool is_parked);
int32_t putair_set_screen_off(bool is_screen_off);
char* putair_get_background_proof_json(void);
uint32_t putair_get_active_upload_count(void);
char* putair_get_notification_summary_json(void);
char* putair_get_notification_summary_json_with_telemetry(
    uint64_t cpp_live_bytes,
    uint64_t cpp_total_bytes,
    uint64_t cpp_speed_bps
);
int32_t putair_control_upload(const char* upload_id, int32_t action);
int32_t putair_resume_after_captcha(const char* upload_id, const char* fresh_cookies);
int32_t putair_set_tor_mode(int32_t enabled, const char* socks_host, uint16_t socks_port);

char* putair_adblock_check(
    const char* url,
    const char* source_url,
    const char* request_type
);

char* putair_adblock_cosmetic(const char* url);
int32_t putair_update_adblock_lists(int32_t force);

int32_t putair_set_site_adblock(const char* host, int32_t enabled);
int32_t putair_is_site_adblock_enabled(const char* host);
char* putair_get_all_site_adblock_json(void);

char* putair_favorites_json(void);
char* putair_upsert_favorite(
    const char* id,
    const char* title,
    const char* url,
    const char* icon_path,
    int32_t position
);
int32_t putair_delete_favorite(const char* id);
int32_t putair_fetch_favicon_async(
    const char* favorite_id,
    const char* page_url,
    const char* dest_path
);

char* putair_get_history_json(const char* section_filter);
int32_t putair_delete_history(const char* upload_id);

// -----------------------------------------------------------------------------
// Built-in rclone + POSIX File Manager FFI exports
// -----------------------------------------------------------------------------
bool putair_fm_init(
    const char* config_dir,
    const char* cache_dir,
    const char* proxy_url
);
uint64_t putair_fm_get_state_version(void);
char* putair_fm_get_state_json(void);
char* putair_fm_create_window(
    const char* provider_type,
    const char* account_name,
    const char* path
);
char* putair_fm_switch_window(const char* window_id);
char* putair_fm_close_window(const char* window_id);
char* putair_fm_select_provider(const char* window_id, const char* provider_type);
char* putair_fm_select_account(const char* window_id, const char* account_name);
char* putair_fm_navigate(const char* window_id, const char* path);
char* putair_fm_navigate_back(const char* window_id);
char* putair_fm_refresh(const char* window_id);
char* putair_fm_update_view_prefs(
    const char* layout,
    const char* sort_field,
    bool sort_asc,
    bool folders_first,
    bool show_hidden
);
char* putair_fm_set_search_query(const char* window_id, const char* query);
char* putair_fm_create_remote(
    const char* account_name,
    const char* provider_type,
    const char* params_json
);
char* putair_fm_delete_remote(const char* account_name);
char* putair_fm_import_rclone_conf(const char* conf_content);
char* putair_fm_export_rclone_conf(void);
char* putair_fm_create_folder(const char* window_id, const char* folder_name);
char* putair_fm_rename_entry(
    const char* window_id,
    const char* old_path,
    const char* new_name,
    bool is_dir
);
char* putair_fm_delete_entries(const char* window_id, const char* paths_json);
char* putair_fm_start_transfer(
    const char* mode,
    const char* src_remote,
    const char* src_paths_json,
    const char* dst_remote,
    const char* dst_dir_path
);
bool putair_fm_cancel_transfer(const char* job_id);
char* putair_fm_get_public_link(const char* window_id, const char* item_path);
char* putair_fm_empty_trash(const char* window_id);
bool putair_fm_apply_proxy(const char* proxy_url);
char* putair_fm_get_providers_catalog_json(
    const char* search_query,
    const char* category
);
char* putair_fm_get_provider_schema_json(
    const char* provider_id,
    const char* sub_provider
);
char* putair_fm_config_step(
    const char* account_name,
    const char* provider_type,
    const char* params_json,
    const char* state,
    const char* result
);
char* putair_fm_start_oauth_login(
    const char* window_id,
    const char* account_name,
    const char* provider_type,
    const char* params_json
);
char* putair_fm_get_oauth_status_json(void);
char* putair_fm_continue_oauth_step(const char* result);
bool putair_fm_cancel_oauth_login(void);
char* putair_fm_update_oauth_client(
    const char* window_id,
    const char* account_name,
    const char* provider_type,
    const char* client_id,
    const char* client_secret
);

void putair_free_string(char* ptr);
void putair_shutdown(void);

#ifdef __cplusplus
}
#endif

#endif // PUTAIR_RUST_H
