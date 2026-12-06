#ifndef _LARGEFILE64_SOURCE
#define _LARGEFILE64_SOURCE 1
#endif

#include "local_fs_posix.hpp"

#include <algorithm>
#include <android/log.h>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <string_view>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>
#include <vector>

namespace {

constexpr const char* kLogTag = "PutAirLocalFs";

#define FS_LOGW(...) __android_log_print(ANDROID_LOG_WARN, kLogTag, __VA_ARGS__)
#define FS_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

struct DirGuard {
    DIR* dir = nullptr;
    explicit DirGuard(DIR* d) noexcept : dir(d) {}
    ~DirGuard() {
        if (dir != nullptr) {
            ::closedir(dir);
        }
    }
    DirGuard(const DirGuard&) = delete;
    DirGuard& operator=(const DirGuard&) = delete;
};

struct FdGuard {
    int fd = -1;
    explicit FdGuard(int f) noexcept : fd(f) {}
    ~FdGuard() {
        if (fd >= 0) {
            ::close(fd);
        }
    }
    int release() noexcept {
        int out = fd;
        fd = -1;
        return out;
    }
    FdGuard(const FdGuard&) = delete;
    FdGuard& operator=(const FdGuard&) = delete;
};

struct LocalEntry {
    std::string name;
    std::string path;
    uint64_t size = 0;
    int64_t modTimeMs = 0;
    bool isDir = false;
    std::string mime;
    bool readable = false;
    bool writable = false;
};

char* dupStdString(const std::string& s) noexcept {
    char* out = static_cast<char*>(std::malloc(s.size() + 1));
    if (out == nullptr) {
        return nullptr;
    }
    if (!s.empty()) {
        std::memcpy(out, s.data(), s.size());
    }
    out[s.size()] = '\0';
    return out;
}

void appendJsonEscaped(std::string& out, std::string_view input) {
    out.push_back('"');
    const auto* bytes = reinterpret_cast<const unsigned char*>(input.data());
    const size_t len = input.size();
    for (size_t i = 0; i < len; ++i) {
        const unsigned char c = bytes[i];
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
                    char hexBuf[7];
                    std::snprintf(hexBuf, sizeof(hexBuf), "\\u%04x", static_cast<unsigned int>(c));
                    out.append(hexBuf);
                } else if (c < 0x80) {
                    out.push_back(static_cast<char>(c));
                } else {
                    // Validate multi-byte UTF-8 sequence; replace invalid byte with U+FFFD
                    size_t extra = 0;
                    uint32_t cp = 0;
                    bool valid = true;
                    if ((c & 0xE0) == 0xC0) {
                        extra = 1;
                        cp = c & 0x1F;
                        if (cp < 2) valid = false;
                    } else if ((c & 0xF0) == 0xE0) {
                        extra = 2;
                        cp = c & 0x0F;
                    } else if ((c & 0xF8) == 0xF0) {
                        extra = 3;
                        cp = c & 0x07;
                        if (cp > 4) valid = false;
                    } else {
                        valid = false;
                    }
                    if (valid && i + extra < len) {
                        for (size_t j = 1; j <= extra; ++j) {
                            const unsigned char cc = bytes[i + j];
                            if ((cc & 0xC0) != 0x80) {
                                valid = false;
                                break;
                            }
                            cp = (cp << 6) | (cc & 0x3F);
                        }
                        if (valid && extra == 2 && (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF))) {
                            valid = false;
                        }
                        if (valid && extra == 3 && (cp < 0x10000 || cp > 0x10FFFF)) {
                            valid = false;
                        }
                    } else {
                        valid = false;
                    }

                    if (valid) {
                        out.append(reinterpret_cast<const char*>(bytes + i), extra + 1);
                        i += extra;
                    } else {
                        out.append("\xEF\xBF\xBD"); // UTF-8 U+FFFD replacement character
                    }
                }
                break;
        }
    }
    out.push_back('"');
}

std::string joinPath(std::string_view dir, std::string_view name) {
    if (dir.empty()) {
        return std::string(name);
    }
    std::string result(dir);
    if (result.back() != '/') {
        result.push_back('/');
    }
    result.append(name);
    return result;
}

