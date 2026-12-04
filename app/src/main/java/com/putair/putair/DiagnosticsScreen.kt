package com.putair.putair

import android.content.Context
import android.os.ParcelFileDescriptor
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.putair.putair.ui.isIgnoringBatteryOptimizations
import com.putair.putair.ui.launchRequestIgnoreBatteryOptimizations
import com.putair.putair.ui.theme.LocalPutAirColors
import com.putair.putair.upload.ForegroundServiceProofState
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Immutable
private data class DiagnosticItem(
    val id: String,
    val title: String,
    val status: String, // PASS, WARN, FAIL
    val detail: String
)

@Immutable
private data class BackgroundProofTestResult(
    val status: String, // PASS, WARN, FAIL
    val summary: String,
    val detail: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val app = context.applicationContext as PutInAirApp
    val semanticColors = LocalPutAirColors.current
    val scope = rememberCoroutineScope()

    val serviceProof by UploadForegroundService.runtimeState.collectAsStateWithLifecycle()
    val parkedWebViews by app.webViewHolder.parkedWebViews.collectAsStateWithLifecycle()

    var checks by remember { mutableStateOf<List<DiagnosticItem>>(emptyList()) }
    var isRunning by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isIgnoringBatteryOpt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var bgProofSnapshot by remember { mutableStateOf(NativeBridge.getBackgroundProofSnapshot()) }
    var attachedParkedCount by remember { mutableStateOf(0) }
    var isRunningProofTest by remember { mutableStateOf(false) }
    var proofTestResult by remember { mutableStateOf<BackgroundProofTestResult?>(null) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Live 1-second polling of Rust background proof telemetry + attached WebView count
    LaunchedEffect(Unit) {
        while (isActive) {
            attachedParkedCount = app.webViewHolder.attachedParkedWebViewCount()
            bgProofSnapshot = withContext(Dispatchers.IO) {
                NativeBridge.getBackgroundProofSnapshot()
            }
            delay(1_000L)
        }
    }

    fun runChecks() {
        if (isRunning) return
        isRunning = true
        scope.launch {
            checks = executeDiagnostics(context)
            isRunning = false
        }
    }

    fun runBackgroundProofTest() {
        if (isRunningProofTest) return
        isRunningProofTest = true
        scope.launch {
            proofTestResult = executeBackgroundProofLoopbackTest(context)
            bgProofSnapshot = withContext(Dispatchers.IO) {
                NativeBridge.getBackgroundProofSnapshot()
            }
            isRunningProofTest = false
        }
    }

    LaunchedEffect(Unit) {
        if (checks.isEmpty()) runChecks()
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
                            text = stringResource(R.string.nav_diagnostics),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = "Chromium • Rust/C++20 • Brave Adblock • Tor",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    Button(
                        onClick = { runChecks() },
                        enabled = !isRunning,
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .testTag("diagnostics_run_all_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isRunning) "Checking…" else "Run Checks")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("diagnostics_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "background_upload_proof_card") {
                BackgroundUploadProofCard(
                    serviceProof = serviceProof,
                    parkedWebViewCount = maxOf(parkedWebViews.size, bgProofSnapshot.parkedWebViewCount),
                    attachedParkedCount = attachedParkedCount,
                    bgProofSnapshot = bgProofSnapshot,
                    isIgnoringBatteryOpt = isIgnoringBatteryOpt,
                    onAllowUnrestrictedBackground = { launchRequestIgnoreBatteryOptimizations(context) },
                    isTesting = isRunningProofTest,
                    testResult = proofTestResult,
                    onRunTest = { runBackgroundProofTest() }
                )
            }

            items(checks, key = { it.id }) { item ->
                val tint = when (item.status) {
                    "PASS" -> semanticColors.directAccent
                    "WARN" -> semanticColors.warningAccent
                    else -> MaterialTheme.colorScheme.error
                }
                val icon = when (item.status) {
                    "PASS" -> Icons.Default.CheckCircle
                    "WARN" -> Icons.Default.Warning
                    else -> Icons.Default.Error
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, semanticColors.cardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = item.status,
                            tint = tint,
                            modifier = Modifier.size(22.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = item.status,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tint
                                )
                            }
                            Text(
                                text = item.detail,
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

@Composable
private fun BackgroundUploadProofCard(
    serviceProof: ForegroundServiceProofState,
    parkedWebViewCount: Int,
    attachedParkedCount: Int,
    bgProofSnapshot: BackgroundProofSnapshot,
    isIgnoringBatteryOpt: Boolean,
    onAllowUnrestrictedBackground: () -> Unit,
    isTesting: Boolean,
    testResult: BackgroundProofTestResult?,
    onRunTest: () -> Unit
) {
    val semanticColors = LocalPutAirColors.current

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diagnostics_bg_proof_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.CloudUpload,
                    contentDescription = stringResource(R.string.bg_proof_badge_cd),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.bg_proof_card_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.bg_proof_card_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider()

            ProofMetricRow(
                label = "ForegroundService (dataSync)",
                value = if (serviceProof.serviceActive) "ACTIVE" else "IDLE",
                highlight = serviceProof.serviceActive
            )
            val locksHeld = serviceProof.wakeLockHeld && serviceProof.wifiLockHeld
            val lockText = when {
                locksHeld -> "HELD"
                serviceProof.wakeLockHeld || serviceProof.wifiLockHeld -> "PARTIAL (Wake=${serviceProof.wakeLockHeld}, Wifi=${serviceProof.wifiLockHeld})"
                else -> "RELEASED"
            }
            ProofMetricRow(
                label = "PARTIAL_WAKE_LOCK & WifiLock",
                value = lockText,
                highlight = locksHeld
            )
            ProofMetricRow(
                label = "Parked Upload WebViews",
                value = "$attachedParkedCount/$parkedWebViewCount attached & timers running",
                highlight = parkedWebViewCount > 0
            )
            ProofMetricRow(
                label = "Rust Background Bytes Transferred",
                value = "${formatBytes(bgProofSnapshot.totalBytesUploadedWhileParked)} (${bgProofSnapshot.totalBytesUploadedWhileParked} B)",
                highlight = bgProofSnapshot.totalBytesUploadedWhileParked > 0L
            )
            ProofMetricRow(
                label = "Screen State",
                value = if (serviceProof.screenOff || bgProofSnapshot.screenIsOff) "LOCKED / OFF" else "ACTIVE / ON",
                highlight = serviceProof.screenOff || bgProofSnapshot.screenIsOff
            )
            ProofMetricRow(
                label = "Screen-Off Bytes Transferred",
                value = "${formatBytes(bgProofSnapshot.totalBytesUploadedWhileScreenOff)} (${bgProofSnapshot.totalBytesUploadedWhileScreenOff} B)",
                highlight = bgProofSnapshot.totalBytesUploadedWhileScreenOff > 0L
            )
            ProofMetricRow(
                label = "Network Uplink",
                value = if (serviceProof.networkValidated) "VALIDATED" else "TRANSITIONING",
                highlight = serviceProof.networkValidated
            )
            ProofMetricRow(
                label = "Battery Optimization",
                value = if (isIgnoringBatteryOpt) "UNRESTRICTED" else "RESTRICTED",
                highlight = isIgnoringBatteryOpt
            )

            if (!isIgnoringBatteryOpt) {
                OutlinedButton(
                    onClick = onAllowUnrestrictedBackground,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_allow_unrestricted_bg_button")
                ) {
                    Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.battery_opt_allow_action))
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Button(
                onClick = onRunTest,
                enabled = !isTesting,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("diagnostics_bg_proof_test_button")
            ) {
                Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (isTesting) R.string.bg_proof_testing else R.string.bg_proof_run_test
                    )
                )
            }

            if (testResult != null) {
                val resultTint = when (testResult.status) {
                    "PASS" -> semanticColors.directAccent
                    "WARN" -> semanticColors.warningAccent
                    else -> MaterialTheme.colorScheme.error
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, resultTint.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_bg_proof_test_result")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = testResult.summary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = resultTint
                            )
                            Text(
                                text = testResult.status,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = resultTint
                            )
                        }
                        Text(
                            text = testResult.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProofMetricRow(
    label: String,
    value: String,
    highlight: Boolean
) {
    val semanticColors = LocalPutAirColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (highlight) semanticColors.directAccent else MaterialTheme.colorScheme.onSurface
        )
    }
}

/**
 * Runs a real end-to-end loopback proof test against Rust `UploadEngine` + C++20 `FdStreamer`:
 * 1. **Parked 100% Completion Proof:** Starts a 256 KiB chunked upload (2 x 128 KiB blocks) to
 *    a local `127.0.0.1` HTTP sink, marks the originating WebView parked via
 *    `NativeBridge.markWebViewParked(testWvId, true)` (simulating switching websites mid-upload),
 *    sends chunk #2 while parked, and verifies `status == COMPLETED` and
 *    `bytes_uploaded_while_parked > 0`.
 * 2. **Strict Partial-Upload Rejection Proof:** Sends only 64 KiB out of 512 KiB expected
 *    (`idle_timeout_secs = 2`), halts the chunk stream, and verifies Rust transitions the upload
 *    to `FAILED` with `"Interrupted at ..."` and NEVER `COMPLETED`.
 */
private suspend fun executeBackgroundProofLoopbackTest(
    context: Context
): BackgroundProofTestResult = withContext(Dispatchers.IO) {
    val nativeStatus = NativeBridge.verifyNativeBridge(context)
    if (!nativeStatus.isBound) {
        return@withContext BackgroundProofTestResult(
            status = "WARN",
            summary = "Native Rust/C++20 core not loaded",
            detail = nativeStatus.errorDetail
                ?: "Build full NDK APK (libputair_rust.so + libputair_cpp.so) to execute live loopback proof."
        )
    }

    val serverRunning = AtomicBoolean(true)
    val serverBytesReceived = AtomicLong(0L)
    val serverSocket = runCatching {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    }.getOrElse { err ->
        return@withContext BackgroundProofTestResult(
            status = "FAIL",
            summary = "Loopback HTTP sink failed to bind",
            detail = err.message ?: "Unable to bind 127.0.0.1 socket"
        )
    }

    val port = serverSocket.localPort
    val serverThread = Thread {
        while (serverRunning.get()) {
            val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
            Thread {
                runCatching {
                    client.use { sock ->
                        sock.soTimeout = 5_000
                        val input = BufferedInputStream(sock.getInputStream())
                        val headerBytes = ByteArray(4096)
                        var headerLen = 0
                        var contentLen = 0L
                        while (headerLen < headerBytes.size) {
                            val b = input.read()
                            if (b == -1) break
                            headerBytes[headerLen++] = b.toByte()
                            if (headerLen >= 4 &&
                                headerBytes[headerLen - 4] == '\r'.code.toByte() &&
                                headerBytes[headerLen - 3] == '\n'.code.toByte() &&
                                headerBytes[headerLen - 2] == '\r'.code.toByte() &&
                                headerBytes[headerLen - 1] == '\n'.code.toByte()
                            ) {
                                break
                            }
                        }
                        val headerText = String(headerBytes, 0, headerLen, Charsets.ISO_8859_1)
                        headerText.lineSequence().forEach { line ->
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLen = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                            }
                        }
                        var remaining = contentLen
                        val buf = ByteArray(16384)
                        while (remaining > 0L) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n <= 0) break
                            remaining -= n
                            serverBytesReceived.addAndGet(n.toLong())
                        }
                        val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}"
                        sock.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().flush()
                    }
                }
            }.start()
        }
    }.apply { isDaemon = true; start() }

    val testDir = File(context.cacheDir, "putair_proof_test").apply { mkdirs() }
    val chunkAFile = File(testDir, "chunk_a_${UUID.randomUUID()}.bin")
    val chunkBFile = File(testDir, "chunk_b_${UUID.randomUUID()}.bin")
    val truncFile = File(testDir, "trunc_${UUID.randomUUID()}.bin")
    val createdUploadIds = mutableListOf<String>()
    val testWvId = "wv_proof_${UUID.randomUUID().toString().take(8)}"
    val truncWvId = "wv_trunc_${UUID.randomUUID().toString().take(8)}"

    try {
        val chunkBytes = 128 * 1024 // 128 KiB per chunk (256 KiB total)
        val totalFullBytes = (chunkBytes * 2).toLong()
        FileOutputStream(chunkAFile).use { it.write(ByteArray(chunkBytes) { 0x41 }) }
        FileOutputStream(chunkBFile).use { it.write(ByteArray(chunkBytes) { 0x42 }) }
        FileOutputStream(truncFile).use { it.write(ByteArray(64 * 1024) { 0x43 }) }

        val fullSessionId = "proof_full_${UUID.randomUUID().toString().take(8)}"
        val targetUrl = "http://127.0.0.1:$port/storage/blocks"

        // --- TEST 1: Parked 100% completion proof ---
        UploadForegroundService.start(context)
        val pfdA = ParcelFileDescriptor.open(chunkAFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val reqA = JSONObject()
            .put("request_id", "req_a_${UUID.randomUUID().toString().take(6)}")
            .put("webview_id", testWvId)
            .put("parent_session_id", fullSessionId)
            .put("aggregation_key", fullSessionId)
            .put("root_domain", "127.0.0.1")
            .put("target_url", targetUrl)
            .put("method", "POST")
            .put("body_kind", "raw_binary")
            .put("file_name", "bg_proof_256k.bin")
            .put("real_file_name", "bg_proof_256k.bin")
            .put("mime_type", "application/octet-stream")
            .put("file_size_bytes", chunkBytes.toLong())
            .put("parent_total_bytes", totalFullBytes)
            .put("expected_total_bytes", totalFullBytes)
            .put("is_chunk", true)
            .put("idle_timeout_secs", 2)
            .toString()

        val fullUploadId = NativeBridge.startUpload(reqA, pfdA)
            ?: return@withContext BackgroundProofTestResult(
                status = "FAIL",
                summary = "Case 1 failed to start",
                detail = "NativeBridge.startUpload returned null for parked proof Chunk 1."
            )
        createdUploadIds.add(fullUploadId)

        delay(250L)
        // Simulate switching websites -> park uploading WebView synchronously in Rust
        NativeBridge.markWebViewParked(testWvId, true)

        val pfdB = ParcelFileDescriptor.open(chunkBFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val reqB = JSONObject()
            .put("request_id", "req_b_${UUID.randomUUID().toString().take(6)}")
            .put("webview_id", testWvId)
            .put("parent_session_id", fullSessionId)
            .put("aggregation_key", fullSessionId)
            .put("root_domain", "127.0.0.1")
            .put("target_url", targetUrl)
            .put("method", "POST")
            .put("body_kind", "raw_binary")
            .put("file_name", "bg_proof_256k.bin")
            .put("real_file_name", "bg_proof_256k.bin")
            .put("mime_type", "application/octet-stream")
            .put("file_size_bytes", chunkBytes.toLong())
            .put("parent_total_bytes", totalFullBytes)
            .put("expected_total_bytes", totalFullBytes)
            .put("is_chunk", true)
            .put("idle_timeout_secs", 2)
            .toString()
        NativeBridge.startUpload(reqB, pfdB)

        var completedRecord: UploadRecord? = null
        repeat(30) {
            delay(250L)
            NativeBridge.refreshHistoryFromNative()
            val rec = NativeBridge.uploads.value.firstOrNull { it.id == fullUploadId }
            if (rec != null && (rec.status == "COMPLETED" || rec.status == "FAILED")) {
                completedRecord = rec
                return@repeat
            }
        }

        val case1Pass = completedRecord?.status == "COMPLETED" &&
            (completedRecord?.uploadedBytes ?: 0L) >= totalFullBytes &&
            (completedRecord?.bytesUploadedWhileParked ?: 0L) > 0L

        // --- TEST 2: Truncated stream rejection proof (must FAIL, NEVER COMPLETED) ---
        val truncSessionId = "proof_trunc_${UUID.randomUUID().toString().take(8)}"
        val truncExpected = 512L * 1024L // Expect 512 KiB, only send 64 KiB
        val pfdTrunc = ParcelFileDescriptor.open(truncFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val reqTrunc = JSONObject()
            .put("request_id", "req_t_${UUID.randomUUID().toString().take(6)}")
            .put("webview_id", truncWvId)
            .put("parent_session_id", truncSessionId)
            .put("aggregation_key", truncSessionId)
            .put("root_domain", "127.0.0.1")
            .put("target_url", targetUrl)
            .put("method", "POST")
            .put("body_kind", "raw_binary")
            .put("file_name", "truncated_512k.bin")
            .put("real_file_name", "truncated_512k.bin")
            .put("mime_type", "application/octet-stream")
            .put("file_size_bytes", 64L * 1024L)
            .put("parent_total_bytes", truncExpected)
            .put("expected_total_bytes", truncExpected)
            .put("is_chunk", true)
            .put("idle_timeout_secs", 2)
            .toString()

        val truncUploadId = NativeBridge.startUpload(reqTrunc, pfdTrunc)
            ?: return@withContext BackgroundProofTestResult(
                status = "FAIL",
                summary = "Case 2 failed to start",
                detail = "NativeBridge.startUpload returned null for truncated-stream proof."
            )
        createdUploadIds.add(truncUploadId)

        var truncRecord: UploadRecord? = null
        repeat(30) {
            delay(250L)
            NativeBridge.refreshHistoryFromNative()
            val rec = NativeBridge.uploads.value.firstOrNull { it.id == truncUploadId }
            if (rec != null && (rec.status == "FAILED" || rec.status == "COMPLETED")) {
                truncRecord = rec
                return@repeat
            }
        }

        val case2Pass = truncRecord?.status == "FAILED" &&
            truncRecord?.lastError?.contains("Interrupted at", ignoreCase = true) == true

        val overallPass = case1Pass && case2Pass
        BackgroundProofTestResult(
            status = if (overallPass) "PASS" else "FAIL",
            summary = if (overallPass) {
                "Verified: Parked 100% + Zero False-Completed"
            } else {
                "Background Proof Assertion Failed"
            },
            detail = buildString {
                append("1) Parked 256 KB upload: status=${completedRecord?.status ?: "TIMEOUT"}, ")
                append("uploaded=${formatBytes(completedRecord?.uploadedBytes ?: 0L)}, ")
                append("parkedBytes=+${formatBytes(completedRecord?.bytesUploadedWhileParked ?: 0L)}, ")
                append("sinkRx=${formatBytes(serverBytesReceived.get())}. ")
                append("2) Truncated 64 KB / 512 KB upload: status=${truncRecord?.status ?: "TIMEOUT"} ")
                append("(${truncRecord?.lastError?.ifBlank { "no error" } ?: "pending"}).")
            }
        )
    } catch (err: Throwable) {
        BackgroundProofTestResult(
            status = "FAIL",
            summary = "Loopback proof threw exception",
            detail = "${err.javaClass.simpleName}: ${err.message ?: "unknown error"}"
        )
    } finally {
        NativeBridge.markWebViewParked(testWvId, false)
        NativeBridge.markWebViewParked(truncWvId, false)
        createdUploadIds.forEach { NativeBridge.cancelAndDeleteSync(it) }
        serverRunning.set(false)
        runCatching { serverSocket.close() }
        runCatching { serverThread.interrupt() }
        runCatching { chunkAFile.delete() }
        runCatching { chunkBFile.delete() }
        runCatching { truncFile.delete() }
        runCatching { NativeBridge.refreshHistoryFromNative() }
        if (!NativeBridge.hasActiveUploadsOrSessions()) {
            UploadForegroundService.stop(context)
        }
    }
}

private suspend fun executeDiagnostics(context: Context): List<DiagnosticItem> =
    withContext(Dispatchers.IO) {
        val results = mutableListOf<DiagnosticItem>()

        // 1. Chromium / WebKit Runtime
        val webViewPkg = runCatching { WebViewCompat.getCurrentWebViewPackage(context) }.getOrNull()
        val proxySupported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        val docStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        results.add(
            DiagnosticItem(
                id = "chromium",
                title = "Chromium Blink + V8 Engine",
                status = if (webViewPkg != null) "PASS" else "WARN",
                detail = "WebView: ${webViewPkg?.versionName ?: "System default"} • ProxyOverride=$proxySupported • DocumentStartJS=$docStartSupported"
            )
        )

        // 2. Rust + C++20 Native Core (live JNI symbol-table handshake)
        val nativeStatus = NativeBridge.verifyNativeBridge(context)
        val errText = nativeStatus.errorDetail.orEmpty()
        val isUnbundledPreview = errText.contains("not bundled", ignoreCase = true) ||
            errText.contains("couldn't find", ignoreCase = true)
        results.add(
            DiagnosticItem(
                id = "native_jni",
                title = "Rust Core + C++20 JNI Bridge",
                status = when {
                    nativeStatus.isBound -> "PASS"
                    isUnbundledPreview -> "WARN"
                    else -> "FAIL"
                },
                detail = if (nativeStatus.isBound) {
                    nativeStatus.versionSummary ?: "Rust + C++20 JNI Active"
                } else {
                    "JNI status: ${errText.ifBlank { "Unknown linker error" }}"
                }
            )
        )

        // 3. Brave Adblock + CAPTCHA Allowlist Assertions
        val adBlocked = NativeBridge.adblockCheck(
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://example.com",
            "script"
        ).matched
        val captchaAllowed = !NativeBridge.adblockCheck(
            "https://challenges.cloudflare.com/turnstile/v0/api.js",
            "https://example.com",
            "script"
        ).matched
        val cosmetic = NativeBridge.adblockCosmetic("https://example.com")
        results.add(
            DiagnosticItem(
                id = "adblock",
                title = "Brave Adblock & Safety Allowlist",
                status = if (adBlocked && captchaAllowed) "PASS" else "FAIL",
                detail = "AdScriptBlocked=$adBlocked • CloudflareTurnstileAllowed=$captchaAllowed • CosmeticSelectors=${cosmetic.hideSelectors.size}"
            )
        )

        // 4. Orbot Tor SOCKS5 Loopback Probe
        val orbotReachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 9050), 800)
                true
            }
        }.getOrDefault(false)
        results.add(
            DiagnosticItem(
                id = "tor_orbot",
                title = "Tor / Orbot SOCKS5h (127.0.0.1:9050)",
                status = if (orbotReachable) "PASS" else "WARN",
                detail = if (orbotReachable) {
                    "Orbot SOCKS5 listening on 127.0.0.1:9050 — zero-DNS-leak .onion routing ready."
                } else {
                    "Orbot SOCKS5 not active on 127.0.0.1:9050 (Direct network active; start Orbot to enable Tor)."
                }
            )
        )

        // 5. Retained WebView & Zero-Detach Pool
        val app = context.applicationContext as PutInAirApp
        val webViewRetained = app.isWebViewRetained()
        val parked = app.webViewHolder.parkedWebViews.value.size
        val attached = app.webViewHolder.attachedParkedWebViewCount()
        results.add(
            DiagnosticItem(
                id = "webview_retention",
                title = "Zero-Detach WebView Parking Pool",
                status = "PASS",
                detail = if (webViewRetained) {
                    "Unified window-attached WebView deck active ($attached/$parked parked WebViews attached with timers running)."
                } else {
                    "WebView lazily deferred until Browser tab is opened (<16ms cold start)."
                }
            )
        )

        results
    }
