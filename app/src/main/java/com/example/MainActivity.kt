package com.example

import android.content.Intent
import android.os.Bundle
import android.view.Choreographer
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import com.example.ui.theme.PutInAirTheme
import com.putair.putair.BrowserScreen
import com.putair.putair.CompactBottomBar
import com.putair.putair.DiagnosticsScreen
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
 * Keeps [BrowserScreen] (and its single unified zero-detach deck hosting BOTH the active
 * foreground `WebView` AND all parked background upload `WebView` instances) permanently
 * mounted to the Window across tab switches, website switches, and app backgrounding so
 * `onDetachedFromWindow()` NEVER fires while a JS/WebWorker chunker is uploading.
 */
@Composable
private fun PersistentTabCanvas(
    currentRoute: String,
    pendingUrl: String?,
    onPendingUrlConsumed: () -> Unit,
    onOpenUrlInBrowser: (String) -> Unit,
    onOpenUploadsTab: () -> Unit
) {
    val isBrowserTab = currentRoute == PutAirNavRoutes.BROWSER
    val isUploadsTab = currentRoute == PutAirNavRoutes.UPLOADS
    val isDiagnosticsTab = currentRoute == PutAirNavRoutes.DIAGNOSTICS

    Box(modifier = Modifier.fillMaxSize()) {
        // Permanently mounted Browser layer hosting the unified zero-detach WebView deck.
        // Uses alpha = 0.01f (NEVER 0f) behind opaque Uploads/Diagnostics layers at zIndex(2f)
        // so Chromium never freezes background JS/WebWorker upload chunkers on tab switches.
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
