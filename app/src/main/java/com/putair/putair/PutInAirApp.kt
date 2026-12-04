package com.putair.putair

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class PutInAirApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeWarmupStarted = AtomicBoolean(false)

    val webViewHolder: WebViewHolder by lazy {
        WebViewHolder(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()
        // Keep Application.onCreate() strictly <16ms; native init is deferred to warmUpNativeAsync().
    }

    fun warmUpNativeAsync() {
        if (!nativeWarmupStarted.compareAndSet(false, true)) return
        appScope.launch {
            NativeBridge.initOnIo(applicationContext)
        }
    }

    fun isWebViewRetained(): Boolean = webViewHolder.isCreated() || webViewHolder.hasParkedSessions()

    fun keepWebViewAliveForUpload(active: Boolean) {
        if (isWebViewRetained()) {
            webViewHolder.setBackgroundKeepAlive(active)
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        NativeBridge.shutdown()
    }
}
