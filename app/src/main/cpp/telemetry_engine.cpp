#include "putair_native.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string_view>
#include <unordered_map>

namespace putair {

namespace {

int64_t steadyNowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

/** Lightweight JSON string field extractor for flat Rust events. */
std::string extractJsonString(std::string_view json, std::string_view key) {
    std::string needle = "\"";
    needle.append(key);
    needle.append("\":\"");
    const size_t start = json.find(needle);
    if (start == std::string_view::npos) return {};
    const size_t valStart = start + needle.size();
    const size_t valEnd = json.find('"', valStart);
    if (valEnd == std::string_view::npos) return {};
    return std::string(json.substr(valStart, valEnd - valStart));
}

uint64_t extractJsonUint64(std::string_view json, std::string_view key) {
    std::string needle = "\"";
    needle.append(key);
    needle.append("\":");
    const size_t start = json.find(needle);
    if (start == std::string_view::npos) return 0;
    size_t pos = start + needle.size();
    while (pos < json.size() && (json[pos] == ' ' || json[pos] == '\t')) ++pos;
    uint64_t acc = 0;
    while (pos < json.size() && json[pos] >= '0' && json[pos] <= '9') {
        acc = acc * 10 + static_cast<uint64_t>(json[pos] - '0');
        ++pos;
    }
    return acc;
}

bool extractJsonBool(std::string_view json, std::string_view key) {
    std::string needle = "\"";
    needle.append(key);
    needle.append("\":");
    const size_t start = json.find(needle);
    if (start == std::string_view::npos) return false;
    size_t pos = start + needle.size();
    while (pos < json.size() && (json[pos] == ' ' || json[pos] == '\t')) ++pos;
    return json.compare(pos, 4, "true") == 0;
}

struct AtomicStreamMetrics {
    std::atomic<uint64_t> lastBytes{0};
    std::atomic<int64_t> lastEmitMs{0};
    std::atomic<double> ewmaSpeedBps{0.0};
};

std::mutex g_metricsMutex;
std::unordered_map<std::string, std::shared_ptr<AtomicStreamMetrics>> g_streamMetrics;
TelemetryEngine::DispatchFn g_dispatcher;

} // namespace

TelemetryEngine& TelemetryEngine::instance() {
    static TelemetryEngine engine;
    return engine;
}

void TelemetryEngine::setDispatcher(DispatchFn dispatcher) {
    std::lock_guard<std::mutex> lock(g_metricsMutex);
    g_dispatcher = std::move(dispatcher);
}

void TelemetryEngine::reset() {
    std::lock_guard<std::mutex> lock(g_metricsMutex);
    g_streamMetrics.clear();
}

void TelemetryEngine::onRustEvent(const char* rawJson) {
    if (rawJson == nullptr) return;
    const std::string_view view(rawJson);

    // Fast path: non-progress lifecycle / CAPTCHA / favicon / WEBVIEW_SESSION_DONE / complete events dispatch immediately
    const bool isProgress = (view.find("\"type\":\"progress\"") != std::string_view::npos);
    if (!isProgress) {
        const bool isFinalComplete =
            (view.find("\"type\":\"complete\"") != std::string_view::npos) &&
            (view.find("\"session_completed\":false") == std::string_view::npos);
        const bool isTerminalStatus =
            (view.find("\"type\":\"status\"") != std::string_view::npos) &&
            (view.find("\"status\":\"COMPLETED\"") != std::string_view::npos ||
             view.find("\"status\":\"CANCELLED\"") != std::string_view::npos ||
             view.find("\"status\":\"FAILED\"") != std::string_view::npos);
        if (isFinalComplete || isTerminalStatus ||
            view.find("\"type\":\"error\"") != std::string_view::npos) {
            const std::string uid = extractJsonString(view, "upload_id");
            if (!uid.empty()) {
                std::lock_guard<std::mutex> lock(g_metricsMutex);
                g_streamMetrics.erase(uid);
            }
        }
        DispatchFn cb;
        {
            std::lock_guard<std::mutex> lock(g_metricsMutex);
            cb = g_dispatcher;
        }
        if (cb) cb(std::string(view));
        return;
    }

    // Progress event: compute lock-free EWMA speed, percentage, ETA & enforce 120ms throttle
    const std::string uploadId = extractJsonString(view, "upload_id");
    if (uploadId.empty()) return;

    const std::string webviewId = extractJsonString(view, "webview_id");
    const std::string requestId = extractJsonString(view, "request_id");
    const uint64_t uploaded = extractJsonUint64(view, "uploaded_bytes");
    const uint64_t total = std::max<uint64_t>(extractJsonUint64(view, "total_bytes"), uploaded);
    const uint64_t chunkLoaded = extractJsonUint64(view, "chunk_loaded");
    const uint64_t chunkTotal = extractJsonUint64(view, "chunk_total");
    const bool isParked = extractJsonBool(view, "is_parked");
    const uint64_t parkedBytes = extractJsonUint64(view, "bytes_uploaded_while_parked");
    const uint64_t lastChunkTs = extractJsonUint64(view, "last_chunk_timestamp_ms");
    const int64_t nowMs = steadyNowMs();

    std::shared_ptr<AtomicStreamMetrics> slot;
    DispatchFn cb;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        auto& ptr = g_streamMetrics[uploadId];
        if (!ptr) {
            ptr = std::make_shared<AtomicStreamMetrics>();
            ptr->lastEmitMs.store(nowMs - kTelemetryThrottleMs, std::memory_order_relaxed);
        }
        slot = ptr;
        cb = g_dispatcher;
    }

