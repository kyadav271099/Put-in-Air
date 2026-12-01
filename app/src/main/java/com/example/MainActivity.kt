package com.example

import android.content.Intent
import android.os.Bundle
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.theme.PutInAirTheme
import com.putair.putair.BrowserScreen
import com.putair.putair.MotionSpecs
import com.putair.putair.PutInAirApp
import com.putair.putair.UploadForegroundService
import com.putair.putair.UploadScreen

private const val ROUTE_UPLOADS = "uploads"
private const val ROUTE_BROWSER = "browser"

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
    val currentRoute = backStack?.destination?.route ?: ROUTE_UPLOADS
    val isExpandedScreen = LocalConfiguration.current.screenWidthDp >= 700

    LaunchedEffect(pendingUrl) {
        if (!pendingUrl.isNullOrBlank() && currentRoute != ROUTE_BROWSER) {
            navController.navigate(ROUTE_BROWSER) {
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val navigateTo: (String) -> Unit = { route ->
        if (currentRoute != route) {
            navController.navigate(route) {
                popUpTo(ROUTE_UPLOADS) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    if (isExpandedScreen) {
        Row(modifier = Modifier.fillMaxSize()) {
            NavigationRail {
                NavigationRailItem(
                    selected = currentRoute == ROUTE_UPLOADS,
                    onClick = { navigateTo(ROUTE_UPLOADS) },
                    icon = { Icon(Icons.Default.CloudUpload, contentDescription = null) },
                    label = { Text(stringResource(R.string.nav_uploads)) },
                    modifier = Modifier.testTag("nav_uploads_tab")
                )
                NavigationRailItem(
                    selected = currentRoute == ROUTE_BROWSER,
                    onClick = { navigateTo(ROUTE_BROWSER) },
                    icon = { Icon(Icons.Default.Language, contentDescription = null) },
                    label = { Text(stringResource(R.string.nav_browser)) },
                    modifier = Modifier.testTag("nav_browser_tab")
                )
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
            bottomBar = {
                NavigationBar(modifier = Modifier.navigationBarsPadding()) {
                    NavigationBarItem(
                        selected = currentRoute == ROUTE_UPLOADS,
                        onClick = { navigateTo(ROUTE_UPLOADS) },
                        icon = { Icon(Icons.Default.CloudUpload, contentDescription = null) },
                        label = { Text(stringResource(R.string.nav_uploads)) },
                        modifier = Modifier.testTag("nav_uploads_tab")
                    )
                    NavigationBarItem(
                        selected = currentRoute == ROUTE_BROWSER,
                        onClick = { navigateTo(ROUTE_BROWSER) },
                        icon = { Icon(Icons.Default.Language, contentDescription = null) },
                        label = { Text(stringResource(R.string.nav_browser)) },
                        modifier = Modifier.testTag("nav_browser_tab")
                    )
                }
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

@Composable
private fun PutInAirNavHost(
    navController: androidx.navigation.NavHostController,
    pendingUrl: String?,
    onPendingUrlConsumed: () -> Unit,
    onOpenUrlInBrowser: (String) -> Unit
) {
    NavHost(
        navController = navController,
        startDestination = ROUTE_UPLOADS,
        enterTransition = { MotionSpecs.navEnterTransition },
        exitTransition = { MotionSpecs.navExitTransition },
        popEnterTransition = { MotionSpecs.navEnterTransition },
        popExitTransition = { MotionSpecs.navExitTransition }
    ) {
        composable(ROUTE_UPLOADS) {
            UploadScreen(onOpenUrlInBrowser = onOpenUrlInBrowser)
        }
        composable(ROUTE_BROWSER) {
            BrowserScreen(
                pendingUrlToOpen = pendingUrl,
                onPendingUrlConsumed = onPendingUrlConsumed
            )
        }
    }
}
