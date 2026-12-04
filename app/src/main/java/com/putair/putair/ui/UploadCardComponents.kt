package com.putair.putair.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.putair.putair.R
import com.putair.putair.UploadRecord
import com.putair.putair.ui.theme.LocalPutAirColors

@Composable
fun TorStatusBanner(
    torEnabled: Boolean,
    orbotInstalled: Boolean,
    onInstallOrbot: () -> Unit,
    onLaunchOrbot: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semanticColors = LocalPutAirColors.current
    val containerColor = when {
        torEnabled -> semanticColors.torContainer
        !orbotInstalled -> semanticColors.warningContainer
        else -> semanticColors.directContainer
    }
    val accentColor = when {
        torEnabled -> semanticColors.torAccent
        !orbotInstalled -> semanticColors.warningAccent
        else -> semanticColors.directAccent
    }
    val statusText = when {
        torEnabled -> stringResource(R.string.tor_status_connected)
        !orbotInstalled -> stringResource(R.string.tor_status_orbot_missing)
        else -> stringResource(R.string.tor_status_direct)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("tor_status_banner"),
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (torEnabled) Icons.Default.Security else Icons.Default.Public,
                    contentDescription = statusText,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!orbotInstalled) {
                TextButton(
                    onClick = onInstallOrbot,
                    modifier = Modifier.testTag("tor_install_orbot_button")
                ) {
                    Text(stringResource(R.string.tor_orbot_install_action))
                }
            } else if (torEnabled) {
                TextButton(
                    onClick = onLaunchOrbot,
                    modifier = Modifier.testTag("tor_launch_orbot_button")
                ) {
                    Text(stringResource(R.string.tor_orbot_start_action))
                }
            }
        }
    }
}

