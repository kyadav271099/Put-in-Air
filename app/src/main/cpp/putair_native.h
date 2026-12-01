#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <jni.h>
#include <string>
#include "putair_rust.h"

namespace putair {

constexpr size_t kChunkBytes = 64 * 1024;           // 64 KiB aligned ring slot
constexpr size_t kRingSlots = 4;                    // 256 KiB per-stream aligned ring
constexpr int64_t kTelemetryThrottleMs = 120;       // Max ~8.3 UI ticks/sec -> 120fps Compose

/**
 * Zero-copy Android ParcelFileDescriptor streamer using dup(fd) + pread/read
 * into 64-byte cache-line aligned 64 KB ring buffers with zero JVM byte copies.
 */
class FdStreamer {
public:
    static FdStreamer& instance();

    /** Duplicates the incoming Android fd and registers an aligned ring context. */
    int32_t adoptFd(int32_t rawFd);

    /** Reads up to `len` bytes starting at `offset` directly into `dst`. */
    int64_t readAt(int32_t fd, uint64_t offset, uint8_t* dst, uint64_t len);

    /** Releases ring buffer state and closes the duplicated fd cleanly. */
    void releaseFd(int32_t fd);

    /** Closes all tracked fds during shutdown. */
    void releaseAll();
};

/**
 * Lock-free atomic EWMA telemetry aggregator that computes smoothed upload speed,
 * percentage, and ETA while throttling Kotlin JNI callbacks to >= 120ms intervals.
 */
class TelemetryEngine {
public:
    using DispatchFn = std::function<void(const std::string& json)>;

    static TelemetryEngine& instance();

    void setDispatcher(DispatchFn dispatcher);

    /**
     * Ingests a raw JSON event emitted by Rust.
     * - "progress" events update lock-free atomics and emit enriched EWMA snapshots
     *   at most once every 120ms.
     * - Non-progress events ("complete", "error", "status", "captcha_required")
     *   bypass throttling and dispatch immediately.
     */
    void onRustEvent(const char* rawJson);

    void reset();
};

// C-linkage trampolines registered with rust_putair_init
extern "C" {
int64_t putair_cpp_fd_read(int32_t fd, uint64_t offset, uint8_t* dst, uint64_t len);
void putair_cpp_fd_close(int32_t fd);
void putair_cpp_rust_event_cb(const char* event_json);
}

} // namespace putair
