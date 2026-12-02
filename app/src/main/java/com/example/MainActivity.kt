package com.example

import android.content.Intent
import android.os.Bundle
import android.view.Choreographer
import android.view.ViewGroup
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
import androidx.compose.runtime.key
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.PutInAirTheme
import com.putair.putair.BrowserScreen
import com.putair.putair.CompactBottomBar
import com.putair.putair.DiagnosticsScreen
import com.putair.putair.ManagedWebView
import com.putair.putair.NativeBridge
import com.putair.putair.PutAirNavRoutes
import com.putair.putair.PutInAirApp
import com.putair.putair.UploadForegroundService
import com.putair.putair.UploadScreen
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {

    private val pendingBrowserUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        splash.setOnExitAnimationListener { it.remove() }

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        enableEdgeToEdge()

        handleIncomingIntent(intent)

        // Defer native Rust/C++20 init until right after the first frame renders (<16ms cold start)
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

    override fun onResume() {
        super.onResume()
        val app = application as? PutInAirApp
        if (app?.isWebViewRetained() == true) {
            app.webViewHolder.ensureActiveForBackgroundUpload()
        }
    }

    override fun onPause() {
        super.onPause()
        keepUploadsAliveIfBackgrounded()
    }

    override fun onStop() {
        super.onStop()
        keepUploadsAliveIfBackgrounded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun keepUploadsAliveIfBackgrounded() {
        val app = application as? PutInAirApp ?: return
        if (NativeBridge.hasActiveUploadsOrSessions() || app.webViewHolder.hasParkedSessions()) {
            UploadForegroundService.ensureRunning(applicationContext)
            app.webViewHolder.ensureActiveForBackgroundUpload()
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

    val activeUploadCountFlow = remember {
        NativeBridge.uploads
            .map { list -> list.count { it.status == "ACTIVE" } }
            .distinctUntilChanged()
    }

    LaunchedEffect(pendingUrl) {
        if (!pendingUrl.isNullOrBlank()) {
            currentRoute = PutAirNavRoutes.BROWSER
        }
    }

    // Back from secondary tabs (Diagnostics or Browser Home) returns cleanly to Uploads
    BackHandler(enabled = currentRoute != PutAirNavRoutes.UPLOADS) {
        currentRoute = PutAirNavRoutes.UPLOADS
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
 * Keeps:
 * 1. `ParkedWebViewsHost` (hidden zero-alpha, non-interactive `Box` layer) permanently hosting
 *    parked background upload `WebView` instances so Chromium never freezes their JS/WebWorkers
 *    when the user navigates to another website, opens a favorite, or switches tabs.
 * 2. [BrowserScreen] (and its active foreground `WebView`) permanently mounted across tab switches.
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
    val app = context.applicationContext as PutInAirApp
    val parkedWebViews by app.webViewHolder.parkedWebViews.collectAsStateWithLifecycle()

    val isBrowserTab = currentRoute == PutAirNavRoutes.BROWSER
    val isUploadsTab = currentRoute == PutAirNavRoutes.UPLOADS
    val isDiagnosticsTab = currentRoute == PutAirNavRoutes.DIAGNOSTICS

    Box(modifier = Modifier.fillMaxSize()) {
        // Persistent zero-alpha non-interactive layer hosting parked background upload WebViews
        ParkedWebViewsHost(
            parkedWebViews = parkedWebViews,
            modifier = Modifier
                .fillMaxSize()
                .zIndex(-1f)
                .graphicsLayer { alpha = 0f }
        )

        // Permanently mounted foreground Browser layer — NEVER unmounted on tab switch
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(if (isBrowserTab) 2f else 0f)
                .graphicsLayer { alpha = if (isBrowserTab) 1f else 0f }
        ) {
            BrowserScreen(
                pendingUrlToOpen = pendingUrl,
                onPendingUrlConsumed = onPendingUrlConsumed,
                onOpenUploadsTab = onOpenUploadsTab,
                isTabVisible = isBrowserTab,
                modifier = Modifier.fillMaxSize()
            )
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

@Composable
private fun ParkedWebViewsHost(
    parkedWebViews: List<ManagedWebView>,
    modifier: Modifier = Modifier
) {
    if (parkedWebViews.isEmpty()) return
    Box(modifier = modifier) {
        parkedWebViews.forEach { managed ->
            key(managed.webviewId) {
                AndroidView(
                    factory = {
                        val wv = managed.webView
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        wv.layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        wv.onResume()
                        wv.resumeTimers()
                        wv
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("parked_webview_${managed.webviewId}")
                )
            }
        }
    }
}
