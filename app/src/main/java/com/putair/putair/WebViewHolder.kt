package com.putair.putair

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Immutable
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.putair.putair.browser.KeepAliveWebView
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class BrowserUiState(
    val currentUrl: String = "",
    val pageTitle: String = "",
    val currentHost: String = "",
    val activeWebViewId: String = "",
    val isOnHomeScreen: Boolean = true,
    val isLoading: Boolean = false,
    val progress: Int = 100,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val siteAdblockEnabled: Boolean = true,
    val desktopMode: Boolean = false
)

/**
 * Represents a single Chromium [WebView] tracked by [WebViewHolder] and
 * [BackgroundUploadWebViewPool], tagged with a unique `webviewId` injected into JS as
 * `window.__putairWebViewId`.
 */
class ManagedWebView(
    val webviewId: String,
    val webView: KeepAliveWebView,
    @Volatile var currentHost: String = "",
    @Volatile var lastObservedUrl: String = "",
    @Volatile var parkedAtMs: Long = 0L,
    @Volatile var lastActivityMs: Long = System.currentTimeMillis()
)

private data class RegisteredFile(
    val token: String,
    val pickedFileId: String,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val lastModified: Long,
    val webviewId: String = "",
    val originHost: String = ""
)

private data class PageRequest(
    val pageOrigin: String,
    val targetUrl: String,
    val sentCookies: Boolean
)

private data class BlobTempSession(
    val file: File,
    val output: OutputStream,
    val fileName: String,
    val mimeType: String
)

/**
 * Retains the foreground Chromium [WebView] AND manages `BackgroundUploadWebViewPool`:
 * - Every `WebView` gets a unique `webviewId` injected at `DOCUMENT_START` (`window.__putairWebViewId`).
 * - When navigating to a new host (or Home/Favorite) while `NativeBridge.isJsSessionActive(activeWebViewId)`
 *   is true, the active `WebView` is parked into `parkedWebViews` (capped at 2 concurrent instances,
 *   mounted in a persistent window-attached `Box` at `zIndex(-1f)` with `View.VISIBLE`,
 *   `alpha = 0.01f`, `RENDERER_PRIORITY_IMPORTANT`, `onResume()`, and `resumeTimers()` active)
 *   and a fresh foreground `WebView` is swapped in immediately.
 * - Full-file native Rust `fd` uploads run decoupled in Rust, so navigating away without an active
 *   JS chunker simply reuses the current `WebView` without parking.
 * - Automatically destroys parked `WebView` instances on `WEBVIEW_SESSION_DONE(webviewId)` from Rust
 *   or after a 5-minute idle safety timeout so zero memory leaks remain on Android 17.
 */
