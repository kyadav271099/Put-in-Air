package com.putair.putair.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalPutAirColors
import com.putair.putair.data.ChecksumStatus
import com.putair.putair.data.ChunkEntity
import com.putair.putair.data.ChunkState
import com.putair.putair.data.NetworkRoute
import com.putair.putair.data.UploadEntity
import com.putair.putair.data.UploadStatus
import com.putair.putair.upload.Sha256IntegrityVerifier
import com.putair.putair.upload.UploadEngine
import com.putair.putair.upload.UploadTelemetry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UploadHistoryCard(
    upload: UploadEntity,
    telemetry: UploadTelemetry?,
    chunks: List<ChunkEntity>,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onRetryFailedChunks: (List<Int>) -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = LocalPutAirColors.current
    var autoFixExpanded by remember(upload.id) { mutableStateOf(false) }

    val effectiveStatus = telemetry?.status ?: upload.status
    val bytesUploaded = telemetry?.bytesUploaded ?: upload.bytesUploaded
    val totalBytes = telemetry?.totalBytes?.takeIf { it > 0 } ?: upload.fileSizeBytes
    val progressPct = telemetry?.progressPercent ?: upload.progressPercent
    val currentSpeed = telemetry?.smoothedSpeedBytesPerSec ?: upload.currentSpeedBytesPerSec
    val avgSpeed = telemetry?.averageSpeedBytesPerSec ?: upload.averageSpeedBytesPerSec
    val etaSeconds = telemetry?.etaSeconds ?: upload.etaSeconds
    val completedChunks = telemetry?.completedChunks ?: upload.completedChunks
    val totalChunks = telemetry?.totalChunks?.takeIf { it > 0 } ?: upload.totalChunks
    val failedChunkIndices = chunks
        .filter { it.state == ChunkState.FAILED }
        .map { it.chunkIndex }
        .ifEmpty { telemetry?.failedChunkIndices ?: upload.failedChunkIndices }
    val diagnosticStatus = telemetry?.diagnosticStatus ?: upload.diagnosticStatus
    val checksumStatus = telemetry?.checksumStatus ?: upload.checksumStatus
    val preSha = telemetry?.preUploadSha256?.ifBlank { upload.preUploadSha256 } ?: upload.preUploadSha256
    val postSha = telemetry?.postUploadSha256?.ifBlank { upload.postUploadSha256 } ?: upload.postUploadSha256

    val isActive = effectiveStatus == UploadStatus.HASHING ||
        effectiveStatus == UploadStatus.UPLOADING ||
        effectiveStatus == UploadStatus.VERIFYING
    val isTorRoute = upload.networkRoute != NetworkRoute.DIRECT

    val formattedTime = remember(upload.createdAtMillis) {
        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(upload.createdAtMillis))
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("upload_card_${upload.id}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                effectiveStatus == UploadStatus.FAILED -> semantic.chunkFailed.copy(alpha = 0.55f)
                isActive && isTorRoute -> semantic.torAccent.copy(alpha = 0.5f)
                isActive -> MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                else -> semantic.cardBorder
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header: File Name + Route Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = upload.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${upload.destinationDomain} • ${UploadEngine.formatBytesShort(totalBytes)} • $formattedTime",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                RouteBadge(route = upload.networkRoute)
            }

            // Live Progress Bar & Telemetry Strip
            if (isActive || effectiveStatus == UploadStatus.PAUSED || effectiveStatus == UploadStatus.QUEUED) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { (progressPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (isTorRoute) semantic.torAccent else MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$progressPct% • ${UploadEngine.formatBytesShort(bytesUploaded)} / ${UploadEngine.formatBytesShort(totalBytes)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isActive) {
                                "${UploadEngine.formatSpeed(currentSpeed)} • ETA ${UploadEngine.formatEta(etaSeconds)}"
                            } else {
                                effectiveStatus.name
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                // Completed / Failed summary telemetry
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Avg ${UploadEngine.formatSpeed(avgSpeed)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${UploadEngine.formatBytesShort(bytesUploaded)} / ${UploadEngine.formatBytesShort(totalBytes)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Segmented Chunk Strip + SHA-256 Integrity Verification Row
            if (totalChunks > 0 || preSha.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = semantic.terminalSurface,
                    border = BorderStroke(1.dp, semantic.cardBorder.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.label_chunks_format, completedChunks, totalChunks),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            ChecksumStatusChip(status = checksumStatus)
                        }

                        // Visual chunk matrix strip (up to 32 segments for clarity)
                        if (chunks.isNotEmpty()) {
                            val visibleChunks = if (chunks.size <= 32) chunks else chunks.take(32)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                visibleChunks.forEach { chunk ->
                                    val color = when (chunk.state) {
                                        ChunkState.COMPLETED -> semantic.chunkVerified
                                        ChunkState.UPLOADING -> semantic.chunkUploading
                                        ChunkState.FAILED -> semantic.chunkFailed
                                        ChunkState.PENDING -> semantic.chunkPending
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(7.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(color)
                                    )
                                }
                            }
                        }

                        if (preSha.isNotBlank()) {
                            Text(
                                text = buildString {
                                    append("SHA-256 PRE: ${preSha.take(16)}…")
                                    if (postSha.isNotBlank()) {
                                        append("  •  POST: ${postSha.take(16)}…")
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Diagnostic status line
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = when (effectiveStatus) {
                        UploadStatus.COMPLETED -> Icons.Filled.CheckCircle
                        UploadStatus.FAILED -> Icons.Filled.ErrorOutline
                        else -> Icons.Filled.Build
                    },
                    contentDescription = null,
                    tint = when (effectiveStatus) {
                        UploadStatus.COMPLETED -> semantic.directAccent
                        UploadStatus.FAILED -> semantic.chunkFailed
                        else -> semantic.warningAccent
                    },
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = diagnosticStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Action Buttons (Pause / Resume / Retry Failed Chunks / Retry / Cancel / Remove)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (isActive) {
                    OutlinedButton(
                        onClick = onPause,
                        modifier = Modifier.testTag("pause_upload_${upload.id}")
                    ) {
                        Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_pause))
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("cancel_upload_${upload.id}")
                    ) {
                        Icon(Icons.Filled.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_cancel))
                    }
                } else if (effectiveStatus == UploadStatus.PAUSED || effectiveStatus == UploadStatus.QUEUED) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier.testTag("resume_upload_${upload.id}")
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_resume))
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("cancel_upload_${upload.id}")
                    ) {
                        Icon(Icons.Filled.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_cancel))
                    }
                } else {
                    if (effectiveStatus == UploadStatus.FAILED || effectiveStatus == UploadStatus.CANCELLED) {
                        if (failedChunkIndices.isNotEmpty()) {
                            Button(
                                onClick = { onRetryFailedChunks(failedChunkIndices) },
                                modifier = Modifier.testTag("retry_chunks_${upload.id}")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("${stringResource(R.string.action_retry_failed_chunks)} (${failedChunkIndices.size})")
                            }
                        } else {
                            Button(
                                onClick = onRetry,
                                modifier = Modifier.testTag("retry_upload_${upload.id}")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                    TextButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("delete_upload_${upload.id}")
                    ) {
                        Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_delete))
                    }
                }
            }

            // Expandable Auto-Fix Log
            if (upload.autoFixLog.isNotBlank()) {
                HorizontalDivider(color = semantic.cardBorder.copy(alpha = 0.5f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { autoFixExpanded = !autoFixExpanded }
                        .padding(vertical = 4.dp)
                        .testTag("autofix_toggle_${upload.id}"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${stringResource(R.string.action_autofix_log)} (${upload.autoFixLog.lines().size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = semantic.warningAccent
                    )
                    Icon(
                        imageVector = if (autoFixExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = stringResource(R.string.action_autofix_log),
                        tint = semantic.warningAccent
                    )
                }

                AnimatedVisibility(visible = autoFixExpanded) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = semantic.terminalSurface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = upload.autoFixLog,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RouteBadge(route: NetworkRoute) {
    val semantic = LocalPutAirColors.current
    val (label, bg, fg, icon) = when (route) {
        NetworkRoute.TOR_ONION -> Quad(
            stringResource(R.string.label_route_tor_onion),
            semantic.torContainer,
            semantic.onTorContainer,
            Icons.Filled.Security
        )
        NetworkRoute.TOR_EXIT -> Quad(
            stringResource(R.string.label_route_tor),
            semantic.torContainer,
            semantic.onTorContainer,
            Icons.Filled.Security
        )
        NetworkRoute.DIRECT -> Quad(
            stringResource(R.string.label_route_direct),
            semantic.directContainer,
            semantic.directAccent,
            Icons.Filled.Wifi
        )
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(12.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = fg)
        }
    }
}

@Composable
private fun ChecksumStatusChip(status: ChecksumStatus) {
    val semantic = LocalPutAirColors.current
    val (label, color) = when (status) {
        ChecksumStatus.VERIFIED -> stringResource(R.string.label_sha256_verified) to semantic.directAccent
        ChecksumStatus.COMPUTING -> stringResource(R.string.label_sha256_pending) to MaterialTheme.colorScheme.primary
        ChecksumStatus.MISMATCH -> stringResource(R.string.label_sha256_mismatch) to semantic.chunkFailed
        else -> "SHA-256 Pending" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.VerifiedUser,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(13.dp)
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
fun QuickUploadDialog(
    onDismiss: () -> Unit,
    onDispatch: (fileUri: Uri, targetUrl: String, method: String, fieldName: String, chunkSizeBytes: Long) -> Unit
) {
    val context = LocalContext.current
    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var selectedLabel by remember { mutableStateOf<String?>(null) }
    var targetUrl by remember { mutableStateOf("https://httpbin.org/post") }
    var fieldName by remember { mutableStateOf("file") }
    var httpMethod by remember { mutableStateOf("POST") }
    var chunkSizeBytes by remember { mutableLongStateOf(1024L * 1024L) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            selectedUri = uri
            val meta = Sha256IntegrityVerifier.resolveFileMetadata(context, uri)
            selectedLabel = "${meta.displayName} (${UploadEngine.formatBytesShort(meta.sizeBytes)})"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.quick_upload_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("quick_upload_pick_file_button")
                ) {
                    Icon(Icons.Filled.AttachFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = selectedLabel ?: stringResource(R.string.quick_upload_pick_file),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedTextField(
                    value = targetUrl,
                    onValueChange = { targetUrl = it },
                    label = { Text(stringResource(R.string.quick_upload_url_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("quick_upload_url_input")
                )

                OutlinedTextField(
                    value = fieldName,
                    onValueChange = { fieldName = it },
                    label = { Text(stringResource(R.string.quick_upload_field_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = stringResource(R.string.quick_upload_chunk_size_label),
                    style = MaterialTheme.typography.labelLarge
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        256L * 1024L to "256 KB",
                        1024L * 1024L to "1 MB",
                        4L * 1024L * 1024L to "4 MB"
                    ).forEach { (bytes, label) ->
                        FilterChip(
                            selected = chunkSizeBytes == bytes,
                            onClick = { chunkSizeBytes = bytes },
                            label = { Text(label) }
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.quick_upload_method_label),
                    style = MaterialTheme.typography.labelLarge
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("POST", "PUT").forEach { method ->
                        FilterChip(
                            selected = httpMethod == method,
                            onClick = { httpMethod = method },
                            label = { Text(method) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    selectedUri?.let { uri ->
                        onDispatch(uri, targetUrl, httpMethod, fieldName, chunkSizeBytes)
                    }
                },
                enabled = selectedUri != null && targetUrl.isNotBlank(),
                modifier = Modifier.testTag("quick_upload_start_button")
            ) {
                Text(stringResource(R.string.quick_upload_start))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_dismiss))
            }
        }
    )
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