std::string inferMimeType(std::string_view name, bool isDir) {
    if (isDir) {
        return "inode/directory";
    }
    const size_t dot = name.rfind('.');
    if (dot == std::string_view::npos || dot + 1 >= name.size()) {
        return "application/octet-stream";
    }
    std::string ext(name.substr(dot + 1));
    std::transform(ext.begin(), ext.end(), ext.begin(), [](unsigned char ch) {
        return static_cast<char>(std::tolower(ch));
    });

    // Video
    if (ext == "mp4" || ext == "m4v") return "video/mp4";
    if (ext == "mkv") return "video/x-matroska";
    if (ext == "webm") return "video/webm";
    if (ext == "mov") return "video/quicktime";
    if (ext == "avi") return "video/x-msvideo";
    if (ext == "ts" || ext == "m2ts") return "video/mp2t";
    if (ext == "3gp") return "video/3gpp";

    // Audio
    if (ext == "mp3") return "audio/mpeg";
    if (ext == "m4a" || ext == "aac") return "audio/mp4";
    if (ext == "flac") return "audio/flac";
    if (ext == "ogg" || ext == "opus") return "audio/ogg";
    if (ext == "wav") return "audio/wav";

    // Images
    if (ext == "jpg" || ext == "jpeg") return "image/jpeg";
    if (ext == "png") return "image/png";
    if (ext == "webp") return "image/webp";
    if (ext == "gif") return "image/gif";
    if (ext == "heic" || ext == "heif") return "image/heic";
    if (ext == "avif") return "image/avif";
    if (ext == "svg") return "image/svg+xml";
    if (ext == "bmp") return "image/bmp";

    // Documents & text
    if (ext == "pdf") return "application/pdf";
    if (ext == "txt" || ext == "log" || ext == "ini" || ext == "conf") return "text/plain";
    if (ext == "md") return "text/markdown";
    if (ext == "json") return "application/json";
    if (ext == "xml") return "application/xml";
    if (ext == "html" || ext == "htm") return "text/html";
    if (ext == "css") return "text/css";
    if (ext == "js" || ext == "mjs") return "text/javascript";
    if (ext == "csv") return "text/csv";
    if (ext == "doc") return "application/msword";
    if (ext == "docx") return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    if (ext == "xls") return "application/vnd.ms-excel";
    if (ext == "xlsx") return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    if (ext == "ppt") return "application/vnd.ms-powerpoint";
    if (ext == "pptx") return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    if (ext == "epub") return "application/epub+zip";

    // Archives & Android packages
    if (ext == "zip") return "application/zip";
    if (ext == "7z") return "application/x-7z-compressed";
    if (ext == "rar") return "application/vnd.rar";
    if (ext == "tar") return "application/x-tar";
    if (ext == "gz" || ext == "tgz") return "application/gzip";
    if (ext == "zst") return "application/zstd";
    if (ext == "xz") return "application/x-xz";
    if (ext == "apk") return "application/vnd.android.package-archive";
    if (ext == "iso") return "application/x-iso9660-image";

    return "application/octet-stream";
}

bool caseInsensitiveLess(std::string_view a, std::string_view b) noexcept {
    const size_t n = std::min(a.size(), b.size());
    for (size_t i = 0; i < n; ++i) {
        const unsigned char ca = static_cast<unsigned char>(std::tolower(static_cast<unsigned char>(a[i])));
        const unsigned char cb = static_cast<unsigned char>(std::tolower(static_cast<unsigned char>(b[i])));
        if (ca != cb) {
            return ca < cb;
        }
    }
    if (a.size() != b.size()) {
        return a.size() < b.size();
    }
    return a < b;
}

