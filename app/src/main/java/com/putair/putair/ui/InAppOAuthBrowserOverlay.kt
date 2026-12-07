package com.putair.putair.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.putair.putair.R
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

private const val OAUTH_PROFILE_PREFIX = "putair_oauth_"

/**
 * Strictly Isolated Incognito / Ephemeral In-App OAuth2 Browser Overlay
 * (zero `Dialog` / `ModalBottomSheet` windows, zero Chrome Custom Tabs, zero external redirects).
 *
 * - Every OAuth session binds a brand-new `putair_oauth_<uuid>` WebView [Profile] via
 *   `WebViewFeature.MULTI_PROFILE` BEFORE touching cookies, storage, or calling `loadUrl(...)`.
 * - NEVER calls `CookieManager.getInstance()` or `WebStorage.getInstance()`, so the main Browser
 *   tab's `DEFAULT` profile keeps all user logins, sessions, and cookies 100% untouched.
 * - Isolates OAuth popup windows (`onCreateWindow`) into the exact same ephemeral profile.
 * - Disables Autofill (`IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS`) to eliminate
 *   `cr_AutofillHintsService` NPEs and prevent cross-account credential leakage.
 * - Immediately wipes cookies/storage, destroys all OAuth WebViews, and deletes the ephemeral
 *   profile directory via `ProfileStore.getInstance().deleteProfile(...)` on completion, error,
 *   cancellation, or disposal.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppOAuthBrowserOverlay(
    request: FmOAuthBrowserRequest,
    oauthStatus: String,
    statusMessage: String,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val currentOnCancel by rememberUpdatedState(onCancel)

    val oauthProfileName = remember(request.authUrl, request.authUrlSeq) {
        "$OAUTH_PROFILE_PREFIX${UUID.randomUUID().toString().replace("-", "").take(12)}"
    }
    val sessionHandle = remember(oauthProfileName) {
        EphemeralOAuthSessionHandle(profileName = oauthProfileName)
    }

    var loadProgress by remember(oauthProfileName) { mutableIntStateOf(10) }
    var canGoBack by remember(oauthProfileName) { mutableStateOf(false) }
    var currentHostLabel by remember(oauthProfileName) {
        mutableStateOf(extractHostLabel(request.authUrl))
    }
    var localStatusOverride by remember(oauthProfileName) { mutableStateOf("") }

    // Immediately wipe & destroy the ephemeral profile on terminal OAuth states
    LaunchedEffect(oauthStatus, sessionHandle) {
        if (oauthStatus == "completed" || oauthStatus == "cancelled" || oauthStatus == "error") {
            sessionHandle.teardownOAuthWebView()
        }
    }

    DisposableEffect(sessionHandle) {
        onDispose {
            sessionHandle.teardownOAuthWebView()
        }
    }

    // IME-first Back handling -> WebView history -> clean ephemeral teardown & OAuth cancel
    BackHandler(enabled = true) {
        when {
            imeVisible -> {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
            sessionHandle.mainWebView?.canGoBack() == true -> {
                sessionHandle.mainWebView?.goBack()
            }
            else -> {
                sessionHandle.teardownOAuthWebView()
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
                onGoBack = { sessionHandle.mainWebView?.takeIf { it.canGoBack() }?.goBack() },
                onReload = { sessionHandle.mainWebView?.reload() },
                onCancel = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    sessionHandle.teardownOAuthWebView()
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
                    createIsolatedOAuthWebView(
                        context = ctx,
                        initialUrl = request.authUrl,
                        sessionHandle = sessionHandle,
                        onProgress = { progress -> loadProgress = progress },
                        onNavigationChanged = { host, backAvailable ->
                            if (host.isNotBlank()) currentHostLabel = host
                            canGoBack = backAvailable
                        },
                        onLoopbackReached = {
                            localStatusOverride = ctx.getString(R.string.fm_oauth_exchanging_token)
                        }
                    )
                },
                onRelease = {
                    sessionHandle.teardownOAuthWebView()
                }
            )
        }
    }
}

/**
 * Holds references to the isolated OAuth [Profile], main OAuth [WebView], and any popup
 * child [WebView]s so teardown is 100% deterministic, idempotent, and frees all WebViews
 * bound to [profileName] BEFORE invoking `ProfileStore.getInstance().deleteProfile(profileName)`.
 */
