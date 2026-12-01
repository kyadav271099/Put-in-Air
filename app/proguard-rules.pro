# put in air — R8 / ProGuard rules for C++20 JNI + Rust FFI + WebView JS Bridge

# Preserve JNI native methods and static callback invoked from C++20 TelemetryEngine
-keep class com.putair.putair.NativeBridge {
    native <methods>;
    public static void onNativeEvent(java.lang.String);
}

# Preserve WebView @JavascriptInterface bridge methods
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Preserve AndroidX WebKit ProxyController / DocumentStart hooks
-keep class androidx.webkit.** { *; }