@Composable
fun UploadTaskCard(
    record: UploadRecord,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit = {},
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semanticColors = LocalPutAirColors.current
    var showLog by remember(record.id) { mutableStateOf(false) }

    val animatedProgress by animateFloatAsState(
        targetValue = record.progressFraction,
        animationSpec = tween(durationMillis = 120, easing = LinearEasing),
        label = "upload_card_progress"
    )
    val isTorRoute = record.routeBadge.contains("Tor", ignoreCase = true)
    val statusColor = when (record.status) {
        "COMPLETED" -> semanticColors.directAccent
        "FAILED", "CANCELLED" -> MaterialTheme.colorScheme.error
        "CAPTCHA_REQUIRED", "PAUSED" -> semanticColors.warningAccent
        else -> MaterialTheme.colorScheme.primary
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize()
            .testTag("upload_card_${record.id}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, semanticColors.cardBorder.copy(alpha = 0.6f))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = record.targetUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isTorRoute) semanticColors.torContainer else semanticColors.directContainer
                ) {
                    Text(
                        text = record.routeBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isTorRoute) semanticColors.torAccent else semanticColors.directAccent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = statusColor,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${stringResource(R.string.label_progress)}: ${formatSize(record.uploadedBytes)} / ${formatSize(record.totalBytes)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (record.status == "ACTIVE") {
                        "${stringResource(R.string.label_speed)}: ${formatRate(record.speedBps)} • ${stringResource(R.string.label_eta)}: ${formatEta(record.etaSeconds)}"
                    } else {
                        "${stringResource(R.string.label_status)}: ${record.status}"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                    fontWeight = FontWeight.Medium
                )
            }

            // Live Verifiable Background Transfer Proof Badge
            val showBgProof = (record.status == "ACTIVE" && (record.isParked || record.bytesUploadedWhileParked > 0L)) ||
                record.bytesUploadedWhileParked > 0L
            if (showBgProof) {
                Spacer(modifier = Modifier.height(8.dp))
                val proofLabel = if (record.status == "ACTIVE") {
                    "Background Active • Parked WebView • +${formatSize(record.bytesUploadedWhileParked)} transferred in background"
                } else {
                    "Verified Background Transfer • +${formatSize(record.bytesUploadedWhileParked)} transferred while parked"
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
                Spacer(modifier = Modifier.height(6.dp))
                val screenOffLabel = "Screen-Off Transfer • +${formatSize(record.bytesUploadedWhileScreenOff)} uploaded while locked"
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

            if (record.totalChunks > 1) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${stringResource(R.string.label_chunks)}: ${record.chunkIndex}/${record.totalChunks}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (record.sha256Verified && record.sha256Hex.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = stringResource(R.string.label_sha256),
                        tint = semanticColors.directAccent,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${stringResource(R.string.label_sha256)}: ${record.sha256Hex.take(16)}…",
                        style = MaterialTheme.typography.labelSmall,
                        color = semanticColors.directAccent
                    )
                }
            }

            if (record.lastError.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = stringResource(R.string.label_error),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${stringResource(R.string.label_error)}: ${record.lastError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (record.autofixLog.isNotEmpty()) {
                    TextButton(
                        onClick = { showLog = !showLog },
                        modifier = Modifier.testTag("toggle_autofix_log_${record.id}")
                    ) {
                        Text("${stringResource(R.string.action_autofix_log)} (${record.autofixLog.size})")
                        Icon(
                            imageVector = if (showLog) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (record.status) {
                        "ACTIVE" -> {
                            IconButton(
                                onClick = onPause,
                                modifier = Modifier.testTag("pause_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Pause, contentDescription = stringResource(R.string.action_pause))
                            }
                            IconButton(
                                onClick = onCancel,
                                modifier = Modifier.testTag("cancel_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_cancel))
                            }
                        }
                        "PAUSED", "QUEUED", "CAPTCHA_REQUIRED" -> {
                            IconButton(
                                onClick = onResume,
                                modifier = Modifier.testTag("resume_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.action_resume))
                            }
                            IconButton(
                                onClick = onCancel,
                                modifier = Modifier.testTag("cancel_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_cancel))
                            }
                        }
                        "COMPLETED" -> {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = stringResource(R.string.tab_completed),
                                tint = semanticColors.directAccent,
                                modifier = Modifier
                                    .padding(end = 4.dp)
                                    .size(20.dp)
                            )
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.testTag("delete_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.action_delete))
                            }
                        }
                        "FAILED", "CANCELLED" -> {
                            IconButton(
                                onClick = onRetry,
                                modifier = Modifier.testTag("retry_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.action_retry))
                            }
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.testTag("delete_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.action_delete))
                            }
                        }
                        else -> {
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.testTag("delete_upload_${record.id}")
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.action_delete))
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showLog && record.autofixLog.isNotEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    color = semanticColors.terminalSurface,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        record.autofixLog.forEach { entry ->
                            Text(
                                text = "• $entry",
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
fun QuickUploadBottomSheet(
    onDismiss: () -> Unit,
    onStartUpload: (targetUrl: String, fieldName: String, uri: Uri) -> Unit
) {
    var targetUrl by remember { mutableStateOf("") }
    var fieldName by remember { mutableStateOf("file") }
    var selectedUri by remember { mutableStateOf<Uri?>(null) }

    val pickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        selectedUri = uri
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text(
                text = stringResource(R.string.quick_upload_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(14.dp))

            OutlinedTextField(
                value = targetUrl,
                onValueChange = { targetUrl = it },
                label = { Text(stringResource(R.string.quick_upload_url_label)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_upload_url_input")
            )

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedTextField(
                value = fieldName,
                onValueChange = { fieldName = it },
                label = { Text(stringResource(R.string.quick_upload_field_label)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_upload_field_input")
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedButton(
                onClick = { pickerLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("quick_upload_pick_file_button")
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = selectedUri?.lastPathSegment
                        ?: stringResource(R.string.quick_upload_pick_file),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (selectedUri == null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.quick_upload_no_file),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("quick_upload_cancel_button")
                ) {
                    Text(stringResource(R.string.quick_upload_cancel))
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        val uri = selectedUri ?: return@Button
                        onStartUpload(targetUrl, fieldName, uri)
                        onDismiss()
                    },
                    enabled = selectedUri != null &&
                        (targetUrl.trim().startsWith("http://") || targetUrl.trim().startsWith("https://")),
                    modifier = Modifier.testTag("quick_upload_submit_button")
                ) {
                    Text(stringResource(R.string.quick_upload_submit))
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format("%.2f GB", gb)
        mb >= 1.0 -> String.format("%.2f MB", mb)
        kb >= 1.0 -> String.format("%.1f KB", kb)
        else -> "$bytes B"
    }
}

private fun formatRate(bps: Long): String {
    if (bps <= 0L) return "0 B/s"
    val kb = bps / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format("%.2f MB/s", mb)
        kb >= 1.0 -> String.format("%.1f KB/s", kb)
        else -> "$bps B/s"
    }
}

private fun formatEta(seconds: Long): String {
    if (seconds <= 0L) return "--"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

fun launchRequestIgnoreBatteryOptimizations(context: Context) {
    val directIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val launched = runCatching {
        context.startActivity(directIntent)
        true
    }.getOrDefault(false)

    if (!launched) {
        val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallbackIntent) }
    }
}

@Composable
fun UnrestrictedBackgroundBanner(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val semanticColors = LocalPutAirColors.current
    var isUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isUnrestricted = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AnimatedVisibility(visible = !isUnrestricted, modifier = modifier) {
        Surface(
            color = semanticColors.warningContainer,
            border = BorderStroke(1.dp, semanticColors.warningAccent.copy(alpha = 0.45f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("unrestricted_background_banner")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Bolt,
                    contentDescription = null,
                    tint = semanticColors.warningAccent,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.battery_opt_banner_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.battery_opt_banner_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Button(
                    onClick = { launchRequestIgnoreBatteryOptimizations(context) },
                    modifier = Modifier.testTag("allow_unrestricted_bg_button")
                ) {
                    Text(
                        text = stringResource(R.string.battery_opt_allow_action),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