class WebViewHolder(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pageRequests = ConcurrentHashMap<String, PageRequest>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastPulseElapsedMs: Long = 0L

    private val pulseRunnable = Runnable {
        _activeWebView.value?.webView?.let { wv ->
            wv.keepAliveActive = true
            wv.pulseKeepAlive()
        }
        _parkedWebViews.value.forEach { parked ->
            parked.webView.keepAliveActive = true
            parked.webView.pulseKeepAlive()
        }
    }

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _activeWebView = MutableStateFlow<ManagedWebView?>(null)
    val activeWebView: StateFlow<ManagedWebView?> = _activeWebView.asStateFlow()

    private val _parkedWebViews = MutableStateFlow<List<ManagedWebView>>(emptyList())
    val parkedWebViews: StateFlow<List<ManagedWebView>> = _parkedWebViews.asStateFlow()

    /**
     * Single unified list of every live WebView (parked + active foreground) rendered inside
     * ONE persistent window-attached Compose Box keyed by `webviewId`.
     * Parking a WebView NEVER removes it from its parent ViewGroup and NEVER fires
     * `onDetachedFromWindow()`, preventing Chromium from suspending JS/WebWorkers.
     */
    private val _allLiveWebViews = MutableStateFlow<List<ManagedWebView>>(emptyList())
    val allLiveWebViews: StateFlow<List<ManagedWebView>> = _allLiveWebViews.asStateFlow()

    private val _poolNotice = MutableStateFlow<String?>(null)
    val poolNotice: StateFlow<String?> = _poolNotice.asStateFlow()

    val webViewInstance: WebView?
        get() = _activeWebView.value?.webView

    @Volatile
    var currentFaviconBitmap: Bitmap? = null
        private set

    @Volatile
    private var fileChooserDelegate: ((ValueCallback<Array<Uri>>) -> Boolean)? = null

    @Volatile
    private var lastFileChooserWebViewId: String? = null

    @Volatile
    private var cameFromHome: Boolean = true

    @Volatile
    private var captchaBaselineCookieHash: Int? = null

    @Volatile
    private var isBrowserTabVisible: Boolean = false

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    private val selectedFiles = ConcurrentHashMap<String, RegisteredFile>()
    private val blobTempFiles = ConcurrentHashMap<String, File>()
    private val blobSessions = ConcurrentHashMap<String, BlobTempSession>()
    private val pendingFileChooserWebViewByCallback = ConcurrentHashMap<Int, String>()
    private val loggedObservedSessions = ConcurrentHashMap.newKeySet<String>()
    private val serviceWorkerClientInstalled = AtomicBoolean(false)

    init {
        // Purge any orphaned blob temp files from previous crashed runs off the main thread
        ioScope.launch {
            runCatching {
                val blobDir = File(appContext.cacheDir, "putair_blobs")
                if (blobDir.isDirectory) {
                    blobDir.listFiles()?.forEach { it.delete() }
                }
            }
        }
        // Observe Tor toggle dynamically and update WebView ProxyController immediately
        scope.launch {
            NativeBridge.torEnabled.collect { enabled ->
                applyProxyOverride(enabled)
            }
        }
        // Replay Rust/C++20 upload progress & real HTTP responses to the EXACT originating WebView
        scope.launch {
            NativeBridge.jsReplayEvents.collect { ev ->
                val key = "${ev.webviewId}|${ev.requestId}"
                val request = pageRequests[key] ?: return@collect
                val target = findManagedWebViewById(ev.webviewId) ?: return@collect
                val reply = replyForPage(key, ev.rawJson, request) ?: return@collect
                target.lastActivityMs = System.currentTimeMillis()
                val js = "window.__putAirNativeCallback && window.__putAirNativeCallback($reply);"
                target.webView.post {
                    // The tab may have moved to another site since it asked.
                    if (UploadOriginPolicy.originOf(target.webView.url) == request.pageOrigin) {
                        runCatching { target.webView.evaluateJavascript(js, null) }
                    }
                }
            }
        }
        // Immediately clear JS picked-file state and destroy parked background WebViews once Rust reports WEBVIEW_SESSION_DONE
        scope.launch {
            NativeBridge.webviewSessionDoneEvents.collect { doneWebViewId ->
                findManagedWebViewById(doneWebViewId)?.webView?.let { wv ->
                    wv.post {
                        runCatching {
                            wv.evaluateJavascript(
                                "if(typeof window.__putairClearPickedFile==='function'){window.__putairClearPickedFile();}else{window.__putairPickedFile=null;window.__putairPickedFiles=null;}",
                                null
                            )
                        }
                    }
                }
                reclaimParkedWebView(doneWebViewId)
            }
        }
        // 5-minute idle safety janitor guaranteeing parked WebViews never leak RAM
        scope.launch {
            while (isActive) {
                delay(JANITOR_SWEEP_INTERVAL_MS)
                sweepIdleParkedWebViews()
            }
        }
        // Snapshot cookie fingerprint off the main thread whenever a CAPTCHA challenge pauses an upload
        scope.launch {
            NativeBridge.activeCaptcha.collect { challenge ->
                if (challenge == null) {
                    captchaBaselineCookieHash = null
                } else {
                    ioScope.launch {
                        captchaBaselineCookieHash = runCatching {
                            CookieManager.getInstance().getCookie(challenge.hostUrl)?.hashCode() ?: 0
                        }.getOrDefault(0)
                    }
                }
            }
        }
        // Refresh current site's AdBlock UI badge when user flips per-site toggle
        scope.launch {
            NativeBridge.siteAdblockVersion.collect {
                val host = _uiState.value.currentHost
                if (host.isNotEmpty()) {
                    val enabled = NativeBridge.isSiteAdblockEnabled(host)
                    _uiState.update { it.copy(siteAdblockEnabled = enabled) }
                }
            }
        }
        // Automatically toggle KeepAliveWebView.keepAliveActive while any upload/JS session is running,
        // and reset to false the moment all uploads finish so normal battery saving resumes.
        scope.launch {
            combine(
                NativeBridge.uploads,
                NativeBridge.webUploadActiveCount,
                _parkedWebViews
            ) { list, webActiveCount, parked ->
                list.any { it.status == "ACTIVE" } || webActiveCount > 0 || parked.isNotEmpty()
            }.distinctUntilChanged().collect { shouldKeepAlive ->
                setBackgroundKeepAlive(shouldKeepAlive)
            }
        }
    }

    fun isCreated(): Boolean = _activeWebView.value != null

    fun hasParkedSessions(): Boolean = _parkedWebViews.value.isNotEmpty()

    fun parkedCount(): Int = _parkedWebViews.value.size

    fun attachedParkedWebViewCount(): Int =
        _parkedWebViews.value.count { it.webView.isAttachedToWindow }

    /**
     * Ensures every parked background [KeepAliveWebView] remains `keepAliveActive = true`,
     * decoupled to `applicationContext`, `View.VISIBLE`, `RENDERER_PRIORITY_IMPORTANT`, and
     * actively resumed after `MainActivity` recreation so ongoing uploads never stall.
     */
    fun resumeAllParkedWebViews() {
        mainHandler.post {
            _parkedWebViews.value.forEach { parked ->
                parked.webView.keepAliveActive = true
                parked.webView.detachToApplicationContext(appContext)
                applyImportantRendererPriority(parked.webView)
                resumeWebViewSafe(parked.webView)
                parked.webView.pulseKeepAlive()
            }
            if (_parkedWebViews.value.isNotEmpty()) {
                syncAllLiveWebViews()
            }
        }
    }

    fun dismissPoolNotice() {
        _poolNotice.value = null
    }

    fun setFileChooserDelegate(delegate: ((ValueCallback<Array<Uri>>) -> Boolean)?) {
        fileChooserDelegate = delegate
    }

    /**
     * Swaps the active foreground [KeepAliveWebView]'s [MutableContextWrapper.baseContext] to the
     * resumed [Activity] so file pickers and dialogs work while interactive. Parked background
     * WebViews remain strictly bound to `applicationContext`.
     */
    fun attachActivityContext(activity: Activity) {
        currentActivityRef = WeakReference(activity)
        mainHandler.post {
            _activeWebView.value?.webView?.attachActivityContext(activity)
        }
    }

    /**
     * Decouples EVERY live [KeepAliveWebView] back to `applicationContext` when `MainActivity`
     * stops (`wm_on_stop_called`) WITHOUT detaching, pausing, or competing with the Home-screen
     * exit animation frame.
     */
    fun detachActivityContext(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
            currentActivityRef = null
        }
        mainHandler.postDelayed({
            if (currentActivityRef?.get() != null) return@postDelayed
            _activeWebView.value?.webView?.detachToApplicationContext(appContext)
            _parkedWebViews.value.forEach { parked ->
                parked.webView.detachToApplicationContext(appContext)
            }
        }, 150L)
    }

    /**
     * Tracks whether the foreground Browser WebView surface is visible so it stays
     * `View.VISIBLE` (never throttled by Chromium) while ignoring touches when obscured.
     */
    fun setBrowserTabVisible(visible: Boolean) {
        isBrowserTabVisible = visible
        if (visible) {
            ensureActiveForBackgroundUpload()
        }
    }

    fun registerPickedUris(uris: List<Uri>) {
        onFileChooserResult(uris, null)
    }

    /**
     * Offloads `takePersistableUriPermission` and `ContentResolver` metadata queries strictly to
     * `Dispatchers.IO` (zero main-thread blocking), registers the picked file(s) in Rust via
     * `NativeBridge.registerPickedFile`, injects `window.__putairPickedFile` into the EXACT
     * `KeepAliveWebView` that opened the file chooser, and ONLY THEN delivers `uris` to
     * Chromium's `ValueCallback` so immediate `change`-triggered uploads always see `pickedFileId`.
     */
    fun onFileChooserResult(uris: List<Uri>, callback: ValueCallback<Array<Uri>>?) {
        val cbKey = callback?.let { System.identityHashCode(it) }
        val boundWvid = cbKey?.let { pendingFileChooserWebViewByCallback.remove(it) }
        if (uris.isEmpty()) {
            mainHandler.post { runCatching { callback?.onReceiveValue(null) } }
            return
        }
        val targetWvid = boundWvid?.takeIf { it.isNotBlank() }
            ?: lastFileChooserWebViewId?.takeIf { it.isNotBlank() }
            ?: _activeWebView.value?.webviewId.orEmpty()

        val originHost = findManagedWebViewById(targetWvid)?.let { managed ->
            managed.currentHost.ifBlank { NativeBridge.normalizeHost(managed.lastObservedUrl) }
        }.orEmpty()

        ioScope.launch {
            if (originHost.isNotEmpty()) {
                NativeBridge.setWebViewHost(targetWvid, originHost)
            }
            val metas = ArrayList<RegisteredFile>(uris.size)
            for (uri in uris) {
                runCatching {
                    appContext.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val meta = runCatching { queryUriMeta(uri) }.getOrNull()
                    ?.copy(webviewId = targetWvid, originHost = originHost) ?: continue
                selectedFiles[meta.token] = meta
                metas.add(meta)
                NativeBridge.registerPickedFile(
                    webviewId = targetWvid,
                    pickedFileId = meta.pickedFileId,
                    fileName = meta.displayName,
                    fileSizeBytes = meta.sizeBytes
                )
                Log.i(
                    UPLOAD_LOG_TAG,
                    "file_picked wvid=$targetWvid pickedFileId=${meta.pickedFileId} name=${meta.displayName} size=${meta.sizeBytes} mime=${meta.mimeType}"
                )
            }

            val injectJs = if (metas.isNotEmpty()) {
                val nowMs = System.currentTimeMillis()
                val arr = JSONArray()
                for (m in metas) {
                    arr.put(
                        JSONObject()
                            .put("id", m.pickedFileId)
                            .put("name", m.displayName)
                            .put("size", m.sizeBytes)
                            .put("mime", m.mimeType)
                            .put("type", m.mimeType)
                            .put("token", m.token)
                            .put("ts", nowMs)
                    )
                }
                val primary = arr.getJSONObject(0)
                "(function(){try{" +
                    "window.__putairPickedFile=$primary;" +
                    "window.__putairPickedFiles=$arr;" +
                    "if(typeof window.__putairOnOsFilePicked==='function'){" +
                    "window.__putairOnOsFilePicked(window.__putairPickedFiles);" +
                    "}" +
                    "}catch(_){}})();"
            } else {
                null
            }

            mainHandler.post {
                var delivered = false
                fun deliverOnce() {
                    if (delivered) return
                    delivered = true
                    runCatching { callback?.onReceiveValue(uris.toTypedArray()) }
                }

                val targetWv = findManagedWebViewById(targetWvid)?.webView
                    ?: _activeWebView.value?.webView
                if (injectJs != null && targetWv != null) {
                    // Deliver uris immediately after evaluateJavascript completes so
                    // window.__putairPickedFile is guaranteed populated before the DOM change event.
                    mainHandler.postDelayed({ deliverOnce() }, 150L)
                    runCatching {
                        targetWv.evaluateJavascript(injectJs) { deliverOnce() }
                    }.onFailure {
                        deliverOnce()
                    }
                } else {
                    deliverOnce()
                }
            }
        }
    }

    fun getOrCreateManagedWebView(): ManagedWebView {
        _activeWebView.value?.let { return it }
        return createAndActivateFreshWebView()
    }

    fun getOrCreateWebView(): WebView = getOrCreateManagedWebView().webView

    /**
     * Zero-interruption navigation:
     * - Checks `NativeBridge.isJsSessionActive(activeWebViewId)` before leaving the current host.
     * - If true, parks the active WebView into `BackgroundUploadWebViewPool` (kept alive in a
     *   hidden non-interactive Box in `MainActivity.kt`) and immediately swaps in a fresh
     *   foreground WebView for the new website.
     * - If false (including full-file Rust `fd` uploads already decoupled from JS), reuses the
     *   current WebView seamlessly.
     */
    fun openUrl(rawUrl: String) {
        val clean = sanitizeBrowserUrl(rawUrl)
        val targetHost = NativeBridge.normalizeHost(clean)
        val current = _activeWebView.value

        // Synchronously check Rust BEFORE calling loadUrl so an active JS upload is NEVER killed
        val hasActiveJs = current != null && NativeBridge.isJsSessionActive(current.webviewId)
        val isDifferentHost = current != null &&
            (current.currentHost.isEmpty() || !current.currentHost.equals(targetHost, ignoreCase = true))
        val isDifferentUrl = current != null &&
            (current.lastObservedUrl.isEmpty() || !current.lastObservedUrl.equals(clean, ignoreCase = true))

        val targetManaged = if (hasActiveJs && (isDifferentHost || isDifferentUrl) && current != null) {
            parkAndSwapForegroundWebView(current)
        } else {
            if (!hasActiveJs && isDifferentHost && current != null) {
                val clearedWvid = current.webviewId
                ioScope.launch { NativeBridge.clearPickedFile(clearedWvid) }
                runCatching {
                    current.webView.evaluateJavascript(
                        "if(typeof window.__putairClearPickedFile==='function'){window.__putairClearPickedFile();}else{window.__putairPickedFile=null;window.__putairPickedFiles=null;}",
                        null
                    )
                }
            }
            getOrCreateManagedWebView()
        }

        val wv = targetManaged.webView
        if (_uiState.value.isOnHomeScreen) {
            cameFromHome = true
        }
        targetManaged.currentHost = targetHost
        targetManaged.lastObservedUrl = clean
        targetManaged.lastActivityMs = System.currentTimeMillis()
        if (targetHost.isNotEmpty()) {
            val boundId = targetManaged.webviewId
            ioScope.launch { NativeBridge.setWebViewHost(boundId, targetHost) }
        }
        currentFaviconBitmap = null

        _uiState.update {
            it.copy(
                currentUrl = clean,
                currentHost = targetHost,
                activeWebViewId = targetManaged.webviewId,
                isOnHomeScreen = false,
                isLoading = true,
                progress = 10,
                canGoBack = wv.canGoBack() || cameFromHome,
                canGoForward = wv.canGoForward(),
                siteAdblockEnabled = NativeBridge.isSiteAdblockEnabled(targetHost)
            )
        }
        wv.loadUrl(clean)
    }

    /**
     * Navigates to the Speed Dial Home Screen. If the current WebView has an active JS-chunked
     * upload, parks it immediately into `BackgroundUploadWebViewPool` and prepares a clean
     * foreground WebView so opening any favorite starts cleanly with zero upload interruption.
     */
    fun openHome() {
        val current = _activeWebView.value
        val activeAfter = if (current != null && NativeBridge.isJsSessionActive(current.webviewId)) {
            parkAndSwapForegroundWebView(current)
        } else {
            current
        }
        val wv = activeAfter?.webView
        currentFaviconBitmap = null
        _uiState.update {
            it.copy(
                activeWebViewId = activeAfter?.webviewId.orEmpty(),
                isOnHomeScreen = true,
                isLoading = false,
                progress = 100,
                canGoBack = false,
                canGoForward = wv != null && hasRealCurrentPage(wv)
            )
        }
    }

    fun goBack(): Boolean {
        val state = _uiState.value
        if (state.isOnHomeScreen) return false

        val managed = _activeWebView.value
        val wv = managed?.webView
        if (wv != null && canGoBackToRealPage(wv)) {
            if (NativeBridge.isJsSessionActive(managed.webviewId)) {
                val list = wv.copyBackForwardList()
                val prevUrl = list.getItemAtIndex(list.currentIndex - 1)?.url.orEmpty()
                val prevHost = NativeBridge.normalizeHost(prevUrl)
                if (prevUrl.startsWith("http") &&
                    prevHost.isNotEmpty() &&
                    !prevHost.equals(managed.currentHost, ignoreCase = true)
                ) {
                    openUrl(prevUrl)
                    return true
                }
            }
            wv.goBack()
            syncNavigationState(managed, wv.url)
            return true
        }

        if (cameFromHome) {
            openHome()
            return true
        }
        return false
    }

    fun goForward(): Boolean {
        val state = _uiState.value
        val managed = _activeWebView.value ?: return false
        val wv = managed.webView

        if (state.isOnHomeScreen && hasRealCurrentPage(wv)) {
            val url = wv.url.orEmpty()
            val host = NativeBridge.normalizeHost(url)
            managed.currentHost = host
            managed.lastObservedUrl = url
            _uiState.update {
                it.copy(
                    isOnHomeScreen = false,
                    currentUrl = url,
                    currentHost = host,
                    activeWebViewId = managed.webviewId,
                    canGoBack = canGoBackToRealPage(wv) || cameFromHome,
                    canGoForward = wv.canGoForward(),
                    siteAdblockEnabled = NativeBridge.isSiteAdblockEnabled(host)
                )
            }
            return true
        }

        if (wv.canGoForward()) {
            wv.goForward()
            syncNavigationState(managed, wv.url)
            return true
        }
        return false
    }

    fun reloadOrStop() {
        val wv = webViewInstance ?: return
        if (_uiState.value.isOnHomeScreen) return
        if (_uiState.value.isLoading) {
            wv.stopLoading()
            _uiState.update { it.copy(isLoading = false, progress = 100) }
        } else {
            wv.reload()
        }
    }

    fun setDesktopMode(enabled: Boolean) {
        if (_uiState.value.desktopMode == enabled) return
        _uiState.update { it.copy(desktopMode = enabled) }
        val wv = webViewInstance ?: return
        applyChromeIdentity(wv.settings, desktopMode = enabled)
        wv.settings.useWideViewPort = true
        wv.settings.loadWithOverviewMode = true
        if (!_uiState.value.isOnHomeScreen) {
            wv.reload()
        }
    }

    fun toggleCurrentSiteAdblock(enabled: Boolean) {
        val host = _uiState.value.currentHost
        if (host.isEmpty()) return
        NativeBridge.setSiteAdblock(host, enabled)
        _uiState.update { it.copy(siteAdblockEnabled = enabled) }
        if (!_uiState.value.isOnHomeScreen) {
            webViewInstance?.reload()
        }
    }

    /**
     * Keeps BOTH the active foreground [KeepAliveWebView] AND every parked background upload
     * [KeepAliveWebView] resumed (`keepAliveActive = true`, `View.VISIBLE`, `onResume()`,
     * `resumeTimers()`) so Chromium never freezes active JS/WebWorker chunking loops when the
     * user presses the Android Home button, switches apps, switches tabs, or turns off the screen.
     */
    fun pulseActiveUploadWebViews(force: Boolean = false, delayMs: Long = 0L) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && (nowElapsed - lastPulseElapsedMs) < PULSE_MIN_INTERVAL_MS) {
            return
        }
        lastPulseElapsedMs = nowElapsed
        mainHandler.removeCallbacks(pulseRunnable)
        if (delayMs > 0L) {
            mainHandler.postDelayed(pulseRunnable, delayMs)
        } else {
            mainHandler.post(pulseRunnable)
        }
    }

    fun ensureActiveForBackgroundUpload() {
        val hasWork = NativeBridge.hasActiveUploadsOrSessions() || hasParkedSessions()
        if (hasWork) {
            pulseActiveUploadWebViews(force = false)
        } else {
            mainHandler.post {
                _activeWebView.value?.webView?.let { resumeWebViewSafe(it) }
                _parkedWebViews.value.forEach { parked -> resumeWebViewSafe(parked.webView) }
            }
        }
    }

    fun setBackgroundKeepAlive(active: Boolean) {
        mainHandler.post {
            _activeWebView.value?.webView?.let { wv ->
                wv.keepAliveActive = active
                if (active) wv.pulseKeepAlive()
            }
            _parkedWebViews.value.forEach { parked ->
                parked.webView.keepAliveActive = active
                if (active) parked.webView.pulseKeepAlive()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun parkAndSwapForegroundWebView(toPark: ManagedWebView): ManagedWebView {
        val now = System.currentTimeMillis()
        toPark.parkedAtMs = now
        toPark.lastActivityMs = now

        // 1. Mark parked synchronously in Rust BEFORE any navigation or swap
        NativeBridge.markWebViewParked(toPark.webviewId, true)

        // 2. Decouple the parked WebView from any Activity context, keep it completely untouched
        //    (no loadUrl/stopLoading/onPause/pauseTimers), non-focusable, non-clickable,
        //    non-touchable, RENDERER_PRIORITY_IMPORTANT, keepAliveActive = true, and actively
        //    resumed inside its existing Window parent so Chromium never freezes its WebWorkers.
        toPark.webView.keepAliveActive = true
        toPark.webView.detachToApplicationContext(appContext)
        applyImportantRendererPriority(toPark.webView)
        toPark.webView.isFocusable = false
        toPark.webView.isFocusableInTouchMode = false
        toPark.webView.isClickable = false
        toPark.webView.setOnTouchListener { _, _ -> true }
        resumeWebViewSafe(toPark.webView)
        toPark.webView.pulseKeepAlive()

        val currentParked = _parkedWebViews.value.toMutableList()
        if (currentParked.size >= MAX_PARKED_WEBVIEWS) {
            // Prefer recycling an idle parked WebView first; otherwise recycle the oldest one
            val idleIdx = currentParked.indexOfFirst { !NativeBridge.isJsSessionActive(it.webviewId) }
            val evictIdx = if (idleIdx >= 0) idleIdx else 0
            val evicted = currentParked.removeAt(evictIdx)
            NativeBridge.markWebViewParked(evicted.webviewId, false)
            val hostLabel = evicted.currentHost.ifBlank { "previous site" }
            _poolNotice.value = if (idleIdx >= 0) {
                "Background upload pool full (max $MAX_PARKED_WEBVIEWS). Freed finished session from $hostLabel."
            } else {
                "Background upload pool limit ($MAX_PARKED_WEBVIEWS) reached. Recycled oldest session from $hostLabel."
            }
            destroyWebViewOnMain(evicted.webView)
        }

        if (currentParked.none { it.webviewId == toPark.webviewId }) {
            currentParked.add(toPark)
        }
        _parkedWebViews.value = currentParked

        UploadForegroundService.ensureRunning(appContext)
        val fresh = createAndActivateFreshWebView()
        Log.i(
            UPLOAD_LOG_TAG,
            "webview_parked wvid=${toPark.webviewId} host=${toPark.currentHost.ifBlank { "unknown" }} swappedTo=${fresh.webviewId} parkedCount=${currentParked.size}"
        )
        return fresh
    }

    private fun createAndActivateFreshWebView(): ManagedWebView {
        val webviewId = "wv_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val created = createConfiguredWebView(webviewId)
        _activeWebView.value = created
        syncAllLiveWebViews()
        _uiState.update { it.copy(activeWebViewId = created.webviewId) }
        applyProxyOverride(NativeBridge.torEnabled.value)
        return created
    }

    private fun syncAllLiveWebViews() {
        val ordered = LinkedHashMap<String, ManagedWebView>()
        _parkedWebViews.value.forEach { ordered[it.webviewId] = it }
        _activeWebView.value?.let { ordered[it.webviewId] = it }
        _allLiveWebViews.value = ordered.values.toList()
    }

    private fun findManagedWebViewById(webviewId: String): ManagedWebView? {
        if (webviewId.isBlank()) return null
        _activeWebView.value?.takeIf { it.webviewId == webviewId }?.let { return it }
        return _parkedWebViews.value.firstOrNull { it.webviewId == webviewId }
    }

    private fun reclaimParkedWebView(webviewId: String) {
        if (webviewId.isBlank()) return
        val current = _parkedWebViews.value
        val target = current.firstOrNull { it.webviewId == webviewId } ?: return
        NativeBridge.markWebViewParked(webviewId, false)
        _parkedWebViews.value = current.filterNot { it.webviewId == webviewId }
        syncAllLiveWebViews()
        destroyWebViewOnMain(target.webView)
    }

    private fun sweepIdleParkedWebViews() {
        val now = System.currentTimeMillis()
        val current = _parkedWebViews.value
        if (current.isEmpty()) return

        // Safe teardown: NEVER destroy a parked WebView while Rust reports an active JS session.
        // Normal teardown happens immediately on WEBVIEW_SESSION_DONE(webviewId); this 5-minute
        // timeout is strictly an idle RAM leak guard.
        val toReclaim = current.filter { parked ->
            val idleMs = now - parked.lastActivityMs
            val isJsActive = NativeBridge.isJsSessionActive(parked.webviewId)
            !isJsActive && idleMs >= PARKED_IDLE_TIMEOUT_MS
        }
        if (toReclaim.isEmpty()) return

        val reclaimIds = toReclaim.map { it.webviewId }.toSet()
        reclaimIds.forEach { NativeBridge.markWebViewParked(it, false) }
        _parkedWebViews.value = current.filterNot { it.webviewId in reclaimIds }
        syncAllLiveWebViews()
        toReclaim.forEach { destroyWebViewOnMain(it.webView) }
    }

    private fun destroyWebViewOnMain(webView: WebView) {
        mainHandler.post {
            runCatching {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
    }

    private fun applyImportantRendererPriority(webView: WebView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
    }

    private fun resumeWebViewSafe(webView: WebView) {
        runCatching {
            if (webView.visibility != View.VISIBLE) {
                webView.visibility = View.VISIBLE
            }
            applyImportantRendererPriority(webView)
            webView.onResume()
            webView.resumeTimers()
        }
    }

    private fun hasRealCurrentPage(wv: WebView): Boolean {
        val u = wv.url.orEmpty()
        return u.startsWith("http://") || u.startsWith("https://")
    }

    private fun canGoBackToRealPage(wv: WebView): Boolean {
        if (!wv.canGoBack()) return false
        val list = wv.copyBackForwardList()
        val prevIdx = list.currentIndex - 1
        if (prevIdx < 0) return false
        val prevUrl = list.getItemAtIndex(prevIdx)?.url.orEmpty()
        return prevUrl.isNotBlank() && prevUrl != "about:blank"
    }

    private fun syncNavigationState(
        managed: ManagedWebView,
        url: String?,
        isLoading: Boolean? = null,
        progress: Int? = null,
        title: String? = null
    ) {
        val safeUrl = url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: return
        val host = NativeBridge.normalizeHost(safeUrl)
        managed.currentHost = host
        managed.lastObservedUrl = safeUrl
        managed.lastActivityMs = System.currentTimeMillis()

        // Only mutate foreground Browser toolbar state if this WebView is currently active
        if (_activeWebView.value?.webviewId != managed.webviewId) {
            return
        }

        val view = managed.webView
        val siteEnabled = NativeBridge.isSiteAdblockEnabled(host)
        val backAvailable = canGoBackToRealPage(view) || cameFromHome
        val forwardAvailable = view.canGoForward()

        _uiState.update { prev ->
            prev.copy(
                currentUrl = safeUrl,
                currentHost = host,
                activeWebViewId = managed.webviewId,
                pageTitle = title?.takeIf { it.isNotBlank() } ?: prev.pageTitle,
                isOnHomeScreen = false,
                isLoading = isLoading ?: prev.isLoading,
                progress = progress ?: prev.progress,
                canGoBack = backAvailable,
                canGoForward = forwardAvailable,
                siteAdblockEnabled = siteEnabled
            )
        }
    }

    private fun applyProxyOverride(torEnabled: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val controller = ProxyController.getInstance()
        if (torEnabled) {
            val cfg = ProxyConfig.Builder()
                .addProxyRule("socks5://127.0.0.1:9050")
                .addProxyRule("http://127.0.0.1:8118")
                .addBypassRule("127.0.0.1")
                .addBypassRule("localhost")
                .addBypassRule("[::1]")
                .build()
            controller.setProxyOverride(cfg, { it.run() }, {})
        } else {
            controller.clearProxyOverride({ it.run() }, {})
        }
    }

    private fun checkCaptchaClearanceCookies(pageUrl: String) {
        val ch = NativeBridge.activeCaptcha.value ?: return
        if (!pageUrl.startsWith("http")) return
        val baseline = captchaBaselineCookieHash
        ioScope.launch {
            val fresh = runCatching {
                CookieManager.getInstance().getCookie(ch.hostUrl).orEmpty()
            }.getOrDefault("")
            if (fresh.isNotEmpty() &&
                (fresh.contains("cf_clearance") || (baseline != null && fresh.hashCode() != baseline))
            ) {
                NativeBridge.resumeAfterCaptcha(ch.uploadId, fresh)
            }
        }
    }

    private fun injectCosmeticsIfSiteEnabled(view: WebView?, pageUrl: String) {
        if (view == null || !pageUrl.startsWith("http")) return
        if (!NativeBridge.isSiteAdblockEnabled(pageUrl)) return
        val viewRef = WeakReference(view)
        ioScope.launch {
            val cosmetic = NativeBridge.adblockCosmetic(pageUrl)
            if (cosmetic.hideSelectors.isNotEmpty() || cosmetic.injectedScript.isNotEmpty()) {
                val selectorsJson = JSONArray(cosmetic.hideSelectors).toString()
                val scriptJson = JSONObject.quote(cosmetic.injectedScript)
                val js = "window.__putAirApplyCosmetics && window.__putAirApplyCosmetics($selectorsJson, $scriptJson);"
                mainHandler.post {
                    viewRef.get()?.let { target ->
                        runCatching { target.evaluateJavascript(js, null) }
                    }
                }
            }
        }
    }

    private fun applyChromeIdentity(settings: WebSettings, desktopMode: Boolean) {
        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(appContext) }
            .getOrDefault("Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36")

        val chromeMatch = CHROME_VERSION_REGEX.find(defaultUa)
        val chromeMajor = chromeMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: "135"
        val chromeFull = chromeMatch?.groupValues?.getOrNull(0)
            ?.removePrefix("Chrome/")
            ?.takeIf { it.isNotBlank() }
            ?: "$chromeMajor.0.0.0"

        val cleanMobileUa = defaultUa
            .replace(WV_TOKEN_AFTER_SEMI_REGEX, "")
            .replace(WV_TOKEN_BEFORE_SEMI_REGEX, "")
            .replace(VERSION_TOKEN_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        val desktopUa =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeFull Safari/537.36"

        settings.userAgentString = if (desktopMode) desktopUa else cleanMobileUa

        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            runCatching {
                val brands = listOf(
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Chromium")
                        .setMajorVersion(chromeMajor)
                        .setFullVersion(chromeFull)
                        .build(),
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Google Chrome")
                        .setMajorVersion(chromeMajor)
                        .setFullVersion(chromeFull)
                        .build(),
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Not-A.Brand")
                        .setMajorVersion("99")
                        .setFullVersion("99.0.0.0")
                        .build()
                )
                val metadata = UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(chromeFull)
                    .setPlatform(if (desktopMode) "Linux" else "Android")
                    .setPlatformVersion(if (desktopMode) "6.6.0" else Build.VERSION.RELEASE)
                    .setArchitecture(if (desktopMode) "x86" else "arm")
                    .setModel(if (desktopMode) "" else Build.MODEL)
                    .setMobile(!desktopMode)
                    .setBitness(64)
                    .build()
                WebSettingsCompat.setUserAgentMetadata(settings, metadata)
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            runCatching {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
            }
        }
    }

    private fun configureServiceWorkers() {
        runCatching {
            val swController = ServiceWorkerController.getInstance()
            val swSettings = swController.serviceWorkerWebSettings
            swSettings.allowContentAccess = true
            swSettings.allowFileAccess = false
            swSettings.blockNetworkLoads = false
            swSettings.cacheMode = WebSettings.LOAD_DEFAULT
            if (serviceWorkerClientInstalled.compareAndSet(false, true)) {
                swController.setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        observeUploadRequestNonBlocking("", request)
                        return null
                    }
                })
            }
        }
    }

    /**
     * Minimal non-blocking HTTP upload observer shared by BOTH `WebViewClient.shouldInterceptRequest`
     * and `ServiceWorkerClient.shouldInterceptRequest`.
     *
     * Performs zero URL regexes or header classification in Kotlin:
     * 1. Fast-rejects non-upload methods (`POST`/`PUT`/`PATCH` only).
     * 2. Fast-rejects via lock-free C++20 `std::atomic` `NativeBridge.hasPendingPickedFile()`.
     * 3. Hands raw request metadata straight to Rust `putair_observe_http_upload` on `Dispatchers.IO`.
     */
    private fun observeUploadRequestNonBlocking(
        webviewId: String,
        request: WebResourceRequest
    ): Boolean {
        val method = request.method?.uppercase().orEmpty()
        if (method != "POST" && method != "PUT" && method != "PATCH") {
            return false
        }
        val hasPending = if (webviewId.isNotEmpty()) {
            NativeBridge.hasPendingPickedFileForWebView(webviewId)
        } else {
            NativeBridge.hasPendingPickedFile()
        }
        if (!hasPending) {
            return false
        }
        val url = request.url?.toString() ?: return false
        val headers = request.requestHeaders
        val contentLength = getHeaderIgnoreCase(headers, "Content-Length").toLongOrNull() ?: -1L
        val contentType = getHeaderIgnoreCase(headers, "Content-Type")
        val contentRange = getHeaderIgnoreCase(headers, "Content-Range")
        val uploadOffset = getHeaderIgnoreCase(headers, "Upload-Offset").toLongOrNull() ?: -1L
        ioScope.launch {
            val uploadId = NativeBridge.observeHttpUpload(
                webviewId = webviewId,
                method = method,
                url = url,
                contentLength = contentLength,
                contentType = contentType,
                contentRange = contentRange,
                uploadOffset = uploadOffset
            )
            if (!uploadId.isNullOrBlank()) {
                findManagedWebViewById(webviewId)?.lastActivityMs = System.currentTimeMillis()
                ensureActiveForBackgroundUpload()
                UploadForegroundService.ensureRunning(appContext)
            }
        }
        return true
    }

    /** Handles an upload handed over by the main frame of the page at [pageOrigin]. */
    private fun startPageUpload(managed: ManagedWebView, pageOrigin: String, payloadJson: String) {
        val webviewId = managed.webviewId
        managed.lastActivityMs = System.currentTimeMillis()
        val payload = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
        val targetUrl = payload.optString("targetUrl")
        val requestId = payload.optString("requestId")
        if (requestId.isBlank()) return
        val httpMethod = payload.optString("method", "POST")
        val token = payload.optString("fileToken")
        val resolvedWebViewId = webviewId
        val sendCookies = UploadOriginPolicy.cookiesAllowed(pageOrigin, targetUrl, httpMethod)
        pageRequests["$webviewId|$requestId"] =
            PageRequest(pageOrigin, targetUrl, sendCookies == true)
        if (sendCookies == null || !pageMayUseFile(token, webviewId, pageOrigin)) {
            Log.w(UPLOAD_LOG_TAG, "upload_refused origin=$pageOrigin")
            NativeBridge.emitSyntheticJsError(webviewId, requestId, "Upload refused by the app")
            return
        }
        val isSingleShot = payload.optBoolean("isSingleShot", false)
        val isChunk = !isSingleShot && payload.optBoolean(
            "isChunk",
            payload.optBoolean("isChunkedSession", false)
        )
        if (isChunk) {
            NativeBridge.markJsSessionStarting(resolvedWebViewId)
        }

        // Offload FD open, CookieManager IPC, and Rust JNI launch to Dispatchers.IO
        // so Chromium's JavaBridge returns immediately without stalling JS/WebWorkers.
        ioScope.launch {
            val opened = openTokenPfd(token)
            if (opened == null) {
                NativeBridge.emitSyntheticJsError(
                    resolvedWebViewId,
                    requestId,
                    "Failed to open selected file descriptor"
                )
                return@launch
            }
            val (pfd, fullFileSize) = opened

            val textParts = JSONArray()
            var fileFieldName = "file"
            val ordered = payload.optJSONArray("orderedParts")
            if (ordered != null) {
                for (i in 0 until ordered.length()) {
                    val part = ordered.optJSONObject(i) ?: continue
                    if (part.optString("kind") == "file") {
                        fileFieldName = part.optString("name", "file")
                    } else if (part.optString("kind") == "text") {
                        textParts.put(
                            JSONObject()
                                .put("name", part.optString("name"))
                                .put("value", part.optString("value"))
                        )
                    }
                }
            }

            val sliceStart = payload.optLong("sliceStart", 0L).coerceAtLeast(0L)
            val remainingBytes = (fullFileSize - sliceStart).coerceAtLeast(0L)
            val requestedSlice = payload.optLong("sliceLength", 0L)
            val sliceLength = when {
                requestedSlice > 0L && remainingBytes > 0L -> requestedSlice.coerceAtMost(remainingBytes)
                requestedSlice > 0L -> requestedSlice
                remainingBytes > 0L -> remainingBytes
                else -> fullFileSize
            }
            val cookies = if (sendCookies) {
                runCatching { CookieManager.getInstance().getCookie(targetUrl).orEmpty() }
                    .getOrDefault("")
            } else {
                ""
            }

            val headersObj = JSONObject()
            val rawHeaders = payload.optJSONObject("headers")
            if (rawHeaders != null) {
                val keys = rawHeaders.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (UploadOriginPolicy.isAllowedHeader(key)) {
                        headersObj.put(key, rawHeaders.optString(key))
                    }
                }
            }
            // The app, not the page, says who is asking.
            headersObj.put("Origin", pageOrigin)
            val referer = payload.optString("referer")
            headersObj.put(
                "Referer",
                if (UploadOriginPolicy.originOf(referer) == pageOrigin) referer else "$pageOrigin/"
            )

            val parentSessionId = payload.optString("uploadSessionId")
                .ifBlank { payload.optString("parentSessionId") }
                .ifBlank { payload.optString("aggregationKey") }
            val pickedFileId = payload.optString("pickedFileId")
                .ifBlank { selectedFiles[token]?.pickedFileId.orEmpty() }
                .ifBlank { NativeBridge.getLatestPickedFileMeta(resolvedWebViewId)?.id.orEmpty() }
            val realFileName = payload.optString("realFileName")
                .ifBlank { payload.optString("fileName", "upload.bin") }
            val wireFileName = payload.optString("wireFileName")
                .ifBlank { realFileName }
            val expectedTotal = payload.optLong(
                "expectedTotalBytes",
                payload.optLong("parentTotalBytes", fullFileSize)
            )

            val nativeReq = JSONObject()
                .put("request_id", requestId)
                .put("webview_id", resolvedWebViewId)
                .put("picked_file_id", pickedFileId)
                .put("parent_session_id", parentSessionId)
                .put("aggregation_key", payload.optString("aggregationKey", parentSessionId))
                .put("root_domain", payload.optString("rootDomain"))
                .put("target_url", targetUrl)
                .put("method", httpMethod.uppercase())
                .put("body_kind", payload.optString("bodyKind", "multipart"))
                .put("file_field_name", fileFieldName)
                .put("file_name", realFileName)
                .put("real_file_name", realFileName)
                .put("wire_file_name", wireFileName)
                .put("mime_type", payload.optString("mimeType", "application/octet-stream"))
                .put("file_size_bytes", sliceLength)
                .put("parent_total_bytes", expectedTotal)
                .put("expected_total_bytes", expectedTotal)
                .put("slice_start", sliceStart)
                .put("is_chunk", isChunk)
                .put("is_single_shot", isSingleShot)
                .put("headers", headersObj)
                .put("text_parts", textParts)
                .put("cookies", cookies)
                .toString()

            val uploadId = NativeBridge.startUpload(nativeReq, pfd)
            if (uploadId != null) {
                if (uploadId != "passthrough") {
                    Log.i(
                        UPLOAD_LOG_TAG,
                        "upload_start mode=rust id=$uploadId wvid=$resolvedWebViewId pickedFileId=$pickedFileId name=$realFileName slice=$sliceLength total=$expectedTotal url=${targetUrl.take(120)}"
                    )
                    ensureActiveForBackgroundUpload()
                    UploadForegroundService.ensureRunning(appContext)
                }
            } else {
                NativeBridge.emitSyntheticJsError(
                    resolvedWebViewId,
                    requestId,
                    "Native upload engine rejected upload request"
                )
            }
        }
    }

    private fun pageMayUseFile(token: String, webviewId: String, pageOrigin: String): Boolean {
        if (token.isBlank()) return false
        // Blob tokens are random and only ever given to the page that created the data.
        if (blobTempFiles.containsKey(token)) return true
        val meta = selectedFiles[token] ?: return false
        return meta.webviewId == webviewId &&
            (meta.originHost.isEmpty() || meta.originHost == NativeBridge.normalizeHost(pageOrigin))
    }

    /** Removes anything from a native reply that the browser would not have shown this page. */
    private fun replyForPage(key: String, rawJson: String, request: PageRequest): String? {
        val reply = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val event = reply.optString("event")
        if (event == "complete" || event == "error") pageRequests.remove(key)
        if (event != "complete") return rawJson
        val headers = reply.optJSONObject("headers") ?: JSONObject()
        val readable = UploadOriginPolicy.canReadReply(
            request.pageOrigin,
            request.targetUrl,
            request.sentCookies,
            headers.optString("access-control-allow-origin")
        )
        if (!readable) {
            reply.put("headers", JSONObject()).put("body", "").put("responseUrl", "")
        } else {
            headers.remove("set-cookie")
            headers.remove("set-cookie2")
        }
        return reply.toString()
    }

    /** mailto:, tel: and similar links belong to other apps; the WebView only shows an error. */
    private fun openExternalLink(request: WebResourceRequest): Boolean {
        val uri = request.url ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme in setOf("about", "data", "blob", "javascript")) return false
        if (request.hasGesture() && scheme in setOf("mailto", "tel", "sms", "geo", "market")) {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { appContext.startActivity(intent) }
                .onFailure { showMessage("No app can open this link") }
        }
        return true
    }

    private fun startDownload(url: String, userAgent: String?, disposition: String?, mimeType: String?) {
        // Android's download manager does not go through Tor.
        if (NativeBridge.torEnabled.value) {
            showMessage("Downloads are off in Tor mode, to keep your IP address private")
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            showMessage("This type of download is not supported yet")
            return
        }
        runCatching {
            val fileName = URLUtil.guessFileName(url, disposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setMimeType(mimeType)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
            userAgent?.let { request.addRequestHeader("User-Agent", it) }
            (appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            showMessage("Downloading $fileName")
        }.onFailure { showMessage("The download could not start") }
    }

    private fun showMessage(text: String) {
        mainHandler.post { Toast.makeText(appContext, text, Toast.LENGTH_LONG).show() }
    }

    /**
     * Single unified factory for EVERY [KeepAliveWebView] (initial foreground instance AND every
     * fresh foreground instance created after parking an uploading WebView):
     * 1. Binds its own `PutAirBridge` tagged with `webviewId`.
     * 2. Injects `window.__putairWebViewId`, `brave_shields_shim.js`, and `universal_upload_hook.js`
     *    via `WebViewCompat.addDocumentStartJavaScript` (with `onPageStarted` fallback only when
     *    `DOCUMENT_START_SCRIPT` is unavailable).
     * 3. Binds a `WebChromeClient` capturing exact `webviewId` in `onShowFileChooser`.
     */
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createConfiguredWebView(webviewId: String): ManagedWebView {
        configureServiceWorkers()

        val mutableContext = MutableContextWrapper(appContext.applicationContext)
        val liveActivity = currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?: (appContext as? PutInAirApp)?.currentResumedActivity()
        val webView = KeepAliveWebView(mutableContext)
        if (liveActivity != null) {
            webView.attachActivityContext(liveActivity)
        }
        val managed = ManagedWebView(webviewId = webviewId, webView = webView)
        webView.visibility = View.VISIBLE
        webView.isClickable = true
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.keepAliveActive = NativeBridge.hasActiveUploadsOrSessions() || hasParkedSessions()
        applyImportantRendererPriority(webView)

        // Prevent touches from leaking into obscured or parked WebViews
        webView.setOnTouchListener { _, _ ->
            val isActive = _activeWebView.value?.webviewId == webviewId
            !isActive || !isBrowserTabVisible
        }

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        settings.databaseEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        applyChromeIdentity(settings, desktopMode = _uiState.value.desktopMode)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        // Single consolidated DOCUMENT_START bootstrap script guaranteeing exact execution order:
        // 1) window.__putairWebViewId, 2) brave_shields_shim.js, 3) universal_upload_hook.js
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val bootstrapScript = buildDocumentStartBootstrapScript(webviewId)
            WebViewCompat.addDocumentStartJavaScript(webView, bootstrapScript, setOf("*"))
        }

        // Thin JS Bridge forwarding uploads, observed Mode-B progress & heartbeats tagged with
        // this WebView's unique ID. All heavy I/O, FD opens, cookie lookups, and JNI dispatches
        // run on Dispatchers.IO so neither the main thread nor JavaBridge is ever starved.
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun onWebUploadHeartbeat(jsWebViewId: String, sessionId: String) {
                    onWebUploadHeartbeat(jsWebViewId, sessionId, 1)
                }

                @JavascriptInterface
                fun onWebUploadHeartbeat(jsWebViewId: String, sessionId: String, activeCount: Int) {
                    val resolvedWvid = jsWebViewId.ifBlank { webviewId }
                    managed.lastActivityMs = System.currentTimeMillis()
                    if (activeCount > 0) {
                        NativeBridge.markJsSessionStarting(resolvedWvid)
                    }
                    ioScope.launch {
                        NativeBridge.onWebUploadHeartbeat(resolvedWvid, sessionId, activeCount)
                        if (activeCount > 0) {
                            ensureActiveForBackgroundUpload()
                            UploadForegroundService.ensureRunning(appContext)
                        }
                    }
                }

                @JavascriptInterface
                fun logUploadDebug(message: String) {
                    val clean = message.trim()
                    if (clean.isNotEmpty()) {
                        if (clean.startsWith("hook_ready|") || clean.startsWith("js_upload_seen|")) {
                            Log.i(UPLOAD_LOG_TAG, "$clean wvid=$webviewId")
                        } else {
                            Log.i(UPLOAD_LOG_TAG, "js_upload_seen wvid=$webviewId $clean")
                        }
                    }
                }

                @JavascriptInterface
                fun onExternalUploadProgress(
                    jsWebViewId: String,
                    pickedFileId: String,
                    realFileName: String,
                    targetUrl: String,
                    deltaBytes: Long,
                    bodySize: Long,
                    expectedTotalBytes: Long,
                    isSingleShot: Boolean,
                    isDone: Boolean,
                    isFailed: Boolean
                ) {
                    val resolvedWvid = jsWebViewId.ifBlank { webviewId }
                    val resolvedPid = pickedFileId.trim().ifBlank {
                        NativeBridge.getLatestPickedFileMeta(resolvedWvid)?.id.orEmpty()
                    }
                    val isLikelyRealUpload = resolvedPid.isNotBlank() || expectedTotalBytes >= 65_536L
                    if (!isLikelyRealUpload) {
                        return
                    }
                    managed.lastActivityMs = System.currentTimeMillis()
                    if (!isDone && !isFailed) {
                        NativeBridge.markJsSessionStarting(resolvedWvid)
                    }
                    val logKey = "$resolvedWvid::${resolvedPid.ifBlank { realFileName }}"
                    if (isDone || isFailed) {
                        loggedObservedSessions.remove(logKey)
                    }
                    ioScope.launch {
                        val uploadId = NativeBridge.reportExternalUploadProgress(
                            webviewId = resolvedWvid,
                            pickedFileId = resolvedPid,
                            fileName = realFileName,
                            targetUrl = targetUrl,
                            deltaBytes = deltaBytes,
                            bodySize = bodySize,
                            expectedTotalBytes = expectedTotalBytes,
                            isSingleShot = isSingleShot,
                            isDone = isDone,
                            isFailed = isFailed
                        )
                        if (uploadId != null) {
                            if (!isDone && !isFailed && loggedObservedSessions.add(logKey)) {
                                Log.i(
                                    UPLOAD_LOG_TAG,
                                    "js_upload_seen mode=external wvid=$resolvedWvid pickedFileId=$resolvedPid name=$realFileName body=$bodySize expected=$expectedTotalBytes singleShot=$isSingleShot url=${targetUrl.take(120)}"
                                )
                            }
                            if (!isDone && !isFailed && NativeBridge.getActiveUploadCount() > 0) {
                                ensureActiveForBackgroundUpload()
                                UploadForegroundService.ensureRunning(appContext)
                            }
                        }
                    }
                }

                @JavascriptInterface
                fun onWebWorkerUploadProgress(
                    jsWebViewId: String,
                    sessionId: String,
                    realFileName: String,
                    deltaBytes: Long,
                    totalBytes: Long,
                    targetUrl: String,
                    isDone: Boolean
                ) {
                    onExternalUploadProgress(
                        jsWebViewId = jsWebViewId,
                        pickedFileId = sessionId,
                        realFileName = realFileName,
                        targetUrl = targetUrl,
                        deltaBytes = deltaBytes,
                        bodySize = deltaBytes,
                        expectedTotalBytes = totalBytes,
                        isSingleShot = false,
                        isDone = isDone,
                        isFailed = false
                    )
                }

                @JavascriptInterface
                fun matchSelectedFile(name: String, size: Long, mime: String, lastModified: Long): String {
                    val host = managed.currentHost
                    val mine = selectedFiles.values.filter {
                        it.webviewId == webviewId &&
                            (host.isEmpty() || it.originHost.isEmpty() || it.originHost == host)
                    }
                    val exact = mine.firstOrNull {
                        it.displayName == name && (size <= 0L || it.sizeBytes == size)
                    }
                    val byName = exact ?: mine.firstOrNull { it.displayName == name }
                    return byName?.token ?: ""
                }

                @JavascriptInterface
                fun beginBlobTransfer(
                    fileName: String,
                    mimeType: String,
                    totalSize: Long,
                    parentKey: String,
                    sliceStart: Long,
                    sliceEnd: Long
                ): String {
                    managed.lastActivityMs = System.currentTimeMillis()
                    return runCatching {
                        val token = "blob_${UUID.randomUUID()}"
                        val dir = File(appContext.cacheDir, "putair_blobs").apply { mkdirs() }
                        val file = File(dir, "$token.bin")
                        val buffered = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
                        blobSessions[token] = BlobTempSession(file, buffered, fileName, mimeType)
                        token
                    }.getOrDefault("")
                }

                @JavascriptInterface
                fun appendBlobChunk(token: String, base64Data: String): Boolean {
                    val session = blobSessions[token] ?: return false
                    return runCatching {
                        val maxDecoded = ((base64Data.length + 3) / 4) * 3
                        val reuseBuf = acquireDecodeBuffer(maxDecoded)
                        val decodedLen = decodeBase64Into(base64Data, reuseBuf)
                        if (decodedLen >= 0) {
                            if (decodedLen > 0) {
                                session.output.write(reuseBuf, 0, decodedLen)
                            }
                            true
                        } else {
                            val fallback = Base64.decode(base64Data, Base64.DEFAULT)
                            session.output.write(fallback)
                            true
                        }
                    }.getOrDefault(false)
                }

                @JavascriptInterface
                fun finishBlobTransfer(token: String): String {
                    val session = blobSessions.remove(token) ?: return ""
                    runCatching { session.output.flush(); session.output.close() }
                    blobTempFiles[token] = session.file
                    return token
                }

                @JavascriptInterface
                fun abortBlobTransfer(token: String) {
                    val session = blobSessions.remove(token) ?: return
                    ioScope.launch {
                        runCatching { session.output.close(); session.file.delete() }
                    }
                }

                @JavascriptInterface
                fun cancelInterceptedUpload(requestId: String) {
                    ioScope.launch {
                        NativeBridge.uploads.value
                            .firstOrNull { it.requestId == requestId }
                            ?.let { NativeBridge.cancelUpload(it.id) }
                    }
                }
            },
            "PutAirBridge"
        )

        // Unlike the object above, this channel tells the app which site and frame is calling.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView, "PutAirUploadChannel", setOf("*")
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                val data = runCatching { message.data }.getOrNull()
                val origin = UploadOriginPolicy.originOf(sourceOrigin.toString())
                if (isMainFrame && data != null && origin != null) {
                    startPageUpload(managed, origin, data)
                }
            }
        }

        webView.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
            startDownload(url, userAgent, disposition, mimeType)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val u = view?.url
                if (!u.isNullOrBlank() && u != "about:blank") {
                    syncNavigationState(
                        managed = managed,
                        url = u,
                        isLoading = newProgress < 100,
                        progress = newProgress,
                        title = view.title
                    )
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (_activeWebView.value?.webviewId == managed.webviewId &&
                    !title.isNullOrBlank() &&
                    !_uiState.value.isOnHomeScreen
                ) {
                    _uiState.update { it.copy(pageTitle = title) }
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null) {
                    if (_activeWebView.value?.webviewId == managed.webviewId) {
                        currentFaviconBitmap = icon
                    }
                    val pageUrl = view?.url.orEmpty()
                    if (pageUrl.startsWith("http")) {
                        val host = NativeBridge.normalizeHost(pageUrl)
                        val matchingFav = NativeBridge.favorites.value.firstOrNull {
                            NativeBridge.normalizeHost(it.url) == host && it.iconPath.isBlank()
                        }
                        if (matchingFav != null) {
                            scope.launch(Dispatchers.IO) {
                                val saved = FaviconCache.saveBitmapForUrl(appContext, pageUrl, icon)
                                if (saved != null) {
                                    NativeBridge.updateFavoriteIconLocal(matchingFav.id, saved)
                                }
                            }
                        }
                    }
                }
            }

            override fun getDefaultVideoPoster(): Bitmap = defaultVideoPosterBitmap

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val cb = filePathCallback ?: return false
                lastFileChooserWebViewId = managed.webviewId
                pendingFileChooserWebViewByCallback[System.identityHashCode(cb)] = managed.webviewId
                return fileChooserDelegate?.invoke(cb) ?: false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    detail?.didCrash() == true
                } else {
                    false
                }
                val causeLabel = if (didCrash) "renderer crash" else "OOM / system kill"
                Log.w(
                    TAG,
                    "onRenderProcessGone ($causeLabel) for webviewId=${managed.webviewId}, host=${managed.currentHost}"
                )

                val hadActiveUpload = NativeBridge.onWebViewRenderProcessGone(
                    managed.webviewId,
                    didCrash
                )

                val isForeground = _activeWebView.value?.webviewId == managed.webviewId
                val lastUrl = managed.lastObservedUrl

                // Detach and destroy the dead WebView cleanly so Chromium doesn't crash the app
                runCatching {
                    val deadView = view ?: managed.webView
                    (deadView.parent as? ViewGroup)?.removeView(deadView)
                    deadView.destroy()
                }

                if (_parkedWebViews.value.any { it.webviewId == managed.webviewId }) {
                    _parkedWebViews.value = _parkedWebViews.value.filterNot {
                        it.webviewId == managed.webviewId
                    }
                    syncAllLiveWebViews()
                    if (hadActiveUpload) {
                        val siteLabel = managed.currentHost.ifBlank { "background site" }
                        _poolNotice.value =
                            "Background tab ($siteLabel) closed by OS ($causeLabel). Native Rust streams continue if already buffered."
                    }
                }

                if (isForeground) {
                    val fresh = createAndActivateFreshWebView()
                    if (hadActiveUpload) {
                        val siteLabel = managed.currentHost.ifBlank { "current site" }
                        _poolNotice.value =
                            "Browser renderer recovered from $causeLabel on $siteLabel."
                    }
                    if (!_uiState.value.isOnHomeScreen &&
                        (lastUrl.startsWith("http://") || lastUrl.startsWith("https://"))
                    ) {
                        val host = NativeBridge.normalizeHost(lastUrl)
                        fresh.currentHost = host
                        fresh.lastObservedUrl = lastUrl
                        _uiState.update {
                            it.copy(
                                currentUrl = lastUrl,
                                currentHost = host,
                                activeWebViewId = fresh.webviewId,
                                isLoading = true,
                                progress = 10
                            )
                        }
                        fresh.webView.loadUrl(lastUrl)
                    }
                }
                return true
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (request == null || !request.isForMainFrame) return false
                val targetUrl = request.url?.toString().orEmpty()
                if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                    return openExternalLink(request)
                }
                val targetHost = NativeBridge.normalizeHost(targetUrl)
                val isCrossOrigin = managed.currentHost.isNotEmpty() &&
                    targetHost.isNotEmpty() &&
                    !managed.currentHost.equals(targetHost, ignoreCase = true)

                if (isCrossOrigin && NativeBridge.isJsSessionActive(managed.webviewId)) {
                    val isForeground = _activeWebView.value?.webviewId == managed.webviewId
                    if (isForeground) {
                        // Intercept cross-origin navigation BEFORE Chromium unloads the uploading page:
                        // park this WebView synchronously and load the new URL in a fresh foreground WebView.
                        mainHandler.post { openUrl(targetUrl) }
                    }
                    // Block in-place navigation on both foreground (handled by openUrl) and parked WebViews
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view?.evaluateJavascript(buildDocumentStartBootstrapScript(webviewId), null)
                } else {
                    view?.evaluateJavascript(
                        "window.__putairWebViewId = ${JSONObject.quote(webviewId)};",
                        null
                    )
                }
                if (favicon != null && _activeWebView.value?.webviewId == managed.webviewId) {
                    currentFaviconBitmap = favicon
                }
                val prevHost = managed.currentHost
                val newHost = NativeBridge.normalizeHost(url.orEmpty())
                if (newHost.isNotEmpty()) {
                    ioScope.launch { NativeBridge.setWebViewHost(managed.webviewId, newHost) }
                }
                if (prevHost.isNotEmpty() &&
                    newHost.isNotEmpty() &&
                    !prevHost.equals(newHost, ignoreCase = true) &&
                    !NativeBridge.isJsSessionActive(managed.webviewId)
                ) {
                    ioScope.launch { NativeBridge.clearPickedFile(managed.webviewId) }
                    runCatching {
                        view?.evaluateJavascript(
                            "if(typeof window.__putairClearPickedFile==='function'){window.__putairClearPickedFile();}else{window.__putairPickedFile=null;window.__putairPickedFiles=null;}",
                            null
                        )
                    }
                }
                syncNavigationState(managed = managed, url = url, isLoading = true, progress = 15)
                if (!url.isNullOrBlank()) {
                    injectCosmeticsIfSiteEnabled(view, url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                syncNavigationState(
                    managed = managed,
                    url = url,
                    isLoading = false,
                    progress = 100,
                    title = view?.title
                )
                ioScope.launch {
                    runCatching { CookieManager.getInstance().flush() }
                }
                val safeUrl = url ?: return
                checkCaptchaClearanceCookies(safeUrl)
                injectCosmeticsIfSiteEnabled(view, safeUrl)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    syncNavigationState(
                        managed = managed,
                        url = request.url?.toString() ?: view?.url,
                        isLoading = false,
                        progress = 100,
                        title = view?.title
                    )
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                syncNavigationState(managed = managed, url = url)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null || request.isForMainFrame) {
                    return super.shouldInterceptRequest(view, request)
                }
                val reqHost = request.url?.host?.lowercase().orEmpty()
                if (reqHost == "127.0.0.1" || reqHost == "localhost" || reqHost == "::1" || reqHost == "[::1]") {
                    return null
                }
                val url = request.url?.toString() ?: return null

                // Universal native HTTP upload observation (POST/PUT/PATCH, zero blocking, zero Kotlin filtering):
                // Gated by lock-free C++20 atomic hasPendingPickedFile(); all classification & deduplication
                // execute inside Rust `putair_observe_http_upload`.
                if (observeUploadRequestNonBlocking(managed.webviewId, request)) {
                    return super.shouldInterceptRequest(view, request)
                }

                val sourceUrl = request.requestHeaders["Referer"]?.takeIf { it.isNotBlank() }
                    ?: managed.lastObservedUrl

                if (sourceUrl.isNotBlank() && !NativeBridge.isSiteAdblockEnabled(sourceUrl)) {
                    return super.shouldInterceptRequest(view, request)
                }

                val reqType = inferAdblockResourceType(url, request.requestHeaders["Accept"])
                val decision = NativeBridge.adblockCheck(url, sourceUrl, reqType)
                if (decision.matched) {
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        204,
                        "No Content",
                        mapOf("X-PutAir-Blocked" to "BraveAdblockRust"),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        return managed
    }

    private fun openTokenPfd(token: String): Pair<ParcelFileDescriptor, Long>? {
        selectedFiles[token]?.let { meta ->
            val pfd = runCatching { appContext.contentResolver.openFileDescriptor(meta.uri, "r") }.getOrNull()
            if (pfd != null) {
                val size = if (meta.sizeBytes > 0L) meta.sizeBytes else pfd.statSize.coerceAtLeast(0L)
                return pfd to size
            }
        }
        blobTempFiles.remove(token)?.let { file ->
            val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
            if (pfd != null) {
                val len = file.length()
                runCatching { file.delete() }
                return pfd to len
            }
        }
        return null
    }

    private fun queryUriMeta(uri: Uri): RegisteredFile {
        var name = "upload.bin"
        var size = 0L
        val lastMod = 0L
        appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
        if (size <= 0L) {
            runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
        }
        val mime = appContext.contentResolver.getType(uri) ?: "application/octet-stream"
        return RegisteredFile(
            token = "file_${UUID.randomUUID()}",
            pickedFileId = UUID.randomUUID().toString(),
            uri = uri,
            displayName = name,
            sizeBytes = size,
            mimeType = mime,
            lastModified = lastMod
        )
    }

    private fun getHeaderIgnoreCase(headers: Map<String, String>?, targetKey: String): String {
        if (headers.isNullOrEmpty()) return ""
        headers[targetKey]?.let { return it }
        for ((k, v) in headers) {
            if (k.equals(targetKey, ignoreCase = true)) {
                return v
            }
        }
        return ""
    }

    private fun buildDocumentStartBootstrapScript(webviewId: String): String {
        val sb = StringBuilder(4096)
        sb.append("window.__putairWebViewId = ").append(JSONObject.quote(webviewId)).append(";\n")
        val shieldsJs = readAssetText("brave_shields_shim.js")
        if (shieldsJs.isNotEmpty()) {
            sb.append(shieldsJs).append('\n')
        }
        val uploadHookJs = readAssetText("universal_upload_hook.js")
        if (uploadHookJs.isNotEmpty()) {
            sb.append(uploadHookJs).append('\n')
        }
        return sb.toString()
    }

    private fun readAssetText(fileName: String): String =
        jsAssetCache.getOrPut(fileName) {
            runCatching { appContext.assets.open(fileName).bufferedReader().use { it.readText() } }
                .getOrDefault("")
        }

    private fun inferAdblockResourceType(url: String, accept: String?): String {
        val lower = url.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".wasm") -> "wasm"
            path.endsWith(".js") || path.endsWith(".mjs") -> "script"
            path.endsWith(".css") -> "stylesheet"
            path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") -> "font"
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg") ||
                path.endsWith(".ico") -> "image"
            accept?.contains("application/wasm") == true -> "wasm"
            accept?.contains("text/css") == true -> "stylesheet"
            accept?.contains("image/") == true -> "image"
            else -> "xmlhttprequest"
        }
    }

    companion object {
        private const val TAG = "PutAirWebViewHolder"
        private const val UPLOAD_LOG_TAG = "PutAirUpload"
        const val MAX_PARKED_WEBVIEWS = 2
        private const val PARKED_IDLE_TIMEOUT_MS = 5 * 60 * 1000L // 5-minute safety timeout
        private const val PULSE_MIN_INTERVAL_MS = 2_000L // Prevent redundant main-thread pulse bursts
        private const val JANITOR_SWEEP_INTERVAL_MS = 30_000L

        /**
         * Single cached 1x1 transparent Bitmap returned by [WebChromeClient.getDefaultVideoPoster]
         * so Chromium never runs background `PipedOutputStream` PNG compression on `<video>` tags
         * (eliminates `java.io.IOException: Pipe closed` and `android-webview-video-poster` CORS errors).
         */
        private val defaultVideoPosterBitmap: Bitmap by lazy {
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }

        private val jsAssetCache = ConcurrentHashMap<String, String>()

        /**
         * Preloads WebView document-start scripts on `Dispatchers.IO` during background warmup
         * so opening the Browser tab performs zero synchronous asset disk reads on the UI thread.
         */
        fun preloadJsAssets(context: Context) {
            val appCtx = context.applicationContext
            for (name in listOf("brave_shields_shim.js", "universal_upload_hook.js")) {
                jsAssetCache.computeIfAbsent(name) {
                    runCatching { appCtx.assets.open(name).bufferedReader().use { it.readText() } }
                        .getOrDefault("")
                }
            }
        }

        private const val DECODE_BUFFER_INITIAL_BYTES = 64 * 1024

        private val decodeBufferPool = object : ThreadLocal<ByteArray>() {
            override fun initialValue(): ByteArray = ByteArray(DECODE_BUFFER_INITIAL_BYTES)
        }

        private val BASE64_DECODE_TABLE = IntArray(128) { -1 }.apply {
            for (c in 'A'..'Z') this[c.code] = c.code - 'A'.code
            for (c in 'a'..'z') this[c.code] = c.code - 'a'.code + 26
            for (c in '0'..'9') this[c.code] = c.code - '0'.code + 52
            this['+'.code] = 62
            this['/'.code] = 63
            this['-'.code] = 62
            this['_'.code] = 63
        }

        private fun acquireDecodeBuffer(minCapacity: Int): ByteArray {
            val current = decodeBufferPool.get()
            if (current != null && current.size >= minCapacity) {
                return current
            }
            val grown = ByteArray(minCapacity.coerceAtLeast(DECODE_BUFFER_INITIAL_BYTES))
            decodeBufferPool.set(grown)
            return grown
        }

        /**
         * Zero-allocation RFC 4648 Base64 decoder writing directly into [dst] to eliminate
         * 64 KiB ByteArray churn and ART blocking GC pauses during multi-chunk JS bursts.
         * Returns decoded byte length, or -1 if input contains unexpected characters.
         */
        private fun decodeBase64Into(src: String, dst: ByteArray): Int {
            var outIdx = 0
            var acc = 0
            var bits = 0
            val len = src.length
            var i = 0
            while (i < len) {
                val ch = src[i].code
                i++
                if (ch == '='.code) {
                    break
                }
                if (ch == ' '.code || ch == '\n'.code || ch == '\r'.code || ch == '\t'.code) {
                    continue
                }
                if (ch >= 128) return -1
                val v = BASE64_DECODE_TABLE[ch]
                if (v < 0) return -1
                acc = (acc shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    if (outIdx >= dst.size) return -1
                    dst[outIdx++] = ((acc ushr bits) and 0xFF).toByte()
                }
            }
            return outIdx
        }

        private val CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)(?:\\.\\d+){0,3}")
        private val WV_TOKEN_AFTER_SEMI_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
        private val WV_TOKEN_BEFORE_SEMI_REGEX = Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE)
        private val VERSION_TOKEN_REGEX = Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
        private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    }
}
