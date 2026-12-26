#include "putair_native.h"

#include <algorithm>
#include <android/log.h>
#include <cstdint>
#include <jni.h>
#include <mutex>
#include <string>

#define LOG_TAG "PutAirJniBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_vm = nullptr;
jclass g_bridgeClass = nullptr;
jmethodID g_onNativeEventMethod = nullptr;
std::mutex g_jniMutex;

/**
 * RAII guard that obtains a valid JNIEnv* for the current thread, attaching
 * worker threads (Tokio/Rust) if detached and detaching automatically on scope exit.
 */
class ScopedJniEnv {
public:
    explicit ScopedJniEnv(JavaVM* vm) : vm_(vm) {
        if (vm_ == nullptr) return;
        const jint status = vm_->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (status == JNI_EDETACHED) {
            if (vm_->AttachCurrentThread(&env_, nullptr) == JNI_OK && env_ != nullptr) {
                attached_ = true;
            } else {
                env_ = nullptr;
            }
        } else if (status != JNI_OK) {
            env_ = nullptr;
        }
    }

    ~ScopedJniEnv() {
        if (attached_ && vm_ != nullptr) {
            vm_->DetachCurrentThread();
        }
    }

    ScopedJniEnv(const ScopedJniEnv&) = delete;
    ScopedJniEnv& operator=(const ScopedJniEnv&) = delete;

    JNIEnv* get() const noexcept { return env_; }
    explicit operator bool() const noexcept { return env_ != nullptr; }

private:
    JavaVM* vm_{nullptr};
    JNIEnv* env_{nullptr};
    bool attached_{false};
};

/** RAII wrapper guaranteeing JNI local references are always deleted on scope exit. */
template <typename T>
class ScopedLocalRef {
public:
    ScopedLocalRef(JNIEnv* env, T ref) noexcept : env_(env), ref_(ref) {}
    ~ScopedLocalRef() {
        if (env_ != nullptr && ref_ != nullptr) {
            env_->DeleteLocalRef(ref_);
        }
    }

    ScopedLocalRef(const ScopedLocalRef&) = delete;
    ScopedLocalRef& operator=(const ScopedLocalRef&) = delete;

    T get() const noexcept { return ref_; }
    explicit operator bool() const noexcept { return ref_ != nullptr; }

private:
    JNIEnv* env_{nullptr};
    T ref_{nullptr};
};

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) return {};
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    // Read UTF-16 and encode it here: GetStringUTFChars returns "modified" UTF-8,
    // which breaks emoji and other characters outside the basic plane.
    const jsize len = env->GetStringLength(jstr);
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) {
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        return {};
    }
    std::string out;
    out.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        unsigned int cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (chars[++i] - 0xDC00);
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        if (cp == 0) continue;
        if (cp < 0x80) {
            out += static_cast<char>(cp);
        } else if (cp < 0x800) {
            out += static_cast<char>(0xC0 | (cp >> 6));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            out += static_cast<char>(0xE0 | (cp >> 12));
            out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        } else {
            out += static_cast<char>(0xF0 | (cp >> 18));
            out += static_cast<char>(0x80 | ((cp >> 12) & 0x3F));
            out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (cp & 0x3F));
        }
    }
    env->ReleaseStringChars(jstr, chars);
    return out;
}

/**
 * Converts standard UTF-8 (including 4-byte non-BMP emoji characters in cloud filenames)
 * into a Java String via UTF-16 `NewString`, completely preventing ART's Modified UTF-8
 * `CheckJNI` aborts that occur with `NewStringUTF` on 4-byte UTF-8 sequences.
 */
