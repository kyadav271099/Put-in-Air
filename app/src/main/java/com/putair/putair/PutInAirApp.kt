package com.putair.putair

import android.app.Application
import android.webkit.WebView
import com.putair.putair.data.AppDatabase
import com.putair.putair.data.UploadRepository
import com.putair.putair.engine.UploadEngine
import com.putair.putair.tor.OrbotProxyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PutInAirApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var retainedWebView: WebView? = null

    val database: AppDatabase by lazy {
        AppDatabase.getInstance(applicationContext)
    }

    val orbotProxyManager: OrbotProxyManager by lazy {
        OrbotProxyManager(applicationContext)
    }

    val uploadRepository: UploadRepository by lazy {
        UploadRepository(database.uploadDao())
    }

    val uploadEngine: UploadEngine by lazy {
        UploadEngine(applicationContext, uploadRepository, orbotProxyManager)
    }

    override fun onCreate() {
        super.onCreate()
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
