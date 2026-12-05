package com.putair.putair

import android.content.Intent
import android.os.Bundle
import android.view.Choreographer
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.putair.putair.ui.theme.PutInAirTheme
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val pendingBrowserUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        splash.setOnExitAnimationListener { it.remove() }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        enableEdgeToEdge()

        handleIncomingIntent(intent)

        // Defer native Rust/C++20 + JS asset init until right after frame 1 renders (<16ms cold start)
        val app = application as PutInAirApp
        Choreographer.getInstance().postFrameCallback {
            reportFullyDrawn()
            app.warmUpNativeAsync()
        }

        setContent {
            PutInAirTheme(darkTheme = true) {
                PutInAirRoot(
                    pendingUrl = pendingBrowserUrl.value,
                    onPendingUrlConsumed = { pendingBrowserUrl.value = null },
                    onRequestOpenUrl = { url -> pendingBrowserUrl.value = url }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Zero synchronous disk, SQLite, or JNI blocking on the main thread.
    }

    override fun onResume() {
        super.onResume()
        // Swap live foreground KeepAliveWebView MutableContextWrapper to this Activity (if created)
        // with zero disk, SQLite, or JNI blocking.
        (application as? PutInAirApp)?.onActivityResumed(this)
    }

    override fun onPause() {
        super.onPause()
        // Zero blocking work on the main thread (<2ms): defer CookieManager flush off-frame
        // on Dispatchers.IO so Chromium's cookie lock never contends with the IApplicationThread
        // visibility transition.
        keepUploadsAliveIfBackgroundedAsync(flushCookies = true, pulseWebViews = false)
    }

    override fun onStop() {
        super.onStop()
        // Decouple KeepAliveWebView MutableContextWrapper back to applicationContext WITHOUT
        // detaching, pausing, or running blocking JNI/Binder work on the main thread (<2ms).
        (application as? PutInAirApp)?.onActivityStopped(this)
        keepUploadsAliveIfBackgroundedAsync(flushCookies = false, pulseWebViews = true, pulseDelayMs = 300L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun keepUploadsAliveIfBackgroundedAsync(
        flushCookies: Boolean,
        pulseWebViews: Boolean,
        pulseDelayMs: Long = 300L
    ) {
        val app = application as? PutInAirApp ?: return
        val appCtx = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            val hasParked = app.isWebViewRetained() && app.webViewHolder.hasParkedSessions()
            if (NativeBridge.hasActiveUploadsOrSessions() || hasParked) {
                UploadForegroundService.ensureRunning(appCtx)
                if (pulseWebViews && app.isWebViewRetained()) {
                    app.webViewHolder.pulseActiveUploadWebViews(force = true, delayMs = pulseDelayMs)
                }
            }
            if (flushCookies && app.isWebViewRetained()) {
                delay(350L)
                runCatching { CookieManager.getInstance().flush() }
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val captchaUrl = intent?.getStringExtra(UploadForegroundService.EXTRA_CAPTCHA_URL)
        if (!captchaUrl.isNullOrBlank() &&
            (captchaUrl.startsWith("http://") || captchaUrl.startsWith("https://"))
        ) {
            pendingBrowserUrl.value = captchaUrl
        }
    }
}

@Composable
private fun PutInAirRoot(
    pendingUrl: String?,
    onPendingUrlConsumed: () -> Unit,
    onRequestOpenUrl: (String) -> Unit
) {
    var currentRoute by rememberSaveable { mutableStateOf(PutAirNavRoutes.UPLOADS) }
    val tabs = PutAirNavRoutes.defaultTabs

    val context = LocalContext.current
    val activity = remember(context) { context as? ComponentActivity }
    val app = remember(context) { context.applicationContext as? PutInAirApp }

    val activeUploadCountFlow = remember {
        NativeBridge.uploads
            .map { list -> list.count { it.status == "ACTIVE" } }
            .distinctUntilChanged()
    }
    val activeUploadCount by activeUploadCountFlow.collectAsStateWithLifecycle(initialValue = 0)
    val webActiveCount by NativeBridge.webUploadActiveCount.collectAsStateWithLifecycle()
    val parkedCount by NativeBridge.parkedWebViewCount.collectAsStateWithLifecycle()
    val hasActiveOrParked = activeUploadCount > 0 || webActiveCount > 0 || parkedCount > 0

    LaunchedEffect(pendingUrl) {
        if (!pendingUrl.isNullOrBlank()) {
            currentRoute = PutAirNavRoutes.BROWSER
        }
    }

    // Back from secondary tabs (Diagnostics or Browser Home) returns cleanly to Uploads
    BackHandler(enabled = currentRoute != PutAirNavRoutes.UPLOADS) {
        currentRoute = PutAirNavRoutes.UPLOADS
    }

    // Back from root Uploads tab NEVER destroys MainActivity while uploads or parked WebViews
    // are active: move task to background smoothly so parked KeepAliveWebViews stay attached.
    BackHandler(enabled = currentRoute == PutAirNavRoutes.UPLOADS && hasActiveOrParked) {
        val stillActive = NativeBridge.hasAnyActiveUpload() ||
            (app?.isWebViewRetained() == true && app.webViewHolder.parkedCount() > 0)
        if (stillActive) {
            UploadForegroundService.ensureRunning(context.applicationContext)
            activity?.moveTaskToBack(true)
        } else {
            activity?.finish()
        }
    }

    val navigateTo: (String) -> Unit = remember {
        { route -> currentRoute = route }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpandedScreen = maxWidth >= 700.dp
        if (isExpandedScreen) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail {
                    tabs.forEach { tab ->
                        val isSelected = currentRoute == tab.route
                        val label = stringResource(tab.labelRes)
                        NavigationRailItem(
                            selected = isSelected,
                            onClick = { navigateTo(tab.route) },
                            icon = {
                                Icon(
                                    imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = label,
                                    modifier = Modifier.size(22.dp)
                                )
                            },
                            label = { Text(label) },
                            modifier = Modifier.testTag(tab.testTag)
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    PersistentTabCanvas(
                        currentRoute = currentRoute,
                        pendingUrl = pendingUrl,
                        onPendingUrlConsumed = onPendingUrlConsumed,
                        onOpenUrlInBrowser = onRequestOpenUrl,
                        onOpenUploadsTab = { currentRoute = PutAirNavRoutes.UPLOADS }
                    )
                }
            }
        } else {
            Scaffold(
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    CompactBottomBar(
                        tabs = tabs,
                        currentRoute = currentRoute,
                        onSelectRoute = navigateTo,
                        activeUploadCountFlow = activeUploadCountFlow
                    )
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    PersistentTabCanvas(
                        currentRoute = currentRoute,
                        pendingUrl = pendingUrl,
                        onPendingUrlConsumed = onPendingUrlConsumed,
                        onOpenUrlInBrowser = onRequestOpenUrl,
                        onOpenUploadsTab = { currentRoute = PutAirNavRoutes.UPLOADS }
                    )
                }
            }
        }
    }
}

/**
 * Lazily mounts [BrowserScreen] on first visit (eliminating cold-start Chromium inflation jank
 * when launching on the Uploads tab) and thereafter keeps its single unified zero-detach deck
 * permanently mounted to the Window across tab switches, website switches, and app backgrounding
 * so `onDetachedFromWindow()` NEVER fires while a JS/WebWorker chunker is uploading.
 */
@Composable
private fun PersistentTabCanvas(
    currentRoute: String,
    pendingUrl: String?,
    onPendingUrlConsumed: () -> Unit,
    onOpenUrlInBrowser: (String) -> Unit,
    onOpenUploadsTab: () -> Unit
) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as? PutInAirApp }
    val isBrowserTab = currentRoute == PutAirNavRoutes.BROWSER
    val isUploadsTab = currentRoute == PutAirNavRoutes.UPLOADS
    val isDiagnosticsTab = currentRoute == PutAirNavRoutes.DIAGNOSTICS

    val hasRetainedWebViews = app?.isWebViewRetained() == true
    var hasMountedBrowser by rememberSaveable {
        mutableStateOf(hasRetainedWebViews)
    }
    if (!hasMountedBrowser && (hasRetainedWebViews || isBrowserTab || !pendingUrl.isNullOrBlank())) {
        hasMountedBrowser = true
    }

    LaunchedEffect(hasMountedBrowser, hasRetainedWebViews) {
        if (hasMountedBrowser && app?.isWebViewRetained() == true) {
            app.webViewHolder.resumeAllParkedWebViews()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Once mounted, BrowserScreen stays permanently attached behind opaque Uploads/Diagnostics
        // layers using alpha = 0.01f (NEVER 0f) so Chromium never freezes active upload chunkers.
        if (hasMountedBrowser) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(if (isBrowserTab) 2f else 0f)
                    .graphicsLayer { alpha = if (isBrowserTab) 1f else 0.01f }
            ) {
                BrowserScreen(
                    pendingUrlToOpen = pendingUrl,
                    onPendingUrlConsumed = onPendingUrlConsumed,
                    onOpenUploadsTab = onOpenUploadsTab,
                    isTabVisible = isBrowserTab,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (isUploadsTab) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                UploadScreen(
                    onOpenUrlInBrowser = onOpenUrlInBrowser,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (isDiagnosticsTab) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                DiagnosticsScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}
