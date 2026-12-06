#include "putair_native.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string_view>
#include <thread>
#include <unordered_map>
#include <vector>

namespace putair {

namespace {

int64_t steadyNowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

/** Fast FNV-1a 64-bit hash to avoid acquiring metaMutex when webviewId/requestId are unchanged. */
uint64_t fnv1aPair(const char* a, const char* b) noexcept {
    uint64_t h = 14695981039346656037ULL;
    if (a != nullptr) {
        for (const unsigned char* p = reinterpret_cast<const unsigned char*>(a); *p != '\0'; ++p) {
            h ^= static_cast<uint64_t>(*p);
            h *= 1099511628211ULL;
        }
    }
    h ^= 0xFFULL;
    h *= 1099511628211ULL;
    if (b != nullptr) {
        for (const unsigned char* p = reinterpret_cast<const unsigned char*>(b); *p != '\0'; ++p) {
            h ^= static_cast<uint64_t>(*p);
            h *= 1099511628211ULL;
        }
    }
    return h;
}

/** Lock-free saturating subtraction on std::atomic<uint64_t>. */
void atomicSaturatingSub(std::atomic<uint64_t>& target, uint64_t delta) noexcept {
    if (delta == 0) return;
    uint64_t cur = target.load(std::memory_order_acquire);
    while (cur > 0) {
        const uint64_t next = (cur > delta) ? (cur - delta) : 0;
        if (target.compare_exchange_weak(
                cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return;
        }
    }
}

/** Lock-free monotonic max update on std::atomic<uint64_t>. */
void atomicFetchMax(std::atomic<uint64_t>& target, uint64_t value) noexcept {
    uint64_t cur = target.load(std::memory_order_acquire);
    while (value > cur) {
        if (target.compare_exchange_weak(
                cur, value, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return;
        }
    }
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

constexpr int64_t kSpeedSlidingWindowMs = 1500;   // 1.5-second sliding window for smooth speed
constexpr size_t kSpeedWindowRingCapacity = 24;   // >= 1500ms / 120ms ticks with headroom

// Lock-free hot-path state flags updated by Rust UploadEngine & TelemetryEngine
// so Android lifecycle hooks (onPause/onStop/shouldInterceptRequest) never acquire mutexes.
std::atomic<bool> g_has_active_upload{false};
std::atomic<bool> g_has_pending_picked_file{false};
std::atomic<uint32_t> g_active_session_count{0};
std::atomic<uint32_t> g_active_upload_count{0};

struct SpeedBucket {
    int64_t timestampMs{0};
    uint64_t deltaBytes{0};
};

struct AtomicSessionTelemetry {
    std::string sessionId;
    std::atomic<uint64_t> committedBytes{0};
    std::atomic<uint64_t> inFlightBytes{0};
    std::atomic<uint64_t> totalBytes{0};
    std::atomic<uint64_t> windowDeltaBytes{0};
    std::atomic<uint64_t> chunkLoaded{0};
    std::atomic<uint64_t> chunkTotal{0};
    std::atomic<uint64_t> parkedBytes{0};
    std::atomic<uint64_t> screenOffBytes{0};
    std::atomic<uint64_t> lastChunkTsMs{0};
    std::atomic<bool> isParked{false};
    std::atomic<bool> isScreenOff{false};
    std::atomic<int64_t> lastEmitMs{0};
    std::atomic<double> ewmaSpeedBps{0.0};
    std::atomic<bool> dirty{false};
    std::atomic<bool> rollbackFlag{false};
    std::atomic<uint64_t> metaHash{0};

    // Ticker-thread-only 1.5s sliding window ring buffer (zero lock contention on addInFlight)
    SpeedBucket speedRing[kSpeedWindowRingCapacity]{};
    size_t speedRingHead{0};
    size_t speedRingCount{0};
    uint64_t speedRingBytes{0};
    uint64_t lastLiveBytesSample{0};
    int64_t firstSampleMs{0};

    std::mutex metaMutex;
    std::string webviewId;
    std::string requestId;
};

std::mutex g_metricsMutex;
std::condition_variable g_tickerCv;
std::unordered_map<std::string, std::shared_ptr<AtomicSessionTelemetry>> g_streamMetrics;
TelemetryEngine::DispatchFn g_dispatcher;
std::thread g_tickerThread;
bool g_tickerRunning = false;
bool g_tickerStopRequested = false;

std::string buildTelemetrySnapshotJson(
    const std::shared_ptr<AtomicSessionTelemetry>& slot,
    int64_t nowMs
) {
    const int64_t prevEmitMs = slot->lastEmitMs.exchange(nowMs, std::memory_order_acq_rel);
    const int64_t deltaMs = std::max<int64_t>(nowMs - prevEmitMs, kTelemetryThrottleMs);
    const uint64_t atomicDelta = slot->windowDeltaBytes.exchange(0, std::memory_order_acq_rel);

    const uint64_t committed = slot->committedBytes.load(std::memory_order_acquire);
    const uint64_t inFlight = slot->inFlightBytes.load(std::memory_order_acquire);
    const uint64_t rawSum = committed + inFlight;
    const uint64_t total = std::max<uint64_t>(slot->totalBytes.load(std::memory_order_acquire), committed);
    const uint64_t liveBytes = (total > 0) ? std::min<uint64_t>(total, rawSum) : rawSum;

    // Derive tick delta from live (in_flight + committed) advancement OR atomic slice stream
    const uint64_t liveDelta = (liveBytes > slot->lastLiveBytesSample)
        ? (liveBytes - slot->lastLiveBytesSample)
        : 0;
    slot->lastLiveBytesSample = liveBytes;
    const uint64_t tickDelta = std::max<uint64_t>(atomicDelta, liveDelta);

    if (slot->firstSampleMs == 0) {
        slot->firstSampleMs = nowMs - deltaMs;
    }

    // Evict buckets older than the 1.5-second sliding window
    const int64_t cutoffMs = nowMs - kSpeedSlidingWindowMs;
    while (slot->speedRingCount > 0) {
        const SpeedBucket& oldest = slot->speedRing[slot->speedRingHead];
        if (oldest.timestampMs >= cutoffMs) {
            break;
        }
        slot->speedRingBytes = (slot->speedRingBytes >= oldest.deltaBytes)
            ? (slot->speedRingBytes - oldest.deltaBytes)
            : 0;
        slot->speedRingHead = (slot->speedRingHead + 1) % kSpeedWindowRingCapacity;
        --slot->speedRingCount;
    }

    // Append current 120ms bucket into the circular buffer
    if (slot->speedRingCount == kSpeedWindowRingCapacity) {
        const SpeedBucket& evicted = slot->speedRing[slot->speedRingHead];
        slot->speedRingBytes = (slot->speedRingBytes >= evicted.deltaBytes)
            ? (slot->speedRingBytes - evicted.deltaBytes)
            : 0;
        slot->speedRingHead = (slot->speedRingHead + 1) % kSpeedWindowRingCapacity;
        --slot->speedRingCount;
    }
    const size_t tailIdx = (slot->speedRingHead + slot->speedRingCount) % kSpeedWindowRingCapacity;
    slot->speedRing[tailIdx] = SpeedBucket{nowMs, tickDelta};
    ++slot->speedRingCount;
    slot->speedRingBytes += tickDelta;

    const int64_t windowOriginMs = (slot->speedRingCount > 1)
        ? std::min<int64_t>(slot->speedRing[slot->speedRingHead].timestampMs, nowMs - deltaMs)
        : std::max<int64_t>(cutoffMs, slot->firstSampleMs);
    const int64_t spanMs = std::clamp<int64_t>(nowMs - windowOriginMs, kTelemetryThrottleMs, kSpeedSlidingWindowMs);
    const double windowBps = static_cast<double>(slot->speedRingBytes) / (static_cast<double>(spanMs) / 1000.0);

    // Sliding-window (1.5s) EWMA speed computed strictly on 120ms cadence so speed glides
    // smoothly across chunk boundaries without ever dropping to 0 KB/s between completions.
    const double prevEwma = slot->ewmaSpeedBps.load(std::memory_order_relaxed);
    double smoothedBps = 0.0;
    if (prevEwma <= 0.0) {
        smoothedBps = windowBps;
    } else if (slot->speedRingBytes > 0) {
        smoothedBps = 0.30 * windowBps + 0.70 * prevEwma;
    } else {
        smoothedBps = prevEwma * 0.80;
        if (smoothedBps < 32.0) smoothedBps = 0.0;
    }
    slot->ewmaSpeedBps.store(smoothedBps, std::memory_order_relaxed);

    const uint64_t denom = std::max<uint64_t>(total, liveBytes);
    const double percent = (denom > 0)
        ? std::min(100.0, (static_cast<double>(liveBytes) * 100.0) / static_cast<double>(denom))
        : 0.0;
    const uint64_t remaining = denom > liveBytes ? (denom - liveBytes) : 0;
    const uint64_t etaSec = (smoothedBps > 64.0)
        ? static_cast<uint64_t>(std::ceil(static_cast<double>(remaining) / smoothedBps))
        : 0;

    std::string webviewId;
    std::string requestId;
    {
        std::lock_guard<std::mutex> metaLock(slot->metaMutex);
        webviewId = slot->webviewId;
        requestId = slot->requestId;
    }

    const uint64_t chunkLoaded = slot->chunkLoaded.load(std::memory_order_acquire);
    const uint64_t chunkTotal = slot->chunkTotal.load(std::memory_order_acquire);
    const bool isParked = slot->isParked.load(std::memory_order_acquire);
    const uint64_t parkedBytes = slot->parkedBytes.load(std::memory_order_acquire);
    const bool isScreenOff = slot->isScreenOff.load(std::memory_order_acquire);
    const uint64_t screenOffBytes = slot->screenOffBytes.load(std::memory_order_acquire);
    const uint64_t lastChunkTs = slot->lastChunkTsMs.load(std::memory_order_acquire);
    const bool isRollback = slot->rollbackFlag.exchange(false, std::memory_order_acq_rel);

    char outBuf[1280];
    const int written = std::snprintf(
        outBuf,
        sizeof(outBuf),
        "{\"type\":\"progress\",\"upload_id\":\"%s\",\"webview_id\":\"%s\",\"request_id\":\"%s\","
        "\"uploaded_bytes\":%llu,\"total_bytes\":%llu,"
        "\"committed_bytes\":%llu,\"in_flight_bytes\":%llu,"
        "\"chunk_loaded\":%llu,\"chunk_total\":%llu,"
        "\"speed_bps\":%llu,\"percent\":%.2f,\"eta_seconds\":%llu,"
        "\"is_parked\":%s,\"bytes_uploaded_while_parked\":%llu,"
        "\"is_screen_off\":%s,\"bytes_uploaded_while_screen_off\":%llu,"
        "\"last_chunk_timestamp_ms\":%llu,\"rollback\":%s}",
        slot->sessionId.c_str(),
        webviewId.c_str(),
        requestId.c_str(),
        static_cast<unsigned long long>(liveBytes),
        static_cast<unsigned long long>(denom),
        static_cast<unsigned long long>(committed),
        static_cast<unsigned long long>(inFlight),
        static_cast<unsigned long long>(chunkLoaded > 0 ? chunkLoaded : liveBytes),
        static_cast<unsigned long long>(chunkTotal > 0 ? chunkTotal : denom),
        static_cast<unsigned long long>(smoothedBps),
        percent,
        static_cast<unsigned long long>(etaSec),
        isParked ? "true" : "false",
        static_cast<unsigned long long>(parkedBytes),
        isScreenOff ? "true" : "false",
        static_cast<unsigned long long>(screenOffBytes),
        static_cast<unsigned long long>(lastChunkTs),
        isRollback ? "true" : "false"
    );

    if (written <= 0) return {};
    return std::string(outBuf, static_cast<size_t>(std::min<int>(written, static_cast<int>(sizeof(outBuf) - 1))));
}

/**
 * Single dedicated 120ms telemetry emitter thread (~8.3 Hz hard cap per session).
 * Rust 32-64 KiB slice writes NEVER invoke JNI inline; they only touch lock-free atomics
 * and this loop drains them at strict steady_clock 120ms intervals.
 */
void tickerLoop() {
    while (true) {
        std::vector<std::shared_ptr<AtomicSessionTelemetry>> activeSlots;
        TelemetryEngine::DispatchFn cb;

        {
            std::unique_lock<std::mutex> lock(g_metricsMutex);
            if (g_streamMetrics.empty() && !g_tickerStopRequested) {
                g_tickerCv.wait(lock, [] {
                    return g_tickerStopRequested || !g_streamMetrics.empty();
                });
            }
            if (g_tickerStopRequested) {
                break;
            }
            // Strict 120ms steady_clock cadence while sessions are active (zero polling when idle)
            const auto wakeAt = std::chrono::steady_clock::now() +
                std::chrono::milliseconds(kTelemetryThrottleMs);
            g_tickerCv.wait_until(
                lock,
                wakeAt,
                [] { return g_tickerStopRequested; }
            );
            if (g_tickerStopRequested) {
                break;
            }
            cb = g_dispatcher;
            activeSlots.reserve(g_streamMetrics.size());
            for (const auto& kv : g_streamMetrics) {
                if (kv.second) {
                    activeSlots.push_back(kv.second);
                }
            }
        }

        if (!cb || activeSlots.empty()) {
            continue;
        }

        const int64_t nowMs = steadyNowMs();
        for (const auto& slot : activeSlots) {
            const int64_t lastEmit = slot->lastEmitMs.load(std::memory_order_acquire);
            if ((nowMs - lastEmit) < kTelemetryThrottleMs) {
                continue;
            }

            const bool isDirty = slot->dirty.exchange(false, std::memory_order_acq_rel);
            const bool hasRollback = slot->rollbackFlag.load(std::memory_order_acquire);
            const uint64_t pendingDelta = slot->windowDeltaBytes.load(std::memory_order_acquire);
            const double prevSpeed = slot->ewmaSpeedBps.load(std::memory_order_relaxed);

            if (!isDirty && !hasRollback && pendingDelta == 0 && prevSpeed <= 0.0) {
                continue;
            }

            const std::string json = buildTelemetrySnapshotJson(slot, nowMs);
            if (!json.empty()) {
                cb(json);
            }
        }
    }
}

void ensureTickerStartedLocked() {
    if (!g_tickerRunning) {
        g_tickerStopRequested = false;
        g_tickerRunning = true;
        g_tickerThread = std::thread(tickerLoop);
    }
}

std::shared_ptr<AtomicSessionTelemetry> getOrCreateSlotLocked(const std::string& sessionId, int64_t nowMs) {
    auto& ptr = g_streamMetrics[sessionId];
    if (!ptr) {
        ptr = std::make_shared<AtomicSessionTelemetry>();
        ptr->sessionId = sessionId;
        ptr->lastEmitMs.store(nowMs - kTelemetryThrottleMs, std::memory_order_relaxed);
        ensureTickerStartedLocked();
        g_tickerCv.notify_one();
    }
    return ptr;
}

} // namespace

TelemetryEngine& TelemetryEngine::instance() {
    static TelemetryEngine engine;
    return engine;
}

void TelemetryEngine::setDispatcher(DispatchFn dispatcher) {
    std::lock_guard<std::mutex> lock(g_metricsMutex);
    g_dispatcher = std::move(dispatcher);
}

void TelemetryEngine::setActiveFlags(
    uint32_t activeSessionCount,
    bool hasPendingPickedFile
) noexcept {
    g_active_session_count.store(activeSessionCount, std::memory_order_release);
    g_active_upload_count.store(activeSessionCount, std::memory_order_release);
    g_has_active_upload.store(activeSessionCount > 0, std::memory_order_release);
    g_has_pending_picked_file.store(hasPendingPickedFile, std::memory_order_release);
}

bool TelemetryEngine::hasAnyActiveUpload() const noexcept {
    return g_has_active_upload.load(std::memory_order_acquire) ||
           g_active_upload_count.load(std::memory_order_acquire) > 0 ||
           g_active_session_count.load(std::memory_order_acquire) > 0;
}

bool TelemetryEngine::hasPendingPickedFile() const noexcept {
    return g_has_pending_picked_file.load(std::memory_order_acquire);
}

uint32_t TelemetryEngine::activeSessionCount() const noexcept {
    return g_active_session_count.load(std::memory_order_acquire);
}

uint32_t TelemetryEngine::activeUploadCount() const noexcept {
    return g_active_upload_count.load(std::memory_order_acquire);
}

void TelemetryEngine::getAggregateLiveTelemetry(
    uint64_t& outLiveBytes,
    uint64_t& outTotalBytes,
    uint64_t& outSpeedBps
) const {
    outLiveBytes = 0;
    outTotalBytes = 0;
    outSpeedBps = 0;
    std::vector<std::shared_ptr<AtomicSessionTelemetry>> slots;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        slots.reserve(g_streamMetrics.size());
        for (const auto& kv : g_streamMetrics) {
            if (kv.second) {
                slots.push_back(kv.second);
            }
        }
    }
    for (const auto& slot : slots) {
        const uint64_t committed = slot->committedBytes.load(std::memory_order_acquire);
        const uint64_t inFlight = slot->inFlightBytes.load(std::memory_order_acquire);
        const uint64_t total = std::max<uint64_t>(slot->totalBytes.load(std::memory_order_acquire), committed);
        const uint64_t rawSum = committed + inFlight;
        const uint64_t live = (total > 0) ? std::min<uint64_t>(total, rawSum) : rawSum;
        outLiveBytes += live;
        outTotalBytes += std::max<uint64_t>(total, live);
        const double ewma = slot->ewmaSpeedBps.load(std::memory_order_relaxed);
        if (ewma > 0.0) {
            outSpeedBps += static_cast<uint64_t>(ewma);
        }
    }
}

void TelemetryEngine::reset() {
    g_has_active_upload.store(false, std::memory_order_release);
    g_has_pending_picked_file.store(false, std::memory_order_release);
    g_active_session_count.store(0, std::memory_order_release);
    g_active_upload_count.store(0, std::memory_order_release);
    std::thread toJoin;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        g_streamMetrics.clear();
        if (g_tickerRunning) {
            g_tickerStopRequested = true;
            g_tickerRunning = false;
            toJoin = std::move(g_tickerThread);
        }
    }
    g_tickerCv.notify_all();
    if (toJoin.joinable()) {
        toJoin.join();
    }
}

void TelemetryEngine::addInFlight(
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
) {
    if (sessionId == nullptr || sessionId[0] == '\0') return;
    const std::string sid(sessionId);
    const int64_t nowMs = steadyNowMs();

    g_has_active_upload.store(true, std::memory_order_release);
    std::shared_ptr<AtomicSessionTelemetry> slot;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        slot = getOrCreateSlotLocked(sid, nowMs);
    }

