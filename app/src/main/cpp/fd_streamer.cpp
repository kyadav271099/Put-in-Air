#include "putair_native.h"

#include <algorithm>
#include <android/log.h>
#include <array>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <unistd.h>
#include <unordered_map>

#define LOG_TAG "PutAirFdStreamer"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace putair {

struct alignas(64) AlignedRingBuffer {
    alignas(64) std::array<uint8_t, kChunkBytes * kRingSlots> storage{};
    std::atomic<size_t> headSlot{0};
    std::atomic<uint64_t> cachedStartOffset{UINT64_MAX};
    std::atomic<size_t> cachedLen{0};
    int32_t fd{-1};
    bool seekable{true};

    explicit AlignedRingBuffer(int32_t ownedFd) : fd(ownedFd) {
        // Probe seekability once; pipes/streams fall back cleanly to sequential read()
#if defined(__ANDROID__)
        const off64_t pos = ::lseek64(fd, 0, SEEK_CUR);
        seekable = (pos != static_cast<off64_t>(-1));
#else
        const off_t pos = ::lseek(fd, 0, SEEK_CUR);
        seekable = (pos != static_cast<off_t>(-1));
#endif
    }

    ~AlignedRingBuffer() {
        if (fd >= 0) {
            ::close(fd);
            fd = -1;
        }
    }
};

namespace {
std::mutex g_fdMapMutex;
std::unordered_map<int32_t, std::shared_ptr<AlignedRingBuffer>> g_fdTable;

ssize_t preadFull64(int32_t fd, void* buf, size_t len, uint64_t offset) {
#if defined(__ANDROID__)
    return ::pread64(fd, buf, len, static_cast<off64_t>(offset));
#else
    return ::pread(fd, buf, len, static_cast<off_t>(offset));
#endif
}
} // namespace

FdStreamer& FdStreamer::instance() {
    static FdStreamer streamer;
    return streamer;
}

int32_t FdStreamer::adoptFd(int32_t rawFd) {
    if (rawFd < 0) {
        return -1;
    }
    const int32_t duped = ::dup(rawFd);
    // Close the detached Kotlin fd right after duplicating so ownership is 100% native
    ::close(rawFd);
    if (duped < 0) {
        LOGE("dup(fd=%d) failed: %s", rawFd, std::strerror(errno));
        return -1;
    }

    auto ring = std::make_shared<AlignedRingBuffer>(duped);
    {
        std::lock_guard<std::mutex> lock(g_fdMapMutex);
        g_fdTable[duped] = std::move(ring);
    }
    return duped;
}

int64_t FdStreamer::readAt(int32_t fd, uint64_t offset, uint8_t* dst, uint64_t len) {
    if (fd < 0 || dst == nullptr || len == 0) {
        return -1;
    }

    std::shared_ptr<AlignedRingBuffer> ring;
    {
        std::lock_guard<std::mutex> lock(g_fdMapMutex);
        auto it = g_fdTable.find(fd);
        if (it != g_fdTable.end()) {
            ring = it->second;
        }
    }

    const size_t requestLen = static_cast<size_t>(std::min<uint64_t>(len, kChunkBytes));

    if (!ring) {
        // Direct 64-bit pread fallback if fd was passed without explicit adoptFd
        ssize_t n = -1;
        do {
            n = preadFull64(fd, dst, requestLen, offset);
        } while (n < 0 && errno == EINTR);
        return static_cast<int64_t>(n);
    }

    // Rotate to next 64-byte aligned slot in the 256 KiB ring buffer
    const size_t slotIdx = ring->headSlot.fetch_add(1, std::memory_order_relaxed) % kRingSlots;
    uint8_t* slotPtr = ring->storage.data() + (slotIdx * kChunkBytes);

    ssize_t bytesRead = -1;
    do {
        if (ring->seekable) {
            bytesRead = preadFull64(ring->fd, slotPtr, requestLen, offset);
        } else {
            bytesRead = ::read(ring->fd, slotPtr, requestLen);
        }
    } while (bytesRead < 0 && errno == EINTR);

    if (bytesRead < 0) {
        LOGE("readAt(fd=%d, offset=%llu) failed: %s",
             ring->fd, static_cast<unsigned long long>(offset), std::strerror(errno));
        return -errno;
    }

    if (bytesRead > 0) {
        std::memcpy(dst, slotPtr, static_cast<size_t>(bytesRead));
        ring->cachedStartOffset.store(offset, std::memory_order_relaxed);
        ring->cachedLen.store(static_cast<size_t>(bytesRead), std::memory_order_relaxed);
    }
    return static_cast<int64_t>(bytesRead);
}

void FdStreamer::releaseFd(int32_t fd) {
    if (fd < 0) return;
    std::shared_ptr<AlignedRingBuffer> victim;
    {
        std::lock_guard<std::mutex> lock(g_fdMapMutex);
        auto it = g_fdTable.find(fd);
        if (it != g_fdTable.end()) {
            victim = std::move(it->second);
            g_fdTable.erase(it);
        }
    }
    // `victim` destructor closes the fd outside the map mutex
}

void FdStreamer::releaseAll() {
    std::unordered_map<int32_t, std::shared_ptr<AlignedRingBuffer>> toRelease;
    {
        std::lock_guard<std::mutex> lock(g_fdMapMutex);
        toRelease.swap(g_fdTable);
    }
}

extern "C" {

int64_t putair_cpp_fd_read(int32_t fd, uint64_t offset, uint8_t* dst, uint64_t len) {
    try {
        return FdStreamer::instance().readAt(fd, offset, dst, len);
    } catch (...) {
        return -1;
    }
}

void putair_cpp_fd_close(int32_t fd) {
    try {
        FdStreamer::instance().releaseFd(fd);
    } catch (...) {}
}

} // extern "C"

} // namespace putair
