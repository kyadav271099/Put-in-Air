package com.putair.putair.ui

import android.annotation.SuppressLint
import android.content.Intent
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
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
import com.putair.putair.NativeBridge
import com.putair.putair.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated in-window OAuth2 Browser Overlay (zero `Dialog` / `ModalBottomSheet` windows).
 *
 * Features:
 * - Clean Chrome mobile User-Agent (strips `; wv` & `Version/x.y`), Chrome `UserAgentMetadata`,
 *   and empty `X-Requested-With` header allowlist to avoid `403: disallowed_useragent`.
 * - Full cookies + 3rd-party cookies + DOM storage + popup window support (`onCreateWindow`)
 *   for Google, Microsoft/OneDrive, Dropbox, Box, pCloud, Yandex, etc.
 * - Zero AdBlock interception; allows `http://127.0.0.1:53682/?code=...&state=...` redirect
 *   directly into rclone's local loopback listener.
 * - Polls `NativeBridge.fmGetOAuthStatusJson()` every 300ms on `Dispatchers.IO` and
 *   automatically flushes cookies, destroys the OAuth WebView, and hands off to the File Manager
 *   when Rust reports `"completed"`, `"needs_step"`, `"error"`, or `"cancelled"`.
 * - 1-tap **"System Browser"** fallback button (plus inline banner if a provider returns 403 /
 *   `disallowed_useragent`).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppOAuthBrowserOverlay(
    request: FmOAuthBrowserRequest,
    onOAuthCompleted: (accountName: String, providerType: String) -> Unit,
    onOAuthNeedsStep: (FmOAuthStatusUi) -> Unit,
    onOAuthError: (String) -> Unit,
    onCancelled: () -> Unit,
    onSystemBrowserLaunched: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val currentOnCompleted by rememberUpdatedState(onOAuthCompleted)
    val currentOnNeedsStep by rememberUpdatedState(onOAuthNeedsStep)
    val currentOnError by rememberUpdatedState(onOAuthError)
    val currentOnCancelled by rememberUpdatedState(onCancelled)
    val currentOnSystemBrowserLaunched by rememberUpdatedState(onSystemBrowserLaunched)

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember { mutableIntStateOf(10) }
    var currentHostLabel by remember(request.authUrl) {
        mutableStateOf(extractHostLabel(request.authUrl))
    }
    var statusLabel by remember(request.authUrl) {
        mutableStateOf(context.getString(R.string.fm_oauth_waiting_callback))
    }
    var showSystemBrowserBanner by remember(request.authUrl) { mutableStateOf(false) }
    var handedOff by remember(request.authUrl) { mutableStateOf(false) }
    var isCancelling by remember(request.authUrl) { mutableStateOf(false) }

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

    fun launchSystemBrowser() {
        keyboardController?.hide()
        focusManager.clearFocus()
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(request.authUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            currentOnSystemBrowserLaunched()
        }.onFailure {
            currentOnError("Could not open system browser.")
        }
    }

    fun cancelFlow() {
        if (handedOff || isCancelling) return
        isCancelling = true
        handedOff = true
        keyboardController?.hide()
        focusManager.clearFocus()
        destroyOAuthWebView()
        scope.launch {
            withContext(Dispatchers.IO) {
                NativeBridge.fmCancelOAuthLogin()
            }
            currentOnCancelled()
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
            else -> cancelFlow()
        }
    }

    // Poll Rust OAuth state machine every 300ms strictly while this overlay is open
    LaunchedEffect(request.authUrl, request.accountName) {
        while (isActive && !handedOff) {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmGetOAuthStatusJson() }
            val parsed = withContext(Dispatchers.Default) { parseFmOAuthStatus(raw) }
            when (parsed.status) {
                "exchanging_token" -> {
                    statusLabel = context.getString(R.string.fm_oauth_exchanging_token)
                }

                "completed" -> {
                    handedOff = true
                    withContext(Dispatchers.IO) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                    destroyOAuthWebView()
                    currentOnCompleted(
                        parsed.accountName.ifBlank { request.accountName },
                        parsed.providerType.ifBlank { request.providerId }
                    )
                    return@LaunchedEffect
                }

                "needs_step" -> {
                    handedOff = true
                    withContext(Dispatchers.IO) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                    destroyOAuthWebView()
                    currentOnNeedsStep(parsed)
                    return@LaunchedEffect
                }

                "error" -> {
                    handedOff = true
                    destroyOAuthWebView()
                    currentOnError(parsed.error.ifBlank { "OAuth sign-in failed." })
                    return@LaunchedEffect
                }

                "cancelled", "idle" -> {
                    if (!isCancelling) {
                        handedOff = true
                        destroyOAuthWebView()
                        currentOnCancelled()
                    }
                    return@LaunchedEffect
                }
            }
            delay(300L)
        }
    }

    DisposableEffect(request.authUrl) {
        onDispose {
            destroyOAuthWebView()
        }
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
                statusLabel = statusLabel,
                onUseSystemBrowser = ::launchSystemBrowser,
                onCancel = ::cancelFlow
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

            AnimatedVisibility(visible = showSystemBrowserBanner) {
                OAuthSystemBrowserFallbackBanner(
                    onContinueInSystemBrowser = ::launchSystemBrowser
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
                        onHostChanged = { host ->
                            if (host.isNotBlank()) currentHostLabel = host
                        },
                        onDisallowedAgentDetected = { showSystemBrowserBanner = true },
                        onLoopbackReached = {
                            statusLabel = ctx.getString(R.string.fm_oauth_exchanging_token)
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
    onUseSystemBrowser: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainer)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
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

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.fm_oauth_signing_in_to, providerDisplayName),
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

        FilledTonalButton(
            onClick = onUseSystemBrowser,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("fm_oauth_system_browser_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.OpenInBrowser,
                contentDescription = stringResource(R.string.fm_oauth_use_system_browser_cd),
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.fm_oauth_use_system_browser),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1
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
                contentDescription = stringResource(R.string.fm_oauth_cancel_cd)
            )
        }
    }
}

