#pragma once

#include <cstdint>

#ifndef PUTAIR_EXPORT
#define PUTAIR_EXPORT __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Lists directory entries using POSIX `opendir` / `readdir` / `fstatat64`.
 * Returns a heap-allocated JSON array of objects:
 *   `[{"name":...,"path":...,"size":...,"modTimeMs":...,"isDir":...,"mime":...,"readable":...,"writable":...}]`
 * Caller must release the returned string via `putair_local_free_string`.
 */
PUTAIR_EXPORT char* putair_local_list_dir_json(const char* dir_path, bool show_hidden);

/**
 * Creates a directory (including any missing parent directories, equivalent to `mkdir -p`).
 * Returns 0 on success, or negative `-errno` on failure.
 */
PUTAIR_EXPORT int32_t putair_local_mkdir(const char* path);

/**
 * Renames or moves a local file or directory atomically via POSIX `rename`.
 * Returns 0 on success, or negative `-errno` on failure.
 */
PUTAIR_EXPORT int32_t putair_local_rename(const char* old_path, const char* new_path);

/**
 * Iteratively deletes a file, symlink, or directory tree without following symlinks.
 * Returns 0 on success, or negative `-errno` on failure.
 */
PUTAIR_EXPORT int32_t putair_local_delete_recursive(const char* path);

/**
 * Queries filesystem storage quota using POSIX `statvfs`.
 * Returns a heap-allocated JSON object:
 *   `{"ok":true,"path":...,"totalBytes":...,"freeBytes":...,"availableBytes":...,"usedBytes":...}`
 * Caller must release the returned string via `putair_local_free_string`.
 */
PUTAIR_EXPORT char* putair_local_stat_quota_json(const char* path);

/**
 * Frees a string returned by `putair_local_list_dir_json` or `putair_local_stat_quota_json`.
 */
PUTAIR_EXPORT void putair_local_free_string(char* ptr);

#ifdef __cplusplus
}
#endif
