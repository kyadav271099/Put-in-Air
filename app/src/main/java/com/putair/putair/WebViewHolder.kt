package com.putair.putair

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Immutable
data class BrowserUiState(
    val currentUrl: String = "",
    val pageTitle: String = "",
    val currentHost: String = "",
    val isOnHomeScreen: Boolean = true,
    val isLoading: Boolean = false,
    val progress: Int = 100,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val siteAdblockEnabled: Boolean = true,
    val desktopMode: Boolean = false
)

private data class RegisteredFile(
    val token: String,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val lastModified: Long
)

private data class BlobTempSession(
    val file: File,
    val output: FileOutputStream,
    val fileName: String,
    val mimeType: String
)

/**
 * Retains a single Chromium WebView instance across Compose tab switches and owns:
 * - Standard Chrome Mobile / Desktop identity (zero `; wv`, zero `Version/4.0`, clean `Sec-CH-UA`
 *   Client Hints, suppressed `X-Requested-With`, full Service Worker + WebCrypto + IndexedDB support)
 * - Real-time URL / Back / Forward state synced in onPageStarted, onPageFinished, and doUpdateVisitedHistory
 * - Clean Home Screen <-> WebView back-stack navigation (handling about:blank cleanly)
 * - Persistent per-site AdBlock enforcement in both shouldInterceptRequest and cosmetic injection
 * - Zero-copy ParcelFileDescriptor + slice offset handoff for spacebyte.in and every modern upload site
 * - Background JS keep-alive (onResume/resumeTimers) while UploadForegroundService is active
 */