int32_t mkdirRecursiveImpl(const std::string& rawPath) noexcept {
    if (rawPath.empty()) {
        return -EINVAL;
    }

    std::string normalized = rawPath;
    while (normalized.size() > 1 && normalized.back() == '/') {
        normalized.pop_back();
    }

    size_t pos = (normalized[0] == '/') ? 1 : 0;
    while (pos <= normalized.size()) {
        const size_t slash = normalized.find('/', pos);
        const std::string prefix = (slash == std::string::npos)
            ? normalized
            : normalized.substr(0, slash);

        if (!prefix.empty()) {
            if (::mkdir(prefix.c_str(), 0755) != 0) {
                const int err = errno;
                if (err == EEXIST) {
                    struct stat64 st{};
                    if (::stat64(prefix.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) {
                        return -ENOTDIR;
                    }
                } else {
                    return -err;
                }
            }
        }

        if (slash == std::string::npos) {
            break;
        }
        pos = slash + 1;
    }
    return 0;
}

struct DeleteFrame {
    std::string path;
    bool childrenVisited = false;
};

int32_t deleteRecursiveImpl(const std::string& targetPath) {
    if (targetPath.empty() || targetPath == "/" || targetPath == "." || targetPath == "..") {
        return -EINVAL;
    }

    struct stat64 rootSt{};
    if (::lstat64(targetPath.c_str(), &rootSt) != 0) {
        return -errno;
    }

    if (!S_ISDIR(rootSt.st_mode)) {
        if (::unlink(targetPath.c_str()) != 0) {
            return -errno;
        }
        return 0;
    }

    std::vector<DeleteFrame> stack;
    stack.reserve(32);
    stack.push_back(DeleteFrame{targetPath, false});

    while (!stack.empty()) {
        DeleteFrame& top = stack.back();
        if (top.childrenVisited) {
            const std::string dirToRemove = std::move(top.path);
            stack.pop_back();
            if (::rmdir(dirToRemove.c_str()) != 0) {
                const int err = errno;
                if (err != ENOENT) {
                    return -err;
                }
            }
            continue;
        }

        top.childrenVisited = true;
        const std::string currentDir = top.path;

        FdGuard dirFdGuard(::open(currentDir.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW));
        if (dirFdGuard.fd < 0) {
            return -errno;
        }
        const int dirFd = dirFdGuard.fd;
        DirGuard dirGuard(::fdopendir(dirFdGuard.release()));
        if (dirGuard.dir == nullptr) {
            const int err = errno;
            ::close(dirFd);
            return -err;
        }

        std::vector<std::string> subdirs;
        while (true) {
            errno = 0;
            struct dirent* ent = ::readdir(dirGuard.dir);
            if (ent == nullptr) {
                if (errno != 0) {
                    return -errno;
                }
                break;
            }
            const char* name = ent->d_name;
            if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
                continue;
            }

            struct stat64 childSt{};
            if (::fstatat64(dirFd, name, &childSt, AT_SYMLINK_NOFOLLOW) != 0) {
                const int err = errno;
                if (err == ENOENT) continue;
                return -err;
            }

            if (S_ISDIR(childSt.st_mode)) {
                subdirs.push_back(joinPath(currentDir, name));
            } else {
                if (::unlinkat(dirFd, name, 0) != 0) {
                    const int err = errno;
                    if (err != ENOENT) {
                        return -err;
                    }
                }
            }
        }

        for (auto& sub : subdirs) {
            stack.push_back(DeleteFrame{std::move(sub), false});
        }
    }

    return 0;
}

} // namespace

