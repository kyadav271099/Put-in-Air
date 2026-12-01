package com.putair.putair

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.R
import com.example.ui.theme.LocalPutAirColors
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private data class PickedFileMeta(
    val token: String,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String
)

private data class BlobStreamSession(
    val file: File,
    val output: FileOutputStream,
    val fileName: String,
    val mimeType: String
)

/**
 * Thin AndroidX WebKit / Chromium shell wired directly to C++20/Rust via NativeBridge:
 * - ProxyController routes WebView through Orbot SOCKS5/HTTP when Tor is ON, clears when OFF.
 * - shouldInterceptRequest invokes Rust Brave Adblock 0.13.6 via C++20 JNI.
 * - DOCUMENT_START injects Brave Shields fingerprint/cosmetic shim + Universal Upload Hook.
 * - onShowFileChooser hands raw ParcelFileDescriptor (`detachFd()`) straight to C++20/Rust.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    pendingUrlToOpen: String?,
    onPendingUrlConsumed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val app = context.applicationContext as PutInAirApp
    val focusManager = LocalFocusManager.current
    val semanticColors = LocalPutAirColors.current

    val torEnabled by NativeBridge.torEnabled.collectAsStateWithLifecycle()
    val blockedCount by NativeBridge.blockedRequestCount.collectAsStateWithLifecycle()
    val activeCaptcha by NativeBridge.activeCaptcha.collectAsStateWithLifecycle()

    var urlInput by remember { mutableStateOf("https://duckduckgo.com") }
    var currentUrl by remember { mutableStateOf("https://duckduckgo.com") }
    var loadProgress by remember { mutableIntStateOf(100) }
    var isLoading by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var shieldsEnabled by remember { mutableStateOf(true) }
    var showShieldsSheet by remember { mutableStateOf(false) }

    // File chooser callback & selected file registry for O(1) zero-copy FD lookup
    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val selectedFiles = remember { ConcurrentHashMap<String, PickedFileMeta>() }
    val blobTempFiles = remember { ConcurrentHashMap<String, File>() }
    val blobSessions = remember { ConcurrentHashMap<String, BlobStreamSession>() }
    var captchaBaselineCookieHash by remember { mutableStateOf<Int?>(null) }

    // Capture baseline cookie fingerprint when CAPTCHA becomes active
    LaunchedEffect(activeCaptcha?.uploadId) {
        val ch = activeCaptcha
        captchaBaselineCookieHash = if (ch != null) {
            CookieManager.getInstance().getCookie(ch.hostUrl)?.hashCode() ?: 0
        } else null
    }

    // Apply WebView ProxyController dynamically whenever Tor toggle flips
    LaunchedEffect(torEnabled) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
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
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val cb = filePathCallback
        filePathCallback = null
        if (uris.isEmpty()) {
            cb?.onReceiveValue(null)
            return@rememberLauncherForActivityResult
        }
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val meta = queryUriMeta(context, uri)
            selectedFiles[meta.token] = meta
        }
        cb?.onReceiveValue(uris.toTypedArray())
    }

    // Build or re-attach retained WebView (zero flicker, zero reload across tab switches)
    val webView = remember(app) {
        app.retainedWebView ?: createConfiguredWebView(
            context = context,
            selectedFiles = selectedFiles,
            blobTempFiles = blobTempFiles,
            blobSessions = blobSessions,
            isShieldsEnabled = { shieldsEnabled },
            onShowFileChooser = { cb ->
                filePathCallback?.onReceiveValue(null)
                filePathCallback = cb
                filePickerLauncher.launch(arrayOf("*/*"))
                true
            },
            onPageStateChanged = { url, loading, progress, back, fwd ->
                currentUrl = url
                urlInput = url
                isLoading = loading
                loadProgress = progress
                canGoBack = back
                canGoForward = fwd
            },
            onCheckCaptchaCookies = { pageUrl ->
                val ch = activeCaptcha
                if (ch != null && pageUrl.startsWith("http")) {
                    val fresh = CookieManager.getInstance().getCookie(ch.hostUrl).orEmpty()
                    val baseline = captchaBaselineCookieHash
                    if (fresh.isNotEmpty() && (fresh.contains("cf_clearance") || (baseline != null && fresh.hashCode() != baseline))) {
                        NativeBridge.resumeAfterCaptcha(ch.uploadId, fresh)
                    }
                }
            }
        ).also { created ->
            app.retainedWebView = created
            created.loadUrl("https://duckduckgo.com")
        }
    }

    // Replay Rust/C++20 upload progress & HTTP responses back to webpage JS (fetch/XHR)
    LaunchedEffect(webView) {
        NativeBridge.jsReplayEvents.collect { ev ->
            val script = "window.__putAirNativeCallback && window.__putAirNativeCallback(${ev.rawJson});"
            webView.post { webView.evaluateJavascript(script, null) }
        }
    }

    // Open incoming CAPTCHA URL or external URL when requested
    LaunchedEffect(pendingUrlToOpen) {
        if (!pendingUrlToOpen.isNullOrBlank()) {
            val clean = sanitizeBrowserUrl(pendingUrlToOpen)
            urlInput = clean
            webView.loadUrl(clean)
            onPendingUrlConsumed()
        }
    }

    // Detach cleanly from parent ViewGroup on dispose WITHOUT destroying the WebView
    DisposableEffect(webView) {
        onDispose {
            (webView.parent as? ViewGroup)?.removeView(webView)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding()
    ) {
        // Compact Chromium Browser Toolbar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (webView.canGoBack()) webView.goBack() },
                        enabled = canGoBack,
                        modifier = Modifier.testTag("browser_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.browser_back_cd)
                        )
                    }
                    IconButton(
                        onClick = { if (webView.canGoForward()) webView.goForward() },
                        enabled = canGoForward,
                        modifier = Modifier.testTag("browser_forward_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = stringResource(R.string.browser_forward_cd)
                        )
                    }

                    // Address Bar
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isOnion = currentUrl.contains(".onion", ignoreCase = true)
                        Icon(
                            imageVector = if (torEnabled || isOnion) Icons.Default.Security else Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (torEnabled || isOnion) semanticColors.torAccent else semanticColors.directAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        BasicTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    focusManager.clearFocus()
                                    val target = sanitizeBrowserUrl(urlInput)
                                    urlInput = target
                                    webView.loadUrl(target)
                                }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("browser_url_input"),
                            decorationBox = { inner ->
                                if (urlInput.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.browser_url_placeholder),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                inner()
                            }
                        )
                    }

                    // Brave Shields Toolbar Icon with Live Blocked Badge
                    IconButton(
                        onClick = { showShieldsSheet = true },
                        modifier = Modifier.testTag("browser_shields_button")
                    ) {
                        BadgedBox(
                            badge = {
                                if (blockedCount > 0 && shieldsEnabled) {
                                    Badge { Text(if (blockedCount > 99) "99+" else "$blockedCount") }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = stringResource(R.string.browser_shields_cd),
                                tint = if (shieldsEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    IconButton(
                        onClick = { if (isLoading) webView.stopLoading() else webView.reload() },
                        modifier = Modifier.testTag("browser_reload_button")
                    ) {
                        Icon(
                            imageVector = if (isLoading) Icons.Default.Close else Icons.Default.Refresh,
                            contentDescription = stringResource(
                                if (isLoading) R.string.browser_stop_cd else R.string.browser_reload_cd
                            )
                        )
                    }
                }

                if (isLoading && loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }
            }
        }

        // CAPTCHA Verification Banner inside Browser
        AnimatedVisibility(visible = activeCaptcha != null) {
            activeCaptcha?.let { ch ->
                Surface(
                    color = semanticColors.warningContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = semanticColors.warningAccent
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${ch.provider} — Verify to Resume Upload",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Complete the challenge below. Upload resumes automatically from ${formatBytes(ch.offsetBytes)}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                val cookies = CookieManager.getInstance().getCookie(ch.hostUrl).orEmpty()
                                NativeBridge.resumeAfterCaptcha(ch.uploadId, cookies)
                            },
                            modifier = Modifier.testTag("captcha_resume_now_button")
                        ) {
                            Text(stringResource(R.string.captcha_solved_action))
                        }
                    }
                }
            }
        }

        // Retained Chromium WebView Canvas
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    webView
                },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("chromium_webview")
            )
        }
    }

    if (showShieldsSheet) {
        ModalBottomSheet(onDismissRequest = { showShieldsSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.shields_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "$blockedCount trackers & ads blocked • Upload/CAPTCHA safe",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = shieldsEnabled,
                        onCheckedChange = { shieldsEnabled = it },
                        modifier = Modifier.testTag("shields_master_switch")
                    )
                }

                HorizontalDivider()

                Text(
                    text = if (NativeBridge.isNativeLoaded) {
                        "Engine: Brave adblock-rust 0.13.6 (C++20 JNI active)"
                    } else {
                        "Engine: Preview fallback (run build_native.ps1 for libputair_rust.so)"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = {
                            NativeBridge.updateAdblockLists(force = true)
                            showShieldsSheet = false
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.shields_update_lists))
                    }
                    Button(
                        onClick = {
                            NativeBridge.resetBlockedCounter()
                            webView.reload()
                            showShieldsSheet = false
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reload Clean")
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createConfiguredWebView(
    context: Context,
    selectedFiles: ConcurrentHashMap<String, PickedFileMeta>,
    blobTempFiles: ConcurrentHashMap<String, File>,
    blobSessions: ConcurrentHashMap<String, BlobStreamSession>,
    isShieldsEnabled: () -> Boolean,
    onShowFileChooser: (ValueCallback<Array<Uri>>) -> Boolean,
    onPageStateChanged: (url: String, loading: Boolean, progress: Int, canGoBack: Boolean, canGoForward: Boolean) -> Unit,
    onCheckCaptchaCookies: (String) -> Unit
): WebView {
    val webView = WebView(context)
    val settings = webView.settings
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.databaseEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = true
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true

    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(webView, false)

    // Inject Brave Shields + Universal Form/XHR/Fetch Upload Hook at DOCUMENT_START
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        val shieldsJs = readAssetText(context, "brave_shields_shim.js")
        val uploadHookJs = readAssetText(context, "universal_upload_hook.js")
        if (shieldsJs.isNotEmpty()) {
            WebViewCompat.addDocumentStartJavaScript(webView, shieldsJs, setOf("*"))
        }
        if (uploadHookJs.isNotEmpty()) {
            WebViewCompat.addDocumentStartJavaScript(webView, uploadHookJs, setOf("*"))
        }
    }

    // Thin JS Bridge forwarding chosen file URIs / blob streams as raw ParcelFileDescriptors to C++20/Rust
    webView.addJavascriptInterface(
        object {
            @JavascriptInterface
            fun matchSelectedFile(name: String, size: Long, mime: String, lastModified: Long): String {
                val match = selectedFiles.values.firstOrNull {
                    it.displayName == name && (size <= 0L || it.sizeBytes == size)
                } ?: selectedFiles.values.firstOrNull { it.displayName == name }
                return match?.token ?: ""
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
                    val dir = File(context.cacheDir, "putair_blobs").apply { mkdirs() }
                    val file = File(dir, "$token.bin")
                    blobSessions[token] = BlobStreamSession(file, FileOutputStream(file), fileName, mimeType)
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

                val (pfd, sizeBytes) = openTokenPfd(context, token, selectedFiles, blobTempFiles)
                    ?: return false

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

                val cookies = CookieManager.getInstance().getCookie(targetUrl).orEmpty()
                val nativeReq = JSONObject()
                    .put("request_id", payload.optString("requestId"))
                    .put("aggregation_key", payload.optString("aggregationKey"))
                    .put("target_url", targetUrl)
                    .put("method", payload.optString("method", "POST"))
                    .put("body_kind", payload.optString("bodyKind", "multipart"))
                    .put("file_field_name", fileFieldName)
                    .put("file_name", payload.optString("fileName", "upload.bin"))
                    .put("mime_type", payload.optString("mimeType", "application/octet-stream"))
                    .put("file_size_bytes", sizeBytes)
                    .put("parent_total_bytes", payload.optLong("parentTotalBytes", sizeBytes))
                    .put("slice_start", payload.optLong("sliceStart", 0L))
                    .put("headers", payload.optJSONObject("headers") ?: JSONObject())
                    .put("text_parts", textParts)
                    .put("cookies", cookies)
                    .toString()

                val uploadId = NativeBridge.startUpload(nativeReq, pfd)
                if (uploadId != null) {
                    UploadForegroundService.ensureRunning(context)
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
            val u = view?.url ?: ""
            onPageStateChanged(u, newProgress < 100, newProgress, view?.canGoBack() == true, view?.canGoForward() == true)
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            return if (filePathCallback != null) onShowFileChooser(filePathCallback) else false
        }
    }

    webView.webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            if (request == null || !isShieldsEnabled() || request.isForMainFrame) {
                return super.shouldInterceptRequest(view, request)
            }
            val url = request.url?.toString() ?: return null
            val sourceUrl = request.requestHeaders["Referer"] ?: ""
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

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            val safeUrl = url ?: return
            onPageStateChanged(safeUrl, false, 100, view?.canGoBack() == true, view?.canGoForward() == true)
            onCheckCaptchaCookies(safeUrl)

            if (isShieldsEnabled() && safeUrl.startsWith("http")) {
                val cosmetic = NativeBridge.adblockCosmetic(safeUrl)
                if (cosmetic.hideSelectors.isNotEmpty() || cosmetic.injectedScript.isNotEmpty()) {
                    val selectorsJson = JSONArray(cosmetic.hideSelectors).toString()
                    val scriptJson = JSONObject.quote(cosmetic.injectedScript)
                    view?.evaluateJavascript(
                        "window.__putAirApplyCosmetics && window.__putAirApplyCosmetics($selectorsJson, $scriptJson);",
                        null
                    )
                }
            }
        }
    }

    return webView
}

private fun openTokenPfd(
    context: Context,
    token: String,
    selectedFiles: ConcurrentHashMap<String, PickedFileMeta>,
    blobTempFiles: ConcurrentHashMap<String, File>
): Pair<ParcelFileDescriptor, Long>? {
    selectedFiles[token]?.let { meta ->
        val pfd = runCatching { context.contentResolver.openFileDescriptor(meta.uri, "r") }.getOrNull()
        if (pfd != null) {
            val size = if (meta.sizeBytes > 0L) meta.sizeBytes else pfd.statSize.coerceAtLeast(0L)
            return pfd to size
        }
    }
    blobTempFiles.remove(token)?.let { file ->
        val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
        if (pfd != null) {
            val len = file.length()
            // Unlink temp file safely on Linux while fd remains open
            runCatching { file.delete() }
            return pfd to len
        }
    }
    return null
}

private fun queryUriMeta(context: Context, uri: Uri): PickedFileMeta {
    var name = "upload.bin"
    var size = 0L
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
    return PickedFileMeta(
        token = "file_${UUID.randomUUID()}",
        uri = uri,
        displayName = name,
        sizeBytes = size,
        mimeType = mime
    )
}

private fun readAssetText(context: Context, fileName: String): String =
    runCatching { context.assets.open(fileName).bufferedReader().use { it.readText() } }.getOrDefault("")

private fun inferAdblockResourceType(url: String, accept: String?): String {
    val lower = url.lowercase()
    return when {
        lower.endsWith(".js") || lower.contains(".js?") -> "script"
        lower.endsWith(".css") || lower.contains(".css?") -> "stylesheet"
        lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".webp") || lower.endsWith(".gif") -> "image"
        accept?.contains("text/css") == true -> "stylesheet"
        accept?.contains("image/") == true -> "image"
        else -> "xmlhttprequest"
    }
}

/**
 * Strips common tracking query params (`utm_*`, `fbclid`, `gclid`, `mc_eid`) and upgrades
 * clearnet HTTP to HTTPS while preserving `.onion` and loopback addresses untouched.
 */
fun sanitizeBrowserUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "https://duckduckgo.com"
    val withScheme = when {
        trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
        trimmed.contains(".onion", ignoreCase = true) -> "http://$trimmed"
        trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
        else -> "https://duckduckgo.com/?q=${Uri.encode(trimmed)}"
    }
    val parsed = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return withScheme
    val host = parsed.host?.lowercase().orEmpty()
    val isOnionOrLoopback = host.endsWith(".onion") || host == "127.0.0.1" || host == "localhost"
    val scheme = if (!isOnionOrLoopback && parsed.scheme.equals("http", ignoreCase = true)) "https" else parsed.scheme

    val strippedParams = setOf("fbclid", "gclid", "dclid", "msclkid", "mc_eid", "igshid", "ref_src")
    val builder = parsed.buildUpon().scheme(scheme).clearQuery()
    parsed.queryParameterNames.forEach { key ->
        val lk = key.lowercase()
        if (!lk.startsWith("utm_") && lk !in strippedParams) {
            parsed.getQueryParameters(key).forEach { value ->
                builder.appendQueryParameter(key, value)
            }
        }
    }
    return builder.build().toString()
}
