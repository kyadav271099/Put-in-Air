package com.putair.putair.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.example.R
import com.example.ui.theme.LocalPutAirColors
import com.putair.putair.tor.OrbotProxyManager
import com.putair.putair.tor.TorConnectionState
import com.putair.putair.upload.UploadDispatchRequest
import java.net.URLEncoder

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    torConnectionState: TorConnectionState,
    isTorEnabled: Boolean,
    onUploadIntercepted: (UploadDispatchRequest) -> Unit,
    onNavigateToUploads: () -> Unit,
    onOpenQuickUpload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val semantic = LocalPutAirColors.current

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var addressText by remember { mutableStateOf(DEFAULT_START_URL) }
    var currentUrl by remember { mutableStateOf(DEFAULT_START_URL) }
    var isLoading by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var interceptedBannerText by remember { mutableStateOf<String?>(null) }

    var pendingFileChooserCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val jsBridge = remember {
        UploadJsBridge { request ->
            onUploadIntercepted(request)
            interceptedBannerText = "Handed off ${request.overrideFileName ?: "file"} to Background Upload Engine"
        }
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFileChooserCallback
        pendingFileChooserCallback = null
        if (callback == null) return@rememberLauncherForActivityResult

        val uris = mutableListOf<Uri>()
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            if (data != null) {
                val clipData = data.clipData
                if (clipData != null) {
                    for (i in 0 until clipData.itemCount) {
                        clipData.getItemAt(i).uri?.let { uris.add(it) }
                    }
                } else {
                    data.data?.let { uris.add(it) }
                }
            }
        }

        // Persist read permission safely where supported (Android 17 explicit URI permission discipline)
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }

        if (uris.isNotEmpty()) {
            jsBridge.recordUserSelectedFiles(uris)
            callback.onReceiveValue(uris.toTypedArray())
        } else {
            callback.onReceiveValue(null)
        }
    }

    BackHandler(enabled = canGoBack) {
        webViewRef?.goBack()
    }

    LaunchedEffect(interceptedBannerText) {
        if (interceptedBannerText != null) {
            kotlinx.coroutines.delay(4500L)
            interceptedBannerText = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingFileChooserCallback?.onReceiveValue(null)
            pendingFileChooserCallback = null
        }
    }

    fun navigateToInput(raw: String) {
        focusManager.clearFocus()
        val resolved = normalizeBrowserAddress(raw, isTorEnabled)
        addressText = resolved
        webViewRef?.loadUrl(resolved)
    }

    val isTorActive = isTorEnabled && torConnectionState == TorConnectionState.TOR_CONNECTED
    val isOnionPage = OrbotProxyManager.isOnionHost(currentUrl)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        // Top Chromium Browser Chrome
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Omnibox + Tor Active / Direct Badge
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(
                            1.dp,
                            if (isOnionPage) semantic.torAccent else semantic.cardBorder
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = when {
                                    isOnionPage -> Icons.Filled.Security
                                    currentUrl.startsWith("https://") -> Icons.Filled.Lock
                                    else -> Icons.Filled.Language
                                },
                                contentDescription = null,
                                tint = when {
                                    isOnionPage -> semantic.torAccent
                                    currentUrl.startsWith("https://") -> semantic.directAccent
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp)
                            )

                            BasicTextField(
                                value = addressText,
                                onValueChange = { addressText = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.labelMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = { navigateToInput(addressText) }
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("browser_url_input"),
                                decorationBox = { innerTextField ->
                                    if (addressText.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.browser_url_placeholder),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    innerTextField()
                                }
                            )
                        }
                    }

                    // Live Tor Active / Direct Badge
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isTorActive) semantic.torContainer else semantic.directContainer,
                        border = BorderStroke(
                            1.dp,
                            if (isTorActive) semantic.torAccent.copy(alpha = 0.6f) else semantic.directAccent.copy(alpha = 0.5f)
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onNavigateToUploads)
                            .testTag("browser_tor_badge")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (isTorActive) semantic.torAccent else semantic.directAccent)
                            )
                            Text(
                                text = stringResource(
                                    if (isTorActive) R.string.tor_badge_active else R.string.tor_badge_direct
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isTorActive) semantic.onTorContainer else semantic.directAccent
                            )
                        }
                    }
                }

                // Navigation controls + Quick Upload trigger
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        IconButton(
                            onClick = { webViewRef?.goBack() },
                            enabled = canGoBack,
                            modifier = Modifier.testTag("browser_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.browser_back_cd)
                            )
                        }
                        IconButton(
                            onClick = { webViewRef?.goForward() },
                            enabled = canGoForward,
                            modifier = Modifier.testTag("browser_forward_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = stringResource(R.string.browser_forward_cd)
                            )
                        }
                        IconButton(
                            onClick = {
                                if (isLoading) webViewRef?.stopLoading() else webViewRef?.reload()
                            },
                            modifier = Modifier.testTag("browser_reload_stop_button")
                        ) {
                            Icon(
                                imageVector = if (isLoading) Icons.Filled.Close else Icons.Filled.Refresh,
                                contentDescription = stringResource(
                                    if (isLoading) R.string.browser_stop_cd else R.string.browser_reload_cd
                                )
                            )
                        }
                        IconButton(
                            onClick = {
                                addressText = DEFAULT_START_URL
                                webViewRef?.loadDataWithBaseURL(
                                    "https://httpbin.org/",
                                    START_PAGE_HTML,
                                    "text/html",
                                    "UTF-8",
                                    null
                                )
                            },
                            modifier = Modifier.testTag("browser_home_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Home,
                                contentDescription = stringResource(R.string.browser_home_cd)
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.browser_intercept_active),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onOpenQuickUpload)
                                .testTag("browser_quick_upload_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CloudUpload,
                                    contentDescription = stringResource(R.string.browser_direct_upload_action),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = stringResource(R.string.browser_direct_upload_action),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
            }
        }

        // Loading progress bar
        if (isLoading) {
            LinearProgressIndicator(
                progress = { (loadProgress / 100f).coerceIn(0.05f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp),
                color = if (isTorActive) semantic.torAccent else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }

        // Handoff confirmation toast banner
        AnimatedVisibility(visible = interceptedBannerText != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onNavigateToUploads)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = interceptedBannerText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "VIEW →",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Chromium Blink + V8 WebView powered by androidx.webkit
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("chromium_webview"),
            factory = { ctx ->
                WebView(ctx).apply {
                    val webView = this
                    webViewRef = webView

                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(webView, true)
                    }

                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowContentAccess = true
                        allowFileAccess = false
                        setSupportMultipleWindows(false)
                        builtInZoomControls = true
                        displayZoomControls = false
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    }

                    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true)
                    }
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
                        WebSettingsCompat.setSafeBrowsingEnabled(settings, true)
                    }

                    addJavascriptInterface(jsBridge, UploadJsBridge.BRIDGE_NAME)

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val uri = request?.url ?: return false
                            val scheme = uri.scheme?.lowercase()
                            return scheme != "http" && scheme != "https"
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            isLoading = true
                            url?.let {
                                currentUrl = it
                                addressText = it
                            }
                            canGoBack = view?.canGoBack() == true
                            canGoForward = view?.canGoForward() == true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            isLoading = false
                            loadProgress = 100
                            url?.let {
                                currentUrl = it
                                addressText = it
                            }
                            canGoBack = view?.canGoBack() == true
                            canGoForward = view?.canGoForward() == true
                            // Inject lightweight upload interception shim
                            view?.evaluateJavascript(UploadJsBridge.INTERCEPTOR_SCRIPT, null)
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            loadProgress = newProgress
                            isLoading = newProgress in 1..99
                        }

                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            pendingFileChooserCallback?.onReceiveValue(null)
                            pendingFileChooserCallback = filePathCallback

                            val allowMultiple =
                                fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                            val pickerIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                                addFlags(
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                )
                            }

                            return try {
                                fileChooserLauncher.launch(pickerIntent)
                                true
                            } catch (_: Exception) {
                                pendingFileChooserCallback?.onReceiveValue(null)
                                pendingFileChooserCallback = null
                                false
                            }
                        }
                    }

                    // Load interactive built-in relay launchpad with live upload test bench
                    loadDataWithBaseURL(
                        "https://httpbin.org/",
                        START_PAGE_HTML,
                        "text/html",
                        "UTF-8",
                        null
                    )
                }
            },
            update = { view ->
                webViewRef = view
            }
        )
    }
}

