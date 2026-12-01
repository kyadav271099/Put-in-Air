package com.putair.putair.upload

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.putair.putair.data.ChunkEntity
import com.putair.putair.data.ChunkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

data class FileMetadata(
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String
)

data class ChunkedSha256Manifest(
    val fullFileSha256: String,
    val totalBytesMeasured: Long,
    val chunks: List<ChunkEntity>
)

data class PostUploadVerificationResult(
    val verified: Boolean,
    val postUploadSha256: String,
    val mismatchedChunkIndices: List<Int>,
    val summary: String
)

/**
 * Streams a file directly from [ContentResolver] in bounded memory buffers to compute
 * full-file and per-chunk SHA-256 checksums before and after upload without ever
 * loading the file into RAM.
 */
object Sha256IntegrityVerifier {

    private const val STREAM_BUFFER_SIZE = 64 * 1024 // 64 KiB fixed RAM footprint

    fun resolveFileMetadata(context: Context, uri: Uri): FileMetadata {
        val resolver = context.contentResolver
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "upload.bin"
        var sizeBytes = -1L

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val queriedName = cursor.getString(nameIdx)
                        if (!queriedName.isNullOrBlank()) displayName = queriedName
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

        if (sizeBytes < 0L) {
            sizeBytes = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }

        val mimeType = resolver.getType(uri) ?: "application/octet-stream"
        return FileMetadata(
            displayName = displayName,
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            mimeType = mimeType
        )
    }

