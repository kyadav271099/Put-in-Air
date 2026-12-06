#include "rclone_loader.hpp"

#include <android/log.h>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <string_view>

namespace {

constexpr const char* kLogTag = "PutAirRclone";
constexpr const char* kRcloneLibraryName = "librclone.so";
constexpr const char* kNotBundledJson = R"({"error":"librclone.so not bundled"})";
constexpr const char* kInvalidMethodJson = R"({"error":"invalid rclone RPC method"})";
constexpr const char* kInvalidInputJson = R"({"error":"invalid UTF-8 input_json"})";
constexpr const char* kInternalErrorJson = R"({"error":"internal rclone bridge exception"})";

#define RCLONE_LOGI(...) __android_log_print(ANDROID_LOG_INFO, kLogTag, __VA_ARGS__)
#define RCLONE_LOGW(...) __android_log_print(ANDROID_LOG_WARN, kLogTag, __VA_ARGS__)
#define RCLONE_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

// Exact C ABI exported by github.com/rclone/rclone/librclone/librclone.go
struct RcloneRPCResult {
    char* Output;
    int Status;
};

using FnRcloneInitialize = void (*)();
using FnRcloneFinalize = void (*)();
using FnRcloneRPC = RcloneRPCResult (*)(char*, char*);
using FnRcloneFreeString = void (*)(char*);

struct RcloneRuntime {
    void* handle = nullptr;
    FnRcloneInitialize fnInit = nullptr;
    FnRcloneFinalize fnFinalize = nullptr;
    FnRcloneRPC fnRpc = nullptr;
    FnRcloneFreeString fnFreeString = nullptr;
    bool initialized = false;
};

std::shared_mutex g_rcloneMutex;
RcloneRuntime g_runtime;
std::atomic<bool> g_rcloneAvailable{false};

bool isValidUtf8(std::string_view s) noexcept {
    const auto* bytes = reinterpret_cast<const unsigned char*>(s.data());
    const size_t len = s.size();
    size_t i = 0;
    while (i < len) {
        const unsigned char c = bytes[i];
        if (c <= 0x7F) {
            ++i;
            continue;
        }
        size_t extra = 0;
        uint32_t cp = 0;
        if ((c & 0xE0) == 0xC0) {
            extra = 1;
            cp = c & 0x1F;
            if (cp < 2) return false; // Overlong encoding
        } else if ((c & 0xF0) == 0xE0) {
            extra = 2;
            cp = c & 0x0F;
        } else if ((c & 0xF8) == 0xF0) {
            extra = 3;
            cp = c & 0x07;
            if (cp > 4) return false; // > U+10FFFF
        } else {
            return false;
        }
        if (i + extra >= len) return false;
        for (size_t j = 1; j <= extra; ++j) {
            const unsigned char cc = bytes[i + j];
            if ((cc & 0xC0) != 0x80) return false;
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (extra == 2 && (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF))) {
            return false;
        }
        if (extra == 3 && (cp < 0x10000 || cp > 0x10FFFF)) {
            return false;
        }
        i += extra + 1;
    }
    return true;
}

char* dupCString(std::string_view text) noexcept {
    char* buf = static_cast<char*>(std::malloc(text.size() + 1));
    if (buf == nullptr) {
        return nullptr;
    }
    if (!text.empty()) {
        std::memcpy(buf, text.data(), text.size());
    }
    buf[text.size()] = '\0';
    return buf;
}

void assignOutJson(char** out_json, std::string_view payload) noexcept {
    if (out_json != nullptr) {
        *out_json = dupCString(payload);
    }
}

void configureProxyEnv(const char* proxy_url) noexcept {
    if (proxy_url != nullptr && proxy_url[0] != '\0') {
        const std::string_view sv(proxy_url);
        if (isValidUtf8(sv)) {
            ::setenv("HTTP_PROXY", proxy_url, 1);
            ::setenv("HTTPS_PROXY", proxy_url, 1);
            ::setenv("ALL_PROXY", proxy_url, 1);
            ::setenv("http_proxy", proxy_url, 1);
            ::setenv("https_proxy", proxy_url, 1);
            ::setenv("all_proxy", proxy_url, 1);
            return;
        }
    }
    ::unsetenv("HTTP_PROXY");
    ::unsetenv("HTTPS_PROXY");
    ::unsetenv("ALL_PROXY");
    ::unsetenv("http_proxy");
    ::unsetenv("https_proxy");
    ::unsetenv("all_proxy");
}

bool loadLibrarySymbolsLocked() noexcept {
    if (g_runtime.handle != nullptr &&
        g_runtime.fnInit != nullptr &&
        g_runtime.fnFinalize != nullptr &&
        g_runtime.fnRpc != nullptr &&
        g_runtime.fnFreeString != nullptr) {
        return true;
    }

    ::dlerror(); // Clear any prior error state
    void* handle = ::dlopen(kRcloneLibraryName, RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        const char* err = ::dlerror();
        RCLONE_LOGW("dlopen(%s) unavailable: %s", kRcloneLibraryName, err ? err : "unknown");
        return false;
    }

    auto resolveSym = [handle](const char* name) -> void* {
        ::dlerror();
        void* sym = ::dlsym(handle, name);
        const char* err = ::dlerror();
        if (sym == nullptr || err != nullptr) {
            RCLONE_LOGE("dlsym(%s) failed: %s", name, err ? err : "null symbol");
            return nullptr;
        }
        return sym;
    };

    auto fnInit = reinterpret_cast<FnRcloneInitialize>(resolveSym("RcloneInitialize"));
    auto fnFinalize = reinterpret_cast<FnRcloneFinalize>(resolveSym("RcloneFinalize"));
    auto fnRpc = reinterpret_cast<FnRcloneRPC>(resolveSym("RcloneRPC"));
    auto fnFreeString = reinterpret_cast<FnRcloneFreeString>(resolveSym("RcloneFreeString"));

    if (fnInit == nullptr || fnFinalize == nullptr || fnRpc == nullptr || fnFreeString == nullptr) {
        ::dlclose(handle);
        return false;
    }

    g_runtime.handle = handle;
    g_runtime.fnInit = fnInit;
    g_runtime.fnFinalize = fnFinalize;
    g_runtime.fnRpc = fnRpc;
    g_runtime.fnFreeString = fnFreeString;
    return true;
}

} // namespace