extern "C" {

PUTAIR_EXPORT char* putair_local_list_dir_json(const char* dir_path, bool show_hidden) {
    try {
        if (dir_path == nullptr || dir_path[0] == '\0') {
            return dupStdString("[]");
        }

        std::string normalizedDir(dir_path);
        while (normalizedDir.size() > 1 && normalizedDir.back() == '/') {
            normalizedDir.pop_back();
        }

        DirGuard dirGuard(::opendir(normalizedDir.c_str()));
        if (dirGuard.dir == nullptr) {
            FS_LOGW("opendir(%s) failed: errno=%d", normalizedDir.c_str(), errno);
            return dupStdString("[]");
        }

        const int dirFd = ::dirfd(dirGuard.dir);
        if (dirFd < 0) {
            return dupStdString("[]");
        }

        std::vector<LocalEntry> entries;
        entries.reserve(64);

        while (true) {
            errno = 0;
            struct dirent* ent = ::readdir(dirGuard.dir);
            if (ent == nullptr) {
                break;
            }

            const char* rawName = ent->d_name;
            if (rawName[0] == '.' &&
                (rawName[1] == '\0' || (rawName[1] == '.' && rawName[2] == '\0'))) {
                continue;
            }
            if (!show_hidden && rawName[0] == '.') {
                continue;
            }

            struct stat64 st{};
            if (::fstatat64(dirFd, rawName, &st, AT_SYMLINK_NOFOLLOW) != 0) {
                continue;
            }

            // Follow symlinks for metadata when target exists so symlinked directories work cleanly
            if (S_ISLNK(st.st_mode)) {
                struct stat64 targetSt{};
                if (::fstatat64(dirFd, rawName, &targetSt, 0) == 0) {
                    st = targetSt;
                }
            }

            LocalEntry item;
            item.name = rawName;
            item.path = joinPath(normalizedDir, item.name);
            item.isDir = S_ISDIR(st.st_mode);
            item.size = item.isDir ? 0ULL : static_cast<uint64_t>(st.st_size > 0 ? st.st_size : 0);
            item.modTimeMs = static_cast<int64_t>(st.st_mtim.tv_sec) * 1000LL +
                             static_cast<int64_t>(st.st_mtim.tv_nsec) / 1000000LL;
            item.mime = inferMimeType(item.name, item.isDir);
            item.readable = (::faccessat(dirFd, rawName, R_OK, 0) == 0);
            item.writable = (::faccessat(dirFd, rawName, W_OK, 0) == 0);

            entries.push_back(std::move(item));
        }

        std::sort(entries.begin(), entries.end(), [](const LocalEntry& a, const LocalEntry& b) {
            if (a.isDir != b.isDir) {
                return a.isDir && !b.isDir;
            }
            return caseInsensitiveLess(a.name, b.name);
        });

        std::string json;
        json.reserve(entries.size() * 192 + 16);
        json.push_back('[');
        for (size_t i = 0; i < entries.size(); ++i) {
            if (i > 0) {
                json.push_back(',');
            }
            const LocalEntry& e = entries[i];
            json.append("{\"name\":");
            appendJsonEscaped(json, e.name);
            json.append(",\"path\":");
            appendJsonEscaped(json, e.path);
            json.append(",\"size\":");
            json.append(std::to_string(e.size));
            json.append(",\"modTimeMs\":");
            json.append(std::to_string(e.modTimeMs));
            json.append(",\"isDir\":");
            json.append(e.isDir ? "true" : "false");
            json.append(",\"mime\":");
            appendJsonEscaped(json, e.mime);
            json.append(",\"readable\":");
            json.append(e.readable ? "true" : "false");
            json.append(",\"writable\":");
            json.append(e.writable ? "true" : "false");
            json.push_back('}');
        }
        json.push_back(']');

        return dupStdString(json);
    } catch (...) {
        FS_LOGE("Exception inside putair_local_list_dir_json");
        return dupStdString("[]");
    }
}

PUTAIR_EXPORT int32_t putair_local_mkdir(const char* path) {
    try {
        if (path == nullptr || path[0] == '\0') {
            return -EINVAL;
        }
        return mkdirRecursiveImpl(std::string(path));
    } catch (...) {
        FS_LOGE("Exception inside putair_local_mkdir");
        return -EIO;
    }
}

PUTAIR_EXPORT int32_t putair_local_rename(const char* old_path, const char* new_path) {
    try {
        if (old_path == nullptr || old_path[0] == '\0' ||
            new_path == nullptr || new_path[0] == '\0') {
            return -EINVAL;
        }
        if (::rename(old_path, new_path) != 0) {
            return -errno;
        }
        return 0;
    } catch (...) {
        FS_LOGE("Exception inside putair_local_rename");
        return -EIO;
    }
}

PUTAIR_EXPORT int32_t putair_local_delete_recursive(const char* path) {
    try {
        if (path == nullptr || path[0] == '\0') {
            return -EINVAL;
        }
        return deleteRecursiveImpl(std::string(path));
    } catch (...) {
        FS_LOGE("Exception inside putair_local_delete_recursive");
        return -EIO;
    }
}

PUTAIR_EXPORT char* putair_local_stat_quota_json(const char* path) {
    try {
        if (path == nullptr || path[0] == '\0') {
            return dupStdString(
                R"({"ok":false,"error":"invalid path","errno":22,"totalBytes":0,"freeBytes":0,"availableBytes":0,"usedBytes":0})"
            );
        }

        struct statvfs vfs{};
        if (::statvfs(path, &vfs) != 0) {
            const int err = errno;
            std::string json;
            json.reserve(160);
            json.append("{\"ok\":false,\"error\":");
            appendJsonEscaped(json, std::strerror(err));
            json.append(",\"errno\":");
            json.append(std::to_string(err));
            json.append(",\"totalBytes\":0,\"freeBytes\":0,\"availableBytes\":0,\"usedBytes\":0}");
            return dupStdString(json);
        }

        const uint64_t blockSize = (vfs.f_frsize > 0)
            ? static_cast<uint64_t>(vfs.f_frsize)
            : static_cast<uint64_t>(vfs.f_bsize);
        const uint64_t totalBytes = static_cast<uint64_t>(vfs.f_blocks) * blockSize;
        const uint64_t freeBytes = static_cast<uint64_t>(vfs.f_bfree) * blockSize;
        const uint64_t availableBytes = static_cast<uint64_t>(vfs.f_bavail) * blockSize;
        const uint64_t usedBytes = (totalBytes >= freeBytes) ? (totalBytes - freeBytes) : 0ULL;

        std::string json;
        json.reserve(256);
        json.append("{\"ok\":true,\"path\":");
        appendJsonEscaped(json, path);
        json.append(",\"totalBytes\":");
        json.append(std::to_string(totalBytes));
        json.append(",\"freeBytes\":");
        json.append(std::to_string(freeBytes));
        json.append(",\"availableBytes\":");
        json.append(std::to_string(availableBytes));
        json.append(",\"usedBytes\":");
        json.append(std::to_string(usedBytes));
        json.push_back('}');
        return dupStdString(json);
    } catch (...) {
        FS_LOGE("Exception inside putair_local_stat_quota_json");
        return dupStdString(
            R"({"ok":false,"error":"internal exception","errno":5,"totalBytes":0,"freeBytes":0,"availableBytes":0,"usedBytes":0})"
        );
    }
}

PUTAIR_EXPORT void putair_local_free_string(char* ptr) {
    try {
        if (ptr != nullptr) {
            std::free(ptr);
        }
    } catch (...) {
        // Never throw across extern "C" boundary
    }
}

} // extern "C"
