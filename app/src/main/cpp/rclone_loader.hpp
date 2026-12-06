#pragma once

#include <cstdint>

#ifndef PUTAIR_EXPORT
#define PUTAIR_EXPORT __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Dynamically loads `librclone.so` via `dlopen(RTLD_NOW | RTLD_LOCAL)`, resolves
 * `RcloneInitialize`, `RcloneFinalize`, `RcloneRPC`, and `RcloneFreeString`, configures
 * `RCLONE_CONFIG`, `RCLONE_CACHE_DIR`, `TMPDIR`, and optional HTTP/HTTPS/ALL proxy
 * environment variables, and initializes the embedded rclone engine.
 *
 * Returns true on success; returns false gracefully without crashing if `librclone.so`
 * is not bundled or fails initialization.
 */
PUTAIR_EXPORT bool putair_rclone_init(
    const char* config_path,
    const char* cache_dir,
    const char* proxy_url
);

/**
 * Invokes `RcloneRPC(method, input_json)` against the loaded `librclone.so` runtime.
 *
 * Copies the returned JSON payload into a native heap buffer assigned to `*out_json`
 * (freed via `putair_rclone_free_string`) and immediately releases the Go-allocated
 * string using `RcloneFreeString`.
 *
 * Returns the HTTP-style status code from rclone (e.g., 200 on success), 400 on invalid
 * arguments, or 503 with `{"error":"librclone.so not bundled"}` when unavailable.
 */
PUTAIR_EXPORT int32_t putair_rclone_rpc(
    const char* method,
    const char* input_json,
    char** out_json
);

/**
 * Frees any string buffer allocated by `putair_rclone_rpc`.
 */
PUTAIR_EXPORT void putair_rclone_free_string(char* ptr);

/**
 * Lock-free availability check returning true when `librclone.so` is loaded and
 * initialized for RPC dispatch.
 */
PUTAIR_EXPORT bool putair_rclone_is_available(void);

/**
 * Finalizes the rclone engine via `RcloneFinalize()` and marks the loader unavailable.
 * Safe to call repeatedly or when `librclone.so` was never loaded.
 */
PUTAIR_EXPORT void putair_rclone_shutdown(void);

#ifdef __cplusplus
}
#endif
