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
constexpr int64_t kTelemetryThrottleMs = 120;       // 120ms real-time EWMA telemetry cadence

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
 * Lock-free atomic EWMA telemetry aggregator tracking `committed_bytes` and
 * `in_flight_bytes` separately per upload session, emitting smoothed 120ms
 * progress + live speed snapshots directly to Kotlin StateFlow & Notification.
 */
class TelemetryEngine {
public:
    using DispatchFn = std::function<void(const std::string& json)>;

    static TelemetryEngine& instance();

    void setDispatcher(DispatchFn dispatcher);

    /**
     * Adds live delta bytes streamed to the socket for an in-flight chunk.
     * Live displayed bytes = min(total_bytes, committed_bytes + in_flight_bytes).
     */
    void addInFlight(
        const char* sessionId,
        uint64_t deltaBytes,
        uint64_t totalBytes,
        const char* webviewId,
        const char* requestId,
        uint64_t chunkLoaded,
        uint64_t chunkTotal,
        bool isParked,
        uint64_t parkedBytes,
        bool isScreenOff,
        uint64_t screenOffBytes,
        uint64_t lastChunkTsMs
    );

    /**
     * Atomically moves completed chunk bytes from `in_flight_bytes` into `committed_bytes`.
     */
    void commitChunk(
        const char* sessionId,
        uint64_t clearInFlightBytes,
        uint64_t committedDeltaBytes,
        uint64_t totalBytes
    );

    /**
     * Cleanly subtracts only a failed/retried chunk's `in_flight_bytes` without touching `committed_bytes`.
     */
    void rollbackInFlight(
        const char* sessionId,
        uint64_t rollbackBytes
    );

    /**
     * Ingests a raw JSON event emitted by Rust.
     * - Non-progress events ("complete", "error", "status", "captcha_required",
     *   "WEBVIEW_SESSION_DONE") bypass throttling and dispatch immediately.
     */
    void onRustEvent(const char* rawJson);

    /** Updates lock-free active-session and pending-picked-file atomics from Rust. */
    void setActiveFlags(uint32_t activeSessionCount, bool hasPendingPickedFile) noexcept;

    /** Lock-free (<0.01ms) check for whether any upload/JS session is active. */
    bool hasAnyActiveUpload() const noexcept;

    /** Lock-free (<0.01ms) check for whether a fresh OS-picked file is pending upload. */
    bool hasPendingPickedFile() const noexcept;

    /** Lock-free (<0.01ms) count of active upload sessions. */
    uint32_t activeSessionCount() const noexcept;

    /** Lock-free (<0.01ms) count of active uploads for foreground notification polling. */
    uint32_t activeUploadCount() const noexcept;

    /** Aggregates live in-flight + committed bytes, total bytes, and EWMA speed from active slots. */
    void getAggregateLiveTelemetry(
        uint64_t& outLiveBytes,
        uint64_t& outTotalBytes,
        uint64_t& outSpeedBps
    ) const;

    void reset();
};

// C-linkage trampolines registered with putair_init
extern "C" {
int64_t putair_cpp_fd_read(int32_t fd, uint64_t offset, uint8_t* dst, uint64_t len);
void putair_cpp_fd_close(int32_t fd);
void putair_cpp_rust_event_cb(const char* event_json);
void putair_telemetry_add_in_flight(const char* session_id, uint64_t delta_bytes);
void putair_cpp_telemetry_add_in_flight(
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
void putair_cpp_telemetry_commit_chunk(
    const char* session_id,
    uint64_t clear_in_flight_bytes,
    uint64_t committed_delta_bytes,
    uint64_t total_bytes
);
void putair_cpp_telemetry_rollback_in_flight(
    const char* session_id,
    uint64_t rollback_bytes
);
void putair_cpp_telemetry_set_active_flags(
    uint32_t active_session_count,
    bool has_pending_picked_file
);
}

} // namespace putair
