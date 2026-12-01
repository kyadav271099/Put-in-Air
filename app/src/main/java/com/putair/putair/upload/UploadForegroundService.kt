package com.putair.putair.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.putair.putair.PutInAirApp
import com.putair.putair.data.NetworkRoute
import com.putair.putair.data.UploadEntity
import com.putair.putair.data.UploadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var uploadEngine: UploadEngine
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        val app = application as PutInAirApp
        uploadEngine = app.uploadEngine
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
        observeTelemetryForNotifications()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Immediately enter foreground state to comply with Android foregroundServiceType="dataSync"
        val initialNotification = buildIdleForegroundNotification()
        startForegroundSafely(initialNotification)

        when (intent?.action) {
            ACTION_ENQUEUE -> {
                val uriString = intent.getStringExtra(EXTRA_FILE_URI)
                val targetUrl = intent.getStringExtra(EXTRA_TARGET_URL)
                if (!uriString.isNullOrBlank() && !targetUrl.isNullOrBlank()) {
                    val method = intent.getStringExtra(EXTRA_HTTP_METHOD) ?: "POST"
                    val fieldName = intent.getStringExtra(EXTRA_FORM_FIELD) ?: "file"
                    val cookies = intent.getStringExtra(EXTRA_COOKIES) ?: ""
                    val headersJson = intent.getStringExtra(EXTRA_HEADERS_JSON) ?: "{}"
                    val chunkSize = intent.getLongExtra(EXTRA_CHUNK_SIZE, UploadEntity.DEFAULT_CHUNK_SIZE_BYTES)
                    val fileNameOverride = intent.getStringExtra(EXTRA_FILE_NAME)

                    val headersMap = mutableMapOf<String, String>()
                    runCatching {
                        val json = JSONObject(headersJson)
                        val keys = json.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            headersMap[k] = json.optString(k)
                        }
                    }

                    serviceScope.launch {
                        uploadEngine.enqueueUpload(
                            UploadDispatchRequest(
                                fileUri = Uri.parse(uriString),
                                targetUrl = targetUrl,
                                httpMethod = method,
                                formFieldName = fieldName,
                                customHeaders = headersMap,
                                cookies = cookies,
                                chunkSizeBytes = chunkSize,
                                overrideFileName = fileNameOverride
                            )
                        )
                    }
                }
            }

            ACTION_PAUSE -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { uploadEngine.pauseUpload(it) }
            }

            ACTION_RESUME -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { uploadEngine.startOrResumeUpload(it) }
            }

            ACTION_RETRY -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { uploadEngine.retryUpload(it) }
            }

            ACTION_RETRY_CHUNKS -> {
                val uploadId = intent.getStringExtra(EXTRA_UPLOAD_ID)
                val chunkArray = intent.getIntArrayExtra(EXTRA_CHUNK_INDICES)
                if (!uploadId.isNullOrBlank() && chunkArray != null && chunkArray.isNotEmpty()) {
                    uploadEngine.retrySpecificFailedChunks(uploadId, chunkArray.toList())
                }
            }

            ACTION_CANCEL -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { uploadEngine.cancelUpload(it) }
            }
        }

        return START_NOT_STICKY
    }

    private fun observeTelemetryForNotifications() {
        serviceScope.launch {
            var lastNotificationUpdateMs = 0L
            uploadEngine.telemetry.collectLatest { telemetryMap ->
                val activeList = telemetryMap.values.filter {
                    it.status == UploadStatus.QUEUED ||
                        it.status == UploadStatus.HASHING ||
                        it.status == UploadStatus.UPLOADING ||
                        it.status == UploadStatus.VERIFYING
                }

                if (activeList.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val primary = activeList.first()
                    if (now - lastNotificationUpdateMs >= 450L || primary.status != UploadStatus.UPLOADING) {
                        lastNotificationUpdateMs = now
                        val notification = buildActiveUploadNotification(primary, activeList.size)
                        notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notification)
                    }
                } else {
                    // Emit final completion/failure summary notification if available, then stop foreground
                    val recentFinished = telemetryMap.values.lastOrNull {
                        it.status == UploadStatus.COMPLETED || it.status == UploadStatus.FAILED
                    }
                    if (recentFinished != null) {
                        val doneNotification = buildTerminalNotification(recentFinished)
                        notificationManager.notify(
                            TERMINAL_NOTIFICATION_BASE_ID + (recentFinished.uploadId.hashCode() and 0x7FFF),
                            doneNotification
                        )
                    }
                    if (!uploadEngine.hasActiveUploads()) {
                        ServiceCompat.stopForeground(this@UploadForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                FOREGROUND_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    private fun buildActiveUploadNotification(
        item: UploadTelemetry,
        activeCount: Int
    ): Notification {
        val routeLabel = when (item.networkRoute) {
            NetworkRoute.TOR_ONION -> "Tor .onion"
            NetworkRoute.TOR_EXIT -> "Tor"
            NetworkRoute.DIRECT -> "Direct"
        }

        val title = when (item.status) {
            UploadStatus.HASHING -> getString(R.string.notif_verifying_title, item.fileName)
            UploadStatus.VERIFYING -> getString(R.string.notif_verifying_title, item.fileName)
            else -> getString(R.string.notif_uploading_title, item.fileName)
        }

        val speedText = UploadEngine.formatSpeed(item.smoothedSpeedBytesPerSec)
        val etaText = UploadEngine.formatEta(item.etaSeconds)
        val chunkInfo = if (item.totalChunks > 0) "Chunks ${item.completedChunks}/${item.totalChunks}" else "Preparing"
        val extraCount = if (activeCount > 1) " (+${activeCount - 1} more)" else ""
        val contentText = "${item.progressPercent}% • $speedText • ETA $etaText • $chunkInfo • $routeLabel$extraCount"

        val pauseIntent = PendingIntent.getService(
            this,
            item.uploadId.hashCode() + 1,
            Intent(this, UploadForegroundService::class.java).apply {
                action = ACTION_PAUSE
                putExtra(EXTRA_UPLOAD_ID, item.uploadId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            item.uploadId.hashCode() + 2,
            Intent(this, UploadForegroundService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_UPLOAD_ID, item.uploadId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val indeterminate = item.status == UploadStatus.HASHING || item.status == UploadStatus.VERIFYING

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$contentText\n${item.diagnosticStatus}"))
            .setProgress(100, item.progressPercent, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.action_pause), pauseIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_cancel), cancelIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun buildTerminalNotification(item: UploadTelemetry): Notification {
        val title = if (item.status == UploadStatus.COMPLETED) {
            getString(R.string.notif_completed_title, item.fileName)
        } else {
            getString(R.string.notif_failed_title, item.fileName)
        }
        val shaSummary = if (item.postUploadSha256.isNotBlank()) {
            " • SHA-256 ${item.postUploadSha256.take(12)}…"
        } else {
            ""
        }
        val openAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (item.status == UploadStatus.COMPLETED) {
                    android.R.drawable.stat_sys_upload_done
                } else {
                    android.R.drawable.stat_notify_error
                }
            )
            .setContentTitle(title)
            .setContentText("${item.diagnosticStatus}$shaSummary")
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
    }

    private fun buildIdleForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Preparing chunked upload relay…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_uploads_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_uploads_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    companion object {
        const val CHANNEL_ID = "put_in_air_uploads_channel"
        const val FOREGROUND_NOTIFICATION_ID = 7001
        const val TERMINAL_NOTIFICATION_BASE_ID = 7100

        const val ACTION_ENQUEUE = "com.putair.putair.action.ENQUEUE"
        const val ACTION_PAUSE = "com.putair.putair.action.PAUSE"
        const val ACTION_RESUME = "com.putair.putair.action.RESUME"
        const val ACTION_RETRY = "com.putair.putair.action.RETRY"
        const val ACTION_RETRY_CHUNKS = "com.putair.putair.action.RETRY_CHUNKS"
        const val ACTION_CANCEL = "com.putair.putair.action.CANCEL"

        const val EXTRA_UPLOAD_ID = "extra_upload_id"
        const val EXTRA_FILE_URI = "extra_file_uri"
        const val EXTRA_TARGET_URL = "extra_target_url"
        const val EXTRA_HTTP_METHOD = "extra_http_method"
        const val EXTRA_FORM_FIELD = "extra_form_field"
        const val EXTRA_COOKIES = "extra_cookies"
        const val EXTRA_HEADERS_JSON = "extra_headers_json"
        const val EXTRA_CHUNK_SIZE = "extra_chunk_size"
        const val EXTRA_FILE_NAME = "extra_file_name"
        const val EXTRA_CHUNK_INDICES = "extra_chunk_indices"

        fun dispatchUpload(context: Context, request: UploadDispatchRequest) {
            val headersJson = JSONObject().apply {
                request.customHeaders.forEach { (k, v) -> put(k, v) }
            }.toString()

            val intent = Intent(context, UploadForegroundService::class.java).apply {
                action = ACTION_ENQUEUE
                data = request.fileUri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(EXTRA_FILE_URI, request.fileUri.toString())
                putExtra(EXTRA_TARGET_URL, request.targetUrl)
                putExtra(EXTRA_HTTP_METHOD, request.httpMethod)
                putExtra(EXTRA_FORM_FIELD, request.formFieldName)
                putExtra(EXTRA_COOKIES, request.cookies)
                putExtra(EXTRA_HEADERS_JSON, headersJson)
                putExtra(EXTRA_CHUNK_SIZE, request.chunkSizeBytes)
                request.overrideFileName?.let { putExtra(EXTRA_FILE_NAME, it) }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendControlAction(
            context: Context,
            action: String,
            uploadId: String,
            chunkIndices: List<Int>? = null
        ) {
            val intent = Intent(context, UploadForegroundService::class.java).apply {
                this.action = action
                putExtra(EXTRA_UPLOAD_ID, uploadId)
                if (!chunkIndices.isNullOrEmpty()) {
                    putExtra(EXTRA_CHUNK_INDICES, chunkIndices.toIntArray())
                }
            }
            if (action == ACTION_RESUME || action == ACTION_RETRY || action == ACTION_RETRY_CHUNKS) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