    /**
     * Single-pass streaming SHA-256 calculator that produces BOTH the full-file SHA-256
     * and the exact per-chunk SHA-256 manifest in O(1) memory.
     */
    suspend fun buildPreUploadManifest(
        context: Context,
        uploadId: String,
        uri: Uri,
        chunkSizeBytes: Long,
        onBytesHashed: (Long) -> Unit = {}
    ): ChunkedSha256Manifest = withContext(Dispatchers.IO) {
        val effectiveChunkSize = chunkSizeBytes.coerceAtLeast(64 * 1024L)
        val fullDigest = MessageDigest.getInstance("SHA-256")
        var chunkDigest = MessageDigest.getInstance("SHA-256")

        val chunks = mutableListOf<ChunkEntity>()
        val buffer = ByteArray(STREAM_BUFFER_SIZE)

        var totalBytesRead = 0L
        var currentChunkIndex = 0
        var currentChunkStart = 0L
        var bytesInCurrentChunk = 0L

        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open ContentResolver stream for URI (read permission missing or file removed).")

        inputStream.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                if (read == 0) continue

                fullDigest.update(buffer, 0, read)

                var offset = 0
                while (offset < read) {
                    val remainingInChunk = (effectiveChunkSize - bytesInCurrentChunk).toInt()
                    val toConsume = min(read - offset, remainingInChunk)

                    chunkDigest.update(buffer, offset, toConsume)
                    bytesInCurrentChunk += toConsume
                    offset += toConsume
                    totalBytesRead += toConsume

                    if (bytesInCurrentChunk == effectiveChunkSize) {
                        chunks.add(
                            ChunkEntity(
                                uploadId = uploadId,
                                chunkIndex = currentChunkIndex,
                                startByte = currentChunkStart,
                                endByte = currentChunkStart + bytesInCurrentChunk - 1L,
                                sizeBytes = bytesInCurrentChunk,
                                chunkSha256 = chunkDigest.digest().toHexString(),
                                state = ChunkState.PENDING
                            )
                        )
                        currentChunkIndex++
                        currentChunkStart = totalBytesRead
                        bytesInCurrentChunk = 0L
                        chunkDigest = MessageDigest.getInstance("SHA-256")
                    }
                }
                onBytesHashed(totalBytesRead)
            }
        }

        if (bytesInCurrentChunk > 0L || chunks.isEmpty()) {
            chunks.add(
                ChunkEntity(
                    uploadId = uploadId,
                    chunkIndex = currentChunkIndex,
                    startByte = currentChunkStart,
                    endByte = if (bytesInCurrentChunk > 0L) currentChunkStart + bytesInCurrentChunk - 1L else 0L,
                    sizeBytes = bytesInCurrentChunk,
                    chunkSha256 = chunkDigest.digest().toHexString(),
                    state = ChunkState.PENDING
                )
            )
        }

        ChunkedSha256Manifest(
            fullFileSha256 = fullDigest.digest().toHexString(),
            totalBytesMeasured = totalBytesRead,
            chunks = chunks
        )
    }

    /**
     * Post-upload verification:
     * 1. Validates every chunk's wire-transmitted SHA-256 and optional server-acked chunk SHA-256
     *    against the pre-upload chunk manifest.
     * 2. Re-streams the source URI to confirm no mid-upload file mutation (TOCTOU corruption) occurred.
     * 3. If the destination server reported a final full-file SHA-256 digest, compares it in constant time.
     * Returns any mismatched chunk indices so UploadInspectorAndFixer can re-transmit only those chunks.
     */
    suspend fun verifyPostUploadIntegrity(
        context: Context,
        uri: Uri,
        expectedFullFileSha256: String,
        chunks: List<ChunkEntity>,
        serverReportedFullSha256: String?
    ): PostUploadVerificationResult = withContext(Dispatchers.IO) {
        val mismatchedChunks = mutableListOf<Int>()

        // 1. Verify each chunk's wire digest and optional server acknowledgment digest
        for (chunk in chunks.sortedBy { it.chunkIndex }) {
            val wireMatches = chunk.transmittedSha256.equals(chunk.chunkSha256, ignoreCase = true)
            val serverChunkMatches = chunk.serverAckSha256.isBlank() ||
                chunk.serverAckSha256.equals(chunk.chunkSha256, ignoreCase = true)

            if (!wireMatches || !serverChunkMatches || chunk.state != ChunkState.COMPLETED) {
                mismatchedChunks.add(chunk.chunkIndex)
            }
        }

        // 2. Re-stream source file to verify source integrity post-transfer (detects file edits mid-upload)
        val postSourceSha = computeStreamingSha256(context.contentResolver, uri)

        // 3. Compare server-returned full SHA-256 if provided
        val normalizedServerSha = serverReportedFullSha256
            ?.trim()
            ?.removePrefix("sha-256=")
            ?.removePrefix("sha256=")
            ?.takeIf { it.length == 64 && it.all { ch -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' } }

        val sourceIntact = constantTimeEquals(postSourceSha, expectedFullFileSha256)
        val serverMatches = normalizedServerSha == null ||
            constantTimeEquals(normalizedServerSha, expectedFullFileSha256)

        if (!sourceIntact && mismatchedChunks.isEmpty()) {
            // Re-hash chunk-by-chunk to isolate exactly which chunks mutated
            val currentChunks = findDivergentChunks(context.contentResolver, uri, chunks)
            mismatchedChunks.addAll(currentChunks)
        }

        val finalSha = normalizedServerSha ?: postSourceSha
        val verified = mismatchedChunks.isEmpty() && sourceIntact && serverMatches

        val summary = when {
            verified && normalizedServerSha != null ->
                "SHA-256 verified end-to-end (server digest matches ${finalSha.take(12)}…)"
            verified ->
                "SHA-256 verified across all ${chunks.size} chunks (${finalSha.take(12)}…)"
            !serverMatches ->
                "Server SHA-256 mismatch (expected ${expectedFullFileSha256.take(10)}…, got ${normalizedServerSha?.take(10)}…)"
            !sourceIntact ->
                "Source file changed during upload; ${mismatchedChunks.size} chunk(s) require re-transmission"
            else ->
                "Integrity mismatch on chunk(s): ${mismatchedChunks.joinToString(", ")}"
        }

        PostUploadVerificationResult(
            verified = verified,
            postUploadSha256 = finalSha,
            mismatchedChunkIndices = mismatchedChunks.distinct().sorted(),
            summary = summary
        )
    }

    private fun computeStreamingSha256(resolver: ContentResolver, uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        resolver.openInputStream(uri)?.use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        } ?: throw IOException("Unable to reopen file URI for post-upload SHA-256 verification")
        return digest.digest().toHexString()
    }

    private fun findDivergentChunks(
        resolver: ContentResolver,
        uri: Uri,
        expectedChunks: List<ChunkEntity>
    ): List<Int> {
        val divergent = mutableListOf<Int>()
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        resolver.openInputStream(uri)?.use { stream ->
            for (chunk in expectedChunks.sortedBy { it.chunkIndex }) {
                val digest = MessageDigest.getInstance("SHA-256")
                var remaining = chunk.sizeBytes
                while (remaining > 0L) {
                    val toRead = min(buffer.size.toLong(), remaining).toInt()
                    val read = stream.read(buffer, 0, toRead)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                    remaining -= read
                }
                val actualHex = digest.digest().toHexString()
                if (!constantTimeEquals(actualHex, chunk.chunkSha256)) {
                    divergent.add(chunk.chunkIndex)
                }
            }
        }
        return divergent
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val bytesA = a.lowercase().toByteArray(Charsets.UTF_8)
        val bytesB = b.lowercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(bytesA, bytesB)
    }

    fun ByteArray.toHexString(): String {
        val hexChars = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }
}

