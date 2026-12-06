#include "rclone_loader.hpp"

#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <unistd.h>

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
    std::string boundConfigPath;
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

std::string normalizeConfigFilePath(std::string_view raw) {
    while (!raw.empty() && (raw.back() == ' ' || raw.back() == '\t' || raw.back() == '\n' || raw.back() == '\r')) {
        raw.remove_suffix(1);
    }
    while (!raw.empty() && (raw.front() == ' ' || raw.front() == '\t')) {
        raw.remove_prefix(1);
    }
    if (raw.empty()) {
        return {};
    }
    while (raw.size() > 1 && raw.back() == '/') {
        raw.remove_suffix(1);
    }

    std::string normalized(raw);
    if (normalized.ends_with(".conf")) {
        return normalized;
    }
    if (normalized == "/") {
        return "/rclone.conf";
    }
    normalized.append("/rclone.conf");
    return normalized;
}

std::string parentDirectoryOf(std::string_view path) {
    const size_t pos = path.find_last_of('/');
    if (pos == std::string_view::npos) {
        return ".";
    }
    if (pos == 0) {
        return "/";
    }
    return std::string(path.substr(0, pos));
}

bool mkdirRecursive(const std::string& dirPath, mode_t mode) noexcept {
    if (dirPath.empty() || dirPath == "/") {
        return true;
    }
    std::string current;
    current.reserve(dirPath.size());
    size_t i = 0;
    if (dirPath[0] == '/') {
        current.push_back('/');
        i = 1;
    }
    while (i < dirPath.size()) {
        const size_t nextSlash = dirPath.find('/', i);
        const size_t end = (nextSlash == std::string::npos) ? dirPath.size() : nextSlash;
        if (end > i) {
            if (!current.empty() && current.back() != '/') {
                current.push_back('/');
            }
            current.append(dirPath, i, end - i);
            if (::mkdir(current.c_str(), mode) != 0 && errno != EEXIST) {
                return false;
            }
        }
        if (nextSlash == std::string::npos) {
            break;
        }
        i = nextSlash + 1;
    }
    return true;
}

void ensureConfigFileReady(
    const std::string& filePath,
    bool& outExists,
    long long& outBytes
) noexcept {
    outExists = false;
    outBytes = 0;
    if (filePath.empty()) {
        return;
    }

    const std::string parentDir = parentDirectoryOf(filePath);
    if (!mkdirRecursive(parentDir, 0700)) {
        RCLONE_LOGW("mkdirRecursive(%s) failed errno=%d", parentDir.c_str(), errno);
    }

    struct stat st{};
    if (::stat(filePath.c_str(), &st) != 0) {
        const int fd = ::open(filePath.c_str(), O_CREAT | O_RDWR, 0600);
        if (fd >= 0) {
            ::fsync(fd);
            ::close(fd);
        } else {
            RCLONE_LOGW("open(%s, O_CREAT) failed errno=%d", filePath.c_str(), errno);
        }
    } else if (S_ISDIR(st.st_mode)) {
        RCLONE_LOGE("config_path=%s is unexpectedly a directory", filePath.c_str());
        return;
    }

    if (::stat(filePath.c_str(), &st) == 0 && S_ISREG(st.st_mode)) {
        outExists = true;
        outBytes = static_cast<long long>(st.st_size);
    }
}

