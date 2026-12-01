package com.putair.putair.inspector

import android.webkit.CookieManager
import com.putair.putair.data.UploadEntity
import com.putair.putair.data.UploadRepository
import com.putair.putair.tor.OrbotProxyManager
import com.putair.putair.tor.TorConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.internal.http2.StreamResetException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

enum class UploadFailureClass {
    STALLED_TRANSFER,
    CHUNK_CHECKSUM_MISMATCH,
    POST_UPLOAD_SHA256_MISMATCH,
    AUTH_EXPIRED_401_403,
    REQUEST_TIMEOUT_408,
    RATE_LIMITED_429,
    SERVER_ERROR_5XX,
    HTTP2_STREAM_RESET,
    TOR_CIRCUIT_BROKEN,
    DNS_OR_CONNECTION_RESET,
    UNSUPPORTED_CHUNKED_RANGE,
    PERMANENT_CLIENT_ERROR
}

sealed class AutoFixDecision {
    data class RetransmitSpecificChunks(
        val chunkIndices: List<Int>,
        val backoffDelayMs: Long,
        val forceHttp1: Boolean,
        val refreshedCookies: String?,
        val serverConfirmedOffset: Long?,
        val diagnosisSummary: String,
        val fixActionSummary: String
    ) : AutoFixDecision()

    data class FallbackToSingleStream(
        val backoffDelayMs: Long,
        val diagnosisSummary: String,
        val fixActionSummary: String
    ) : AutoFixDecision()

    data class GiveUp(
        val diagnosisSummary: String
    ) : AutoFixDecision()
}

data class ActiveTransferSample(
    val uploadId: String,
    val bytesUploaded: Long,
    val currentSpeedBytesPerSec: Long,
    val activeChunkIndex: Int,
    val lastProgressTimestampMs: Long
)

/**
 * Continuously inspects active uploads for stalls (>15s at 0 B/s), diagnoses HTTP/transport/Tor/checksum
 * failures, and dispatches automated targeted repairs — including requesting re-transmission of ONLY
 * specific failed or checksum-mismatched chunks rather than restarting the entire file.
 */