    // Pure lock-free atomic accumulation: NEVER invoke JNI inline from 32-64 KiB slice loops.
    if (deltaBytes > 0) {
        slot->inFlightBytes.fetch_add(deltaBytes, std::memory_order_acq_rel);
        slot->windowDeltaBytes.fetch_add(deltaBytes, std::memory_order_acq_rel);
    }
    if (totalBytes > 0) {
        atomicFetchMax(slot->totalBytes, totalBytes);
    }
    if (chunkLoaded > 0) {
        slot->chunkLoaded.store(chunkLoaded, std::memory_order_release);
    }
    if (chunkTotal > 0) {
        slot->chunkTotal.store(chunkTotal, std::memory_order_release);
    }
    slot->isParked.store(isParked, std::memory_order_release);
    if (parkedBytes > 0) {
        atomicFetchMax(slot->parkedBytes, parkedBytes);
    }
    slot->isScreenOff.store(isScreenOff, std::memory_order_release);
    if (screenOffBytes > 0) {
        atomicFetchMax(slot->screenOffBytes, screenOffBytes);
    }
    if (lastChunkTsMs > 0) {
        atomicFetchMax(slot->lastChunkTsMs, lastChunkTsMs);
    }

    const bool hasWebViewId = (webviewId != nullptr && webviewId[0] != '\0');
    const bool hasRequestId = (requestId != nullptr && requestId[0] != '\0');
    if (hasWebViewId || hasRequestId) {
        const uint64_t nextHash = fnv1aPair(hasWebViewId ? webviewId : "", hasRequestId ? requestId : "");
        if (slot->metaHash.load(std::memory_order_acquire) != nextHash) {
            std::lock_guard<std::mutex> metaLock(slot->metaMutex);
            if (hasWebViewId) slot->webviewId = webviewId;
            if (hasRequestId) slot->requestId = requestId;
            slot->metaHash.store(nextHash, std::memory_order_release);
        }
    }

