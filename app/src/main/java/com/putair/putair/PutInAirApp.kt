package com.putair.putair

import android.app.Application
import com.putair.putair.data.AppDatabase
import com.putair.putair.data.UploadRepository
import com.putair.putair.inspector.UploadInspectorAndFixer
import com.putair.putair.tor.OrbotProxyManager
import com.putair.putair.upload.UploadEngine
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

    val database: AppDatabase by lazy {
        AppDatabase.getInstance(applicationContext)
    }

    val orbotProxyManager: OrbotProxyManager by lazy {
        OrbotProxyManager(applicationContext)
    }

    val uploadRepository: UploadRepository by lazy {
        UploadRepository(database.uploadDao())
    }

    val uploadInspector: UploadInspectorAndFixer by lazy {
        UploadInspectorAndFixer(applicationContext, uploadRepository, orbotProxyManager)
    }

    val uploadEngine: UploadEngine by lazy {
        UploadEngine(applicationContext, uploadRepository, orbotProxyManager, uploadInspector)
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

    fun isWebViewRetained(): Boolean = webViewHolder.isCreated()

    fun keepWebViewAliveForUpload(active: Boolean) {
        if (webViewHolder.isCreated()) {
            webViewHolder.setBackgroundKeepAlive(active)
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        NativeBridge.shutdown()
    }
}
