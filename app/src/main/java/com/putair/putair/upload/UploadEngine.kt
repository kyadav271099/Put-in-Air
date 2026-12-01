package com.putair.putair.upload

import android.content.Context
import android.net.Uri
import android.util.Log
import com.putair.putair.data.ChecksumStatus
import com.putair.putair.data.ChunkEntity
import com.putair.putair.data.ChunkState
import com.putair.putair.data.NetworkRoute
import com.putair.putair.data.UploadEntity
import com.putair.putair.data.UploadRepository
import com.putair.putair.data.UploadStatus
import com.putair.putair.inspector.AutoFixDecision
import com.putair.putair.inspector.UploadInspectorAndFixer
import com.putair.putair.tor.OrbotProxyManager
import com.putair.putair.tor.TorConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

data class UploadTelemetry(
    val uploadId: String,
    val fileName: String,
    val status: UploadStatus,
    val bytesUploaded: Long,
    val totalBytes: Long,
    val progressPercent: Int,
    val smoothedSpeedBytesPerSec: Long,
    val averageSpeedBytesPerSec: Long,
    val etaSeconds: Long,
    val activeChunkIndex: Int,
    val completedChunks: Int,
    val totalChunks: Int,
    val failedChunkIndices: List<Int>,
    val preUploadSha256: String,
    val postUploadSha256: String,
    val checksumStatus: ChecksumStatus,
    val networkRoute: NetworkRoute,
    val diagnosticStatus: String
)

data class UploadDispatchRequest(
    val fileUri: Uri,
    val targetUrl: String,
    val httpMethod: String = "POST",
    val formFieldName: String = "file",
    val customHeaders: Map<String, String> = emptyMap(),
    val cookies: String = "",
    val chunkSizeBytes: Long = UploadEntity.DEFAULT_CHUNK_SIZE_BYTES,
    val overrideFileName: String? = null
)

/**
 * Chunked background upload engine with:
 * - Pre-upload O(1)-RAM streaming SHA-256 checksum & per-chunk manifest calculation
 * - Chunk-by-chunk Content-Range streaming with per-chunk SHA-256 verification headers
 * - Targeted re-transmission of ONLY failed/mismatched chunks requested by [UploadInspectorAndFixer]
 * - Post-upload full-file + chunk-level SHA-256 integrity verification
 * - Real-time StateFlow telemetry with EWMA smoothed speed and ETA
 */