private fun normalizeBrowserAddress(rawInput: String, isTorEnabled: Boolean): String {
    val trimmed = rawInput.trim()
    if (trimmed.isBlank()) return DEFAULT_START_URL
    if (trimmed.startsWith("https://", ignoreCase = true) ||
        trimmed.startsWith("http://", ignoreCase = true)
    ) {
        return trimmed
    }
    if (!trimmed.contains(" ") && trimmed.contains(".")) {
        return if (trimmed.lowercase().endsWith(".onion")) {
            "http://$trimmed"
        } else {
            "https://$trimmed"
        }
    }
    val encoded = URLEncoder.encode(trimmed, "UTF-8")
    return if (isTorEnabled) {
        "https://duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion/?q=$encoded"
    } else {
        "https://duckduckgo.com/?q=$encoded"
    }
}

private const val DEFAULT_START_URL = "https://httpbin.org/post"

private val START_PAGE_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>put in air — Relay Launchpad</title>
<style>
  :root { color-scheme: dark; }
  body {
    margin: 0; padding: 24px 18px 40px;
    background: #090D12; color: #F1F5F9;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  }
  .card {
    background: #10161F; border: 1px solid #2B384A;
    border-radius: 16px; padding: 18px; margin-bottom: 16px;
  }
  h1 { font-size: 20px; margin: 0 0 6px; letter-spacing: -0.02em; }
  p { font-size: 13px; color: #94A3B8; line-height: 1.5; margin: 0 0 14px; }
  .pill {
    display: inline-block; font-family: monospace; font-size: 11px;
    padding: 4px 10px; border-radius: 999px; margin-bottom: 12px;
    background: #0A2A3D; color: #38BDF8; border: 1px solid #1E4E6E;
  }
  .links { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
  a.tile {
    display: block; text-decoration: none; color: #F1F5F9;
    background: #17202D; border: 1px solid #2B384A;
    border-radius: 12px; padding: 12px;
  }
  a.tile strong { display: block; font-size: 13px; margin-bottom: 4px; }
  a.tile span { font-size: 11px; color: #94A3B8; font-family: monospace; word-break: break-all; }
  label { display: block; font-size: 12px; color: #94A3B8; margin-bottom: 6px; }
  input[type="file"] {
    width: 100%; box-sizing: border-box; padding: 12px;
    border-radius: 10px; background: #17202D; border: 1px dashed #38BDF8;
    color: #F1F5F9; margin-bottom: 12px;
  }
  button {
    width: 100%; padding: 13px; border: none; border-radius: 12px;
    background: #38BDF8; color: #031926; font-weight: 700; font-size: 14px;
  }
</style>
</head>
<body>
  <div class="card">
    <div class="pill">BLINK + V8 • UPLOAD BRIDGE ARMED</div>
    <h1>put in air Relay Browser</h1>
    <p>Any file upload started via &lt;input type="file"&gt;, HTML forms, XHR, or fetch() is automatically handed off to the chunked SHA-256 foreground service.</p>
    <form action="https://httpbin.org/post" method="POST" enctype="multipart/form-data">
      <label for="testFile">Test Browser-Intercepted Chunked Upload (httpbin.org/post)</label>
      <input id="testFile" name="file" type="file" required />
      <button type="submit">Intercept &amp; Put In Air</button>
    </form>
  </div>

  <div class="card">
    <h1>Quick Destinations</h1>
    <p>Switch Tor ON in the Uploads top bar before opening .onion hidden services.</p>
    <div class="links">
      <a class="tile" href="https://check.torproject.org">
        <strong>Tor Check</strong>
        <span>check.torproject.org</span>
      </a>
      <a class="tile" href="https://duckduckgo.com">
        <strong>DuckDuckGo</strong>
        <span>duckduckgo.com</span>
      </a>
      <a class="tile" href="https://duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion">
        <strong>DuckDuckGo Onion</strong>
        <span>.onion v3 hidden service</span>
      </a>
      <a class="tile" href="https://httpbin.org/forms/post">
        <strong>HTTPBin Form</strong>
        <span>httpbin.org/forms/post</span>
      </a>
    </div>
  </div>
</body>
</html>
""".trimIndent()
