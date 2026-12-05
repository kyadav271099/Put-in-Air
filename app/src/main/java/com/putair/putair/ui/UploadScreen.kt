package com.putair.putair.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.NativeBridge
import com.putair.putair.R
import com.putair.putair.UploadRecord
import com.putair.putair.UploadSection
import com.putair.putair.ui.theme.LocalPutAirColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadScreen(
    viewModel: MainViewModel,
    onOpenUrlInBrowser: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semanticColors = LocalPutAirColors.current

    val allUploads by viewModel.uploads.collectAsStateWithLifecycle()
    val selectedSection by viewModel.selectedSection.collectAsStateWithLifecycle()
    val torEnabled by viewModel.torEnabled.collectAsStateWithLifecycle()
    val orbotInstalled by viewModel.orbotInstalled.collectAsStateWithLifecycle()
    val activeCaptcha by viewModel.activeCaptcha.collectAsStateWithLifecycle()

    var showQuickUploadSheet by remember { mutableStateOf(false) }
    var showOrbotDialog by remember { mutableStateOf(false) }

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

    val sections = remember {
        listOf(
            UploadSection.UPLOADING to R.string.tab_uploading,
            UploadSection.COMPLETED to R.string.tab_completed,
            UploadSection.FAILED to R.string.tab_failed
        )
    }
    val initialPage = remember(selectedSection) {
        sections.indexOfFirst { it.first == selectedSection }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { 3 })
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(pagerState.currentPage) {
        val section = sections[pagerState.currentPage].first
        if (selectedSection != section) {
            viewModel.selectSection(section)
        }
    }

    val userUploads = remember(allUploads) {
        allUploads.filterNot { NativeBridge.isSyntheticProofRecord(it) }
    }
    val uploadingItems = remember(userUploads) {
        userUploads
            .filter {
                it.status == "ACTIVE" ||
                    it.status == "QUEUED" ||
                    it.status == "PAUSED" ||
                    it.status == "CAPTCHA_REQUIRED"
            }
            .sortedWith(
                compareByDescending<UploadRecord> { it.status == "ACTIVE" }
                    .thenByDescending { it.updatedAtMs }
            )
    }
    val completedItems = remember(userUploads) {
        userUploads
            .filter { it.status == "COMPLETED" }
            .sortedByDescending { it.updatedAtMs }
    }
    val failedItems = remember(userUploads) {
        userUploads
            .filter { it.status == "FAILED" || it.status == "CANCELLED" }
            .sortedByDescending { it.updatedAtMs }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.statusBars,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.uploads_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.uploads_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Icon(
                            imageVector = if (torEnabled) Icons.Default.Security else Icons.Default.Public,
                            contentDescription = stringResource(R.string.tor_toggle_label),
                            tint = if (torEnabled) semanticColors.torAccent else semanticColors.directAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(
                                if (torEnabled) R.string.tor_status_connected else R.string.tor_status_direct
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (torEnabled) semanticColors.torAccent else semanticColors.directAccent
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = torEnabled,
                            onCheckedChange = { enable ->
                                if (!viewModel.setTorEnabled(enable)) {
                                    showOrbotDialog = true
                                }
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = semanticColors.onTorContainer,
                                checkedTrackColor = semanticColors.torAccent
                            ),
                            modifier = Modifier.testTag("uploads_tor_switch")
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showQuickUploadSheet = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.uploads_quick_add)) },
                modifier = Modifier.testTag("uploads_fab_new")
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (!hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.permission_notif_banner),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            },
                            modifier = Modifier.testTag("grant_notif_permission_button")
                        ) {
                            Text(stringResource(R.string.permission_notif_grant))
                        }
                    }
                }
            }

            TorStatusBanner(
                torEnabled = torEnabled,
                orbotInstalled = orbotInstalled,
                onInstallOrbot = { viewModel.openOrbotStorePage() },
                onLaunchOrbot = { viewModel.launchOrbot() },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )

            activeCaptcha?.let { challenge ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    color = semanticColors.warningContainer,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, semanticColors.warningAccent)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = semanticColors.warningAccent
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.captcha_banner_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = semanticColors.warningAccent
                            )
                            Text(
                                text = "${challenge.provider}: ${challenge.reason}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(
                            onClick = { onOpenUrlInBrowser(challenge.hostUrl) },
                            modifier = Modifier.testTag("captcha_open_browser_button")
                        ) {
                            Text(stringResource(R.string.captcha_banner_action))
                        }
                    }
                }
            }

            TabRow(
                selectedTabIndex = pagerState.currentPage,
                containerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.fillMaxWidth()
            ) {
                sections.forEachIndexed { index, (section, labelRes) ->
                    Tab(
                        selected = pagerState.currentPage == index,
                        onClick = {
                            viewModel.selectSection(section)
                            coroutineScope.launch {
                                pagerState.animateScrollToPage(index)
                            }
                        },
                        text = { Text(stringResource(labelRes)) },
                        modifier = Modifier.testTag("upload_tab_${section.nativeKey.lowercase()}")
                    )
                }
            }

            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("uploads_horizontal_pager")
            ) { page ->
                val section = sections[page].first
                val pageItems = when (page) {
                    0 -> uploadingItems
                    1 -> completedItems
                    else -> failedItems
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    if (section == UploadSection.COMPLETED && pageItems.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { viewModel.clearCompletedHistory() },
                                modifier = Modifier.testTag("clear_completed_history_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteSweep,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.action_clear_history))
                            }
                        }
                    }

                    if (pageItems.isEmpty()) {
                        val emptyTitleRes = when (section) {
                            UploadSection.UPLOADING -> R.string.uploads_empty_title
                            UploadSection.COMPLETED -> R.string.uploads_empty_completed_title
                            UploadSection.FAILED -> R.string.uploads_empty_failed_title
                        }
                        val emptyBodyRes = when (section) {
                            UploadSection.UPLOADING -> R.string.uploads_empty_body
                            UploadSection.COMPLETED -> R.string.uploads_empty_completed_body
                            UploadSection.FAILED -> R.string.uploads_empty_failed_body
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = stringResource(emptyTitleRes),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(emptyBodyRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(pageItems, key = { it.id }) { record ->
                                UploadTaskCard(
                                    record = record,
                                    onPause = { viewModel.pauseUpload(record.id) },
                                    onResume = { viewModel.resumeUpload(record.id) },
                                    onCancel = { viewModel.cancelUpload(record.id) },
                                    onRetry = {
                                        if (record.targetUrl.startsWith("http://") || record.targetUrl.startsWith("https://")) {
                                            onOpenUrlInBrowser(record.targetUrl)
                                        } else {
                                            viewModel.resumeUpload(record.id)
                                        }
                                    },
                                    onDelete = { viewModel.deleteHistory(record.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showQuickUploadSheet) {
        QuickUploadBottomSheet(
            onDismiss = { showQuickUploadSheet = false },
            onStartUpload = { url, field, uri ->
                viewModel.startDirectUpload(url, field, uri)
            }
        )
    }

    if (showOrbotDialog) {
        AlertDialog(
            onDismissRequest = { showOrbotDialog = false },
            title = { Text(stringResource(R.string.tor_orbot_missing_title)) },
            text = { Text(stringResource(R.string.tor_orbot_missing_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showOrbotDialog = false
                        viewModel.openOrbotStorePage()
                    }
                ) {
                    Text(stringResource(R.string.tor_orbot_install_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showOrbotDialog = false }) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        )
    }
}
