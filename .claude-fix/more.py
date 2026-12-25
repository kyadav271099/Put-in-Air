def edit(path, old, new):
    t = open(path).read()
    assert t.count(old) == 1, (path, old[:80], t.count(old))
    open(path, 'w').write(t.replace(old, new))
M = 'app/src/main/'
P = M + 'java/com/putair/putair/'
edit(P+'NativeBridge.kt', "                isNativeLoaded = true\n", '''                isNativeLoaded = true
                // Restore Tor before anything in the native core reaches the network.
                if (_torEnabled.value) putair_set_tor_mode(true, "127.0.0.1", 9050)
''')
edit(P+'PutInAirApp.kt', "        super.onCreate()\n        // Keep", '''        super.onCreate()
        // One tiny preference read; it must happen before any WebView is created.
        NativeBridge.restoreTorPreference(this)
        // Keep''')
edit(P+'PutInAirApp.kt', '"socks5://127.0.0.1:9050"', '"socks5h://127.0.0.1:9050"')
U = P+'UploadScreen.kt'
edit(U, "filled.VerifiedUser\n", "filled.Info\n")
edit(U, "Icons.Default.VerifiedUser", "Icons.Default.Info")
edit(U, 'text = "SHA-256 ${', 'text = "Local SHA-256 ${')
edit(M+'AndroidManifest.xml', 'android:allowBackup="true"', 'android:allowBackup="false"')
edit(M+'assets/universal_upload_hook.js', "isCloudStorageUploadUrl(absUrl) || hasFreshPickedFile())) {",
     "isCloudStorageUploadUrl(absUrl) || hasFreshPickedFile() ||\n                  !canHandOff(absUrl, !!xhr.withCredentials))) {")
edit('app/build.gradle.kts', 'versionCode = 2\n', 'versionCode = 3\n')
edit('app/build.gradle.kts', 'versionName = "2.0.0-native"', 'versionName = "2.0.1-native"')

C = M + 'cpp/jni_bridge.cpp'
s = open(C).read()
a = s.index('std::string jstringToStdString(JNIEnv* env, jstring jstr) {')
b = s.index('\n}\n', a) + 3
s = s[:a] + r'''std::string jstringToStdString(JNIEnv* env, jstring jstr) {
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
''' + s[b:]
open(C, 'w').write(s)