    int64_t expectedEmitMs = slot->lastEmitMs.load(std::memory_order_acquire);
    const int64_t deltaMs = nowMs - expectedEmitMs;
    const bool reachedEnd = (total > 0 && uploaded >= total);

    // Enforce 120ms throttle gate unless this tick completes the stream
    if (deltaMs < kTelemetryThrottleMs && !reachedEnd) {
        return;
    }

    if (!slot->lastEmitMs.compare_exchange_strong(
            expectedEmitMs, nowMs, std::memory_order_acq_rel)) {
        return;
    }

    const uint64_t prevBytes = slot->lastBytes.exchange(uploaded, std::memory_order_acq_rel);
    const uint64_t deltaBytes = uploaded > prevBytes ? (uploaded - prevBytes) : 0;
    const double dtSec = std::max(0.05, static_cast<double>(std::max<int64_t>(deltaMs, 1)) / 1000.0);
    const double instantBps = static_cast<double>(deltaBytes) / dtSec;

    // Exponentially Weighted Moving Average (alpha = 0.25) for butter-smooth UI readouts
    const double prevEwma = slot->ewmaSpeedBps.load(std::memory_order_relaxed);
    const double smoothedBps = (prevEwma <= 0.0)
        ? instantBps
        : (0.25 * instantBps + 0.75 * prevEwma);
    slot->ewmaSpeedBps.store(smoothedBps, std::memory_order_relaxed);

    const double percent = (total > 0)
        ? std::min(100.0, (static_cast<double>(uploaded) * 100.0) / static_cast<double>(total))
        : 0.0;
    const uint64_t remaining = total > uploaded ? (total - uploaded) : 0;
    const uint64_t etaSec = (smoothedBps > 64.0)
        ? static_cast<uint64_t>(std::ceil(static_cast<double>(remaining) / smoothedBps))
        : 0;

    char outBuf[1024];
    const int written = std::snprintf(
        outBuf,
        sizeof(outBuf),
        "{\"type\":\"progress\",\"upload_id\":\"%s\",\"webview_id\":\"%s\",\"request_id\":\"%s\","
        "\"uploaded_bytes\":%llu,\"total_bytes\":%llu,"
        "\"chunk_loaded\":%llu,\"chunk_total\":%llu,"
        "\"speed_bps\":%llu,\"percent\":%.2f,\"eta_seconds\":%llu,"
        "\"is_parked\":%s,\"bytes_uploaded_while_parked\":%llu,\"last_chunk_timestamp_ms\":%llu}",
        uploadId.c_str(),
        webviewId.c_str(),
        requestId.c_str(),
        static_cast<unsigned long long>(uploaded),
        static_cast<unsigned long long>(total),
        static_cast<unsigned long long>(chunkLoaded > 0 ? chunkLoaded : uploaded),
        static_cast<unsigned long long>(chunkTotal > 0 ? chunkTotal : total),
        static_cast<unsigned long long>(smoothedBps),
        percent,
        static_cast<unsigned long long>(etaSec),
        isParked ? "true" : "false",
        static_cast<unsigned long long>(parkedBytes),
        static_cast<unsigned long long>(lastChunkTs)
    );

    if (cb && written > 0) {
        cb(std::string(outBuf, static_cast<size_t>(std::min<int>(written, static_cast<int>(sizeof(outBuf) - 1)))));
    }
}

extern "C" {

void putair_cpp_rust_event_cb(const char* event_json) {
    try {
        TelemetryEngine::instance().onRustEvent(event_json);
    } catch (...) {}
}

} // extern "C"

} // namespace putair