jstring utf8ToJstring(JNIEnv* env, const char* utf8, const char* fallback = "{}") {
    if (env == nullptr) return nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    const char* src = (utf8 != nullptr) ? utf8 : fallback;
    if (src == nullptr) src = "";

    std::u16string u16;
    const unsigned char* p = reinterpret_cast<const unsigned char*>(src);
    while (*p != 0) {
        uint32_t cp = 0;
        const unsigned char b0 = *p++;
        if (b0 < 0x80) {
            cp = b0;
        } else if ((b0 & 0xE0) == 0xC0 && (p[0] & 0xC0) == 0x80) {
            cp = ((b0 & 0x1Fu) << 6) | (p[0] & 0x3Fu);
            p += 1;
        } else if ((b0 & 0xF0) == 0xE0 && (p[0] & 0xC0) == 0x80 && (p[1] & 0xC0) == 0x80) {
            cp = ((b0 & 0x0Fu) << 12) | ((p[0] & 0x3Fu) << 6) | (p[1] & 0x3Fu);
            p += 2;
        } else if ((b0 & 0xF8) == 0xF0
                   && (p[0] & 0xC0) == 0x80
                   && (p[1] & 0xC0) == 0x80
                   && (p[2] & 0xC0) == 0x80) {
            cp = ((b0 & 0x07u) << 18)
                 | ((p[0] & 0x3Fu) << 12)
                 | ((p[1] & 0x3Fu) << 6)
                 | (p[2] & 0x3Fu);
            p += 3;
        } else {
            cp = 0xFFFDu;
        }

        if (cp <= 0xFFFFu) {
            u16.push_back(static_cast<char16_t>(cp));
        } else if (cp <= 0x10FFFFu) {
            cp -= 0x10000u;
            u16.push_back(static_cast<char16_t>(0xD800u + (cp >> 10)));
            u16.push_back(static_cast<char16_t>(0xDC00u + (cp & 0x3FFu)));
        } else {
            u16.push_back(static_cast<char16_t>(0xFFFDu));
        }
    }

    jstring result = env->NewString(
        reinterpret_cast<const jchar*>(u16.data()),
        static_cast<jsize>(u16.size())
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        result = nullptr;
    }
    if (result != nullptr) {
        return result;
    }
    jstring fb = env->NewStringUTF(fallback != nullptr ? fallback : "{}");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return fb;
}

jstring rustStringToJstringAndFree(JNIEnv* env, char* rustPtr, const char* fallback = "{}") {
    if (rustPtr == nullptr) {
        return utf8ToJstring(env, fallback, fallback);
    }
    jstring result = utf8ToJstring(env, rustPtr, fallback);
    putair_free_string(rustPtr);
    return result;
}