    slot->dirty.store(true, std::memory_order_release);
}

void TelemetryEngine::commitChunk(
    const char* sessionId,
    uint64_t clearInFlightBytes,
    uint64_t committedDeltaBytes,
    uint64_t totalBytes
) {
    if (sessionId == nullptr || sessionId[0] == '\0') return;
    const std::string sid(sessionId);
    const int64_t nowMs = steadyNowMs();

    std::shared_ptr<AtomicSessionTelemetry> slot;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        slot = getOrCreateSlotLocked(sid, nowMs);
    }

    // Atomically transfer chunk bytes from in_flight_bytes into committed_bytes
    if (clearInFlightBytes > 0) {
        atomicSaturatingSub(slot->inFlightBytes, clearInFlightBytes);
    }
    if (committedDeltaBytes > 0) {
        slot->committedBytes.fetch_add(committedDeltaBytes, std::memory_order_acq_rel);
    }
    if (totalBytes > 0) {
        atomicFetchMax(slot->totalBytes, totalBytes);
    }
    slot->dirty.store(true, std::memory_order_release);
}

void TelemetryEngine::rollbackInFlight(
    const char* sessionId,
    uint64_t rollbackBytes
) {
    if (sessionId == nullptr || sessionId[0] == '\0' || rollbackBytes == 0) return;
    const std::string sid(sessionId);

    std::shared_ptr<AtomicSessionTelemetry> slot;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        auto it = g_streamMetrics.find(sid);
        if (it == g_streamMetrics.end() || !it->second) return;
        slot = it->second;
    }

    // Subtract ONLY this chunk's in-flight bytes; committed_bytes stays completely untouched.
    // Emitted cleanly on the next 120ms ticker beat without bypassing the JNI throttle gate.
    atomicSaturatingSub(slot->inFlightBytes, rollbackBytes);
    atomicSaturatingSub(slot->windowDeltaBytes, rollbackBytes);
    slot->rollbackFlag.store(true, std::memory_order_release);
    slot->dirty.store(true, std::memory_order_release);
}

