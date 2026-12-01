package com.putair.putair

import android.app.Application
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Minimal Application shell engineered for <16ms cold start.
 * Performs zero I/O or library loading in onCreate(); defers native Rust/C++20
 * initialization to Dispatchers.IO right after the first Compose frame renders.
 */
class PutInAirApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Single retained Chromium WebView across tab switches (zero flicker, zero reload)
    @Volatile
    var retainedWebView: WebView? = null

    override fun onCreate() {
        super.onCreate()
        // Intentionally empty on main thread for ultra-fast cold start
    }

    fun warmUpNativeAsync() {
        appScope.launch {
            NativeBridge.initOnIo(applicationContext)
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        NativeBridge.shutdown()
    }
}