std::string jsonEscapeString(std::string_view input) {
    std::string out;
    out.reserve(input.size() + 8);
    for (unsigned char c : input) {
        switch (c) {
            case '"':  out.append("\\\""); break;
            case '\\': out.append("\\\\"); break;
            case '\b': out.append("\\b"); break;
            case '\f': out.append("\\f"); break;
            case '\n': out.append("\\n"); break;
            case '\r': out.append("\\r"); break;
            case '\t': out.append("\\t"); break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out.append(buf);
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    return out;
}

int bindRcloneConfigPathLocked(const std::string& configFilePath) {
    if (!g_runtime.initialized || g_runtime.fnRpc == nullptr || g_runtime.fnFreeString == nullptr) {
        return -1;
    }
    if (configFilePath.empty()) {
        return -1;
    }
    std::string method("config/setpath");
    std::string payload = std::string(R"({"path":")") + jsonEscapeString(configFilePath) + R"("})";
    RcloneRPCResult res = g_runtime.fnRpc(method.data(), payload.data());
    if (res.Output != nullptr) {
        g_runtime.fnFreeString(res.Output);
    }
    if (res.Status >= 200 && res.Status < 300) {
        g_runtime.boundConfigPath = configFilePath;
    }
    return res.Status;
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

        std::string normalizedConfigPath;
        bool configExists = false;
        long long configBytes = 0;

        if (config_path != nullptr && config_path[0] != '\0') {
            const std::string_view rawConfig(config_path);
            if (!isValidUtf8(rawConfig)) {
                RCLONE_LOGE("putair_rclone_init rejected invalid UTF-8 config_path");
                return false;
            }
            normalizedConfigPath = normalizeConfigFilePath(rawConfig);
            if (!normalizedConfigPath.empty()) {
                ensureConfigFileReady(normalizedConfigPath, configExists, configBytes);
                const std::string configParent = parentDirectoryOf(normalizedConfigPath);
                ::setenv("RCLONE_CONFIG", normalizedConfigPath.c_str(), 1);
                ::setenv("HOME", configParent.c_str(), 1);
                ::setenv("XDG_CONFIG_HOME", configParent.c_str(), 1);
            }
        }

        if (cache_dir != nullptr && cache_dir[0] != '\0') {
            const std::string_view rawCache(cache_dir);
            if (!isValidUtf8(rawCache)) {
                RCLONE_LOGE("putair_rclone_init rejected invalid UTF-8 cache_dir");
                return false;
            }
            const std::string cacheDirStr(rawCache);
            mkdirRecursive(cacheDirStr, 0700);
            ::setenv("RCLONE_CACHE_DIR", cacheDirStr.c_str(), 1);
            ::setenv("TMPDIR", cacheDirStr.c_str(), 1);
            ::setenv("XDG_CACHE_HOME", cacheDirStr.c_str(), 1);
        }

        configureProxyEnv(proxy_url);
        // Always bypass Tor/SOCKS5 proxies for rclone's local OAuth2 loopback listener
        // (127.0.0.1:53682) and prevent Go from trying to spawn xdg-open on Android.
        ::setenv("NO_PROXY", "127.0.0.1,localhost,::1", 1);
        ::setenv("no_proxy", "127.0.0.1,localhost,::1", 1);
        ::setenv("RCLONE_AUTH_NO_OPEN_BROWSER", "true", 1);

        if (!loadLibrarySymbolsLocked()) {
            g_rcloneAvailable.store(false, std::memory_order_release);
            return false;
        }

        const bool firstInit = !g_runtime.initialized;
        if (firstInit) {
            g_runtime.fnInit();
            g_runtime.initialized = true;
            RCLONE_LOGI("librclone.so loaded and initialized successfully");
        } else {
            RCLONE_LOGI("librclone.so already initialized; environment updated");
        }

        // CRITICAL: Always bind Go's internal configfile path via config/setpath immediately
        // after RcloneInitialize() so rclone never defaults to an unwritable Android root path
        // or ephemeral memory storage.
        if (!normalizedConfigPath.empty() &&
            (firstInit || g_runtime.boundConfigPath != normalizedConfigPath)) {
            const int setPathStatus = bindRcloneConfigPathLocked(normalizedConfigPath);
            struct stat postSt{};
            if (::stat(normalizedConfigPath.c_str(), &postSt) == 0 && S_ISREG(postSt.st_mode)) {
                configExists = true;
                configBytes = static_cast<long long>(postSt.st_size);
            }
            RCLONE_LOGI(
                "config_path=%s exists=%s bytes=%lld setpath_status=%d",
                normalizedConfigPath.c_str(),
                configExists ? "true" : "false",
                configBytes,
                setPathStatus
            );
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
            g_runtime.boundConfigPath.clear();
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