class UploadInspectorAndFixer(
    private val repository: UploadRepository,
    private val orbotProxyManager: OrbotProxyManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSamples = ConcurrentHashMap<String, ActiveTransferSample>()
    private var stallMonitorJob: Job? = null

    @Volatile
    private var onStallDetectedCallback: (suspend (uploadId: String, stalledChunkIndex: Int) -> Unit)? = null

    fun startMonitoring(onStallDetected: suspend (uploadId: String, stalledChunkIndex: Int) -> Unit) {
        onStallDetectedCallback = onStallDetected
        if (stallMonitorJob?.isActive == true) return

        stallMonitorJob = scope.launch {
            while (isActive) {
                delay(MONITOR_INTERVAL_MS)
                val now = System.currentTimeMillis()
                activeSamples.values.forEach { sample ->
                    val stalledDurationMs = now - sample.lastProgressTimestampMs
                    if (sample.currentSpeedBytesPerSec == 0L && stalledDurationMs >= STALL_THRESHOLD_MS) {
                        // Reset sample timestamp so we don't fire duplicate alerts while recovery runs
                        activeSamples[sample.uploadId] = sample.copy(lastProgressTimestampMs = now)
                        repository.appendAutoFixEvent(
                            uploadId = sample.uploadId,
                            eventMessage = "INSPECT: Stall detected (0 B/s for ${stalledDurationMs / 1000}s on chunk #${sample.activeChunkIndex}). Requesting targeted chunk re-transmission.",
                            diagnosticStatus = "Auto-Fix: Recovering stalled chunk #${sample.activeChunkIndex}"
                        )
                        onStallDetectedCallback?.invoke(sample.uploadId, sample.activeChunkIndex)
                    }
                }
            }
        }
    }

    fun reportTransferHeartbeat(
        uploadId: String,
        bytesUploaded: Long,
        currentSpeedBytesPerSec: Long,
        activeChunkIndex: Int
    ) {
        val now = System.currentTimeMillis()
        val prev = activeSamples[uploadId]
        val progressed = prev == null || bytesUploaded > prev.bytesUploaded || currentSpeedBytesPerSec > 0L
        activeSamples[uploadId] = ActiveTransferSample(
            uploadId = uploadId,
            bytesUploaded = bytesUploaded,
            currentSpeedBytesPerSec = currentSpeedBytesPerSec,
            activeChunkIndex = activeChunkIndex,
            lastProgressTimestampMs = if (progressed) now else prev.lastProgressTimestampMs
        )
    }

    fun clearHeartbeat(uploadId: String) {
        activeSamples.remove(uploadId)
    }

    /**
     * Classifies an upload chunk error and constructs an automated fix plan targeting ONLY
     * the failed chunk indices (unless the server explicitly rejects Content-Range).
     */
    suspend fun diagnoseAndPlanFix(
        upload: UploadEntity,
        failedChunkIndices: List<Int>,
        httpCode: Int? = null,
        retryAfterSeconds: Long? = null,
        throwable: Throwable? = null,
        isChecksumMismatch: Boolean = false,
        isPostUploadHashMismatch: Boolean = false,
        attemptNumber: Int
    ): AutoFixDecision {
        val failureClass = classifyFailure(
            upload = upload,
            httpCode = httpCode,
            throwable = throwable,
            isChecksumMismatch = isChecksumMismatch,
            isPostUploadHashMismatch = isPostUploadHashMismatch
        )

        val targetChunks = failedChunkIndices.distinct().sorted()

        if (attemptNumber >= MAX_AUTO_RETRIES) {
            val summary = "Max auto-fix attempts ($MAX_AUTO_RETRIES) exhausted after ${failureClass.name}"
            repository.appendAutoFixEvent(
                uploadId = upload.id,
                eventMessage = "INSPECT: $summary for chunk(s) ${targetChunks.joinToString(",")}.",
                diagnosticStatus = summary
            )
            return AutoFixDecision.GiveUp(summary)
        }

        val backoffMs = computeExponentialBackoffWithJitter(
            attempt = attemptNumber,
            retryAfterSeconds = retryAfterSeconds
        )

        return when (failureClass) {
            UploadFailureClass.CHUNK_CHECKSUM_MISMATCH,
            UploadFailureClass.POST_UPLOAD_SHA256_MISMATCH -> {
                val diag = "SHA-256 integrity mismatch detected on chunk(s) ${targetChunks.joinToString(", ")}"
                val fix = "Requesting targeted re-transmission of chunk(s) ${targetChunks.joinToString(", ")} only (preserving verified chunks)"
                repository.markChunksForRetransmission(upload.id, targetChunks, diag)
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "AUTO-FIX: $diag -> $fix.",
                    diagnosticStatus = "Re-transmitting corrupted chunk(s) ${targetChunks.joinToString(",")}",
                    incrementRetry = true
                )
                AutoFixDecision.RetransmitSpecificChunks(
                    chunkIndices = targetChunks,
                    backoffDelayMs = min(backoffMs, 3000L),
                    forceHttp1 = upload.forceHttp1,
                    refreshedCookies = null,
                    serverConfirmedOffset = null,
                    diagnosisSummary = diag,
                    fixActionSummary = fix
                )
            }

            UploadFailureClass.AUTH_EXPIRED_401_403 -> {
                val refreshedCookies = refreshCookiesFromWebView(upload.targetUrl)
                val diag = "HTTP $httpCode auth/session expiration on chunk(s) ${targetChunks.joinToString(",")}"
                val fix = if (!refreshedCookies.isNullOrBlank()) {
                    "Refreshed session cookies from WebView CookieManager; retrying chunk(s) ${targetChunks.joinToString(",")}"
                } else {
                    "Session cookie refresh returned empty; retrying chunk(s) with backoff ${backoffMs}ms"
                }
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "AUTO-FIX: $diag -> $fix.",
                    diagnosticStatus = "Auto-Fix: Refreshed cookies, retrying chunk(s)",
                    incrementRetry = true,
                    updatedCookies = refreshedCookies ?: upload.cookiesSnapshot
                )
                AutoFixDecision.RetransmitSpecificChunks(
                    chunkIndices = targetChunks,
                    backoffDelayMs = backoffMs,
                    forceHttp1 = upload.forceHttp1,
                    refreshedCookies = refreshedCookies,
                    serverConfirmedOffset = null,
                    diagnosisSummary = diag,
                    fixActionSummary = fix
                )
            }

            UploadFailureClass.HTTP2_STREAM_RESET -> {
                val diag = "HTTP/2 multiplexed stream reset (${throwable?.javaClass?.simpleName ?: "RST_STREAM"})"
                val fix = "Downgrading transport to HTTP/1.1 and re-transmitting chunk(s) ${targetChunks.joinToString(",")}"
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "AUTO-FIX: $diag -> $fix.",
                    diagnosticStatus = "Auto-Fix: Switched to HTTP/1.1",
                    incrementRetry = true,
                    forceHttp1 = true
                )
                AutoFixDecision.RetransmitSpecificChunks(
                    chunkIndices = targetChunks,
                    backoffDelayMs = backoffMs,
                    forceHttp1 = true,
                    refreshedCookies = null,
                    serverConfirmedOffset = null,
                    diagnosisSummary = diag,
                    fixActionSummary = fix
                )
            }

            UploadFailureClass.TOR_CIRCUIT_BROKEN -> {
                val diag = "Tor circuit or Orbot proxy unreachable (${throwable?.message ?: "SOCKS5 failure"})"
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "INSPECT: $diag. Probing Orbot ports 9050/8118 and re-triggering Orbot…",
                    diagnosticStatus = "Auto-Fix: Re-establishing Tor circuit…"
                )
                val state = orbotProxyManager.ensureTorConnectedAndApplyProxy(
                    triggerOrbotIfNeeded = true,
                    waitAttempts = 4
                )
                if (state != TorConnectionState.TOR_CONNECTED) {
                    val failMsg = "Orbot proxy unavailable ($state). Start Orbot to resume chunk(s) ${targetChunks.joinToString(",")}."
                    repository.appendAutoFixEvent(
                        uploadId = upload.id,
                        eventMessage = "AUTO-FIX: $failMsg",
                        diagnosticStatus = failMsg
                    )
                    AutoFixDecision.GiveUp(failMsg)
                } else {
                    val fix = "Orbot Tor circuit restored (${orbotProxyManager.activeProxyEndpoint.value}); forcing HTTP/1.1 for .onion resilience and retrying chunk(s) ${targetChunks.joinToString(",")}"
                    repository.appendAutoFixEvent(
                        uploadId = upload.id,
                        eventMessage = "AUTO-FIX: $fix.",
                        diagnosticStatus = "Auto-Fix: Tor restored, retrying chunk(s)",
                        incrementRetry = true,
                        forceHttp1 = OrbotProxyManager.isOnionHost(upload.targetUrl) || upload.forceHttp1
                    )
                    AutoFixDecision.RetransmitSpecificChunks(
                        chunkIndices = targetChunks,
                        backoffDelayMs = backoffMs,
                        forceHttp1 = OrbotProxyManager.isOnionHost(upload.targetUrl) || upload.forceHttp1,
                        refreshedCookies = null,
                        serverConfirmedOffset = null,
                        diagnosisSummary = diag,
                        fixActionSummary = fix
                    )
                }
            }

            UploadFailureClass.UNSUPPORTED_CHUNKED_RANGE -> {
                val diag = "Server rejected Content-Range chunking (HTTP $httpCode)"
                val fix = "Falling back to full streaming multipart upload with SHA-256 verification"
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "AUTO-FIX: $diag -> $fix.",
                    diagnosticStatus = "Auto-Fix: Fallback to single-stream upload",
                    incrementRetry = true
                )
                AutoFixDecision.FallbackToSingleStream(
                    backoffDelayMs = 1000L,
                    diagnosisSummary = diag,
                    fixActionSummary = fix
                )
            }

            UploadFailureClass.STALLED_TRANSFER,
            UploadFailureClass.REQUEST_TIMEOUT_408,
            UploadFailureClass.RATE_LIMITED_429,
            UploadFailureClass.SERVER_ERROR_5XX,
            UploadFailureClass.DNS_OR_CONNECTION_RESET -> {
                val serverOffset = probeResumableOffset(upload)
                val offsetNote = if (serverOffset != null) " (server offset $serverOffset B)" else ""
                val diag = "${failureClass.name} (HTTP ${httpCode ?: "-"}, ${throwable?.javaClass?.simpleName ?: "timeout"})"
                val fix = "Retrying chunk(s) ${targetChunks.joinToString(",")} after ${backoffMs}ms jittered backoff$offsetNote"
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "AUTO-FIX: $diag -> $fix.",
                    diagnosticStatus = "Auto-Fix: Retrying chunk(s) (${attemptNumber + 1}/$MAX_AUTO_RETRIES)",
                    incrementRetry = true
                )
                AutoFixDecision.RetransmitSpecificChunks(
                    chunkIndices = targetChunks,
                    backoffDelayMs = backoffMs,
                    forceHttp1 = upload.forceHttp1,
                    refreshedCookies = null,
                    serverConfirmedOffset = serverOffset,
                    diagnosisSummary = diag,
                    fixActionSummary = fix
                )
            }

            UploadFailureClass.PERMANENT_CLIENT_ERROR -> {
                val diag = "Non-recoverable client error HTTP $httpCode on chunk(s) ${targetChunks.joinToString(",")}"
                repository.appendAutoFixEvent(
                    uploadId = upload.id,
                    eventMessage = "INSPECT: $diag.",
                    diagnosticStatus = diag
                )
                AutoFixDecision.GiveUp(diag)
            }
        }
    }

    /**
     * Allows direct targeted re-transmission request from diagnostics or UI for specific failed chunks.
     */
    suspend fun requestTargetedChunkRetransmission(
        uploadId: String,
        failedChunkIndices: List<Int>,
        reason: String
    ) {
        if (failedChunkIndices.isEmpty()) return
        val sorted = failedChunkIndices.distinct().sorted()
        repository.markChunksForRetransmission(uploadId, sorted, reason)
        repository.appendAutoFixEvent(
            uploadId = uploadId,
            eventMessage = "INSPECTOR: Queued targeted re-transmission for chunk(s) [${sorted.joinToString(", ")}] — $reason",
            diagnosticStatus = "Re-transmitting chunk(s) ${sorted.joinToString(", ")}"
        )
    }

    private fun classifyFailure(
        upload: UploadEntity,
        httpCode: Int?,
        throwable: Throwable?,
        isChecksumMismatch: Boolean,
        isPostUploadHashMismatch: Boolean
    ): UploadFailureClass {
        if (isPostUploadHashMismatch) return UploadFailureClass.POST_UPLOAD_SHA256_MISMATCH
        if (isChecksumMismatch) return UploadFailureClass.CHUNK_CHECKSUM_MISMATCH

        if (httpCode != null) {
            return when (httpCode) {
                401, 403 -> UploadFailureClass.AUTH_EXPIRED_401_403
                408 -> UploadFailureClass.REQUEST_TIMEOUT_408
                416, 501 -> UploadFailureClass.UNSUPPORTED_CHUNKED_RANGE
                429 -> UploadFailureClass.RATE_LIMITED_429
                in 500..599 -> UploadFailureClass.SERVER_ERROR_5XX
                else -> UploadFailureClass.PERMANENT_CLIENT_ERROR
            }
        }

        if (throwable != null) {
            val msg = throwable.message?.lowercase().orEmpty()
            if (throwable is StreamResetException || msg.contains("stream was reset") || msg.contains("goaway") || msg.contains("protocol_error")) {
                return UploadFailureClass.HTTP2_STREAM_RESET
            }
            if (upload.isTorEnabled && (
                    throwable is ConnectException ||
                        msg.contains("socks") ||
                        msg.contains("127.0.0.1") ||
                        msg.contains("proxy") ||
                        msg.contains("tor")
                    )
            ) {
                return UploadFailureClass.TOR_CIRCUIT_BROKEN
            }
            if (throwable is SocketTimeoutException ||
                throwable is UnknownHostException ||
                throwable is SocketException ||
                throwable is SSLException ||
                throwable is IOException
            ) {
                return UploadFailureClass.DNS_OR_CONNECTION_RESET
            }
        }

        return UploadFailureClass.STALLED_TRANSFER
    }

    private fun refreshCookiesFromWebView(targetUrl: String): String? {
        return runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.flush()
            cookieManager.getCookie(targetUrl)
        }.getOrNull()
    }

    /**
     * Performs a lightweight HEAD probe to detect server-side resumable offset headers
     * (`Upload-Offset`, `X-Upload-Offset`, or `Range`) before re-transmitting chunks.
     */
    private suspend fun probeResumableOffset(upload: UploadEntity): Long? {
        return runCatching {
            val client: OkHttpClient = orbotProxyManager.buildUploadHttpClient(
                useTor = upload.isTorEnabled,
                forceHttp1 = upload.forceHttp1
            )
            val requestBuilder = Request.Builder()
                .url(upload.targetUrl)
                .head()
                .header("X-Upload-Id", upload.id)
                .header("X-File-SHA256", upload.preUploadSha256)

            if (upload.cookiesSnapshot.isNotBlank()) {
                requestBuilder.header("Cookie", upload.cookiesSnapshot)
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                val offsetHeader = response.header("Upload-Offset")
                    ?: response.header("X-Upload-Offset")
                offsetHeader?.toLongOrNull()
            }
        }.getOrNull()
    }

    private fun computeExponentialBackoffWithJitter(
        attempt: Int,
        retryAfterSeconds: Long?
    ): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds * 1000L).coerceAtMost(30_000L)
        }
        val baseMs = 1_200.0 * 2.0.pow(attempt.coerceAtMost(5).toDouble())
        val jitterMs = Random.nextDouble(0.0, 750.0)
        return (baseMs + jitterMs).toLong().coerceAtMost(30_000L)
    }

    companion object {
        const val STALL_THRESHOLD_MS = 15_000L
        const val MONITOR_INTERVAL_MS = 2_000L
        const val MAX_AUTO_RETRIES = 5
    }
}
