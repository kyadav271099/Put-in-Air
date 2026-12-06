package com.putair.putair.ui

import android.annotation.SuppressLint
import android.content.Context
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
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.putair.putair.R
import com.putair.putair.upload.UploadForegroundService
import java.util.Locale

/**
 * Dedicated in-window OAuth2 Browser Overlay (zero `Dialog` / `ModalBottomSheet` windows).
 *
 * - **Google OAuth (`drive`, `googlephotos`, `googlecloudstorage`, or `accounts.google.com`)**:
 *   Immediately engages `UploadForegroundService.startForOAuthKeepAlive(...)` so Android 17 never
 *   freezes `librclone.so`'s `127.0.0.1:53682` callback listener, launches **Chrome Custom Tabs**
 *   (eliminating Google's `403: disallowed_useragent`), and displays a sleek Material 3 Expressive
 *   `"Waiting for browser sign-in…"` card with 1-tap **"Reopen Browser"** and **"Cancel"**.
 * - **All other OAuth providers (Dropbox, OneDrive, Box, pCloud, Yandex, etc.)**:
 *   Uses the fast embedded Chrome-identity `WebView` with zero AdBlock interception, popup support,
 *   and 1-tap Chrome Custom Tabs fallback if a provider ever blocks embedded login.
 * - **Single Reactive Poller:** OAuth completion/step transitions are driven exclusively by
 *   `FileManagerScreen`'s 250ms reactive poller + `ON_RESUME` check (no competing pollers).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppOAuthBrowserOverlay(
    request: FmOAuthBrowserRequest,
    statusMessage: String,
    onCancel: () -> Unit,
    onCustomTabLaunched: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val currentOnCancel by rememberUpdatedState(onCancel)
    val currentOnCustomTabLaunched by rememberUpdatedState(onCustomTabLaunched)
    val currentOnError by rememberUpdatedState(onError)

    val preferCustomTabsInitial = remember(request.providerId, request.authUrl) {
        shouldUseCustomTabsForOAuth(request.providerId, request.authUrl)
    }
    var useCustomTabsMode by remember(request.authUrl, request.authUrlSeq) {
        mutableStateOf(preferCustomTabsInitial)
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember(request.authUrl, request.authUrlSeq) { mutableIntStateOf(10) }
    var currentHostLabel by remember(request.authUrl, request.authUrlSeq) {
        mutableStateOf(extractHostLabel(request.authUrl))
    }
    var localStatusOverride by remember(request.authUrl, request.authUrlSeq) { mutableStateOf("") }
    var showCustomTabBanner by remember(request.authUrl, request.authUrlSeq) { mutableStateOf(false) }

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

    fun launchOAuthCustomTab() {
        keyboardController?.hide()
        focusManager.clearFocus()
        destroyOAuthWebView()
        useCustomTabsMode = true
        UploadForegroundService.startForOAuthKeepAlive(context, request.providerDisplayName)
        val launched = launchChromeCustomTabOrBrowser(context, request.authUrl)
        if (launched) {
            currentOnCustomTabLaunched()
        } else {
            UploadForegroundService.stopOAuthKeepAlive(context)
            currentOnError("Could not open browser for sign-in.")
        }
    }

    // Auto-launch Chrome Custom Tabs immediately for Google OAuth providers
    LaunchedEffect(request.authUrl, request.authUrlSeq, preferCustomTabsInitial) {
        if (preferCustomTabsInitial) {
            launchOAuthCustomTab()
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
            !useCustomTabsMode && webViewRef?.canGoBack() == true -> {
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

    if (useCustomTabsMode) {
        OAuthCustomTabsWaitingOverlay(
            providerDisplayName = request.providerDisplayName,
            accountName = request.accountName,
            statusMessage = effectiveStatus,
            onReopenBrowser = ::launchOAuthCustomTab,
            onCancel = {
                destroyOAuthWebView()
                currentOnCancel()
            },
            modifier = modifier
        )
        return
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
                onUseSystemBrowser = ::launchOAuthCustomTab,
                onCancel = {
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

            AnimatedVisibility(visible = showCustomTabBanner) {
                OAuthSystemBrowserFallbackBanner(
                    onContinueInSystemBrowser = ::launchOAuthCustomTab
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
                        onDisallowedAgentDetected = { showCustomTabBanner = true },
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
private fun OAuthCustomTabsWaitingOverlay(
    providerDisplayName: String,
    accountName: String,
    statusMessage: String,
    onReopenBrowser: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(20.dp)
            .testTag("fm_oauth_custom_tabs_waiting_overlay"),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(colors.surface)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(24.dp))
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = colors.onPrimaryContainer,
                    modifier = Modifier.size(24.dp)
                )
            }

            Text(
                text = stringResource(R.string.fm_oauth_waiting_browser_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )

            Text(
                text = stringResource(R.string.fm_oauth_waiting_browser_body, providerDisplayName),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            if (accountName.isNotBlank()) {
                Text(
                    text = "$providerDisplayName • $accountName",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
            )

            Text(
                text = statusMessage,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("fm_oauth_cancel_button")
                ) {
                    Text(stringResource(R.string.action_cancel), maxLines = 1)
                }

                Button(
                    onClick = onReopenBrowser,
                    modifier = Modifier
                        .weight(1.3f)
                        .height(48.dp)
                        .testTag("fm_oauth_reopen_browser_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInBrowser,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.fm_oauth_reopen_browser),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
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

internal fun shouldUseCustomTabsForOAuth(providerId: String, authUrl: String): Boolean {
    val base = providerId.substringBefore(':').lowercase(Locale.US).trim()
    if (base == "drive" || base == "googlephotos" || base == "googlecloudstorage" || base == "gcs") {
        return true
    }
    val host = extractHostLabel(authUrl).lowercase(Locale.US)
    return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
}

internal fun launchChromeCustomTabOrBrowser(context: Context, url: String): Boolean {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
    val customTabOk = runCatching {
        val customTabsIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(false)
            .build()
        customTabsIntent.launchUrl(context, uri)
        true
    }.getOrDefault(false)
    if (customTabOk) return true

    return runCatching {
        val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(fallback)
        true
    }.getOrDefault(false)
}

@SuppressLint("SetJavaScriptEnabled")
private fun createOAuthWebView(
    context: Context,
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
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme == "http" || scheme == "https") {
                if (isLoopbackHost(uri.host)) {
                    onLoopbackReached()
                }
                return false
            }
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
        ): WebResourceResponse? = null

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
                val host = request.url?.host.orEmpty().lowercase(Locale.US)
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
    val h = host?.lowercase(Locale.US)?.trim() ?: return false
    return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
}

private fun isLoopbackUrl(url: String): Boolean =
    isLoopbackHost(extractHostLabel(url))

private fun looksLikeDisallowedUserAgent(url: String, title: String?): Boolean {
    val u = url.lowercase(Locale.US)
    val t = title.orEmpty().lowercase(Locale.US)
    return u.contains("disallowed_useragent") ||
        t.contains("disallowed_useragent") ||
        (t.contains("403") && (u.contains("accounts.google.com") || t.contains("access blocked")))
}

private val OAUTH_CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)(?:\\.\\d+){0,3}")
private val OAUTH_WV_AFTER_SEMI_REGEX = Regex(";\\s*wv\\b", RegexOption.IGNORE_CASE)
private val OAUTH_WV_BEFORE_SEMI_REGEX = Regex("\\bwv\\s*;\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_VERSION_TOKEN_REGEX = Regex("\\bVersion/\\d+(?:\\.\\d+)*\\s*", RegexOption.IGNORE_CASE)
private val OAUTH_MULTI_SPACE_REGEX = Regex("\\s{2,}")
