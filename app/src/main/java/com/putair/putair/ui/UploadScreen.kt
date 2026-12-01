package com.putair.putair.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.theme.LocalPutAirColors
import com.putair.putair.tor.TorConnectionState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadScreen(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semantic = LocalPutAirColors.current

    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val activeUploads by viewModel.activeUploads.collectAsStateWithLifecycle()
    val queuedAndPaused by viewModel.queuedAndPausedUploads.collectAsStateWithLifecycle()
    val completedUploads by viewModel.completedUploads.collectAsStateWithLifecycle()
    val failedUploads by viewModel.failedUploads.collectAsStateWithLifecycle()
    val allUploads by viewModel.allUploads.collectAsStateWithLifecycle()
    val chunksByUploadId by viewModel.chunksByUploadId.collectAsStateWithLifecycle()
    val liveTelemetry by viewModel.liveTelemetry.collectAsStateWithLifecycle()

    val isTorEnabled by viewModel.isTorEnabled.collectAsStateWithLifecycle()
    val torState by viewModel.torConnectionState.collectAsStateWithLifecycle()
    val showOrbotDialog by viewModel.showOrbotGuideDialog.collectAsStateWithLifecycle()
    val showQuickUploadDialog by viewModel.showQuickUploadDialog.collectAsStateWithLifecycle()

    var hasNotifPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted
    }

    val displayedUploads = when (selectedTab) {
        UploadFilterTab.ACTIVE -> activeUploads
        UploadFilterTab.QUEUED_PAUSED -> queuedAndPaused
        UploadFilterTab.COMPLETED -> completedUploads
        UploadFilterTab.FAILED -> failedUploads
        UploadFilterTab.ALL -> allUploads
    }

    val tabs = listOf(
        Triple(UploadFilterTab.ACTIVE, stringResource(R.string.tab_active), activeUploads.size),
        Triple(UploadFilterTab.QUEUED_PAUSED, stringResource(R.string.tab_queued_paused), queuedAndPaused.size),
        Triple(UploadFilterTab.COMPLETED, stringResource(R.string.tab_completed), completedUploads.size),
        Triple(UploadFilterTab.FAILED, stringResource(R.string.tab_failed), failedUploads.size),
        Triple(UploadFilterTab.ALL, stringResource(R.string.tab_all), allUploads.size)
    )

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.uploads_title),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.uploads_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    // STRICT REQUIREMENT: Prominent Tor / Orbot ON/OFF Toggle Switch + Live Status Pill
                    // in the top-right corner of the TopAppBar on the Upload Screen.
                    TorTopRightControl(
                        isTorEnabled = isTorEnabled,
                        torConnectionState = torState,
                        onToggle = { viewModel.toggleTorMode(it) }
                    )
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { viewModel.openQuickUploadDialog() },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.uploads_quick_add)) },
                modifier = Modifier.testTag("fab_new_upload")
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Android 13+ POST_NOTIFICATIONS permission banner
            AnimatedVisibility(visible = !hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Surface(
                    color = semantic.warningContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.NotificationsActive,
                            contentDescription = null,
                            tint = semantic.warningAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.permission_notif_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            modifier = Modifier.testTag("grant_notifications_button")
                        ) {
                            Text(
                                text = stringResource(R.string.permission_notif_grant),
                                color = semantic.warningAccent
                            )
                        }
                    }
                }
            }

            // Categorized Filter Tabs
            ScrollableTabRow(
                selectedTabIndex = selectedTab.index,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.primary,
                edgePadding = 12.dp,
                divider = {}
            ) {
                tabs.forEach { (tab, label, count) ->
                    Tab(
                        selected = selectedTab == tab,
                        onClick = { viewModel.selectTab(tab) },
                        modifier = Modifier.testTag("upload_tab_${tab.name.lowercase()}"),
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge
                                )
                                if (count > 0) {
                                    Surface(
                                        shape = CircleShape,
                                        color = if (selectedTab == tab) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant
                                        }
                                    ) {
                                        Text(
                                            text = count.toString(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selectedTab == tab) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    )
                }
            }

            // Responsive centered container for tablets/foldables
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
            ) {
                if (displayedUploads.isEmpty()) {
                    EmptyUploadsState(
                        tab = selectedTab,
                        onStartUpload = { viewModel.openQuickUploadDialog() },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("uploads_list"),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 16.dp,
                            bottom = 96.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(
                            items = displayedUploads,
                            key = { it.id }
                        ) { upload ->
                            UploadHistoryCard(
                                upload = upload,
                                telemetry = liveTelemetry[upload.id],
                                chunks = chunksByUploadId[upload.id].orEmpty(),
                                onPause = { viewModel.pauseUpload(upload.id) },
                                onResume = { viewModel.resumeUpload(upload.id) },
                                onRetry = { viewModel.retryUpload(upload.id) },
                                onRetryFailedChunks = { failedIdx ->
                                    viewModel.retryFailedChunksOnly(upload.id, failedIdx)
                                },
                                onCancel = { viewModel.cancelUpload(upload.id) },
                                onDelete = { viewModel.deleteUpload(upload.id) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showQuickUploadDialog) {
        QuickUploadDialog(
            onDismiss = { viewModel.dismissQuickUploadDialog() },
            onDispatch = { uri, url, method, field, chunkSize ->
                viewModel.dispatchQuickUpload(uri, url, method, field, chunkSize)
            }
        )
    }

    if (showOrbotDialog) {
        OrbotGuidanceDialog(
            torState = torState,
            onLaunchOrbot = {
                viewModel.dismissOrbotGuideDialog()
                viewModel.launchOrbotApp()
            },
            onInstallOrbot = {
                viewModel.dismissOrbotGuideDialog()
                viewModel.openOrbotInstallPage()
            },
            onRetryProbe = {
                viewModel.dismissOrbotGuideDialog()
                viewModel.toggleTorMode(true)
            },
            onDismiss = { viewModel.dismissOrbotGuideDialog() }
        )
    }
}

@Composable
private fun TorTopRightControl(
    isTorEnabled: Boolean,
    torConnectionState: TorConnectionState,
    onToggle: (Boolean) -> Unit
) {
    val semantic = LocalPutAirColors.current

    val (pillText, dotColor, bgColor, fgColor) = when (torConnectionState) {
        TorConnectionState.TOR_CONNECTED -> TorPillStyle(
            stringResource(R.string.tor_status_connected),
            semantic.torAccent,
            semantic.torContainer,
            semantic.onTorContainer
        )
        TorConnectionState.CONNECTING -> TorPillStyle(
            stringResource(R.string.tor_status_connecting),
            semantic.warningAccent,
            semantic.warningContainer,
            semantic.warningAccent
        )
        TorConnectionState.ORBOT_OFF,
        TorConnectionState.ORBOT_NOT_INSTALLED -> TorPillStyle(
            stringResource(R.string.tor_status_orbot_off),
            semantic.chunkFailed,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        TorConnectionState.DIRECT -> TorPillStyle(
            stringResource(R.string.tor_status_direct),
            semantic.directAccent,
            semantic.directContainer,
            semantic.directAccent
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(end = 10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = bgColor,
            border = BorderStroke(1.dp, dotColor.copy(alpha = 0.5f)),
            modifier = Modifier.testTag("tor_status_pill")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = pillText,
                    style = MaterialTheme.typography.labelMedium,
                    color = fgColor
                )
            }
        }

        Switch(
            checked = isTorEnabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                checkedTrackColor = semantic.torAccent,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.testTag("tor_toggle_switch")
        )
    }
}

@Composable
private fun EmptyUploadsState(
    tab: UploadFilterTab,
    onStartUpload: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_empty_uplink),
            contentDescription = stringResource(R.string.uploads_empty_title),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 360.dp)
                .height(180.dp)
                .clip(RoundedCornerShape(20.dp))
        )
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.uploads_empty_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.uploads_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 340.dp)
        )
        if (tab == UploadFilterTab.ACTIVE || tab == UploadFilterTab.ALL) {
            Spacer(modifier = Modifier.height(20.dp))
            OutlinedButton(
                onClick = onStartUpload,
                modifier = Modifier.testTag("empty_quick_upload_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.uploads_quick_add))
            }
        }
    }
}

