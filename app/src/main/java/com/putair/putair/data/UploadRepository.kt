package com.putair.putair.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class UploadRepository(private val uploadDao: UploadDao) {

    val allUploads: Flow<List<UploadEntity>> = uploadDao.observeAllUploads()
    val activeUploads: Flow<List<UploadEntity>> = uploadDao.observeActiveUploads()
    val queuedAndPausedUploads: Flow<List<UploadEntity>> = uploadDao.observeQueuedAndPausedUploads()
    val completedUploads: Flow<List<UploadEntity>> = uploadDao.observeCompletedUploads()
    val failedUploads: Flow<List<UploadEntity>> = uploadDao.observeFailedUploads()

    val chunksByUploadId: Flow<Map<String, List<ChunkEntity>>> =
        uploadDao.observeAllChunks().map { list -> list.groupBy { it.uploadId } }

    suspend fun getUploadById(uploadId: String): UploadEntity? = uploadDao.getUploadById(uploadId)

    suspend fun getActiveUploadsOnce(): List<UploadEntity> = uploadDao.getActiveUploadsOnce()

    suspend fun upsertUpload(upload: UploadEntity) = uploadDao.upsertUpload(upload)

    suspend fun updateUpload(upload: UploadEntity) = uploadDao.updateUpload(upload)

    suspend fun updateProgress(
        uploadId: String,
        bytesUploaded: Long,
        currentSpeed: Long,
        averageSpeed: Long,
        etaSeconds: Long,
        completedChunks: Int,
        failedChunkIndices: List<Int>
    ) {
        uploadDao.updateProgress(
            uploadId = uploadId,
            bytesUploaded = bytesUploaded,
            currentSpeed = currentSpeed,
            averageSpeed = averageSpeed,
            etaSeconds = etaSeconds,
            completedChunks = completedChunks,
            failedChunksCsv = failedChunkIndices.joinToString(",")
        )
    }

    suspend fun updateStatus(
        uploadId: String,
        status: UploadStatus,
        diagnosticStatus: String
    ) {
        uploadDao.updateStatus(uploadId, status, diagnosticStatus)
    }

    suspend fun updateIntegrityMetadata(
        uploadId: String,
        preSha256: String,
        postSha256: String,
        checksumStatus: ChecksumStatus,
        totalChunks: Int
    ) {
        uploadDao.updateIntegrityMetadata(
            uploadId = uploadId,
            preSha256 = preSha256,
            postSha256 = postSha256,
            checksumStatus = checksumStatus,
            totalChunks = totalChunks
        )
    }

    suspend fun appendAutoFixEvent(
        uploadId: String,
        eventMessage: String,
        diagnosticStatus: String? = null,
        incrementRetry: Boolean = false,
        forceHttp1: Boolean? = null,
        updatedCookies: String? = null
    ) {
        val current = uploadDao.getUploadById(uploadId) ?: return
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$timestamp] $eventMessage"
        val combinedLog = if (current.autoFixLog.isBlank()) {
            entry
        } else {
            "${current.autoFixLog}\n$entry"
        }
        uploadDao.updateDiagnostics(
            uploadId = uploadId,
            autoFixLog = combinedLog,
            diagnosticStatus = diagnosticStatus ?: current.diagnosticStatus,
            retryCount = if (incrementRetry) current.retryCount + 1 else current.retryCount,
            forceHttp1 = forceHttp1 ?: current.forceHttp1,
            cookiesSnapshot = updatedCookies ?: current.cookiesSnapshot
        )
    }

    suspend fun deleteUpload(uploadId: String) = uploadDao.deleteUploadById(uploadId)

    suspend fun clearFinishedHistory() = uploadDao.clearFinishedHistory()

    suspend fun upsertChunks(chunks: List<ChunkEntity>) = uploadDao.upsertChunks(chunks)

    suspend fun getChunksForUpload(uploadId: String): List<ChunkEntity> =
        uploadDao.getChunksForUpload(uploadId)

    suspend fun updateChunkResult(
        uploadId: String,
        chunkIndex: Int,
        state: ChunkState,
        transmittedSha256: String = "",
        serverAckSha256: String = "",
        attemptCount: Int,
        lastError: String = ""
    ) {
        uploadDao.updateChunkResult(
            uploadId = uploadId,
            chunkIndex = chunkIndex,
            state = state,
            transmittedSha256 = transmittedSha256,
            serverAckSha256 = serverAckSha256,
            attemptCount = attemptCount,
            lastError = lastError
        )
    }

    suspend fun markChunksForRetransmission(
        uploadId: String,
        chunkIndices: List<Int>,
        reason: String
    ) {
        if (chunkIndices.isEmpty()) return
        uploadDao.markChunksForRetransmission(uploadId, chunkIndices, reason)
    }
}
