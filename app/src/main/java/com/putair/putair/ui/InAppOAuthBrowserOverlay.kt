package com.putair.putair.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.putair.putair.R
import java.util.Locale

/**
 * Dedicated in-window OAuth2 Browser Overlay (zero `Dialog` / `ModalBottomSheet` windows,
 * zero Chrome Custom Tabs, zero external browser redirects).
 *
 * Strictly routes 100% of rclone OAuth2 providers—including Google Drive, Google Photos,
 * Google Cloud Storage, Dropbox, OneDrive, Box, pCloud, Yandex, Koofr, etc.—through an
 * embedded, hardened Chrome-identity WebView:
 * - Strips `; wv` and `Version/...` tokens from the default Chromium UA and sets modern
 *   `UserAgentMetadata` + clears `X-Requested-With` via `WebSettingsCompat`.
 * - Allows `http://127.0.0.1:53682/...` and `http://localhost:53682/...` loopback redirects
 *   directly in-place with zero AdBlock interception.
 * - Handles OAuth popups (`onCreateWindow`) in-place inside the same WebView.
 * - Driven exclusively by `FileManagerScreen`'s single reactive 250ms poller on `Dispatchers.IO`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppOAuthBrowserOverlay(
    request: FmOAuthBrowserRequest,
    statusMessage: String,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val currentOnCancel by rememberUpdatedState(onCancel)

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember(request.authUrl, request.authUrlSeq) { mutableIntStateOf(10) }
    var canGoBack by remember(request.authUrl, request.authUrlSeq) { mutableStateOf(false) }
    var currentHostLabel by remember(request.authUrl, request.authUrlSeq) {
        mutableStateOf(extractHostLabel(request.authUrl))
    }
    var localStatusOverride by remember(request.authUrl, request.authUrlSeq) { mutableStateOf("") }

    fun destroyOAuthWebView() {
        val wv = webViewRef
        webViewRef = null
        if (wv != null) {
            runCatching {
                wv.stopLoading()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.webChromeClient = null
                wv.webViewClient = WebViewClient()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.removeAllViews()
                wv.destroy()
            }
        }
    }

    DisposableEffect(request.authUrl, request.authUrlSeq) {
        onDispose {
            destroyOAuthWebView()
        }
    }

    // IME-first Back handling -> WebView history -> clean OAuth cancel
    BackHandler(enabled = true) {
        when {
            imeVisible -> {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
            webViewRef?.canGoBack() == true -> {
                webViewRef?.goBack()
            }
            else -> {
                destroyOAuthWebView()
                currentOnCancel()
            }
        }
    }

    val effectiveStatus = localStatusOverride.ifBlank {
        statusMessage.ifBlank { stringResource(R.string.fm_oauth_waiting_callback) }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .testTag("fm_oauth_browser_overlay")
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            OAuthBrowserTopBar(
                providerDisplayName = request.providerDisplayName,
                hostLabel = currentHostLabel,
                statusLabel = effectiveStatus,
                canGoBack = canGoBack,
                onGoBack = { webViewRef?.takeIf { it.canGoBack() }?.goBack() },
                onReload = { webViewRef?.reload() },
                onCancel = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    destroyOAuthWebView()
                    currentOnCancel()
                }
            )

            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { (loadProgress / 100f).coerceIn(0.05f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            } else {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
            }

            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("fm_oauth_webview"),
                factory = { ctx ->
                    createOAuthWebView(
                        context = ctx,
                        initialUrl = request.authUrl,
                        onProgress = { progress -> loadProgress = progress },
                        onNavigationChanged = { host, backAvailable ->
                            if (host.isNotBlank()) currentHostLabel = host
                            canGoBack = backAvailable
                        },
                        onLoopbackReached = {
                            localStatusOverride = ctx.getString(R.string.fm_oauth_exchanging_token)
                        }
                    ).also { created ->
                        webViewRef = created
                    }
                }
            )
        }
    }
}

@Composable
private fun OAuthBrowserTopBar(
    providerDisplayName: String,
    hostLabel: String,
    statusLabel: String,
    canGoBack: Boolean,
    onGoBack: () -> Unit,
    onReload: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainer)
            .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = colors.onPrimaryContainer,
                modifier = Modifier.size(17.dp)
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp)
        ) {
            Text(
                text = stringResource(R.string.fm_oauth_provider_sign_in_title, providerDisplayName),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (hostLabel.isNotBlank()) "$hostLabel • $statusLabel" else statusLabel,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        IconButton(
            onClick = onGoBack,
            enabled = canGoBack,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("fm_oauth_back_button")
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.fm_oauth_back_cd),
                modifier = Modifier.size(20.dp)
            )
        }

        IconButton(
            onClick = onReload,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("fm_oauth_reload_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.fm_oauth_reload_cd),
                modifier = Modifier.size(20.dp)
            )
        }

        IconButton(
            onClick = onCancel,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("fm_oauth_cancel_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.fm_oauth_cancel_cd),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createOAuthWebView(
    context: Context,
    initialUrl: String,
    onProgress: (Int) -> Unit,
    onNavigationChanged: (host: String, canGoBack: Boolean) -> Unit,
    onLoopbackReached: () -> Unit
): WebView {
    val webView = WebView(context)
    webView.layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )
    webView.visibility = View.VISIBLE
    webView.isFocusable = true
    webView.isFocusableInTouchMode = true

    val settings = webView.settings
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    @Suppress("DEPRECATION")
    settings.databaseEnabled = true
    settings.javaScriptCanOpenWindowsAutomatically = true
    settings.setSupportMultipleWindows(true)
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.cacheMode = WebSettings.LOAD_DEFAULT

    applyCleanChromeOAuthIdentity(context, settings)

    val cookieManager = CookieManager.getInstance()
    cookieManager.setAcceptCookie(true)
    cookieManager.setAcceptThirdPartyCookies(webView, true)

    webView.webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            onProgress(newProgress)
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val tempChild = WebView(context)
            tempChild.settings.javaScriptEnabled = true
            applyCleanChromeOAuthIdentity(context, tempChild.settings)
            tempChild.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    child: WebView?,
                    req: WebResourceRequest?
                ): Boolean {
                    val target = req?.url?.toString().orEmpty()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        webView.loadUrl(target)
                    }
                    runCatching { child?.destroy() }
                    return true
                }

                override fun onPageStarted(child: WebView?, url: String?, favicon: Bitmap?) {
                    val target = url.orEmpty()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        webView.loadUrl(target)
                    }
                    runCatching { child?.destroy() }
                }
            }
            transport.webView = tempChild
            resultMsg.sendToTarget()
            return true
        }
    }

    webView.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            val uri = request?.url ?: return false
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme == "http" || scheme == "https") {
                if (isLoopbackHost(uri.host)) {
                    onLoopbackReached()
                }
                return false
            }
            // Strictly stay inside the in-app OAuth browser; never bounce to external browsers.
            return true
        }

        // Zero AdBlock/Shields interception for OAuth flows and 127.0.0.1 loopback callbacks.
        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? = null

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            val safeUrl = url.orEmpty()
            onNavigationChanged(extractHostLabel(safeUrl), view?.canGoBack() == true)
            if (isLoopbackUrl(safeUrl)) {
                onLoopbackReached()
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            val safeUrl = url.orEmpty()
            onNavigationChanged(extractHostLabel(safeUrl), view?.canGoBack() == true)
            if (isLoopbackUrl(safeUrl)) {
                onLoopbackReached()
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame == true && isLoopbackHost(request.url?.host)) {
                onLoopbackReached()
            }
        }
    }

    webView.loadUrl(initialUrl)
    return webView
}

private fun applyCleanChromeOAuthIdentity(context: Context, settings: WebSettings) {
    val defaultUa = runCatching { WebSettings.getDefaultUserAgent(context) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: runCatching { settings.userAgentString }.getOrDefault("")

    val chromeMatch = OAUTH_CHROME_VERSION_REGEX.find(defaultUa)
    val chromeFull = chromeMatch?.value ?: "Chrome/134.0.0.0"
    val chromeMajor = chromeMatch?.groupValues?.getOrNull(1) ?: "134"

    val cleanedUa = defaultUa
        .replace(OAUTH_WV_AFTER_SEMI_REGEX, "")
        .replace(OAUTH_WV_BEFORE_SEMI_REGEX, "")
        .replace(OAUTH_VERSION_TOKEN_REGEX, "")
        .replace(OAUTH_MULTI_SPACE_REGEX, " ")
        .trim()
        .ifBlank {
            "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; K) AppleWebKit/537.36 (KHTML, like Gecko) $chromeFull Mobile Safari/537.36"
        }
    settings.userAgentString = cleanedUa

    if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
        runCatching {
            val chromeVer = chromeFull.substringAfter('/')
            val brands = listOf(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium")
                    .setMajorVersion(chromeMajor)
                    .setFullVersion(chromeVer)
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Google Chrome")
                    .setMajorVersion(chromeMajor)
                    .setFullVersion(chromeVer)
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Not-A.Brand")
                    .setMajorVersion("99")
                    .setFullVersion("99.0.0.0")
                    .build()
            )
            val metadata = UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(chromeVer)
                .setPlatform("Android")
                .setPlatformVersion(Build.VERSION.RELEASE ?: "16")
                .setArchitecture("")
                .setModel(Build.MODEL ?: "K")
                .setMobile(true)
                .setBitness(UserAgentMetadata.BITNESS_DEFAULT)
                .setWow64(false)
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

private fun extractHostLabel(url: String): String =
    runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")

private fun isLoopbackHost(host: String?): Boolean {
    val h = host?.lowercase(Locale.US)?.trim() ?: return false
    return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
}

private fun isLoopbackUrl(url: String): Boolean =
    isLoopbackHost(extractHostLabel(url))

private val OAUTH_CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)(?:\\.\\d+){0,3}")
private val OAUTH_WV_AFTER_SEMI_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
private val OAUTH_WV_BEFORE_SEMI_REGEX = Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_VERSION_TOKEN_REGEX = Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_MULTI_SPACE_REGEX = Regex("\\s{2,}")
