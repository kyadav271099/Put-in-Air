# =============================================================================
# put in air — Production R8 Full-Mode Surgical Keep Rules
# Covers C++20 JNI (jni_bridge.cpp), Rust FFI, WebView @JavascriptInterface
# (PutAirBridge), Android entry points, and AndroidX WebKit support boundaries.
# =============================================================================

# Aggressive R8 Full-Mode bytecode optimization
-optimizationpasses 5
-allowaccessmodification
-renamesourcefileattribute SourceFile

# Preserve annotations, generic signatures, inner/enclosing metadata, and line tables
# required by R8 Full Mode for @JavascriptInterface, Kotlin coroutines, and diagnostics.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable

# -----------------------------------------------------------------------------
# 1. C++20 JNI & Rust FFI Boundary (`com.putair.putair.NativeBridge`)
# -----------------------------------------------------------------------------
# Preserve NativeBridge class name, Kotlin singleton INSTANCE, every native method,
# and the exact static callback invoked by C++20 `jni_bridge.cpp` via FindClass/GetStaticMethodID.
-keep,includedescriptorclasses class com.putair.putair.NativeBridge {
    public static final com.putair.putair.NativeBridge INSTANCE;
    native <methods>;
    public static void onNativeEvent(java.lang.String);
}

# Safety net: never rename or strip any native method or its descriptor classes anywhere
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# -----------------------------------------------------------------------------
# 2. WebView @JavascriptInterface (`PutAirBridge` for universal_upload_hook.js)
# -----------------------------------------------------------------------------
# Under R8 Full Mode, classes passed to WebView.addJavascriptInterface(...) must
# preserve every @JavascriptInterface method with exact names and parameter types.
-keepclasseswithmembers,includedescriptorclasses class * {
    @android.webkit.JavascriptInterface <methods>;
}

-keepclassmembers,includedescriptorclasses class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Explicitly preserve WebViewHolder's anonymous PutAirBridge implementation(s)
-keep,includedescriptorclasses class com.putair.putair.WebViewHolder$* {
    @android.webkit.JavascriptInterface <methods>;
}

-keep,includedescriptorclasses class com.putair.putair.**PutAirBridge* {
    @android.webkit.JavascriptInterface <methods>;
}

# -----------------------------------------------------------------------------
# 3. Android OS Entry Points, Custom WebView & ViewModel (Surgical Rules)
# -----------------------------------------------------------------------------
-keep class com.putair.putair.PutInAirApp {
    public <init>();
}
-keep class com.putair.putair.MainActivity {
    public <init>();
}
-keep class com.putair.putair.upload.UploadForegroundService {
    public <init>();
}
-keep class com.putair.putair.browser.KeepAliveWebView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.putair.putair.ui.MainViewModel {
    public <init>(android.app.Application);
}

# Preserve enums used in state transitions and Compose rememberSaveable
-keepclassmembers enum com.putair.putair.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# -----------------------------------------------------------------------------
# 4. AndroidX WebKit (Multi-Profile Ephemeral OAuth, ProxyController, Metadata)
# -----------------------------------------------------------------------------
# Chromium WebView APK binds `org.chromium.support_lib_boundary` interfaces via
# dynamic InvocationHandler proxies; keep only the boundary interface signatures
# and the specific androidx.webkit API classes actively used by put in air.
-keep,includedescriptorclasses interface org.chromium.support_lib_boundary.** {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.Profile {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.ProfileStore {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.WebViewCompat {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.WebViewFeature {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.WebSettingsCompat {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.UserAgentMetadata {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.UserAgentMetadata$** {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.ProxyController {
    public <methods>;
}
-keepclassmembers,includedescriptorclasses class androidx.webkit.ProxyConfig {
    public <methods>;
}

# -----------------------------------------------------------------------------
# 5. Clean R8 Full-Mode Suppression for Optional Third-Party JVM References
# -----------------------------------------------------------------------------
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn kotlin.annotations.jvm.**
-dontwarn kotlinx.coroutines.debug.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn okio.**
-dontwarn okhttp3.**