class UploadEngine(
    private val context: Context,
    private val repository: UploadRepository,
    private val orbotProxyManager: OrbotProxyManager,
    private val inspector: UploadInspectorAndFixer
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val pauseOrCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    private val _telemetry = MutableStateFlow<Map<String, UploadTelemetry>>(emptyMap())
    val telemetry: StateFlow<Map<String, UploadTelemetry>> = _telemetry.asStateFlow()

    init {
        inspector.startMonitoring { stalledUploadId, stalledChunkIndex ->
            handleStalledChunk(stalledUploadId, stalledChunkIndex)
        }
    }

    suspend fun enqueueUpload(request: UploadDispatchRequest): UploadEntity {
        val metadata = Sha256IntegrityVerifier.resolveFileMetadata(context, request.fileUri)
        val fileName = request.overrideFileName?.takeIf { it.isNotBlank() } ?: metadata.displayName
        val isTor = orbotProxyManager.isTorEnabled.value
        val isOnion = OrbotProxyManager.isOnionHost(request.targetUrl)
        val route = when {
            isTor && isOnion -> NetworkRoute.TOR_ONION
            isTor -> NetworkRoute.TOR_EXIT
            else -> NetworkRoute.DIRECT
        }
        val domain = runCatching { Uri.parse(request.targetUrl).host ?: request.targetUrl }
            .getOrDefault(request.targetUrl)

        val headersJson = JSONObject().apply {
            request.customHeaders.forEach { (k, v) -> put(k, v) }
        }.toString()

        val uploadId = UUID.randomUUID().toString()
        val entity = UploadEntity(
            id = uploadId,
            fileName = fileName,
            fileUri = request.fileUri.toString(),
            mimeType = metadata.mimeType,
            fileSizeBytes = metadata.sizeBytes,
            targetUrl = request.targetUrl,
            destinationDomain = domain,
            httpMethod = request.httpMethod.uppercase(),
            formFieldName = request.formFieldName.ifBlank { "file" },
            customHeadersJson = headersJson,
            cookiesSnapshot = request.cookies,
            status = UploadStatus.QUEUED,
            networkRoute = route,
            isTorEnabled = isTor || isOnion,
            chunkSizeBytes = request.chunkSizeBytes.coerceAtLeast(64 * 1024L),
            checksumStatus = ChecksumStatus.PENDING,
            diagnosticStatus = "Queued — preparing pre-upload SHA-256 manifest"
        )

        repository.upsertUpload(entity)
        publishTelemetry(entity, activeChunkIndex = 0)
        startOrResumeUpload(uploadId, specificChunkIndices = null)
        return entity
    }

    fun startOrResumeUpload(uploadId: String, specificChunkIndices: List<Int>? = null) {
        if (activeJobs[uploadId]?.isActive == true) return

        val cancelFlag = AtomicBoolean(false)
        pauseOrCancelFlags[uploadId] = cancelFlag

        val job = scope.launch {
            try {
                executeChunkedUploadPipeline(uploadId, specificChunkIndices, cancelFlag)
            } catch (_: CancellationException) {
                // Cooperative pause/cancel handled by caller
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected pipeline error for upload $uploadId", e)
                val current = repository.getUploadById(uploadId)
                if (current != null && current.status != UploadStatus.PAUSED && current.status != UploadStatus.CANCELLED) {
                    repository.updateStatus(uploadId, UploadStatus.FAILED, e.message ?: "Unexpected upload error")
                    repository.appendAutoFixEvent(uploadId, "ERROR: ${e.message ?: e.javaClass.simpleName}")
                    repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
                }
            } finally {
                inspector.clearHeartbeat(uploadId)
                activeCalls.remove(uploadId)
                activeJobs.remove(uploadId)
            }
        }
        activeJobs[uploadId] = job
    }

    fun pauseUpload(uploadId: String) {
        pauseOrCancelFlags[uploadId]?.set(true)
        activeCalls.remove(uploadId)?.cancel()
        activeJobs.remove(uploadId)?.cancel()
        inspector.clearHeartbeat(uploadId)

        scope.launch {
            repository.updateStatus(uploadId, UploadStatus.PAUSED, "Paused by user (chunks preserved)")
            repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
        }
    }

    fun cancelUpload(uploadId: String) {
        pauseOrCancelFlags[uploadId]?.set(true)
        activeCalls.remove(uploadId)?.cancel()
        activeJobs.remove(uploadId)?.cancel()
        inspector.clearHeartbeat(uploadId)

        scope.launch {
            repository.updateStatus(uploadId, UploadStatus.CANCELLED, "Cancelled by user")
            repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
        }
    }

    fun retryUpload(uploadId: String) {
        scope.launch {
            val chunks = repository.getChunksForUpload(uploadId)
            val failedOrPending = chunks
                .filter { it.state != ChunkState.COMPLETED }
                .map { it.chunkIndex }

            if (failedOrPending.isNotEmpty()) {
                inspector.requestTargetedChunkRetransmission(
                    uploadId = uploadId,
                    failedChunkIndices = failedOrPending,
                    reason = "User requested retry of incomplete chunk(s)"
                )
                startOrResumeUpload(uploadId, specificChunkIndices = failedOrPending)
            } else {
                startOrResumeUpload(uploadId, specificChunkIndices = null)
            }
        }
    }

    fun retrySpecificFailedChunks(uploadId: String, chunkIndices: List<Int>) {
        if (chunkIndices.isEmpty()) return
        scope.launch {
            inspector.requestTargetedChunkRetransmission(
                uploadId = uploadId,
                failedChunkIndices = chunkIndices,
                reason = "Targeted failed-chunk re-transmission"
            )
            startOrResumeUpload(uploadId, specificChunkIndices = chunkIndices)
        }
    }

    private suspend fun handleStalledChunk(uploadId: String, stalledChunkIndex: Int) {
        val current = repository.getUploadById(uploadId) ?: return
        if (current.status != UploadStatus.UPLOADING) return

        // Abort the hung OkHttp socket call cleanly; the loop catches the IOException and invokes AutoFix
        activeCalls[uploadId]?.cancel()
    }

    private suspend fun executeChunkedUploadPipeline(
        uploadId: String,
        requestedChunkIndices: List<Int>?,
        cancelFlag: AtomicBoolean
    ) {
        var upload = repository.getUploadById(uploadId) ?: return
        val fileUri = Uri.parse(upload.fileUri)

        // Ensure Tor circuit if required
        val effectiveUseTor = orbotProxyManager.isTorEnabled.value || OrbotProxyManager.isOnionHost(upload.targetUrl)
        val updatedRoute = when {
            effectiveUseTor && OrbotProxyManager.isOnionHost(upload.targetUrl) -> NetworkRoute.TOR_ONION
            effectiveUseTor -> NetworkRoute.TOR_EXIT
            else -> NetworkRoute.DIRECT
        }
        if (upload.isTorEnabled != effectiveUseTor || upload.networkRoute != updatedRoute) {
            upload = upload.copy(isTorEnabled = effectiveUseTor, networkRoute = updatedRoute)
            repository.updateUpload(upload)
        }

        if (effectiveUseTor) {
            val torState = orbotProxyManager.ensureTorConnectedAndApplyProxy(triggerOrbotIfNeeded = true)
            if (torState != TorConnectionState.TOR_CONNECTED) {
                val msg = if (torState == TorConnectionState.ORBOT_NOT_INSTALLED) {
                    "Tor required but Orbot is not installed"
                } else {
                    "Tor proxy unavailable ($torState). Start Orbot to upload."
                }
                repository.updateStatus(uploadId, UploadStatus.FAILED, msg)
                repository.appendAutoFixEvent(uploadId, "INSPECT: $msg")
                repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
                return
            }
        }

        // PHASE 1: Pre-upload streaming SHA-256 & chunk manifest generation (only if not yet computed)
        var chunks = repository.getChunksForUpload(uploadId)
        if (upload.preUploadSha256.isBlank() || chunks.isEmpty()) {
            repository.updateStatus(uploadId, UploadStatus.HASHING, "Computing pre-upload SHA-256 & chunk manifest…")
            repository.updateIntegrityMetadata(
                uploadId = uploadId,
                preSha256 = "",
                postSha256 = "",
                checksumStatus = ChecksumStatus.COMPUTING,
                totalChunks = 0
            )
            repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }

            val manifest = Sha256IntegrityVerifier.buildPreUploadManifest(
                context = context,
                uploadId = uploadId,
                uri = fileUri,
                chunkSizeBytes = upload.chunkSizeBytes
            )
            chunks = manifest.chunks
            repository.upsertChunks(chunks)

            val resolvedSize = if (upload.fileSizeBytes <= 0L) manifest.totalBytesMeasured else upload.fileSizeBytes
            upload = upload.copy(
                fileSizeBytes = resolvedSize,
                totalChunks = chunks.size,
                preUploadSha256 = manifest.fullFileSha256,
                checksumStatus = ChecksumStatus.PENDING,
                diagnosticStatus = "SHA-256 ready (${manifest.fullFileSha256.take(12)}…) • ${chunks.size} chunk(s)"
            )
            repository.updateUpload(upload)
            repository.appendAutoFixEvent(
                uploadId = uploadId,
                eventMessage = "HASH: Pre-upload SHA-256 = ${manifest.fullFileSha256.take(16)}… partitioned into ${chunks.size} chunk(s) (${formatBytesShort(upload.chunkSizeBytes)} each)."
            )
        }

        // Determine which chunks need transmission (either specifically requested failed chunks or all incomplete chunks)
        val initialQueue = if (!requestedChunkIndices.isNullOrEmpty()) {
            chunks.filter { it.chunkIndex in requestedChunkIndices }.map { it.chunkIndex }.toMutableList()
        } else {
            chunks.filter { it.state != ChunkState.COMPLETED }.map { it.chunkIndex }.toMutableList()
        }

        if (initialQueue.isEmpty()) {
            // All chunks already uploaded — jump directly to post-upload verification
            runPostUploadVerificationLoop(uploadId, fileUri, serverFinalSha256 = null, cancelFlag = cancelFlag)
            return
        }

        repository.updateStatus(
            uploadId,
            UploadStatus.UPLOADING,
            "Streaming ${initialQueue.size}/${chunks.size} chunk(s) over ${updatedRoute.name}"
        )

        val transferStartTimeMs = System.currentTimeMillis()
        var ewmaSpeedBps = 0.0
        var lastSampleTimeMs = transferStartTimeMs
        var bytesSinceLastSample = 0L
        var lastDbPersistMs = 0L
        var lastServerFinalSha: String? = null
        var fallbackSingleStream = false

        var completedBytesBase = chunks
            .filter { it.state == ChunkState.COMPLETED && it.chunkIndex !in initialQueue }
            .sumOf { it.sizeBytes }

        val chunkQueue = ArrayDeque(initialQueue)
        val chunkAttempts = mutableMapOf<Int, Int>()

        while (chunkQueue.isNotEmpty()) {
            if (cancelFlag.get()) return

            val chunkIdx = chunkQueue.removeFirst()
            upload = repository.getUploadById(uploadId) ?: return
            chunks = repository.getChunksForUpload(uploadId)
            val chunk = chunks.firstOrNull { it.chunkIndex == chunkIdx } ?: continue

            val attempt = chunkAttempts.getOrDefault(chunkIdx, 0)
            repository.updateChunkResult(
                uploadId = uploadId,
                chunkIndex = chunkIdx,
                state = ChunkState.UPLOADING,
                attemptCount = chunk.attemptCount + 1
            )

            val client: OkHttpClient = orbotProxyManager.buildUploadHttpClient(
                useTor = upload.isTorEnabled,
                forceHttp1 = upload.forceHttp1
            )

            var currentChunkWritten = 0L
            val chunkBody = CountingRequestBody(
                contentResolver = context.contentResolver,
                fileUri = fileUri,
                mimeType = upload.mimeType,
                startByte = chunk.startByte,
                byteCount = chunk.sizeBytes,
                cancelSignal = cancelFlag
            ) { deltaBytes, chunkBytesWritten ->
                currentChunkWritten = chunkBytesWritten
                bytesSinceLastSample += deltaBytes
                val now = System.currentTimeMillis()
                val elapsedSampleMs = now - lastSampleTimeMs

                if (elapsedSampleMs >= 300L) {
                    val instantSpeed = (bytesSinceLastSample * 1000.0) / max(elapsedSampleMs, 1L)
                    ewmaSpeedBps = if (ewmaSpeedBps <= 0.0) {
                        instantSpeed
                    } else {
                        (SPEED_EWMA_ALPHA * instantSpeed) + ((1.0 - SPEED_EWMA_ALPHA) * ewmaSpeedBps)
                    }
                    lastSampleTimeMs = now
                    bytesSinceLastSample = 0L

                    val totalUploadedNow = (completedBytesBase + currentChunkWritten).coerceAtMost(upload.fileSizeBytes)
                    val totalElapsedSec = max((now - transferStartTimeMs) / 1000.0, 0.2)
                    val avgSpeed = (totalUploadedNow / totalElapsedSec).toLong()
                    val smoothedSpeed = ewmaSpeedBps.toLong()
                    val remainingBytes = (upload.fileSizeBytes - totalUploadedNow).coerceAtLeast(0L)
                    val etaSec = if (smoothedSpeed > 0L) remainingBytes / smoothedSpeed else -1L

                    inspector.reportTransferHeartbeat(
                        uploadId = uploadId,
                        bytesUploaded = totalUploadedNow,
                        currentSpeedBytesPerSec = smoothedSpeed,
                        activeChunkIndex = chunkIdx
                    )

                    val liveCompletedCount = chunks.count { it.state == ChunkState.COMPLETED }
                    val failedList = chunks.filter { it.state == ChunkState.FAILED }.map { it.chunkIndex }

                    publishTelemetry(
                        upload = upload.copy(
                            status = UploadStatus.UPLOADING,
                            bytesUploaded = totalUploadedNow,
                            currentSpeedBytesPerSec = smoothedSpeed,
                            averageSpeedBytesPerSec = avgSpeed,
                            etaSeconds = etaSec,
                            completedChunks = liveCompletedCount,
                            failedChunkIndicesCsv = failedList.joinToString(",")
                        ),
                        activeChunkIndex = chunkIdx
                    )

                    if (now - lastDbPersistMs >= 800L) {
                        lastDbPersistMs = now
                        scope.launch {
                            repository.updateProgress(
                                uploadId = uploadId,
                                bytesUploaded = totalUploadedNow,
                                currentSpeed = smoothedSpeed,
                                averageSpeed = avgSpeed,
                                etaSeconds = etaSec,
                                completedChunks = liveCompletedCount,
                                failedChunkIndices = failedList
                            )
                        }
                    }
                }
            }

            inspector.reportTransferHeartbeat(
                uploadId = uploadId,
                bytesUploaded = completedBytesBase,
                currentSpeedBytesPerSec = ewmaSpeedBps.toLong(),
                activeChunkIndex = chunkIdx
            )

            var httpCode: Int? = null
            var retryAfterSec: Long? = null
            var thrown: Throwable? = null
            var serverChunkSha = ""
            var serverFullSha: String? = null
            var chunkSucceeded = false

            try {
                val request = buildChunkRequest(upload, chunk, chunkBody)
                val call = client.newCall(request)
                activeCalls[uploadId] = call

                call.execute().use { response ->
                    httpCode = response.code
                    retryAfterSec = response.header("Retry-After")?.toLongOrNull()
                    serverChunkSha = extractServerChunkSha256(response)
                    serverFullSha = extractServerFileSha256(response)

                    if (response.isSuccessful) {
                        val wireSha = chunkBody.lastTransmittedSha256
                        val wireOk = wireSha.equals(chunk.chunkSha256, ignoreCase = true)
                        val serverChunkOk = serverChunkSha.isBlank() ||
                            serverChunkSha.equals(chunk.chunkSha256, ignoreCase = true)

                        if (wireOk && serverChunkOk) {
                            chunkSucceeded = true
                            if (!serverFullSha.isNullOrBlank()) {
                                lastServerFinalSha = serverFullSha
                            }
                            repository.updateChunkResult(
                                uploadId = uploadId,
                                chunkIndex = chunkIdx,
                                state = ChunkState.COMPLETED,
                                transmittedSha256 = wireSha,
                                serverAckSha256 = serverChunkSha,
                                attemptCount = chunk.attemptCount + 1,
                                lastError = ""
                            )
                            completedBytesBase += chunk.sizeBytes
                        } else {
                            val mismatchMsg = "Chunk #$chunkIdx SHA-256 mismatch (expected ${chunk.chunkSha256.take(10)}, wire ${wireSha.take(10)})"
                            repository.updateChunkResult(
                                uploadId = uploadId,
                                chunkIndex = chunkIdx,
                                state = ChunkState.FAILED,
                                transmittedSha256 = wireSha,
                                serverAckSha256 = serverChunkSha,
                                attemptCount = chunk.attemptCount + 1,
                                lastError = mismatchMsg
                            )
                            val decision = inspector.diagnoseAndPlanFix(
                                upload = upload,
                                failedChunkIndices = listOf(chunkIdx),
                                isChecksumMismatch = true,
                                attemptNumber = attempt
                            )
                            if (!applyAutoFixDecision(uploadId, decision, chunkQueue, chunkAttempts, cancelFlag)) {
                                return
                            }
                        }
                    } else {
                        val errMsg = "HTTP ${response.code} ${response.message}"
                        repository.updateChunkResult(
                            uploadId = uploadId,
                            chunkIndex = chunkIdx,
                            state = ChunkState.FAILED,
                            transmittedSha256 = chunkBody.lastTransmittedSha256,
                            attemptCount = chunk.attemptCount + 1,
                            lastError = errMsg
                        )
                    }
                }
            } catch (e: UploadInterruptedException) {
                if (cancelFlag.get()) return
                thrown = e
            } catch (e: Exception) {
                if (cancelFlag.get()) return
                thrown = e
                repository.updateChunkResult(
                    uploadId = uploadId,
                    chunkIndex = chunkIdx,
                    state = ChunkState.FAILED,
                    transmittedSha256 = chunkBody.lastTransmittedSha256,
                    attemptCount = chunk.attemptCount + 1,
                    lastError = e.message ?: e.javaClass.simpleName
                )
            } finally {
                activeCalls.remove(uploadId)
            }

            if (!chunkSucceeded && (httpCode == null || httpCode !in 200..299)) {
                val decision = inspector.diagnoseAndPlanFix(
                    upload = upload,
                    failedChunkIndices = listOf(chunkIdx),
                    httpCode = httpCode,
                    retryAfterSeconds = retryAfterSec,
                    throwable = thrown,
                    attemptNumber = attempt
                )
                when (decision) {
                    is AutoFixDecision.FallbackToSingleStream -> {
                        fallbackSingleStream = true
                        delay(decision.backoffDelayMs)
                        break
                    }
                    else -> {
                        if (!applyAutoFixDecision(uploadId, decision, chunkQueue, chunkAttempts, cancelFlag)) {
                            return
                        }
                    }
                }
            }

            // Persist chunk completion progress immediately
            val refreshedChunks = repository.getChunksForUpload(uploadId)
            val completedCount = refreshedChunks.count { it.state == ChunkState.COMPLETED }
            val failedIndices = refreshedChunks.filter { it.state == ChunkState.FAILED }.map { it.chunkIndex }
            val totalUploadedNow = refreshedChunks.filter { it.state == ChunkState.COMPLETED }.sumOf { it.sizeBytes }
            val elapsedSec = max((System.currentTimeMillis() - transferStartTimeMs) / 1000.0, 0.2)
            val avgSpeed = (totalUploadedNow / elapsedSec).toLong()

            repository.updateProgress(
                uploadId = uploadId,
                bytesUploaded = totalUploadedNow,
                currentSpeed = ewmaSpeedBps.toLong(),
                averageSpeed = avgSpeed,
                etaSeconds = if (ewmaSpeedBps > 0.0) {
                    ((upload.fileSizeBytes - totalUploadedNow).coerceAtLeast(0L) / ewmaSpeedBps.toLong())
                } else {
                    -1L
                },
                completedChunks = completedCount,
                failedChunkIndices = failedIndices
            )
            repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = chunkIdx) }
        }

        if (cancelFlag.get()) return

        if (fallbackSingleStream) {
            val singleStreamSuccess = executeSingleStreamFallback(uploadId, fileUri, cancelFlag)
            if (!singleStreamSuccess) return
        }

        // PHASE 3: Post-Upload SHA-256 Integrity Verification & targeted failed-chunk re-transmission
        runPostUploadVerificationLoop(
            uploadId = uploadId,
            fileUri = fileUri,
            serverFinalSha256 = lastServerFinalSha,
            cancelFlag = cancelFlag
        )
    }

    private suspend fun applyAutoFixDecision(
        uploadId: String,
        decision: AutoFixDecision,
        chunkQueue: ArrayDeque<Int>,
        chunkAttempts: MutableMap<Int, Int>,
        cancelFlag: AtomicBoolean
    ): Boolean {
        return when (decision) {
            is AutoFixDecision.RetransmitSpecificChunks -> {
                if (cancelFlag.get()) return false
                delay(decision.backoffDelayMs)
                if (cancelFlag.get()) return false
                decision.chunkIndices.forEach { idx ->
                    chunkAttempts[idx] = chunkAttempts.getOrDefault(idx, 0) + 1
                    if (!chunkQueue.contains(idx)) {
                        chunkQueue.addFirst(idx)
                    }
                }
                true
            }
            is AutoFixDecision.FallbackToSingleStream -> true
            is AutoFixDecision.GiveUp -> {
                repository.updateStatus(uploadId, UploadStatus.FAILED, decision.diagnosisSummary)
                repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
                false
            }
        }
    }

    private suspend fun executeSingleStreamFallback(
        uploadId: String,
        fileUri: Uri,
        cancelFlag: AtomicBoolean
    ): Boolean {
        val upload = repository.getUploadById(uploadId) ?: return false
        val client = orbotProxyManager.buildUploadHttpClient(
            useTor = upload.isTorEnabled,
            forceHttp1 = upload.forceHttp1
        )
        val body = CountingRequestBody(
            contentResolver = context.contentResolver,
            fileUri = fileUri,
            mimeType = upload.mimeType,
            startByte = 0L,
            byteCount = upload.fileSizeBytes,
            cancelSignal = cancelFlag
        ) { _, written ->
            publishTelemetry(
                upload.copy(bytesUploaded = written, status = UploadStatus.UPLOADING),
                activeChunkIndex = 0
            )
        }
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(upload.formFieldName, upload.fileName, body)
            .build()

        val reqBuilder = Request.Builder()
            .url(upload.targetUrl)
            .method(if (upload.httpMethod == "PUT") "PUT" else "POST", multipart)
            .header("X-Upload-Id", upload.id)
            .header("X-File-SHA256", upload.preUploadSha256)

        if (upload.cookiesSnapshot.isNotBlank()) {
            reqBuilder.header("Cookie", upload.cookiesSnapshot)
        }
        applyCustomHeaders(reqBuilder, upload.customHeadersJson)

        return try {
            val call = client.newCall(reqBuilder.build())
            activeCalls[uploadId] = call
            call.execute().use { response ->
                if (response.isSuccessful) {
                    val chunks = repository.getChunksForUpload(uploadId)
                    chunks.forEach { chunk ->
                        repository.updateChunkResult(
                            uploadId = uploadId,
                            chunkIndex = chunk.chunkIndex,
                            state = ChunkState.COMPLETED,
                            transmittedSha256 = chunk.chunkSha256,
                            attemptCount = chunk.attemptCount + 1
                        )
                    }
                    repository.updateProgress(
                        uploadId = uploadId,
                        bytesUploaded = upload.fileSizeBytes,
                        currentSpeed = 0L,
                        averageSpeed = upload.averageSpeedBytesPerSec,
                        etaSeconds = 0L,
                        completedChunks = chunks.size,
                        failedChunkIndices = emptyList()
                    )
                    true
                } else {
                    repository.updateStatus(
                        uploadId,
                        UploadStatus.FAILED,
                        "Single-stream fallback failed with HTTP ${response.code}"
                    )
                    repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
                    false
                }
            }
        } catch (e: Exception) {
            if (!cancelFlag.get()) {
                repository.updateStatus(uploadId, UploadStatus.FAILED, e.message ?: "Fallback failed")
                repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
            }
            false
        } finally {
            activeCalls.remove(uploadId)
        }
    }

    private suspend fun runPostUploadVerificationLoop(
        uploadId: String,
        fileUri: Uri,
        serverFinalSha256: String?,
        cancelFlag: AtomicBoolean
    ) {
        if (cancelFlag.get()) return
        val upload = repository.getUploadById(uploadId) ?: return
        val chunks = repository.getChunksForUpload(uploadId)

        repository.updateStatus(uploadId, UploadStatus.VERIFYING, "Verifying post-upload SHA-256 integrity…")
        repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = chunks.size) }

        val verification = Sha256IntegrityVerifier.verifyPostUploadIntegrity(
            context = context,
            uri = fileUri,
            expectedFullFileSha256 = upload.preUploadSha256,
            chunks = chunks,
            serverReportedFullSha256 = serverFinalSha256
        )

        if (verification.verified) {
            repository.updateIntegrityMetadata(
                uploadId = uploadId,
                preSha256 = upload.preUploadSha256,
                postSha256 = verification.postUploadSha256,
                checksumStatus = ChecksumStatus.VERIFIED,
                totalChunks = chunks.size
            )
            repository.updateProgress(
                uploadId = uploadId,
                bytesUploaded = upload.fileSizeBytes,
                currentSpeed = 0L,
                averageSpeed = upload.averageSpeedBytesPerSec,
                etaSeconds = 0L,
                completedChunks = chunks.size,
                failedChunkIndices = emptyList()
            )
            repository.updateStatus(uploadId, UploadStatus.COMPLETED, verification.summary)
            repository.appendAutoFixEvent(uploadId, "VERIFY: ${verification.summary}")
            repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = chunks.size) }
        } else {
            val badChunks = verification.mismatchedChunkIndices
                .ifEmpty { chunks.map { it.chunkIndex } }

            repository.updateIntegrityMetadata(
                uploadId = uploadId,
                preSha256 = upload.preUploadSha256,
                postSha256 = verification.postUploadSha256,
                checksumStatus = ChecksumStatus.MISMATCH,
                totalChunks = chunks.size
            )

            val decision = inspector.diagnoseAndPlanFix(
                upload = upload,
                failedChunkIndices = badChunks,
                isPostUploadHashMismatch = true,
                attemptNumber = upload.retryCount
            )

            when (decision) {
                is AutoFixDecision.RetransmitSpecificChunks -> {
                    delay(decision.backoffDelayMs)
                    if (!cancelFlag.get()) {
                        executeChunkedUploadPipeline(uploadId, decision.chunkIndices, cancelFlag)
                    }
                }
                else -> {
                    repository.updateStatus(uploadId, UploadStatus.FAILED, verification.summary)
                    repository.getUploadById(uploadId)?.let { publishTelemetry(it, activeChunkIndex = 0) }
                }
            }
        }
    }

    private fun buildChunkRequest(
        upload: UploadEntity,
        chunk: ChunkEntity,
        chunkBody: CountingRequestBody
    ): Request {
        val requestBody = if (upload.httpMethod == "PUT") {
            chunkBody
        } else {
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("upload_id", upload.id)
                .addFormDataPart("chunk_index", chunk.chunkIndex.toString())
                .addFormDataPart("total_chunks", upload.totalChunks.toString())
                .addFormDataPart("chunk_sha256", chunk.chunkSha256)
                .addFormDataPart("file_sha256", upload.preUploadSha256)
                .addFormDataPart(upload.formFieldName, upload.fileName, chunkBody)
                .build()
        }

        val contentRange = if (upload.fileSizeBytes > 0L) {
            "bytes ${chunk.startByte}-${chunk.endByte}/${upload.fileSizeBytes}"
        } else {
            "bytes 0-0/0"
        }

        val builder = Request.Builder()
            .url(upload.targetUrl)
            .method(if (upload.httpMethod == "PUT") "PUT" else "POST", requestBody)
            .header("Content-Range", contentRange)
            .header("X-Upload-Id", upload.id)
            .header("X-Chunk-Index", chunk.chunkIndex.toString())
            .header("X-Total-Chunks", upload.totalChunks.toString())
            .header("X-Chunk-SHA256", chunk.chunkSha256)
            .header("X-File-SHA256", upload.preUploadSha256)
            .header("X-File-Name", upload.fileName)

        if (upload.cookiesSnapshot.isNotBlank()) {
            builder.header("Cookie", upload.cookiesSnapshot)
        }
        applyCustomHeaders(builder, upload.customHeadersJson)
        return builder.build()
    }

    private fun applyCustomHeaders(builder: Request.Builder, headersJson: String) {
        runCatching {
            val obj = JSONObject(headersJson)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.optString(key)
                if (key.isNotBlank() &&
                    value.isNotBlank() &&
                    !key.equals("Content-Length", ignoreCase = true) &&
                    !key.equals("Host", ignoreCase = true) &&
                    !key.contains('\r') && !key.contains('\n') &&
                    !value.contains('\r') && !value.contains('\n')
                ) {
                    builder.header(key, value)
                }
            }
        }
    }

    private fun extractServerChunkSha256(response: Response): String {
        return response.header("X-Chunk-SHA256")
            ?: response.header("X-Content-SHA256")
            ?: ""
    }

    private fun extractServerFileSha256(response: Response): String? {
        val headerSha = response.header("X-File-SHA256")
            ?: response.header("Digest")
        if (!headerSha.isNullOrBlank()) return headerSha

        // Inspect small JSON responses (capped at 16 KiB) for optional server-returned checksum
        val peek = runCatching { response.peekBody(16 * 1024).string() }.getOrNull() ?: return null
        return runCatching {
            val json = JSONObject(peek)
            json.optString("sha256").takeIf { it.length == 64 }
                ?: json.optString("file_sha256").takeIf { it.length == 64 }
                ?: json.optString("checksum").takeIf { it.length == 64 }
        }.getOrNull()
    }

    private fun publishTelemetry(upload: UploadEntity, activeChunkIndex: Int) {
        val item = UploadTelemetry(
            uploadId = upload.id,
            fileName = upload.fileName,
            status = upload.status,
            bytesUploaded = upload.bytesUploaded,
            totalBytes = upload.fileSizeBytes,
            progressPercent = upload.progressPercent,
            smoothedSpeedBytesPerSec = upload.currentSpeedBytesPerSec,
            averageSpeedBytesPerSec = upload.averageSpeedBytesPerSec,
            etaSeconds = upload.etaSeconds,
            activeChunkIndex = activeChunkIndex,
            completedChunks = upload.completedChunks,
            totalChunks = upload.totalChunks,
            failedChunkIndices = upload.failedChunkIndices,
            preUploadSha256 = upload.preUploadSha256,
            postUploadSha256 = upload.postUploadSha256,
            checksumStatus = upload.checksumStatus,
            networkRoute = upload.networkRoute,
            diagnosticStatus = upload.diagnosticStatus
        )
        _telemetry.update { current -> current + (upload.id to item) }
    }

    fun hasActiveUploads(): Boolean {
        return activeJobs.values.any { it.isActive }
    }

    companion object {
        private const val TAG = "UploadEngine"
        private const val SPEED_EWMA_ALPHA = 0.30

        fun formatBytesShort(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(java.util.Locale.US, "%.2f MB", mb)
            val gb = mb / 1024.0
            return String.format(java.util.Locale.US, "%.2f GB", gb)
        }

        fun formatSpeed(bytesPerSec: Long): String {
            if (bytesPerSec <= 0L) return "0 KB/s"
            val kb = bytesPerSec / 1024.0
            return if (kb < 1024.0) {
                String.format(java.util.Locale.US, "%.1f KB/s", kb)
            } else {
                String.format(java.util.Locale.US, "%.2f MB/s", kb / 1024.0)
            }
        }

        fun formatEta(seconds: Long): String {
            if (seconds < 0L) return "--"
            val hrs = seconds / 3600
            val mins = (seconds % 3600) / 60
            val secs = seconds % 60
            return when {
                hrs > 0 -> "${hrs}h ${mins}m"
                mins > 0 -> "${mins}m ${secs}s"
                else -> "${secs}s"
            }
        }
    }
}