void dispatchJsonToKotlin(const std::string& json) {
    try {
        JavaVM* vm = nullptr;
        jclass bridgeCls = nullptr;
        jmethodID methodId = nullptr;
        {
            std::lock_guard<std::mutex> lock(g_jniMutex);
            vm = g_vm;
            bridgeCls = g_bridgeClass;
            methodId = g_onNativeEventMethod;
        }
        if (vm == nullptr || bridgeCls == nullptr || methodId == nullptr) {
            return;
        }

        ScopedJniEnv scopedEnv(vm);
        if (!scopedEnv) {
            return;
        }
        JNIEnv* env = scopedEnv.get();

        ScopedLocalRef<jstring> payload(env, utf8ToJstring(env, json.c_str(), "{}"));
        if (payload) {
            env->CallStaticVoidMethod(bridgeCls, methodId, payload.get());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    } catch (...) {
        LOGE("Exception suppressed in dispatchJsonToKotlin");
    }
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    std::lock_guard<std::mutex> lock(g_jniMutex);
    g_vm = vm;
    LOGI("libputair_cpp.so loaded (C++20 + Rust FFI ready)");
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void* /*reserved*/) {
    try {
        putair_shutdown();
        putair::FdStreamer::instance().releaseAll();
        putair::TelemetryEngine::instance().reset();

        std::lock_guard<std::mutex> lock(g_jniMutex);
        if (vm != nullptr && g_bridgeClass != nullptr) {
            JNIEnv* env = nullptr;
            if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env != nullptr) {
                env->DeleteGlobalRef(g_bridgeClass);
            }
        }
        g_bridgeClass = nullptr;
        g_onNativeEventMethod = nullptr;
        g_vm = nullptr;
    } catch (...) {}
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_nativePing(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* rustVerPtr = putair_rust_version();
        std::string rustVer = (rustVerPtr != nullptr) ? std::string(rustVerPtr) : "unknown";
        if (rustVerPtr != nullptr) {
            putair_free_string(rustVerPtr);
        }
        const std::string combined =
            "Rust + C++20 JNI Active [" + rustVer + " | C++20 FdStreamer + 120ms TelemetryEngine]";
        return env->NewStringUTF(combined.c_str());
    } catch (...) {
        LOGE("Exception in nativePing");
        return env->NewStringUTF("ERROR: C++20 nativePing exception");
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1init(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring dbPath,
    jstring adblockDir
) {
    try {
        {
            std::lock_guard<std::mutex> lock(g_jniMutex);
            if (g_bridgeClass == nullptr) {
                ScopedLocalRef<jclass> localCls(env, env->FindClass("com/putair/putair/NativeBridge"));
                if (localCls) {
                    g_bridgeClass = reinterpret_cast<jclass>(env->NewGlobalRef(localCls.get()));
                    g_onNativeEventMethod = env->GetStaticMethodID(
                        g_bridgeClass,
                        "onNativeEvent",
                        "(Ljava/lang/String;)V"
                    );
                }
            }
        }

        putair::TelemetryEngine::instance().setDispatcher(dispatchJsonToKotlin);

        const std::string db = jstringToStdString(env, dbPath);
        const std::string adblock = jstringToStdString(env, adblockDir);
        const int32_t rc = putair_init(
            db.c_str(),
            adblock.c_str(),
            putair::putair_cpp_rust_event_cb,
            putair::putair_cpp_fd_read,
            putair::putair_cpp_fd_close,
            putair::putair_cpp_telemetry_add_in_flight,
            putair::putair_cpp_telemetry_commit_chunk,
            putair::putair_cpp_telemetry_rollback_in_flight,
            putair::putair_cpp_telemetry_set_active_flags
        );
        return static_cast<jint>(rc);
    } catch (...) {
        LOGE("Exception in putair_init");
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1start_1upload(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring requestJson,
    jint detachedFd
) {
    try {
        const std::string req = jstringToStdString(env, requestJson);
        const int32_t nativeFd = putair::FdStreamer::instance().adoptFd(static_cast<int32_t>(detachedFd));
        if (nativeFd < 0) {
            return env->NewStringUTF("{\"error\":\"Failed to adopt Android file descriptor\"}");
        }
        char* resp = putair_start_upload(req.c_str(), nativeFd);
        return rustStringToJstringAndFree(env, resp);
    } catch (...) {
        LOGE("Exception in putair_start_upload");
        return env->NewStringUTF("{\"error\":\"Native JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1report_1external_1upload_1progress(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring pickedFileId,
    jstring fileName,
    jstring targetUrl,
    jlong deltaBytes,
    jlong bodySize,
    jlong expectedTotalBytes,
    jboolean isSingleShot,
    jboolean isDone,
    jboolean isFailed
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string pid = jstringToStdString(env, pickedFileId);
        const std::string fname = jstringToStdString(env, fileName);
        const std::string url = jstringToStdString(env, targetUrl);
        const uint64_t delta = deltaBytes > 0 ? static_cast<uint64_t>(deltaBytes) : 0ULL;
        const uint64_t body = bodySize > 0 ? static_cast<uint64_t>(bodySize) : 0ULL;
        const uint64_t expectedTot = expectedTotalBytes > 0 ? static_cast<uint64_t>(expectedTotalBytes) : 0ULL;
        char* resp = putair_report_external_upload_progress(
            wvid.c_str(),
            pid.c_str(),
            fname.c_str(),
            url.c_str(),
            delta,
            body,
            expectedTot,
            isSingleShot == JNI_TRUE,
            isDone == JNI_TRUE,
            isFailed == JNI_TRUE
        );
        return rustStringToJstringAndFree(env, resp);
    } catch (...) {
        LOGE("Exception in putair_report_external_upload_progress");
        return env->NewStringUTF("{\"error\":\"Native JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1observe_1http_1upload(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring method,
    jstring url,
    jlong contentLength,
    jstring contentType,
    jstring contentRange,
    jlong uploadOffset
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string httpMethod = jstringToStdString(env, method);
        const std::string targetUrl = jstringToStdString(env, url);
        const std::string ct = jstringToStdString(env, contentType);
        const std::string range = jstringToStdString(env, contentRange);
        char* resp = putair_observe_http_upload(
            wvid.c_str(),
            httpMethod.c_str(),
            targetUrl.c_str(),
            static_cast<int64_t>(contentLength),
            ct.c_str(),
            range.c_str(),
            static_cast<int64_t>(uploadOffset)
        );
        return rustStringToJstringAndFree(env, resp, "{\"ignored\":true}");
    } catch (...) {
        LOGE("Exception in putair_observe_http_upload");
        return env->NewStringUTF("{\"error\":\"Native JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1on_1native_1upload_1observed(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring url,
    jstring method,
    jlong contentLength,
    jstring contentRange
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string targetUrl = jstringToStdString(env, url);
        const std::string httpMethod = jstringToStdString(env, method);
        const uint64_t len = contentLength > 0 ? static_cast<uint64_t>(contentLength) : 0ULL;
        const std::string range = jstringToStdString(env, contentRange);
        char* resp = putair_on_native_upload_observed(
            wvid.c_str(),
            targetUrl.c_str(),
            httpMethod.c_str(),
            len,
            range.c_str()
        );
        return rustStringToJstringAndFree(env, resp);
    } catch (...) {
        LOGE("Exception in putair_on_native_upload_observed");
        return env->NewStringUTF("{\"error\":\"Native JNI exception\"}");
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1register_1picked_1file(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring pickedFileId,
    jstring fileName,
    jlong totalBytes
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string pid = jstringToStdString(env, pickedFileId);
        const std::string fname = jstringToStdString(env, fileName);
        const uint64_t tot = totalBytes > 0 ? static_cast<uint64_t>(totalBytes) : 0ULL;
        return static_cast<jint>(
            putair_register_picked_file(wvid.c_str(), pid.c_str(), fname.c_str(), tot)
        );
    } catch (...) {
        LOGE("Exception in putair_register_picked_file");
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1clear_1picked_1file(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        return static_cast<jint>(putair_clear_picked_file(wvid.c_str()));
    } catch (...) {
        LOGE("Exception in putair_clear_picked_file");
        return -99;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1has_1pending_1picked_1file_1for_1webview(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        return putair_has_pending_picked_file_for_webview(wvid.c_str()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        LOGE("Exception in putair_has_pending_picked_file_for_webview");
        return JNI_FALSE;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1set_1webview_1host(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring host
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string h = jstringToStdString(env, host);
        return static_cast<jint>(putair_set_webview_host(wvid.c_str(), h.c_str()));
    } catch (...) {
        LOGE("Exception in putair_set_webview_host");
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1notify_1session_1heartbeat(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jstring sessionId,
    jint activeCount
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        const std::string sid = jstringToStdString(env, sessionId);
        return static_cast<jint>(
            putair_notify_session_heartbeat(wvid.c_str(), sid.c_str(), static_cast<int32_t>(activeCount))
        );
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1has_1any_1active_1upload(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        return putair::TelemetryEngine::instance().hasAnyActiveUpload() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1has_1pending_1picked_1file(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        return putair::TelemetryEngine::instance().hasPendingPickedFile() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1active_1session_1count(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        return static_cast<jint>(putair::TelemetryEngine::instance().activeSessionCount());
    } catch (...) {
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1active_1upload_1count(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        const uint32_t telemetryCount = putair::TelemetryEngine::instance().activeUploadCount();
        const uint32_t rustCount = putair_get_active_upload_count();
        return static_cast<jint>(std::max(telemetryCount, rustCount));
    } catch (...) {
        return 0;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1notification_1summary_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    static constexpr const char* kFallbackSummary =
        "{\"activeCount\":0,\"title\":\"put in air\",\"text\":\"Finishing background transfer…\","
        "\"percent\":0,\"indeterminate\":true,\"lastCompletedName\":\"\",\"primaryUploadId\":\"\"}";
    try {
        uint64_t liveBytes = 0;
        uint64_t totalBytes = 0;
        uint64_t speedBps = 0;
        putair::TelemetryEngine::instance().getAggregateLiveTelemetry(liveBytes, totalBytes, speedBps);
        char* resp = putair_get_notification_summary_json_with_telemetry(
            liveBytes,
            totalBytes,
            speedBps
        );
        return rustStringToJstringAndFree(env, resp, kFallbackSummary);
    } catch (...) {
        LOGE("Exception in putair_get_notification_summary_json");
        return env->NewStringUTF(kFallbackSummary);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_hasActiveJsSession(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId
) {
    try {
        if (!putair::TelemetryEngine::instance().hasAnyActiveUpload()) {
            return JNI_FALSE;
        }
        const std::string wvid = jstringToStdString(env, webviewId);
        return putair_has_active_js_session(wvid.c_str()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1mark_1webview_1parked(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring webviewId,
    jboolean isParked
) {
    try {
        const std::string wvid = jstringToStdString(env, webviewId);
        return static_cast<jint>(
            putair_mark_webview_parked(wvid.c_str(), isParked == JNI_TRUE)
        );
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1set_1screen_1off(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jboolean isScreenOff
) {
    try {
        return static_cast<jint>(putair_set_screen_off(isScreenOff == JNI_TRUE));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1background_1proof_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_get_background_proof_json();
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"parked_webview_ids\":[],\"parked_webview_count\":0,\"active_session_count\":0,\"active_parked_session_count\":0,\"total_bytes_uploaded_while_parked\":0,\"screen_is_off\":false,\"total_bytes_uploaded_while_screen_off\":0,\"last_chunk_timestamp_ms\":0,\"sessions\":[]}"
        );
    } catch (...) {
        return env->NewStringUTF(
            "{\"parked_webview_ids\":[],\"parked_webview_count\":0,\"active_session_count\":0,\"active_parked_session_count\":0,\"total_bytes_uploaded_while_parked\":0,\"screen_is_off\":false,\"total_bytes_uploaded_while_screen_off\":0,\"last_chunk_timestamp_ms\":0,\"sessions\":[]}"
        );
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1pause_1resume_1cancel(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring uploadId,
    jint action
) {
    try {
        const std::string id = jstringToStdString(env, uploadId);
        return static_cast<jint>(putair_control_upload(id.c_str(), static_cast<int32_t>(action)));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1resume_1after_1captcha(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring uploadId,
    jstring freshCookies
) {
    try {
        const std::string id = jstringToStdString(env, uploadId);
        const std::string cookies = jstringToStdString(env, freshCookies);
        return static_cast<jint>(putair_resume_after_captcha(id.c_str(), cookies.c_str()));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1set_1tor_1mode(
    JNIEnv* env,
    jobject /*thiz*/,
    jboolean enabled,
    jstring socksHost,
    jint socksPort
) {
    try {
        const std::string host = jstringToStdString(env, socksHost);
        return static_cast<jint>(putair_set_tor_mode(
            enabled == JNI_TRUE ? 1 : 0,
            host.c_str(),
            static_cast<uint16_t>(socksPort)
        ));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1adblock_1check(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring url,
    jstring sourceUrl,
    jstring requestType
) {
    try {
        const std::string u = jstringToStdString(env, url);
        const std::string s = jstringToStdString(env, sourceUrl);
        const std::string rt = jstringToStdString(env, requestType);
        char* res = putair_adblock_check(u.c_str(), s.c_str(), rt.c_str());
        return rustStringToJstringAndFree(env, res, "{\"matched\":false}");
    } catch (...) {
        return env->NewStringUTF("{\"matched\":false}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1adblock_1cosmetic(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring url
) {
    try {
        const std::string u = jstringToStdString(env, url);
        char* res = putair_adblock_cosmetic(u.c_str());
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"hide_selectors\":[],\"injected_script\":\"\",\"generichide\":false}"
        );
    } catch (...) {
        return env->NewStringUTF("{\"hide_selectors\":[],\"injected_script\":\"\",\"generichide\":false}");
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1update_1adblock_1lists(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jboolean force
) {
    try {
        return static_cast<jint>(putair_update_adblock_lists(force == JNI_TRUE ? 1 : 0));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1set_1site_1adblock(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring host,
    jboolean enabled
) {
    try {
        const std::string h = jstringToStdString(env, host);
        return static_cast<jint>(putair_set_site_adblock(h.c_str(), enabled == JNI_TRUE ? 1 : 0));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1is_1site_1adblock_1enabled(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring host
) {
    try {
        const std::string h = jstringToStdString(env, host);
        return putair_is_site_adblock_enabled(h.c_str()) != 0 ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_TRUE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1all_1site_1adblock_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_get_all_site_adblock_json();
        return rustStringToJstringAndFree(env, res, "{}");
    } catch (...) {
        return env->NewStringUTF("{}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1favorites_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_favorites_json();
        return rustStringToJstringAndFree(env, res, "[]");
    } catch (...) {
        return env->NewStringUTF("[]");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1upsert_1favorite(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring id,
    jstring title,
    jstring url,
    jstring iconPath,
    jint position
) {
    try {
        const std::string idS = jstringToStdString(env, id);
        const std::string titleS = jstringToStdString(env, title);
        const std::string urlS = jstringToStdString(env, url);
        const std::string iconS = jstringToStdString(env, iconPath);
        char* res = putair_upsert_favorite(
            idS.c_str(),
            titleS.c_str(),
            urlS.c_str(),
            iconS.c_str(),
            static_cast<int32_t>(position)
        );
        return rustStringToJstringAndFree(env, res, "{\"error\":\"Upsert failed\"}");
    } catch (...) {
        return env->NewStringUTF("{\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1delete_1favorite(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring id
) {
    try {
        const std::string idS = jstringToStdString(env, id);
        return static_cast<jint>(putair_delete_favorite(idS.c_str()));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1fetch_1favicon_1async(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring favoriteId,
    jstring pageUrl,
    jstring destPath
) {
    try {
        const std::string fid = jstringToStdString(env, favoriteId);
        const std::string u = jstringToStdString(env, pageUrl);
        const std::string dst = jstringToStdString(env, destPath);
        return static_cast<jint>(putair_fetch_favicon_async(fid.c_str(), u.c_str(), dst.c_str()));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1get_1history_1json(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring sectionFilter
) {
    try {
        const std::string section = jstringToStdString(env, sectionFilter);
        char* res = putair_get_history_json(section.c_str());
        return rustStringToJstringAndFree(env, res, "[]");
    } catch (...) {
        return env->NewStringUTF("[]");
    }
}

JNIEXPORT jint JNICALL
Java_com_putair_putair_NativeBridge_putair_1delete_1history(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring uploadId
) {
    try {
        const std::string id = jstringToStdString(env, uploadId);
        return static_cast<jint>(putair_delete_history(id.c_str()));
    } catch (...) {
        return -99;
    }
}

// -----------------------------------------------------------------------------
// Built-in rclone + POSIX File Manager JNI bridge (1:1 with NativeBridge.kt)
// -----------------------------------------------------------------------------

namespace {
constexpr const char* kFmEmptyStateFallback =
    "{\"rcloneAvailable\":false,\"activeProviderId\":\"local\","
    "\"activeProviderDisplayName\":\"Local Device Storage\","
    "\"activeRcloneType\":\"local\",\"activeSubProvider\":\"\",\"providerAccountCounts\":{},"
    "\"windows\":[],\"activeWindowId\":\"\","
    "\"providers\":[],\"accountsForActiveProvider\":[],\"activeProviderAccounts\":[],"
    "\"allAccounts\":[],\"accounts\":[],\"entries\":[],"
    "\"quota\":{\"totalBytes\":0,\"usedBytes\":0,\"freeBytes\":0,\"trashedBytes\":0,\"available\":false},"
    "\"prefs\":{\"viewLayout\":\"detailed_list\",\"sortField\":\"name\",\"sortAsc\":true,"
    "\"foldersFirst\":true,\"showHidden\":false,\"lastProviderType\":\"local\","
    "\"lastAccountName\":\"device\",\"updatedAtMs\":0},"
    "\"activeTransfers\":[],\"transfers\":[],\"activeTransferCount\":0}";
} // namespace

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1init(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring configDir,
    jstring cacheDir,
    jstring proxyUrl
) {
    try {
        const std::string cfg = jstringToStdString(env, configDir);
        const std::string cache = jstringToStdString(env, cacheDir);
        const std::string proxy = jstringToStdString(env, proxyUrl);
        return putair_fm_init(cfg.c_str(), cache.c_str(), proxy.c_str()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        LOGE("Exception in putair_fm_init");
        return JNI_FALSE;
    }
}

JNIEXPORT jlong JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1state_1version(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        return static_cast<jlong>(putair_fm_get_state_version());
    } catch (...) {
        LOGE("Exception in putair_fm_get_state_version");
        return 0;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1state_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_fm_get_state_json();
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_get_state_json");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1create_1window(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring providerType,
    jstring accountName,
    jstring path
) {
    try {
        const std::string pt = jstringToStdString(env, providerType);
        const std::string ac = jstringToStdString(env, accountName);
        const std::string p = jstringToStdString(env, path);
        char* res = putair_fm_create_window(pt.c_str(), ac.c_str(), p.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_create_window");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1switch_1window(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        char* res = putair_fm_switch_window(wid.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_switch_window");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1close_1window(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        char* res = putair_fm_close_window(wid.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_close_window");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1select_1provider(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring providerType
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string pt = jstringToStdString(env, providerType);
        char* res = putair_fm_select_provider(wid.c_str(), pt.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_select_provider");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1select_1account(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring accountName
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string acct = jstringToStdString(env, accountName);
        char* res = putair_fm_select_account(wid.c_str(), acct.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_select_account");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1navigate(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring path
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string p = jstringToStdString(env, path);
        char* res = putair_fm_navigate(wid.c_str(), p.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_navigate");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1navigate_1back(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        char* res = putair_fm_navigate_back(wid.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_navigate_back");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1refresh(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        char* res = putair_fm_refresh(wid.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_refresh");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1update_1view_1prefs(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring layout,
    jstring sortField,
    jboolean sortAsc,
    jboolean foldersFirst,
    jboolean showHidden
) {
    try {
        const std::string l = jstringToStdString(env, layout);
        const std::string sf = jstringToStdString(env, sortField);
        char* res = putair_fm_update_view_prefs(
            l.c_str(),
            sf.c_str(),
            sortAsc == JNI_TRUE,
            foldersFirst == JNI_TRUE,
            showHidden == JNI_TRUE
        );
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_update_view_prefs");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1set_1search_1query(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring query
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string q = jstringToStdString(env, query);
        char* res = putair_fm_set_search_query(wid.c_str(), q.c_str());
        return rustStringToJstringAndFree(env, res, kFmEmptyStateFallback);
    } catch (...) {
        LOGE("Exception in putair_fm_set_search_query");
        return env->NewStringUTF(kFmEmptyStateFallback);
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1create_1remote(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring accountName,
    jstring providerType,
    jstring paramsJson
) {
    try {
        const std::string acct = jstringToStdString(env, accountName);
        const std::string pt = jstringToStdString(env, providerType);
        const std::string params = jstringToStdString(env, paramsJson);
        char* res = putair_fm_create_remote(acct.c_str(), pt.c_str(), params.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_create_remote");
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1delete_1remote(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring accountName
) {
    try {
        const std::string acct = jstringToStdString(env, accountName);
        char* res = putair_fm_delete_remote(acct.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_delete_remote");
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1import_1rclone_1conf(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring confContent
) {
    try {
        const std::string content = jstringToStdString(env, confContent);
        char* res = putair_fm_import_rclone_conf(content.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"imported\":[],\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_import_rclone_conf");
        return env->NewStringUTF("{\"ok\":false,\"imported\":[],\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1export_1rclone_1conf(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_fm_export_rclone_conf();
        return rustStringToJstringAndFree(env, res, "");
    } catch (...) {
        LOGE("Exception in putair_fm_export_rclone_conf");
        return env->NewStringUTF("");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1create_1folder(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring folderName
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string name = jstringToStdString(env, folderName);
        char* res = putair_fm_create_folder(wid.c_str(), name.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_create_folder");
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1rename_1entry(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring oldPath,
    jstring newName,
    jboolean isDir
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string oldP = jstringToStdString(env, oldPath);
        const std::string newN = jstringToStdString(env, newName);
        char* res = putair_fm_rename_entry(wid.c_str(), oldP.c_str(), newN.c_str(), isDir == JNI_TRUE);
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_rename_entry");
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1delete_1entries(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring pathsJson
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string paths = jstringToStdString(env, pathsJson);
        char* res = putair_fm_delete_entries(wid.c_str(), paths.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"deleted\":0,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_delete_entries");
        return env->NewStringUTF("{\"ok\":false,\"deleted\":0,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1start_1transfer(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring mode,
    jstring srcRemote,
    jstring srcPathsJson,
    jstring dstRemote,
    jstring dstDirPath
) {
    try {
        const std::string m = jstringToStdString(env, mode);
        const std::string sr = jstringToStdString(env, srcRemote);
        const std::string sp = jstringToStdString(env, srcPathsJson);
        const std::string dr = jstringToStdString(env, dstRemote);
        const std::string dp = jstringToStdString(env, dstDirPath);
        char* res = putair_fm_start_transfer(m.c_str(), sr.c_str(), sp.c_str(), dr.c_str(), dp.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"jobId\":\"\",\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_start_transfer");
        return env->NewStringUTF("{\"ok\":false,\"jobId\":\"\",\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1cancel_1transfer(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jobId
) {
    try {
        const std::string jid = jstringToStdString(env, jobId);
        return putair_fm_cancel_transfer(jid.c_str()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        LOGE("Exception in putair_fm_cancel_transfer");
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1public_1link(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring itemPath
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string path = jstringToStdString(env, itemPath);
        char* res = putair_fm_get_public_link(wid.c_str(), path.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"url\":\"\",\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_get_public_link");
        return env->NewStringUTF("{\"ok\":false,\"url\":\"\",\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1empty_1trash(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        char* res = putair_fm_empty_trash(wid.c_str());
        return rustStringToJstringAndFree(env, res, "{\"ok\":false,\"error\":\"JNI error\"}");
    } catch (...) {
        LOGE("Exception in putair_fm_empty_trash");
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JNI exception\"}");
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1apply_1proxy(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring proxyUrl
) {
    try {
        const std::string proxy = jstringToStdString(env, proxyUrl);
        return putair_fm_apply_proxy(proxy.c_str()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        LOGE("Exception in putair_fm_apply_proxy");
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1providers_1catalog_1json(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring searchQuery,
    jstring category
) {
    try {
        const std::string q = jstringToStdString(env, searchQuery);
        const std::string cat = jstringToStdString(env, category);
        char* res = putair_fm_get_providers_catalog_json(q.c_str(), cat.c_str());
        return rustStringToJstringAndFree(env, res, "[]");
    } catch (...) {
        LOGE("Exception in putair_fm_get_providers_catalog_json");
        return env->NewStringUTF("[]");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1provider_1schema_1json(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring providerId,
    jstring subProvider
) {
    try {
        const std::string pid = jstringToStdString(env, providerId);
        const std::string sub = jstringToStdString(env, subProvider);
        char* res = putair_fm_get_provider_schema_json(pid.c_str(), sub.c_str());
        return rustStringToJstringAndFree(env, res, "{\"fields\":[],\"subProviders\":[]}");
    } catch (...) {
        LOGE("Exception in putair_fm_get_provider_schema_json");
        return env->NewStringUTF("{\"fields\":[],\"subProviders\":[]}");
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1config_1step(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring accountName,
    jstring providerType,
    jstring paramsJson,
    jstring state,
    jstring result
) {
    try {
        const std::string acct = jstringToStdString(env, accountName);
        const std::string ptype = jstringToStdString(env, providerType);
        const std::string params = jstringToStdString(env, paramsJson);
        const std::string st = jstringToStdString(env, state);
        const std::string resIn = jstringToStdString(env, result);
        char* res = putair_fm_config_step(
            acct.c_str(),
            ptype.c_str(),
            params.c_str(),
            st.c_str(),
            resIn.c_str()
        );
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"ok\":false,\"done\":false,\"state\":\"\",\"error\":\"JNI error\",\"option\":null}"
        );
    } catch (...) {
        LOGE("Exception in putair_fm_config_step");
        return env->NewStringUTF(
            "{\"ok\":false,\"done\":false,\"state\":\"\",\"error\":\"JNI exception\",\"option\":null}"
        );
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1start_1oauth_1login(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring accountName,
    jstring providerType,
    jstring paramsJson
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string acct = jstringToStdString(env, accountName);
        const std::string ptype = jstringToStdString(env, providerType);
        const std::string params = jstringToStdString(env, paramsJson);
        char* res = putair_fm_start_oauth_login(
            wid.c_str(),
            acct.c_str(),
            ptype.c_str(),
            params.c_str()
        );
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"JNI error\",\"nextState\":\"\",\"nextOption\":null}"
        );
    } catch (...) {
        LOGE("Exception in putair_fm_start_oauth_login");
        return env->NewStringUTF(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"JNI exception\",\"nextState\":\"\",\"nextOption\":null}"
        );
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1get_1oauth_1status_1json(
    JNIEnv* env,
    jobject /*thiz*/
) {
    try {
        char* res = putair_fm_get_oauth_status_json();
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"ok\":true,\"status\":\"idle\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"\",\"nextState\":\"\",\"nextOption\":null}"
        );
    } catch (...) {
        LOGE("Exception in putair_fm_get_oauth_status_json");
        return env->NewStringUTF(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"JNI exception\",\"nextState\":\"\",\"nextOption\":null}"
        );
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1continue_1oauth_1step(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring result
) {
    try {
        const std::string resIn = jstringToStdString(env, result);
        char* res = putair_fm_continue_oauth_step(resIn.c_str());
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"JNI error\",\"nextState\":\"\",\"nextOption\":null}"
        );
    } catch (...) {
        LOGE("Exception in putair_fm_continue_oauth_step");
        return env->NewStringUTF(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"error\":\"JNI exception\",\"nextState\":\"\",\"nextOption\":null}"
        );
    }
}

JNIEXPORT jboolean JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1cancel_1oauth_1login(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        return putair_fm_cancel_oauth_login() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        LOGE("Exception in putair_fm_cancel_oauth_login");
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_putair_putair_NativeBridge_putair_1fm_1update_1oauth_1client(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring windowId,
    jstring accountName,
    jstring providerType,
    jstring clientId,
    jstring clientSecret
) {
    try {
        const std::string wid = jstringToStdString(env, windowId);
        const std::string acct = jstringToStdString(env, accountName);
        const std::string ptype = jstringToStdString(env, providerType);
        const std::string cid = jstringToStdString(env, clientId);
        const std::string csec = jstringToStdString(env, clientSecret);
        char* res = putair_fm_update_oauth_client(
            wid.c_str(),
            acct.c_str(),
            ptype.c_str(),
            cid.c_str(),
            csec.c_str()
        );
        return rustStringToJstringAndFree(
            env,
            res,
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"JNI error\",\"nextState\":\"\",\"nextOption\":null}"
        );
    } catch (...) {
        LOGE("Exception in putair_fm_update_oauth_client");
        return env->NewStringUTF(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"JNI exception\",\"nextState\":\"\",\"nextOption\":null}"
        );
    }
}

JNIEXPORT void JNICALL
Java_com_putair_putair_NativeBridge_putair_1shutdown(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        putair_shutdown();
        putair::FdStreamer::instance().releaseAll();
        putair::TelemetryEngine::instance().reset();
    } catch (...) {}
}

} // extern "C"