class WebViewHolder(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    @Volatile
    var webViewInstance: WebView? = null
        private set

    @Volatile
    var currentFaviconBitmap: Bitmap? = null
        private set

    @Volatile
    private var fileChooserDelegate: ((ValueCallback<Array<Uri>>) -> Boolean)? = null

    @Volatile
    private var cameFromHome: Boolean = true

    @Volatile
    private var captchaBaselineCookieHash: Int? = null

    @Volatile
    private var lastObservedPageUrl: String = ""

    private val selectedFiles = ConcurrentHashMap<String, RegisteredFile>()
    private val blobTempFiles = ConcurrentHashMap<String, File>()
    private val blobSessions = ConcurrentHashMap<String, BlobTempSession>()

    init {
        // Observe Tor toggle dynamically and update WebView ProxyController immediately
        scope.launch {
            NativeBridge.torEnabled.collect { enabled ->
                applyProxyOverride(enabled)
            }
        }
        // Replay Rust/C++20 upload progress & real HTTP responses back into webpage fetch/XHR
        scope.launch {
            NativeBridge.jsReplayEvents.collect { ev ->
                val wv = webViewInstance ?: return@collect
                val js = "window.__putAirNativeCallback && window.__putAirNativeCallback(${ev.rawJson});"
                wv.post { wv.evaluateJavascript(js, null) }
            }
        }
        // Snapshot cookie fingerprint whenever a CAPTCHA challenge pauses an upload
        scope.launch {
            NativeBridge.activeCaptcha.collect { challenge ->
                captchaBaselineCookieHash = challenge?.let {
                    CookieManager.getInstance().getCookie(it.hostUrl)?.hashCode() ?: 0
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
    }

    fun isCreated(): Boolean = webViewInstance != null

    fun setFileChooserDelegate(delegate: ((ValueCallback<Array<Uri>>) -> Boolean)?) {
        fileChooserDelegate = delegate
    }

    fun registerPickedUris(uris: List<Uri>) {
        uris.forEach { uri ->
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val meta = queryUriMeta(uri)
            selectedFiles[meta.token] = meta
        }
    }

    fun getOrCreateWebView(): WebView {
        webViewInstance?.let { return it }
        return createWebView().also { created ->
            webViewInstance = created
            applyProxyOverride(NativeBridge.torEnabled.value)
        }
    }

    fun openUrl(rawUrl: String) {
        val clean = sanitizeBrowserUrl(rawUrl)
        val wv = getOrCreateWebView()
        if (_uiState.value.isOnHomeScreen) {
            cameFromHome = true
        }
        val host = NativeBridge.normalizeHost(clean)
        lastObservedPageUrl = clean
        currentFaviconBitmap = null
        _uiState.update {
            it.copy(
                currentUrl = clean,
                currentHost = host,
                isOnHomeScreen = false,
                isLoading = true,
                progress = 10,
                canGoBack = wv.canGoBack() || cameFromHome,
                canGoForward = wv.canGoForward(),
                siteAdblockEnabled = NativeBridge.isSiteAdblockEnabled(host)
            )
        }
        wv.loadUrl(clean)
    }

    fun openHome() {
        val wv = webViewInstance
        currentFaviconBitmap = null
        _uiState.update {
            it.copy(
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

        val wv = webViewInstance
        if (wv != null && canGoBackToRealPage(wv)) {
            wv.goBack()
            syncNavigationState(wv, wv.url)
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
        val wv = webViewInstance ?: return false

        if (state.isOnHomeScreen && hasRealCurrentPage(wv)) {
            val url = wv.url.orEmpty()
            val host = NativeBridge.normalizeHost(url)
            _uiState.update {
                it.copy(
                    isOnHomeScreen = false,
                    currentUrl = url,
                    currentHost = host,
                    canGoBack = canGoBackToRealPage(wv) || cameFromHome,
                    canGoForward = wv.canGoForward(),
                    siteAdblockEnabled = NativeBridge.isSiteAdblockEnabled(host)
                )
            }
            return true
        }

        if (wv.canGoForward()) {
            wv.goForward()
            syncNavigationState(wv, wv.url)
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

    /**
     * Switches between standard Chrome Mobile and Chrome Desktop identity (both User-Agent
     * and Sec-CH-UA Client Hints) and reloads the active page cleanly.
     */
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

    /**
     * Toggles per-site AdBlock persistently in Rust SQLite and immediately reloads
     * the page. Never auto-resets on reload, redirect, or app restart.
     */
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
     * Tier-3 Keep-Alive invoked by UploadForegroundService while uploads are active
     * so JS chunk upload loops (like spacebyte.in) do not freeze when app is backgrounded.
     */
    fun setBackgroundKeepAlive(active: Boolean) {
        if (!active) return
        mainHandler.post {
            val wv = webViewInstance ?: return@post
            runCatching {
                wv.onResume()
                wv.resumeTimers()
            }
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
        view: WebView?,
        url: String?,
        isLoading: Boolean? = null,
        progress: Int? = null,
        title: String? = null
    ) {
        val safeUrl = url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: return
        val host = NativeBridge.normalizeHost(safeUrl)
        lastObservedPageUrl = safeUrl
        // Read persisted site setting — NEVER overwrite or auto-reset it!
        val siteEnabled = NativeBridge.isSiteAdblockEnabled(host)
        val backAvailable = (view != null && canGoBackToRealPage(view)) || cameFromHome
        val forwardAvailable = view?.canGoForward() == true

        _uiState.update { prev ->
            prev.copy(
                currentUrl = safeUrl,
                currentHost = host,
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
                .build()
            controller.setProxyOverride(cfg, { it.run() }, {})
        } else {
            controller.clearProxyOverride({ it.run() }, {})
        }
    }

    private fun checkCaptchaClearanceCookies(pageUrl: String) {
        val ch = NativeBridge.activeCaptcha.value ?: return
        if (!pageUrl.startsWith("http")) return
        val fresh = CookieManager.getInstance().getCookie(ch.hostUrl).orEmpty()
        val baseline = captchaBaselineCookieHash
        if (fresh.isNotEmpty() &&
            (fresh.contains("cf_clearance") || (baseline != null && fresh.hashCode() != baseline))
        ) {
            NativeBridge.resumeAfterCaptcha(ch.uploadId, fresh)
        }
    }

    private fun injectCosmeticsIfSiteEnabled(view: WebView?, pageUrl: String) {
        if (!pageUrl.startsWith("http")) return
        // Respect persisted per-site OFF setting strictly!
        if (!NativeBridge.isSiteAdblockEnabled(pageUrl)) return
        val cosmetic = NativeBridge.adblockCosmetic(pageUrl)
        if (cosmetic.hideSelectors.isNotEmpty() || cosmetic.injectedScript.isNotEmpty()) {
            val selectorsJson = JSONArray(cosmetic.hideSelectors).toString()
            val scriptJson = JSONObject.quote(cosmetic.injectedScript)
            view?.evaluateJavascript(
                "window.__putAirApplyCosmetics && window.__putAirApplyCosmetics($selectorsJson, $scriptJson);",
                null
            )
        }
    }

    /**
     * Strips Android WebView fingerprints (`; wv`, `Version/4.0`) from the system Chromium
     * User-Agent, aligns `Sec-CH-UA` Client Hints to standard Google Chrome / Chromium brands,
     * and suppresses `X-Requested-With` so modern web apps (Proton Drive, Mega, Google Drive)
     * never reject the browser as an unsupported WebView.
     */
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
            val swSettings = ServiceWorkerController.getInstance().serviceWorkerWebSettings
            swSettings.allowContentAccess = true
            swSettings.allowFileAccess = false
            swSettings.blockNetworkLoads = false
            swSettings.cacheMode = WebSettings.LOAD_DEFAULT
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        configureServiceWorkers()

        val webView = WebView(appContext)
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

        // Enable cookies + cross-subdomain SSO cookies (e.g., account.proton.me <-> drive.proton.me)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        // Inject Brave Shields shim + Universal Upload Hook at DOCUMENT_START on main frame + all iframes
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val shieldsJs = readAssetText("brave_shields_shim.js")
            val uploadHookJs = readAssetText("universal_upload_hook.js")
            if (shieldsJs.isNotEmpty()) {
                WebViewCompat.addDocumentStartJavaScript(webView, shieldsJs, setOf("*"))
            }
            if (uploadHookJs.isNotEmpty()) {
                WebViewCompat.addDocumentStartJavaScript(webView, uploadHookJs, setOf("*"))
            }
        }

        // Thin JS Bridge handing chosen files & dynamic blobs directly to C++20/Rust
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun matchSelectedFile(name: String, size: Long, mime: String, lastModified: Long): String {
                    val exact = selectedFiles.values.firstOrNull {
                        it.displayName == name && (size <= 0L || it.sizeBytes == size)
                    }
                    val byName = exact ?: selectedFiles.values.firstOrNull { it.displayName == name }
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
                    return runCatching {
                        val token = "blob_${UUID.randomUUID()}"
                        val dir = File(appContext.cacheDir, "putair_blobs").apply { mkdirs() }
                        val file = File(dir, "$token.bin")
                        blobSessions[token] = BlobTempSession(file, FileOutputStream(file), fileName, mimeType)
                        token
                    }.getOrDefault("")
                }

                @JavascriptInterface
                fun appendBlobChunk(token: String, base64Data: String): Boolean {
                    val session = blobSessions[token] ?: return false
                    return runCatching {
                        val decoded = Base64.decode(base64Data, Base64.DEFAULT)
                        session.output.write(decoded)
                        true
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
                    runCatching { session.output.close(); session.file.delete() }
                }

                @JavascriptInterface
                fun startUniversalUpload(payloadJson: String): Boolean {
                    val payload = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return false
                    val targetUrl = payload.optString("targetUrl")
                    if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) return false
                    val token = payload.optString("fileToken")

                    val (pfd, fullFileSize) = openTokenPfd(token) ?: return false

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
                    val cookies = CookieManager.getInstance().getCookie(targetUrl).orEmpty()

                    val headersObj = JSONObject()
                    val rawHeaders = payload.optJSONObject("headers")
                    var hasOrigin = false
                    var hasReferer = false
                    if (rawHeaders != null) {
                        val keys = rawHeaders.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val value = rawHeaders.optString(key)
                            if (key.equals("origin", ignoreCase = true)) hasOrigin = true
                            if (key.equals("referer", ignoreCase = true)) hasReferer = true
                            headersObj.put(key, value)
                        }
                    }
                    val origin = payload.optString("origin")
                    if (!hasOrigin && origin.isNotBlank() && origin != "null") {
                        headersObj.put("Origin", origin)
                    }
                    val referer = payload.optString("referer")
                    if (!hasReferer && referer.isNotBlank() &&
                        (referer.startsWith("http://") || referer.startsWith("https://"))
                    ) {
                        headersObj.put("Referer", referer)
                    }

                    val nativeReq = JSONObject()
                        .put("request_id", payload.optString("requestId"))
                        .put("aggregation_key", payload.optString("aggregationKey"))
                        .put("target_url", targetUrl)
                        .put("method", payload.optString("method", "POST"))
                        .put("body_kind", payload.optString("bodyKind", "multipart"))
                        .put("file_field_name", fileFieldName)
                        .put("file_name", payload.optString("fileName", "upload.bin"))
                        .put("mime_type", payload.optString("mimeType", "application/octet-stream"))
                        .put("file_size_bytes", sliceLength)
                        .put("parent_total_bytes", payload.optLong("parentTotalBytes", fullFileSize))
                        .put("slice_start", sliceStart)
                        .put("headers", headersObj)
                        .put("text_parts", textParts)
                        .put("cookies", cookies)
                        .toString()

                    val uploadId = NativeBridge.startUpload(nativeReq, pfd)
                    if (uploadId != null) {
                        UploadForegroundService.ensureRunning(appContext)
                        return true
                    }
                    return false
                }

                @JavascriptInterface
                fun cancelInterceptedUpload(requestId: String) {
                    NativeBridge.uploads.value
                        .firstOrNull { it.requestId == requestId }
                        ?.let { NativeBridge.cancelUpload(it.id) }
                }
            },
            "PutAirBridge"
        )

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val u = view?.url
                if (!u.isNullOrBlank() && u != "about:blank") {
                    syncNavigationState(
                        view = view,
                        url = u,
                        isLoading = newProgress < 100,
                        progress = newProgress,
                        title = view?.title
                    )
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank() && !_uiState.value.isOnHomeScreen) {
                    _uiState.update { it.copy(pageTitle = title) }
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null) {
                    currentFaviconBitmap = icon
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

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val cb = filePathCallback ?: return false
                return fileChooserDelegate?.invoke(cb) ?: false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (favicon != null) currentFaviconBitmap = favicon
                syncNavigationState(view = view, url = url, isLoading = true, progress = 15)
                if (!url.isNullOrBlank()) {
                    injectCosmeticsIfSiteEnabled(view, url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                syncNavigationState(
                    view = view,
                    url = url,
                    isLoading = false,
                    progress = 100,
                    title = view?.title
                )
                val safeUrl = url ?: return
                checkCaptchaClearanceCookies(safeUrl)
                injectCosmeticsIfSiteEnabled(view, safeUrl)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                syncNavigationState(view = view, url = url)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null || request.isForMainFrame) {
                    return super.shouldInterceptRequest(view, request)
                }
                val url = request.url?.toString() ?: return null
                val sourceUrl = request.requestHeaders["Referer"]?.takeIf { it.isNotBlank() }
                    ?: lastObservedPageUrl

                // Strictly honor persistent per-site AdBlock OFF setting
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

        return webView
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
        val mime = appContext.contentResolver.getType(uri) ?: "application/octet-stream"
        return RegisteredFile(
            token = "file_${UUID.randomUUID()}",
            uri = uri,
            displayName = name,
            sizeBytes = size,
            mimeType = mime,
            lastModified = lastMod
        )
    }

    private fun readAssetText(fileName: String): String =
        runCatching { appContext.assets.open(fileName).bufferedReader().use { it.readText() } }.getOrDefault("")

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
        private val CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)(?:\\.\\d+){0,3}")
        private val WV_TOKEN_AFTER_SEMI_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
        private val WV_TOKEN_BEFORE_SEMI_REGEX = Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE)
        private val VERSION_TOKEN_REGEX = Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
        private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
    }
}