extern "C" {

PUTAIR_EXPORT bool putair_rclone_init(
    const char* config_path,
    const char* cache_dir,
    const char* proxy_url
) {
    try {
        std::unique_lock<std::shared_mutex> lock(g_rcloneMutex);

        if (config_path != nullptr && config_path[0] != '\0') {
            if (!isValidUtf8(std::string_view(config_path))) {
                RCLONE_LOGE("putair_rclone_init rejected invalid UTF-8 config_path");
                return false;
            }
            ::setenv("RCLONE_CONFIG", config_path, 1);
        }

        if (cache_dir != nullptr && cache_dir[0] != '\0') {
            if (!isValidUtf8(std::string_view(cache_dir))) {
                RCLONE_LOGE("putair_rclone_init rejected invalid UTF-8 cache_dir");
                return false;
            }
            ::setenv("RCLONE_CACHE_DIR", cache_dir, 1);
            ::setenv("TMPDIR", cache_dir, 1);
            ::setenv("XDG_CACHE_HOME", cache_dir, 1);
        }

        configureProxyEnv(proxy_url);

        if (!loadLibrarySymbolsLocked()) {
            g_rcloneAvailable.store(false, std::memory_order_release);
            return false;
        }

        if (!g_runtime.initialized) {
            g_runtime.fnInit();
            g_runtime.initialized = true;
            RCLONE_LOGI("librclone.so loaded and initialized successfully");
        } else {
            RCLONE_LOGI("librclone.so already initialized; environment updated");
        }

        g_rcloneAvailable.store(true, std::memory_order_release);
        return true;
    } catch (...) {
        RCLONE_LOGE("Exception inside putair_rclone_init");
        g_rcloneAvailable.store(false, std::memory_order_release);
        return false;
    }
}

PUTAIR_EXPORT int32_t putair_rclone_rpc(
    const char* method,
    const char* input_json,
    char** out_json
) {
    try {
        if (out_json != nullptr) {
            *out_json = nullptr;
        }

        if (method == nullptr || method[0] == '\0') {
            assignOutJson(out_json, kInvalidMethodJson);
            return 400;
        }
        const std::string_view methodView(method);
        if (!isValidUtf8(methodView)) {
            assignOutJson(out_json, kInvalidMethodJson);
            return 400;
        }

        std::string_view inputView("{}");
        if (input_json != nullptr && input_json[0] != '\0') {
            inputView = std::string_view(input_json);
            if (!isValidUtf8(inputView)) {
                assignOutJson(out_json, kInvalidInputJson);
                return 400;
            }
        }

        std::shared_lock<std::shared_mutex> lock(g_rcloneMutex);
        if (!g_runtime.initialized || g_runtime.fnRpc == nullptr || g_runtime.fnFreeString == nullptr) {
            assignOutJson(out_json, kNotBundledJson);
            return 503;
        }

        std::string methodBuf(methodView);
        std::string inputBuf(inputView);

        RcloneRPCResult result = g_runtime.fnRpc(methodBuf.data(), inputBuf.data());
        if (result.Output != nullptr) {
            if (out_json != nullptr) {
                *out_json = dupCString(std::string_view(result.Output));
            }
            g_runtime.fnFreeString(result.Output);
        } else {
            assignOutJson(out_json, "{}");
        }

        return static_cast<int32_t>(result.Status);
    } catch (...) {
        RCLONE_LOGE("Exception inside putair_rclone_rpc");
        assignOutJson(out_json, kInternalErrorJson);
        return 500;
    }
}

PUTAIR_EXPORT void putair_rclone_free_string(char* ptr) {
    try {
        if (ptr != nullptr) {
            std::free(ptr);
        }
    } catch (...) {
        // Never throw across extern "C" boundary
    }
}

PUTAIR_EXPORT bool putair_rclone_is_available(void) {
    try {
        return g_rcloneAvailable.load(std::memory_order_acquire);
    } catch (...) {
        return false;
    }
}

PUTAIR_EXPORT void putair_rclone_shutdown(void) {
    try {
        std::unique_lock<std::shared_mutex> lock(g_rcloneMutex);
        g_rcloneAvailable.store(false, std::memory_order_release);

        if (g_runtime.initialized && g_runtime.fnFinalize != nullptr) {
            g_runtime.fnFinalize();
            g_runtime.initialized = false;
            RCLONE_LOGI("librclone.so finalized cleanly");
        }
        // Intentionally retain the dlopen handle after Go runtime initialization:
        // Go's c-shared runtime threads (sysmon/GC) remain alive for process lifetime
        // on Android, so dlclose() would unmap active Go runtime pages.
    } catch (...) {
        RCLONE_LOGE("Exception inside putair_rclone_shutdown");
        g_rcloneAvailable.store(false, std::memory_order_release);
    }
}

} // extern "C"