/**
 * Memory-safe, chunked streaming [RequestBody] for Android 17 compliance.
 * Streams strictly the byte slice [startByte..endByte] directly from [ContentResolver]
 * using a 32 KiB buffer without ever loading the file or full chunk into RAM.
 * Simultaneously computes a live wire-level SHA-256 hash of transmitted bytes and
 * reports throttled progress deltas.
 */
class CountingRequestBody(
    private val contentResolver: ContentResolver,
    private val fileUri: Uri,
    private val mimeType: String,
    private val startByte: Long,
    private val byteCount: Long,
    private val cancelSignal: AtomicBoolean,
    private val onBytesWritten: (deltaBytes: Long, chunkBytesWritten: Long) -> Unit
) : RequestBody() {

    @Volatile
    var lastTransmittedSha256: String = ""
        private set

    override fun contentType(): MediaType? =
        mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaTypeOrNull()

    override fun contentLength(): Long = byteCount

    override fun isOneShot(): Boolean = false

    override fun writeTo(sink: BufferedSink) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var bytesRemaining = byteCount
        var totalWritten = 0L

        openPositionedStream(startByte).use { stream ->
            while (bytesRemaining > 0L) {
                if (cancelSignal.get()) {
                    throw UploadInterruptedException("Upload paused or cancelled by user")
                }

                val maxRead = min(buffer.size.toLong(), bytesRemaining).toInt()
                val read = stream.read(buffer, 0, maxRead)
                if (read == -1) break
                if (read == 0) continue

                sink.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                bytesRemaining -= read
                totalWritten += read

                onBytesWritten(read.toLong(), totalWritten)
            }
        }

        sink.flush()
        lastTransmittedSha256 = with(Sha256IntegrityVerifier) { digest.digest().toHexString() }
    }

    private fun openPositionedStream(offset: Long): InputStream {
        // Prefer direct FileChannel seek via AssetFileDescriptor when supported for O(1) chunk offset seeking
        val afd = runCatching { contentResolver.openAssetFileDescriptor(fileUri, "r") }.getOrNull()
        if (afd != null) {
            try {
                val fis = afd.createInputStream()
                if (offset > 0L) {
                    val baseOffset = afd.startOffset.coerceAtLeast(0L)
                    fis.channel.position(baseOffset + offset)
                }
                return object : java.io.FilterInputStream(fis) {
                    override fun close() {
                        runCatching { super.close() }
                        runCatching { afd.close() }
                    }
                }
            } catch (_: Exception) {
                runCatching { afd.close() }
            }
        }

        // Fallback to sequential skip for non-seekable virtual ContentProvider streams
        val stream = contentResolver.openInputStream(fileUri)
            ?: throw IOException("Cannot open ContentResolver stream for URI: $fileUri")
        var toSkip = offset
        val skipBuffer = ByteArray(16 * 1024)
        while (toSkip > 0L) {
            val skipped = stream.skip(toSkip)
            if (skipped > 0L) {
                toSkip -= skipped
            } else {
                val read = stream.read(skipBuffer, 0, min(skipBuffer.size.toLong(), toSkip).toInt())
                if (read == -1) break
                toSkip -= read
            }
        }
        return stream
    }

    companion object {
        private const val BUFFER_SIZE = 32 * 1024 // 32 KiB bounded streaming buffer
    }
}

class UploadInterruptedException(message: String) : IOException(message)
