package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.theme.PutInAirTheme
import com.putair.putair.browser.BrowserScreen
import com.putair.putair.ui.MainViewModel
import com.putair.putair.ui.UploadScreen

object PutAirRoutes {
    const val ROUTE_UPLOADS = "uploads"
    const val ROUTE_BROWSER = "browser"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PutInAirTheme(darkTheme = true) {
                PutInAirRoot()
            }
        }
    }
}

@Composable
private fun PutInAirRoot(
    viewModel: MainViewModel = viewModel()
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: PutAirRoutes.ROUTE_UPLOADS

    val activeUploads by viewModel.activeUploads.collectAsStateWithLifecycle()
    val isTorEnabled by viewModel.isTorEnabled.collectAsStateWithLifecycle()
    val torState by viewModel.torConnectionState.collectAsStateWithLifecycle()

    fun navigateTo(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        if (useNavigationRail) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    NavigationRailItem(
                        selected = currentRoute == PutAirRoutes.ROUTE_UPLOADS,
                        onClick = { navigateTo(PutAirRoutes.ROUTE_UPLOADS) },
                        modifier = Modifier.testTag("nav_uploads"),
                        icon = {
                            UploadNavIcon(
                                selected = currentRoute == PutAirRoutes.ROUTE_UPLOADS,
                                activeCount = activeUploads.size
                            )
                        },
                        label = { Text(stringResource(R.string.nav_uploads)) }
                    )
                    NavigationRailItem(
                        selected = currentRoute == PutAirRoutes.ROUTE_BROWSER,
                        onClick = { navigateTo(PutAirRoutes.ROUTE_BROWSER) },
                        modifier = Modifier.testTag("nav_browser"),
                        icon = {
                            Icon(
                                imageVector = if (currentRoute == PutAirRoutes.ROUTE_BROWSER) {
                                    Icons.Filled.Public
                                } else {
                                    Icons.Outlined.Public
                                },
                                contentDescription = stringResource(R.string.nav_browser)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_browser)) }
                    )
                }

                PutInAirNavHost(
                    navController = navController,
                    viewModel = viewModel,
                    isTorEnabled = isTorEnabled,
                    torState = torState,
                    onNavigateToUploads = { navigateTo(PutAirRoutes.ROUTE_UPLOADS) },
                    modifier = Modifier.weight(1f)
                )
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        NavigationBarItem(
                            selected = currentRoute == PutAirRoutes.ROUTE_UPLOADS,
                            onClick = { navigateTo(PutAirRoutes.ROUTE_UPLOADS) },
                            modifier = Modifier.testTag("nav_uploads"),
                            icon = {
                                UploadNavIcon(
                                    selected = currentRoute == PutAirRoutes.ROUTE_UPLOADS,
                                    activeCount = activeUploads.size
                                )
                            },
                            label = { Text(stringResource(R.string.nav_uploads)) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == PutAirRoutes.ROUTE_BROWSER,
                            onClick = { navigateTo(PutAirRoutes.ROUTE_BROWSER) },
                            modifier = Modifier.testTag("nav_browser"),
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == PutAirRoutes.ROUTE_BROWSER) {
                                        Icons.Filled.Public
                                    } else {
                                        Icons.Outlined.Public
                                    },
                                    contentDescription = stringResource(R.string.nav_browser)
                                )
                            },
                            label = { Text(stringResource(R.string.nav_browser)) }
                        )
                    }
                }
            ) { innerPadding ->
                PutInAirNavHost(
                    navController = navController,
                    viewModel = viewModel,
                    isTorEnabled = isTorEnabled,
                    torState = torState,
                    onNavigateToUploads = { navigateTo(PutAirRoutes.ROUTE_UPLOADS) },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
        }
    }
}

@Composable
private fun PutInAirNavHost(
    navController: androidx.navigation.NavHostController,
    viewModel: MainViewModel,
    isTorEnabled: Boolean,
    torState: com.putair.putair.tor.TorConnectionState,
    onNavigateToUploads: () -> Unit,
    modifier: Modifier = Modifier
) {
    NavHost(
        navController = navController,
        startDestination = PutAirRoutes.ROUTE_UPLOADS,
        modifier = modifier
    ) {
        composable(PutAirRoutes.ROUTE_UPLOADS) {
            UploadScreen(viewModel = viewModel)
        }
        composable(PutAirRoutes.ROUTE_BROWSER) {
            BrowserScreen(
                torConnectionState = torState,
                isTorEnabled = isTorEnabled,
                onUploadIntercepted = { request ->
                    viewModel.dispatchBackgroundUpload(request)
                },
                onNavigateToUploads = onNavigateToUploads,
                onOpenQuickUpload = {
                    onNavigateToUploads()
                    viewModel.openQuickUploadDialog()
                }
            )
        }
    }
}

@Composable
private fun UploadNavIcon(
    selected: Boolean,
    activeCount: Int
) {
    BadgedBox(
        badge = {
            if (activeCount > 0) {
                Badge {
                    Text(text = activeCount.toString())
                }
            }
        }
    ) {
        Icon(
            imageVector = if (selected) Icons.Filled.CloudUpload else Icons.Outlined.CloudUpload,
            contentDescription = stringResource(R.string.nav_uploads)
        )
    }
}
