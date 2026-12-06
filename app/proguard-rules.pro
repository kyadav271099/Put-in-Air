# =============================================================================
# put in air — Production R8 Full-Mode Rules
# Covers C++20 JNI (jni_bridge.cpp), Rust FFI, WebView @JavascriptInterface
# (PutAirBridge), Foreground Service, KeepAliveWebView, and AndroidX WebKit.
# =============================================================================

# Aggressive R8 bytecode optimization
-optimizationpasses 5
-allowaccessmodification
-renamesourcefileattribute SourceFile

# Preserve annotations, generic signatures, inner/enclosing class metadata, and line tables
# Required by R8 Full Mode for @JavascriptInterface, Kotlin coroutines, and crash reporting.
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
# Under R8 Full Mode, anonymous inner classes passed to WebView.addJavascriptInterface(...)
# must keep both the class (as public/accessible) AND every @JavascriptInterface method
# with exact names and descriptor types.
-keep class android.webkit.JavascriptInterface { *; }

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

-keep class com.putair.putair.**PutAirBridge* { *; }

# -----------------------------------------------------------------------------
# 3. Android OS Entry Points, Custom WebView & Lifecycle Classes
# -----------------------------------------------------------------------------
-keep class com.putair.putair.PutInAirApp { *; }
-keep class com.putair.putair.MainActivity { *; }
-keep class com.putair.putair.upload.UploadForegroundService { *; }
-keep class com.putair.putair.browser.KeepAliveWebView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <methods>;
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
-keep class androidx.webkit.** { *; }
-keep class androidx.webkit.Profile { *; }
-keep class androidx.webkit.ProfileStore { *; }
-keep class androidx.webkit.WebViewCompat { *; }
-keep class androidx.webkit.WebViewFeature { *; }
-keep class org.chromium.support_lib_boundary.** { *; }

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
