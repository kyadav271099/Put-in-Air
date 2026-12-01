#include "putair_native.h"

#include <android/log.h>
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

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

jstring rustStringToJstringAndFree(JNIEnv* env, char* rustPtr) {
    if (rustPtr == nullptr) {
        return env->NewStringUTF("{}");
    }
    jstring result = env->NewStringUTF(rustPtr);
    rust_putair_free_string(rustPtr);
    return result;
}

void dispatchJsonToKotlin(const std::string& json) {
    JavaVM* vm = g_vm;
    jclass bridgeCls = g_bridgeClass;
    jmethodID methodId = g_onNativeEventMethod;
    if (vm == nullptr || bridgeCls == nullptr || methodId == nullptr) {
        return;
    }

    JNIEnv* env = nullptr;
    bool attached = false;
    const jint envStatus = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (envStatus == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
            return;
        }
        attached = true;
    } else if (envStatus != JNI_OK || env == nullptr) {
        return;
    }

    jstring payload = env->NewStringUTF(json.c_str());
    if (payload != nullptr) {
        env->CallStaticVoidMethod(bridgeCls, methodId, payload);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(payload);
    }

    if (attached) {
        vm->DetachCurrentThread();
    }
}

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    LOGI("libputair_cpp.so loaded (C++20 + Rust FFI ready)");
    return JNI_VERSION_1_6;
}

extern "C" {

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
                jclass localCls = env->FindClass("com/putair/putair/NativeBridge");
                if (localCls != nullptr) {
                    g_bridgeClass = reinterpret_cast<jclass>(env->NewGlobalRef(localCls));
                    g_onNativeEventMethod = env->GetStaticMethodID(
                        g_bridgeClass,
                        "onNativeEvent",
                        "(Ljava/lang/String;)V"
                    );
                    env->DeleteLocalRef(localCls);
                }
            }
        }

        putair::TelemetryEngine::instance().setDispatcher(dispatchJsonToKotlin);

        const std::string db = jstringToStdString(env, dbPath);
        const std::string adblock = jstringToStdString(env, adblockDir);
        const int32_t rc = rust_putair_init(
            db.c_str(),
            adblock.c_str(),
            putair::putair_cpp_rust_event_cb,
            putair::putair_cpp_fd_read,
            putair::putair_cpp_fd_close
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
        char* resp = rust_putair_start_upload(req.c_str(), nativeFd);
        return rustStringToJstringAndFree(env, resp);
    } catch (...) {
        LOGE("Exception in putair_start_upload");
        return env->NewStringUTF("{\"error\":\"Native JNI exception\"}");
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
        return static_cast<jint>(rust_putair_control_upload(id.c_str(), static_cast<int32_t>(action)));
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
        return static_cast<jint>(rust_putair_resume_after_captcha(id.c_str(), cookies.c_str()));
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
        return static_cast<jint>(rust_putair_set_tor_mode(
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
        char* res = rust_putair_adblock_check(u.c_str(), s.c_str(), rt.c_str());
        return rustStringToJstringAndFree(env, res);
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
        char* res = rust_putair_adblock_cosmetic(u.c_str());
        return rustStringToJstringAndFree(env, res);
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
        return static_cast<jint>(rust_putair_update_adblock_lists(force == JNI_TRUE ? 1 : 0));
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
        return static_cast<jint>(rust_putair_set_site_adblock(h.c_str(), enabled == JNI_TRUE ? 1 : 0));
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
        return rust_putair_is_site_adblock_enabled(h.c_str()) != 0 ? JNI_TRUE : JNI_FALSE;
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
        char* res = rust_putair_get_all_site_adblock_json();
        return rustStringToJstringAndFree(env, res);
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
        char* res = rust_putair_get_favorites_json();
        return rustStringToJstringAndFree(env, res);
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
        char* res = rust_putair_upsert_favorite(
            idS.c_str(),
            titleS.c_str(),
            urlS.c_str(),
            iconS.c_str(),
            static_cast<int32_t>(position)
        );
        return rustStringToJstringAndFree(env, res);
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
        return static_cast<jint>(rust_putair_delete_favorite(idS.c_str()));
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
        return static_cast<jint>(rust_putair_fetch_favicon_async(fid.c_str(), u.c_str(), dst.c_str()));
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
        char* res = rust_putair_get_history_json(section.c_str());
        return rustStringToJstringAndFree(env, res);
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
        return static_cast<jint>(rust_putair_delete_history(id.c_str()));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT void JNICALL
Java_com_putair_putair_NativeBridge_putair_1shutdown(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    try {
        rust_putair_shutdown();
        putair::FdStreamer::instance().releaseAll();
        putair::TelemetryEngine::instance().reset();
    } catch (...) {}
}

} // extern "C"