private class EphemeralOAuthSessionHandle(
    val profileName: String
) {
    private val tornDown = AtomicBoolean(false)

    @Volatile
    var mainWebView: WebView? = null

    @Volatile
    var boundProfile: Profile? = null

    val childWebViews = CopyOnWriteArrayList<WebView>()

    fun registerChild(child: WebView) {
        if (tornDown.get()) {
            destroySingleWebView(child)
        } else {
            childWebViews.add(child)
        }
    }

    fun destroyChild(child: WebView?) {
        if (child == null) return
        childWebViews.remove(child)
        destroySingleWebView(child)
    }

    fun teardownOAuthWebView() {
        if (!tornDown.compareAndSet(false, true)) return
        val mainHandler = Handler(Looper.getMainLooper())
        val runTeardown = Runnable {
            // 1. Detach and destroy every popup child WebView bound to this ephemeral profile FIRST
            val children = ArrayList(childWebViews)
            childWebViews.clear()
            children.forEach { destroySingleWebView(it) }

            // 2. Detach main OAuth WebView from ViewGroup and stop active loads/JS/media
            //    (NEVER call global pauseTimers() because it freezes the main Browser tab!)
            val mainWv = mainWebView
            mainWebView = null
            if (mainWv != null) {
                runCatching {
                    mainWv.webViewClient = WebViewClient()
                    mainWv.webChromeClient = null
                    mainWv.stopLoading()
                    mainWv.loadUrl("about:blank")
                    mainWv.onPause()
                    (mainWv.parent as? ViewGroup)?.removeView(mainWv)
                }
            }

            // 3. Wipe isolated profile cookies and WebStorage ONLY (never touch DEFAULT profile)
            val profile = boundProfile
            boundProfile = null
            if (profile != null) {
                runCatching { profile.cookieManager.removeAllCookies(null) }
                runCatching { profile.webStorage.deleteAllData() }
            }

            // 4. Clear history/cache and destroy main OAuth WebView so Chromium releases the renderer
            if (mainWv != null) {
                runCatching {
                    mainWv.clearHistory()
                    mainWv.clearCache(true)
                    mainWv.removeAllViews()
                    mainWv.destroy()
                }
            }

            // 5. Delete the ephemeral profile on the next main-looper tick so Chromium tears down
            //    the child renderer process cleanly with zero OOM leaks
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                val deleteTask = Runnable {
                    runCatching {
                        ProfileStore.getInstance().deleteProfile(profileName)
                    }
                }
                mainHandler.post(deleteTask)
                mainHandler.postDelayed(deleteTask, 250L)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runTeardown.run()
        } else {
            mainHandler.post(runTeardown)
        }
    }

    private fun destroySingleWebView(wv: WebView) {
        val runDestroy = Runnable {
            runCatching {
                wv.webViewClient = WebViewClient()
                wv.webChromeClient = null
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.onPause()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.clearHistory()
                wv.clearCache(true)
                wv.removeAllViews()
                wv.destroy()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runDestroy.run()
        } else {
            Handler(Looper.getMainLooper()).post(runDestroy)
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
                .background(colors.tertiaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = colors.onTertiaryContainer,
                modifier = Modifier.size(17.dp)
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.fm_oauth_provider_sign_in_title, providerDisplayName),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.tertiaryContainer)
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                        .testTag("fm_oauth_incognito_badge"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = colors.onTertiaryContainer,
                        modifier = Modifier.size(10.dp)
                    )
                    Text(
                        text = stringResource(R.string.fm_oauth_incognito_badge),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onTertiaryContainer,
                        maxLines = 1
                    )
                }
            }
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

/**
 * Sweeps any orphaned `putair_oauth_*` profiles left behind by a previous process kill/crash
 * without ever touching the `DEFAULT` profile used by the main Browser tab.
 */
private fun sweepOrphanedOAuthProfiles() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    runCatching {
        val store = ProfileStore.getInstance()
        store.allProfileNames
            .filter { it.startsWith(OAUTH_PROFILE_PREFIX) }
            .forEach { staleName ->
                runCatching { store.deleteProfile(staleName) }
            }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createIsolatedOAuthWebView(
    context: Context,
    initialUrl: String,
    sessionHandle: EphemeralOAuthSessionHandle,
    onProgress: (Int) -> Unit,
    onNavigationChanged: (host: String, canGoBack: Boolean) -> Unit,
    onLoopbackReached: () -> Unit
): WebView {
    // Sweep any leftover ephemeral OAuth profiles before binding this session's fresh profile
    sweepOrphanedOAuthProfiles()

    val webView = WebView(context)
    webView.layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )
    webView.visibility = View.VISIBLE
    webView.isFocusable = true
    webView.isFocusableInTouchMode = true
    // Prevent cr_AutofillHintsService NPE and stop autofill from mixing credentials across accounts
    webView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS

    // Bind isolated ephemeral profile BEFORE configuring cookies, storage, or calling loadUrl()
    var oauthProfile: Profile? = null
    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        runCatching {
            WebViewCompat.setProfile(webView, sessionHandle.profileName)
            oauthProfile = WebViewCompat.getProfile(webView)
        }
    }
    sessionHandle.boundProfile = oauthProfile
    sessionHandle.mainWebView = webView

    // Configure cookies STRICTLY on the isolated OAuth profile (never CookieManager.getInstance())
    oauthProfile?.cookieManager?.let { cm ->
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
    }

    configureIncognitoOAuthSettings(context, webView.settings)

    webView.webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            onProgress(newProgress)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            // OAuth sign-in pages never need camera/microphone/EME hardware access; deny silently.
            runCatching { request?.deny() }
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?
        ) {
            runCatching { callback?.invoke(origin, false, false) }
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val popupWebView = WebView(context)
            popupWebView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS

            // Bind popup child WebView to the EXACT SAME isolated OAuth profile before transport attach
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching {
                    WebViewCompat.setProfile(popupWebView, sessionHandle.profileName)
                    val childProfile = WebViewCompat.getProfile(popupWebView)
                    childProfile.cookieManager.setAcceptCookie(true)
                    childProfile.cookieManager.setAcceptThirdPartyCookies(popupWebView, true)
                }
            }
            configureIncognitoOAuthSettings(context, popupWebView.settings)
            popupWebView.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    runCatching { request?.deny() }
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    runCatching { callback?.invoke(origin, false, false) }
                }

                override fun onCloseWindow(window: WebView?) {
                    sessionHandle.destroyChild(window ?: popupWebView)
                }
            }
            sessionHandle.registerChild(popupWebView)

            popupWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    child: WebView?,
                    req: WebResourceRequest?
                ): Boolean {
                    val target = req?.url?.toString().orEmpty()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        webView.loadUrl(target)
                    }
                    sessionHandle.destroyChild(child)
                    return true
                }

                override fun onPageStarted(child: WebView?, url: String?, favicon: Bitmap?) {
                    val target = url.orEmpty()
                    if (target.startsWith("http://") || target.startsWith("https://")) {
                        webView.loadUrl(target)
                    }
                    sessionHandle.destroyChild(child)
                }
            }
            transport.webView = popupWebView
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
            // Strictly stay inside the isolated in-app OAuth browser; never leave the app.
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

@SuppressLint("SetJavaScriptEnabled")
private fun configureIncognitoOAuthSettings(context: Context, settings: WebSettings) {
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    @Suppress("DEPRECATION")
    settings.databaseEnabled = true
    @Suppress("DEPRECATION")
    settings.saveFormData = false
    settings.cacheMode = WebSettings.LOAD_NO_CACHE
    settings.javaScriptCanOpenWindowsAutomatically = true
    settings.setSupportMultipleWindows(true)
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mediaPlaybackRequiresUserGesture = true
    @Suppress("DEPRECATION")
    settings.setGeolocationEnabled(false)

    applyCleanChromeOAuthIdentity(context, settings)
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
