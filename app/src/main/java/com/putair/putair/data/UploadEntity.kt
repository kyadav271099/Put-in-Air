package com.putair.putair.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter

enum class UploadStatus {
    QUEUED,
    HASHING,
    UPLOADING,
    VERIFYING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

enum class NetworkRoute {
    TOR_ONION,
    TOR_EXIT,
    DIRECT
}

enum class ChecksumStatus {
    PENDING,
    COMPUTING,
    VERIFIED,
    MISMATCH,
    UNAVAILABLE
}

enum class ChunkState {
    PENDING,
    UPLOADING,
    COMPLETED,
    FAILED
}

@Entity(tableName = "uploads")
data class UploadEntity(
    @PrimaryKey
    val id: String,
    val fileName: String,
    val fileUri: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val bytesUploaded: Long = 0L,
    val targetUrl: String,
    val destinationDomain: String,
    val httpMethod: String = "POST",
    val formFieldName: String = "file",
    val customHeadersJson: String = "{}",
    val cookiesSnapshot: String = "",
    val status: UploadStatus = UploadStatus.QUEUED,
    val networkRoute: NetworkRoute = NetworkRoute.DIRECT,
    val isTorEnabled: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val completedAtMillis: Long? = null,
    val averageSpeedBytesPerSec: Long = 0L,
    val currentSpeedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val diagnosticStatus: String = "Queued for dispatch",
    val autoFixLog: String = "",
    val retryCount: Int = 0,
    val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    val totalChunks: Int = 0,
    val completedChunks: Int = 0,
    val failedChunkIndicesCsv: String = "",
    val preUploadSha256: String = "",
    val postUploadSha256: String = "",
    val checksumStatus: ChecksumStatus = ChecksumStatus.PENDING,
    val forceHttp1: Boolean = false
) {
    val progressPercent: Int
        get() = if (fileSizeBytes > 0L) {
            ((bytesUploaded.coerceAtMost(fileSizeBytes) * 100L) / fileSizeBytes).toInt()
        } else if (status == UploadStatus.COMPLETED) {
            100
        } else {
            0
        }

    val failedChunkIndices: List<Int>
        get() = failedChunkIndicesCsv
            .split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .distinct()
            .sorted()

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES: Long = 1024L * 1024L // 1 MiB
    }
}

@Entity(
    tableName = "upload_chunks",
    primaryKeys = ["uploadId", "chunkIndex"],
    foreignKeys = [
        ForeignKey(
            entity = UploadEntity::class,
            parentColumns = ["id"],
            childColumns = ["uploadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["uploadId"])]
)
data class ChunkEntity(
    val uploadId: String,
    val chunkIndex: Int,
    val startByte: Long,
    val endByte: Long,
    val sizeBytes: Long,
    val chunkSha256: String,
    val transmittedSha256: String = "",
    val serverAckSha256: String = "",
    val state: ChunkState = ChunkState.PENDING,
    val attemptCount: Int = 0,
    val lastError: String = ""
)

class UploadTypeConverters {
    @TypeConverter
    fun fromUploadStatus(value: UploadStatus): String = value.name

    @TypeConverter
    fun toUploadStatus(value: String): UploadStatus =
        runCatching { UploadStatus.valueOf(value) }.getOrDefault(UploadStatus.FAILED)

    @TypeConverter
    fun fromNetworkRoute(value: NetworkRoute): String = value.name

    @TypeConverter
    fun toNetworkRoute(value: String): NetworkRoute =
        runCatching { NetworkRoute.valueOf(value) }.getOrDefault(NetworkRoute.DIRECT)

    @TypeConverter
    fun fromChecksumStatus(value: ChecksumStatus): String = value.name

    @TypeConverter
    fun toChecksumStatus(value: String): ChecksumStatus =
        runCatching { ChecksumStatus.valueOf(value) }.getOrDefault(ChecksumStatus.PENDING)

    @TypeConverter
    fun fromChunkState(value: ChunkState): String = value.name

    @TypeConverter
    fun toChunkState(value: String): ChunkState =
        runCatching { ChunkState.valueOf(value) }.getOrDefault(ChunkState.PENDING)
}
