package com.putair.putair

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.ui.UnrestrictedBackgroundBanner
import com.putair.putair.ui.theme.LocalPutAirColors
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.launch
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadScreen(
    onOpenUrlInBrowser: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semanticColors = LocalPutAirColors.current

    val allUploads by NativeBridge.uploads.collectAsStateWithLifecycle()
    val torEnabled by NativeBridge.torEnabled.collectAsStateWithLifecycle()
    val activeCaptcha by NativeBridge.activeCaptcha.collectAsStateWithLifecycle()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    val coroutineScope = rememberCoroutineScope()
    var showQuickUploadSheet by remember { mutableStateOf(false) }
    var showOrbotDialog by remember { mutableStateOf(false) }

    var hasNotifPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )
    }
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasNotifPermission = granted }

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
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.uploads_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = if (NativeBridge.isNativeLoaded) {
                                "Rust Core + C++20 FD Streamer"
                            } else {
                                stringResource(R.string.uploads_subtitle)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    // Prominent Tor / Orbot ON/OFF Toggle Switch in top-right corner
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (torEnabled) semanticColors.torContainer else semanticColors.directContainer,
                        modifier = Modifier.padding(end = 10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 2.dp, bottom = 2.dp)
                        ) {
                            AnimatedContent(
                                targetState = torEnabled,
                                transitionSpec = { MotionSpecs.statusPillTransform() },
                                label = "tor_status_pill"
                            ) { isTor ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = if (isTor) Icons.Default.Security else Icons.Default.Public,
                                        contentDescription = null,
                                        tint = if (isTor) semanticColors.torAccent else semanticColors.directAccent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(
                                            if (isTor) R.string.tor_status_connected else R.string.tor_status_direct
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (isTor) semanticColors.onTorContainer else semanticColors.directAccent
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Switch(
                                checked = torEnabled,
                                onCheckedChange = { enable ->
                                    if (enable && !isOrbotInstalled(context)) {
                                        showOrbotDialog = true
                                    }
                                    NativeBridge.setTorMode(enable)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = semanticColors.torAccent,
                                    checkedTrackColor = semanticColors.torContainer
                                ),
                                modifier = Modifier.testTag("tor_top_right_switch")
                            )
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showQuickUploadSheet = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.uploads_quick_add)) },
                modifier = Modifier.testTag("quick_upload_fab")
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Runtime POST_NOTIFICATIONS prompt on Android 13+
            AnimatedVisibility(visible = !hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.permission_notif_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            modifier = Modifier.testTag("grant_notifications_button")
                        ) {
                            Text(stringResource(R.string.permission_notif_grant))
                        }
                    }
                }
            }

            // Battery optimization unrestricted background prompt
            UnrestrictedBackgroundBanner()

            // CAPTCHA Action Required Banner
            AnimatedVisibility(visible = activeCaptcha != null) {
                activeCaptcha?.let { ch ->
                    Surface(
                        color = semanticColors.warningContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenUrlInBrowser(ch.hostUrl) }
                            .testTag("upload_captcha_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = semanticColors.warningAccent
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.captcha_banner_title),
                                    style = MaterialTheme.typography.labelLarge
                                )
                                Text(
                                    text = "${ch.provider} paused transfer safely — tap to open ${ch.hostUrl}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Button(onClick = { onOpenUrlInBrowser(ch.hostUrl) }) {
                                Text(stringResource(R.string.captcha_banner_action))
                            }
                        }
                    }
                }
            }

            // Exactly 3 evenly spaced tabs bidirectionally synced with HorizontalPager
            val tabs = remember {
                listOf(
                    UploadSection.UPLOADING to R.string.tab_uploading,
                    UploadSection.COMPLETED to R.string.tab_completed,
                    UploadSection.FAILED to R.string.tab_failed
                )
            }
            TabRow(
                selectedTabIndex = pagerState.currentPage,
                containerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                tabs.forEachIndexed { index, (section, labelRes) ->
                    Tab(
                        selected = pagerState.currentPage == index,
                        onClick = {
                            coroutineScope.launch {
                                pagerState.animateScrollToPage(index)
                            }
                        },
                        text = {
                            Text(
                                text = stringResource(labelRes),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        modifier = Modifier.testTag("tab_${section.nativeKey.lowercase()}")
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
                val section = tabs[page].first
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
                                onClick = { NativeBridge.clearCompletedHistory() },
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
                        EmptyUploadsView(
                            section = section,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("uploads_lazy_column_${section.nativeKey.lowercase()}"),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(
                                items = pageItems,
                                key = { it.id },
                                contentType = { it.status }
                            ) { record ->
                                UploadCard(
                                    record = record,
                                    onPause = { NativeBridge.pauseUpload(record.id) },
                                    onResume = { NativeBridge.resumeUpload(record.id) },
                                    onCancel = { NativeBridge.cancelUpload(record.id) },
                                    onRetry = {
                                        if (record.targetUrl.startsWith("http://") || record.targetUrl.startsWith("https://")) {
                                            onOpenUrlInBrowser(record.targetUrl)
                                        } else {
                                            NativeBridge.resumeUpload(record.id)
                                        }
                                    },
                                    onDelete = { NativeBridge.deleteHistory(record.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showQuickUploadSheet) {
        QuickUploadSheet(
            onDismiss = { showQuickUploadSheet = false },
            onStarted = {
                showQuickUploadSheet = false
                coroutineScope.launch {
                    pagerState.animateScrollToPage(0)
                }
            }
        )
    }

    if (showOrbotDialog) {
        AlertDialog(
            onDismissRequest = { showOrbotDialog = false },
            title = { Text(stringResource(R.string.tor_orbot_missing_title)) },
            text = { Text(stringResource(R.string.tor_orbot_missing_body)) },
            confirmButton = {
                TextButton(onClick = { showOrbotDialog = false }) {
                    Text(stringResource(R.string.action_dismiss))
                }
            }
        )
    }
}

@Composable
private fun UploadCard(
    record: UploadRecord,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit
) {
    val semanticColors = LocalPutAirColors.current
    var expandedLog by remember(record.id) { mutableStateOf(false) }
    val animatedProgress by animateFloatAsState(
        targetValue = record.progressFraction,
        animationSpec = tween(durationMillis = 120, easing = LinearEasing),
        label = "upload_progress"
    )

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = MotionSpecs.expandableLogSpring)
            .testTag("upload_card_${record.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, semanticColors.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${record.httpMethod} • ${record.targetUrl}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                // Route Badge (Tor .onion / Tor / Direct)
                val isTorRoute = record.routeBadge.startsWith("Tor")
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isTorRoute) semanticColors.torContainer else semanticColors.directContainer
                ) {
                    Text(
                        text = record.routeBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isTorRoute) semanticColors.onTorContainer else semanticColors.directAccent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${formatBytes(record.uploadedBytes)} / ${formatBytes(record.totalBytes)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val telemetryRight = when (record.status) {
                    "ACTIVE" -> "${formatSpeed(record.speedBps)} • ETA ${formatEta(record.etaSeconds)}"
                    "COMPLETED" -> "Avg ${formatSpeed(record.avgSpeedBps)}"
                    else -> record.status
                }
                Text(
                    text = telemetryRight,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary
                )
            }

            // Live Verifiable Background Transfer Proof Badge
            val showBgProof = (record.status == "ACTIVE" && (record.isParked || record.bytesUploadedWhileParked > 0L)) ||
                record.bytesUploadedWhileParked > 0L
            if (showBgProof) {
                val isActiveBg = record.status == "ACTIVE"
                val proofLabel = if (isActiveBg) {
                    "Background Active • Parked WebView • +${formatBytes(record.bytesUploadedWhileParked)} transferred in background"
                } else {
                    "Verified Background Transfer • +${formatBytes(record.bytesUploadedWhileParked)} transferred while parked"
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("upload_bg_proof_badge_${record.id}")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudUpload,
                            contentDescription = stringResource(R.string.bg_proof_badge_cd),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = proofLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Live Verifiable Screen-Off Transfer Proof Badge
            val showScreenOffProof = (record.status == "ACTIVE" && record.isScreenOff) ||
                record.bytesUploadedWhileScreenOff > 0L
            if (showScreenOffProof) {
                val screenOffLabel = "Screen-Off Transfer • +${formatBytes(record.bytesUploadedWhileScreenOff)} uploaded while locked"
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semanticColors.directContainer,
                    border = BorderStroke(1.dp, semanticColors.directAccent.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("upload_screen_off_proof_badge_${record.id}")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = stringResource(R.string.bg_proof_badge_cd),
                            tint = semanticColors.directAccent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = screenOffLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = semanticColors.directAccent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (record.sha256Verified && record.sha256Hex.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = semanticColors.directAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "SHA-256 ${record.sha256Hex.take(16)}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = semanticColors.directAccent
                    )
                }
            }

            if (record.lastError.isNotEmpty()) {
                Text(
                    text = record.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // Action Controls & Expandable Auto-Fix Log Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (record.status) {
                        "ACTIVE" -> {
                            IconButton(
                                onClick = onPause,
                                modifier = Modifier.testTag("upload_pause_${record.id}")
                            ) {
                                Icon(Icons.Default.Pause, contentDescription = stringResource(R.string.action_pause))
                            }
                            IconButton(
                                onClick = onCancel,
                                modifier = Modifier.testTag("upload_cancel_${record.id}")
                            ) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_cancel))
                            }
                        }
                        "PAUSED", "QUEUED", "CAPTCHA_REQUIRED" -> {
                            IconButton(
                                onClick = onResume,
                                modifier = Modifier.testTag("upload_resume_${record.id}")
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.action_resume))
                            }
                            IconButton(
                                onClick = onCancel,
                                modifier = Modifier.testTag("upload_cancel_${record.id}")
                            ) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_cancel))
                            }
                        }
                        "FAILED", "CANCELLED" -> {
                            IconButton(
                                onClick = onRetry,
                                modifier = Modifier.testTag("upload_retry_${record.id}")
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.action_retry))
                            }
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.testTag("upload_delete_${record.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.action_delete))
                            }
                        }
                        else -> {
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.testTag("upload_delete_${record.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.action_delete))
                            }
                        }
                    }
                }

                if (record.autofixLog.isNotEmpty()) {
                    TextButton(onClick = { expandedLog = !expandedLog }) {
                        Text("${stringResource(R.string.action_autofix_log)} (${record.autofixLog.size})")
                        Icon(
                            imageVector = if (expandedLog) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null
                        )
                    }
                }
            }

            if (expandedLog && record.autofixLog.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semanticColors.terminalSurface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        record.autofixLog.takeLast(8).forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickUploadSheet(
    onDismiss: () -> Unit,
    onStarted: () -> Unit
) {
    val context = LocalContext.current
    var targetUrl by remember { mutableStateOf("https://httpbin.org/post") }
    var fieldName by remember { mutableStateOf("file") }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }
    var pickedName by remember { mutableStateOf("") }
    var pickedSize by remember { mutableStateOf(0L) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            pickedUri = uri
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0) pickedName = c.getString(nIdx) ?: "file.bin"
                        if (sIdx >= 0 && !c.isNull(sIdx)) pickedSize = c.getLong(sIdx)
                    }
                }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.quick_upload_title),
                style = MaterialTheme.typography.titleLarge
            )
            OutlinedTextField(
                value = targetUrl,
                onValueChange = { targetUrl = it },
                label = { Text(stringResource(R.string.quick_upload_url_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = fieldName,
                onValueChange = { fieldName = it },
                label = { Text(stringResource(R.string.quick_upload_field_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = { picker.launch(arrayOf("*/*")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    if (pickedName.isNotEmpty()) "$pickedName (${formatBytes(pickedSize)})"
                    else stringResource(R.string.quick_upload_pick_file)
                )
            }
            Button(
                onClick = {
                    val uri = pickedUri ?: return@Button
                    val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                        ?: return@Button
                    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                    val reqJson = JSONObject()
                        .put("target_url", targetUrl.trim())
                        .put("method", "POST")
                        .put("body_kind", "multipart")
                        .put("file_field_name", fieldName.ifBlank { "file" })
                        .put("file_name", pickedName.ifBlank { "upload.bin" })
                        .put("mime_type", mime)
                        .put("file_size_bytes", if (pickedSize > 0L) pickedSize else pfd.statSize.coerceAtLeast(0L))
                        .toString()

                    NativeBridge.startUpload(reqJson, pfd)
                    UploadForegroundService.ensureRunning(context)
                    onStarted()
                },
                enabled = pickedUri != null && (targetUrl.startsWith("http://") || targetUrl.startsWith("https://")),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.CheckCircle, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.quick_upload_start))
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun EmptyUploadsView(
    section: UploadSection,
    modifier: Modifier = Modifier
) {
    val titleRes = when (section) {
        UploadSection.UPLOADING -> R.string.uploads_empty_title
        UploadSection.COMPLETED -> R.string.uploads_empty_completed_title
        UploadSection.FAILED -> R.string.uploads_empty_failed_title
    }
    val bodyRes = when (section) {
        UploadSection.UPLOADING -> R.string.uploads_empty_body
        UploadSection.COMPLETED -> R.string.uploads_empty_completed_body
        UploadSection.FAILED -> R.string.uploads_empty_failed_body
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_empty_uplink),
            contentDescription = stringResource(titleRes),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(160.dp)
                .clip(RoundedCornerShape(24.dp))
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleLarge
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(bodyRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun isOrbotInstalled(context: Context): Boolean =
    runCatching {
        context.packageManager.getPackageInfo("org.torproject.android", 0)
        true
    }.getOrDefault(false)