void TelemetryEngine::onRustEvent(const char* rawJson) {
    if (rawJson == nullptr) return;
    const std::string_view view(rawJson);

    // Bypass the 120ms gate ONLY for non-progress lifecycle / terminal / CAPTCHA /
    // WEBVIEW_SESSION_DONE / chunk-ACK / favicon events.
    const bool isProgress = (view.find("\"type\":\"progress\"") != std::string_view::npos);
    if (!isProgress) {
        const bool isFinalComplete =
            (view.find("\"type\":\"complete\"") != std::string_view::npos) &&
            (view.find("\"session_completed\":false") == std::string_view::npos);
        const bool isTerminalStatus =
            (view.find("\"type\":\"status\"") != std::string_view::npos) &&
            (view.find("\"status\":\"COMPLETED\"") != std::string_view::npos ||
             view.find("\"status\":\"CANCELLED\"") != std::string_view::npos ||
             view.find("\"status\":\"DELETED\"") != std::string_view::npos ||
             view.find("\"status\":\"FAILED\"") != std::string_view::npos);
        if (isFinalComplete || isTerminalStatus ||
            view.find("\"type\":\"error\"") != std::string_view::npos) {
            const std::string uid = extractJsonString(view, "upload_id");
            if (!uid.empty()) {
                std::lock_guard<std::mutex> lock(g_metricsMutex);
                g_streamMetrics.erase(uid);
                if (g_streamMetrics.empty() &&
                    g_active_session_count.load(std::memory_order_acquire) == 0) {
                    g_active_upload_count.store(0, std::memory_order_release);
                    g_has_active_upload.store(false, std::memory_order_release);
                }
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

    // Fallback path if a JSON progress event is emitted directly: fold into the lock-free atomic slot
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
    const bool isScreenOff = extractJsonBool(view, "is_screen_off");
    const uint64_t screenOffBytes = extractJsonUint64(view, "bytes_uploaded_while_screen_off");
    const uint64_t lastChunkTs = extractJsonUint64(view, "last_chunk_timestamp_ms");

    std::shared_ptr<AtomicSessionTelemetry> slot;
    {
        std::lock_guard<std::mutex> lock(g_metricsMutex);
        slot = getOrCreateSlotLocked(uploadId, steadyNowMs());
    }
    const uint64_t currentTotal = slot->committedBytes.load(std::memory_order_acquire) +
                                  slot->inFlightBytes.load(std::memory_order_acquire);
    const uint64_t delta = uploaded > currentTotal ? (uploaded - currentTotal) : 0;
    addInFlight(
        uploadId.c_str(),
        delta,
        total,
        webviewId.c_str(),
        requestId.c_str(),
        chunkLoaded,
        chunkTotal,
        isParked,
        parkedBytes,
        isScreenOff,
        screenOffBytes,
        lastChunkTs
    );
}

extern "C" {

void putair_cpp_rust_event_cb(const char* event_json) {
    try {
        TelemetryEngine::instance().onRustEvent(event_json);
    } catch (...) {}
}

void putair_telemetry_add_in_flight(const char* session_id, uint64_t delta_bytes) {
    try {
        TelemetryEngine::instance().addInFlight(
            session_id, delta_bytes, 0, "", "", 0, 0, false, 0, false, 0, 0
        );
    } catch (...) {}
}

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
) {
    try {
        TelemetryEngine::instance().addInFlight(
            session_id,
            delta_bytes,
            total_bytes,
            webview_id,
            request_id,
            chunk_loaded,
            chunk_total,
            is_parked,
            parked_bytes,
            is_screen_off,
            screen_off_bytes,
            last_chunk_ts_ms
        );
    } catch (...) {}
}

void putair_cpp_telemetry_commit_chunk(
    const char* session_id,
    uint64_t clear_in_flight_bytes,
    uint64_t committed_delta_bytes,
    uint64_t total_bytes
) {
    try {
        TelemetryEngine::instance().commitChunk(
            session_id,
            clear_in_flight_bytes,
            committed_delta_bytes,
            total_bytes
        );
    } catch (...) {}
}

void putair_cpp_telemetry_rollback_in_flight(
    const char* session_id,
    uint64_t rollback_bytes
) {
    try {
        TelemetryEngine::instance().rollbackInFlight(session_id, rollback_bytes);
    } catch (...) {}
}

void putair_cpp_telemetry_set_active_flags(
    uint32_t active_session_count,
    bool has_pending_picked_file
) {
    try {
        TelemetryEngine::instance().setActiveFlags(active_session_count, has_pending_picked_file);
    } catch (...) {}
}

} // extern "C"

} // namespace putair