@Composable
private fun OrbotGuidanceDialog(
    torState: TorConnectionState,
    onLaunchOrbot: () -> Unit,
    onInstallOrbot: () -> Unit,
    onRetryProbe: () -> Unit,
    onDismiss: () -> Unit
) {
    val isMissing = torState == TorConnectionState.ORBOT_NOT_INSTALLED
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Security,
                contentDescription = null,
                tint = LocalPutAirColors.current.torAccent
            )
        },
        title = {
            Text(
                text = if (isMissing) {
                    stringResource(R.string.tor_orbot_missing_title)
                } else {
                    "Orbot Proxy Offline (127.0.0.1:9050)"
                },
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = if (isMissing) {
                    stringResource(R.string.tor_orbot_missing_body)
                } else {
                    "Orbot is installed, but its SOCKS5 (9050) and HTTP (8118) ports are not reachable yet. Launch Orbot, connect to Tor, and tap Re-check."
                },
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            if (isMissing) {
                Button(onClick = onInstallOrbot) {
                    Text(stringResource(R.string.tor_orbot_install_action))
                }
            } else {
                Button(onClick = onLaunchOrbot) {
                    Text(stringResource(R.string.tor_orbot_start_action))
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!isMissing) {
                    TextButton(onClick = onRetryProbe) {
                        Text("Re-check")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        }
    )
}

private data class TorPillStyle(
    val text: String,
    val dotColor: androidx.compose.ui.graphics.Color,
    val bgColor: androidx.compose.ui.graphics.Color,
    val fgColor: androidx.compose.ui.graphics.Color
)
