package com.putair.putair.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface UploadDao {

    @Query("SELECT * FROM uploads ORDER BY createdAtMillis DESC")
    fun observeAllUploads(): Flow<List<UploadEntity>>

    @Query("SELECT * FROM uploads WHERE status IN ('HASHING', 'UPLOADING', 'VERIFYING') ORDER BY updatedAtMillis DESC")
    fun observeActiveUploads(): Flow<List<UploadEntity>>

    @Query("SELECT * FROM uploads WHERE status IN ('QUEUED', 'PAUSED') ORDER BY updatedAtMillis DESC")
    fun observeQueuedAndPausedUploads(): Flow<List<UploadEntity>>

    @Query("SELECT * FROM uploads WHERE status = 'COMPLETED' ORDER BY completedAtMillis DESC")
    fun observeCompletedUploads(): Flow<List<UploadEntity>>

    @Query("SELECT * FROM uploads WHERE status IN ('FAILED', 'CANCELLED') ORDER BY updatedAtMillis DESC")
    fun observeFailedUploads(): Flow<List<UploadEntity>>

    @Query("SELECT * FROM uploads WHERE id = :uploadId LIMIT 1")
    suspend fun getUploadById(uploadId: String): UploadEntity?

    @Query("SELECT * FROM uploads WHERE status IN ('HASHING', 'UPLOADING', 'VERIFYING')")
    suspend fun getActiveUploadsOnce(): List<UploadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUpload(upload: UploadEntity)

    @Update
    suspend fun updateUpload(upload: UploadEntity)

    @Query(
        """
        UPDATE uploads SET
            bytesUploaded = :bytesUploaded,
            currentSpeedBytesPerSec = :currentSpeed,
            averageSpeedBytesPerSec = :averageSpeed,
            etaSeconds = :etaSeconds,
            completedChunks = :completedChunks,
            failedChunkIndicesCsv = :failedChunksCsv,
            updatedAtMillis = :updatedAt
        WHERE id = :uploadId
        """
    )
    suspend fun updateProgress(
        uploadId: String,
        bytesUploaded: Long,
        currentSpeed: Long,
        averageSpeed: Long,
        etaSeconds: Long,
        completedChunks: Int,
        failedChunksCsv: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE uploads SET
            status = :status,
            diagnosticStatus = :diagnosticStatus,
            updatedAtMillis = :updatedAt,
            completedAtMillis = CASE WHEN :status = 'COMPLETED' THEN :updatedAt ELSE completedAtMillis END
        WHERE id = :uploadId
        """
    )
    suspend fun updateStatus(
        uploadId: String,
        status: UploadStatus,
        diagnosticStatus: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE uploads SET
            preUploadSha256 = :preSha256,
            postUploadSha256 = :postSha256,
            checksumStatus = :checksumStatus,
            totalChunks = :totalChunks,
            updatedAtMillis = :updatedAt
        WHERE id = :uploadId
        """
    )
    suspend fun updateIntegrityMetadata(
        uploadId: String,
        preSha256: String,
        postSha256: String,
        checksumStatus: ChecksumStatus,
        totalChunks: Int,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE uploads SET
            autoFixLog = :autoFixLog,
            diagnosticStatus = :diagnosticStatus,
            retryCount = :retryCount,
            forceHttp1 = :forceHttp1,
            cookiesSnapshot = :cookiesSnapshot,
            updatedAtMillis = :updatedAt
        WHERE id = :uploadId
        """
    )
    suspend fun updateDiagnostics(
        uploadId: String,
        autoFixLog: String,
        diagnosticStatus: String,
        retryCount: Int,
        forceHttp1: Boolean,
        cookiesSnapshot: String,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM uploads WHERE id = :uploadId")
    suspend fun deleteUploadById(uploadId: String)

    @Query("DELETE FROM uploads WHERE status IN ('COMPLETED', 'FAILED', 'CANCELLED')")
    suspend fun clearFinishedHistory()

    // Chunk persistence queries
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChunks(chunks: List<ChunkEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChunk(chunk: ChunkEntity)

    @Query("SELECT * FROM upload_chunks WHERE uploadId = :uploadId ORDER BY chunkIndex ASC")
    suspend fun getChunksForUpload(uploadId: String): List<ChunkEntity>

    @Query("SELECT * FROM upload_chunks WHERE uploadId = :uploadId ORDER BY chunkIndex ASC")
    fun observeChunksForUpload(uploadId: String): Flow<List<ChunkEntity>>

    @Query("SELECT * FROM upload_chunks ORDER BY uploadId, chunkIndex ASC")
    fun observeAllChunks(): Flow<List<ChunkEntity>>

    @Query(
        """
        UPDATE upload_chunks SET
            state = :state,
            transmittedSha256 = :transmittedSha256,
            serverAckSha256 = :serverAckSha256,
            attemptCount = :attemptCount,
            lastError = :lastError
        WHERE uploadId = :uploadId AND chunkIndex = :chunkIndex
        """
    )
    suspend fun updateChunkResult(
        uploadId: String,
        chunkIndex: Int,
        state: ChunkState,
        transmittedSha256: String,
        serverAckSha256: String,
        attemptCount: Int,
        lastError: String
    )

    @Query(
        """
        UPDATE upload_chunks SET
            state = 'PENDING',
            lastError = :reason
        WHERE uploadId = :uploadId AND chunkIndex IN (:chunkIndices)
        """
    )
    suspend fun markChunksForRetransmission(
        uploadId: String,
        chunkIndices: List<Int>,
        reason: String
    )
}