@Composable
private fun OAuthSystemBrowserFallbackBanner(
    onContinueInSystemBrowser: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.tertiaryContainer)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = colors.onTertiaryContainer,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.fm_oauth_google_fallback_title),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onTertiaryContainer
            )
            Text(
                text = stringResource(R.string.fm_oauth_google_fallback_body),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onTertiaryContainer.copy(alpha = 0.9f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(
            onClick = onContinueInSystemBrowser,
            modifier = Modifier.testTag("fm_oauth_fallback_banner_button")
        ) {
            Text(
                text = stringResource(R.string.fm_oauth_google_fallback_action),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createOAuthWebView(
    context: android.content.Context,
    initialUrl: String,
    onProgress: (Int) -> Unit,
    onHostChanged: (String) -> Unit,
    onDisallowedAgentDetected: () -> Unit,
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

    applyCleanChromeOAuthIdentity(settings)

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
            // Route OAuth SSO / MFA popups directly into the main OAuth WebView so auth flows
            // (Microsoft/Google/Apple/Dropbox popups) never drop silently.
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val tempChild = WebView(context)
            tempChild.settings.javaScriptEnabled = true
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
            val scheme = uri.scheme?.lowercase().orEmpty()
            // Always load http/https (including http://127.0.0.1:53682/?code=...&state=...) directly
            // inside this WebView so rclone's local loopback listener captures the OAuth callback.
            if (scheme == "http" || scheme == "https") {
                if (isLoopbackHost(uri.host)) {
                    onLoopbackReached()
                }
                return false
            }
            // Allow external custom-scheme intents (e.g. authenticator / passkey / FIDO apps)
            return runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            // Zero AdBlock interception in the OAuth WebView
            return null
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            val safeUrl = url.orEmpty()
            val host = extractHostLabel(safeUrl)
            if (host.isNotBlank()) onHostChanged(host)
            if (isLoopbackUrl(safeUrl)) {
                onLoopbackReached()
            }
            if (looksLikeDisallowedUserAgent(safeUrl, null)) {
                onDisallowedAgentDetected()
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            val safeUrl = url.orEmpty()
            val title = view?.title
            if (looksLikeDisallowedUserAgent(safeUrl, title)) {
                onDisallowedAgentDetected()
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame == true && errorResponse?.statusCode == 403) {
                val host = request.url?.host.orEmpty().lowercase()
                if (host.contains("google.com") || host.contains("accounts.")) {
                    onDisallowedAgentDetected()
                }
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame == true && isLoopbackHost(request.url?.host)) {
                // Loopback callback page may close immediately once rclone receives the token
                onLoopbackReached()
            }
        }
    }

    webView.loadUrl(initialUrl)
    return webView
}

private fun applyCleanChromeOAuthIdentity(settings: WebSettings) {
    val defaultUa = runCatching { settings.userAgentString }.getOrDefault("")
    val chromeFull = OAUTH_CHROME_VERSION_REGEX.find(defaultUa)?.value ?: "Chrome/134.0.0.0"
    val chromeMajor = OAUTH_CHROME_VERSION_REGEX.find(defaultUa)?.groupValues?.getOrNull(1) ?: "134"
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
            val brands = listOf(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium")
                    .setMajorVersion(chromeMajor)
                    .setFullVersion(chromeFull.substringAfter('/'))
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Google Chrome")
                    .setMajorVersion(chromeMajor)
                    .setFullVersion(chromeFull.substringAfter('/'))
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Not-A.Brand")
                    .setMajorVersion("99")
                    .setFullVersion("99.0.0.0")
                    .build()
            )
            val metadata = UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(chromeFull.substringAfter('/'))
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
    val h = host?.lowercase()?.trim() ?: return false
    return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
}

private fun isLoopbackUrl(url: String): Boolean =
    isLoopbackHost(extractHostLabel(url))

private fun looksLikeDisallowedUserAgent(url: String, title: String?): Boolean {
    val u = url.lowercase()
    val t = title.orEmpty().lowercase()
    return u.contains("disallowed_useragent") ||
        t.contains("disallowed_useragent") ||
        (t.contains("403") && (u.contains("accounts.google.com") || t.contains("access blocked")))
}

private val OAUTH_CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)(?:\\.\\d+){0,3}")
private val OAUTH_WV_AFTER_SEMI_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
private val OAUTH_WV_BEFORE_SEMI_REGEX = Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_VERSION_TOKEN_REGEX = Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_MULTI_SPACE_REGEX = Regex("\\s{2,}")
