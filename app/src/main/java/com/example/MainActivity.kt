package com.example

import android.content.Intent
import android.os.Bundle
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.theme.PutInAirTheme
import com.putair.putair.BrowserScreen
import com.putair.putair.CompactBottomBar
import com.putair.putair.DiagnosticsScreen
import com.putair.putair.MotionSpecs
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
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
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: PutAirNavRoutes.UPLOADS
    val tabs = PutAirNavRoutes.defaultTabs

    val activeUploadCountFlow = remember {
        NativeBridge.uploads
            .map { list -> list.count { it.status == "ACTIVE" } }
            .distinctUntilChanged()
    }

    LaunchedEffect(pendingUrl) {
        if (!pendingUrl.isNullOrBlank() && currentRoute != PutAirNavRoutes.BROWSER) {
            navController.navigate(PutAirNavRoutes.BROWSER) {
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val navigateTo: (String) -> Unit = remember(navController, currentRoute) {
        { route ->
            if (currentRoute != route) {
                navController.navigate(route) {
                    popUpTo(PutAirNavRoutes.UPLOADS) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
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
                    PutInAirNavHost(
                        navController = navController,
                        pendingUrl = pendingUrl,
                        onPendingUrlConsumed = onPendingUrlConsumed,
                        onOpenUrlInBrowser = onRequestOpenUrl
                    )
                }
            }
        } else {
            Scaffold(
                // Bottom bar handles navigationBarsPadding() directly for crisp flush edge-to-edge fit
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
                    PutInAirNavHost(
                        navController = navController,
                        pendingUrl = pendingUrl,
                        onPendingUrlConsumed = onPendingUrlConsumed,
                        onOpenUrlInBrowser = onRequestOpenUrl
                    )
                }
            }
        }
    }
}

@Composable
private fun PutInAirNavHost(
    navController: NavHostController,
    pendingUrl: String?,
    onPendingUrlConsumed: () -> Unit,
    onOpenUrlInBrowser: (String) -> Unit
) {
    NavHost(
        navController = navController,
        startDestination = PutAirNavRoutes.UPLOADS,
        enterTransition = { MotionSpecs.navEnterTransition },
        exitTransition = { MotionSpecs.navExitTransition },
        popEnterTransition = { MotionSpecs.navEnterTransition },
        popExitTransition = { MotionSpecs.navExitTransition }
    ) {
        composable(PutAirNavRoutes.BROWSER) {
            BrowserScreen(
                pendingUrlToOpen = pendingUrl,
                onPendingUrlConsumed = onPendingUrlConsumed
            )
        }
        composable(PutAirNavRoutes.UPLOADS) {
            UploadScreen(onOpenUrlInBrowser = onOpenUrlInBrowser)
        }
        composable(PutAirNavRoutes.DIAGNOSTICS) {
            DiagnosticsScreen()
        }
    }
}
