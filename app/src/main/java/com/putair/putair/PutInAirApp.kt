package com.putair.putair

import android.app.Activity
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

class PutInAirApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeWarmupStarted = AtomicBoolean(false)

    @Volatile
    private var resumedActivityRef: WeakReference<Activity>? = null

    private val _webViewHolder = lazy {
        // Pages' uploads are sent by the native engine, which needs the browser's User-Agent.
        // Read it here, when the browser engine is about to start anyway, not at app launch.
        runCatching {
            android.system.Os.setenv("PUTAIR_USER_AGENT", browserUserAgent(), true)
        }
        WebViewHolder(applicationContext).also { showUploadResultPages(it) }
    }

    val webViewHolder: WebViewHolder
        get() = _webViewHolder.value

    override fun onCreate() {
        super.onCreate()
        // One tiny preference read; it must happen before any WebView is created.
        NativeBridge.restoreTorPreference(this)
        // Keep Application.onCreate() strictly <16ms; native init is deferred to warmUpNativeAsync().
    }

    fun warmUpNativeAsync() {
        if (!nativeWarmupStarted.compareAndSet(false, true)) return
        appScope.launch {
            WebViewHolder.preloadJsAssets(applicationContext)
            NativeBridge.initOnIo(applicationContext)
            val fmConfigDir = File(applicationContext.filesDir, "rclone").apply { mkdirs() }.absolutePath
            val fmCacheDir = File(applicationContext.cacheDir, "rclone").apply { mkdirs() }.absolutePath
            val proxyUrl = if (NativeBridge.torEnabled.value) "socks5h://127.0.0.1:9050" else ""
            NativeBridge.fmInit(fmConfigDir, fmCacheDir, proxyUrl)
        }
    }

    private fun showUploadResultPages(holder: WebViewHolder) {
        appScope.launch(Dispatchers.Main) {
            NativeBridge.jsReplayEvents.collect { event ->
                runCatching { showResultPage(holder, event.webviewId, event.rawJson) }
            }
        }
    }

    /**
     * A browser shows the page that answers a form upload. When the native engine sends the
     * upload instead, the tab has to be taken to that page.
     */
    private fun showResultPage(holder: WebViewHolder, webviewId: String, rawJson: String) {
        val reply = JSONObject(rawJson)
        if (reply.optString("event") != "complete" || reply.optInt("status") !in 200..299) return
        val headers = reply.optJSONObject("headers") ?: return
        if (!headers.optString("content-type").startsWith("text/html", ignoreCase = true)) return
        val resultUrl = reply.optString("responseUrl")
        val webView = (listOfNotNull(holder.activeWebView.value) + holder.parkedWebViews.value)
            .firstOrNull { it.webviewId == webviewId }?.webView ?: return
        // Stay within the site, and leave the tab alone if the user has already moved on.
        val origin = UploadOriginPolicy.originOf(resultUrl) ?: return
        val formPage = headers.optString("x-putair-page").substringBefore('#')
        if (UploadOriginPolicy.originOf(webView.url) != origin) return
        if (webView.url.orEmpty().substringBefore('#') != formPage) return

        headers.optString("set-cookie").split('\n').filter { it.isNotBlank() }
            .forEach { android.webkit.CookieManager.getInstance().setCookie(resultUrl, it) }
        val body = reply.optString("body")
        if (headers.optString("x-putair-redirected") == "1") {
            webView.loadUrl(resultUrl)
        } else if (body.trimStart().startsWith("<!doctype", ignoreCase = true) ||
            body.trimStart().startsWith("<html", ignoreCase = true)
        ) {
            webView.loadDataWithBaseURL(resultUrl, body, "text/html", "UTF-8", resultUrl)
        }
    }

    /** Same cleanup as the in-app browser applies for its mobile identity. */
    private fun browserUserAgent(): String =
        android.webkit.WebSettings.getDefaultUserAgent(applicationContext)
            .replace(Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()

    fun currentResumedActivity(): Activity? =
        resumedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    /**
     * Zero-blocking lifecycle hook called from `MainActivity.onResume()`.
     * Swaps the active foreground `KeepAliveWebView`'s `MutableContextWrapper.baseContext`
     * to `activity` ONLY if a WebView already exists, avoiding cold-start jank.
     */
    fun onActivityResumed(activity: Activity) {
        resumedActivityRef = WeakReference(activity)
        if (_webViewHolder.isInitialized()) {
            _webViewHolder.value.attachActivityContext(activity)
            if (isWebViewRetained()) {
                _webViewHolder.value.ensureActiveForBackgroundUpload()
            }
        }
    }

    /**
     * Zero-blocking lifecycle hook called from `MainActivity.onStop()`.
     * Swaps all live `KeepAliveWebView` `MutableContextWrapper.baseContext` references back to
     * `applicationContext` WITHOUT detaching or pausing them so Android 17 `wm_on_stop_called`
     * never freezes active or parked JS/WebWorker upload sessions.
     */
    fun onActivityStopped(activity: Activity) {
        if (resumedActivityRef?.get() === activity) {
            resumedActivityRef = null
        }
        if (_webViewHolder.isInitialized()) {
            _webViewHolder.value.detachActivityContext(activity)
        }
    }

    fun isWebViewRetained(): Boolean =
        _webViewHolder.isInitialized() &&
            (_webViewHolder.value.isCreated() || _webViewHolder.value.hasParkedSessions())

    fun keepWebViewAliveForUpload(active: Boolean) {
        if (isWebViewRetained()) {
            _webViewHolder.value.setBackgroundKeepAlive(active)
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        NativeBridge.shutdown()
    }
}
