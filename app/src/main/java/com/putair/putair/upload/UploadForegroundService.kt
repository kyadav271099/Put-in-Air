package com.putair.putair.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.putair.putair.NativeBridge
import com.putair.putair.PutInAirApp
import com.putair.putair.UploadRecord
import com.putair.putair.formatBytes
import com.putair.putair.formatEta
import com.putair.putair.formatSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Thin Android 17 `dataSync` foreground service wired strictly to [NativeBridge].
 * Holds `PARTIAL_WAKE_LOCK` and `WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`) while Rust
 * background uploads, JS chunk heartbeats, OR parked background WebView sessions are active.
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webKeepAliveJob: Job? = null
    private var isInForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        observeNativeUploads()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) NativeBridge.pauseUpload(id)
            }
            ACTION_RESUME -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) NativeBridge.resumeUpload(id)
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) NativeBridge.cancelUpload(id)
            }
            else -> {
                val active = NativeBridge.uploads.value.filter { it.status == "ACTIVE" }
                promoteToForeground(buildProgressNotification(active))
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopWebViewKeepAliveLoop()
        releaseTransferLocks()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeNativeUploads() {
        serviceScope.launch {
            val app = application as? PutInAirApp
            val parkedFlow = app?.webViewHolder?.parkedWebViews ?: flowOf(emptyList())

            combine(
                NativeBridge.uploads,
                NativeBridge.webUploadActiveCount,
                parkedFlow
            ) { list, webActiveCount, parked ->
                Triple(list, webActiveCount, parked.size)
            }.collectLatest { (list, webActiveCount, parkedCount) ->
                val active = list.filter { it.status == "ACTIVE" }
                val hasActiveWork = active.isNotEmpty() || webActiveCount > 0 || parkedCount > 0

                if (hasActiveWork) {
                    acquireTransferLocks()
                    startWebViewKeepAliveLoop(app)
                    promoteToForeground(buildProgressNotification(active))
                } else {
                    stopWebViewKeepAliveLoop()
                    releaseTransferLocks()
                    app?.keepWebViewAliveForUpload(false)
                    val pausedCaptcha = list.any { it.status == "CAPTCHA_REQUIRED" }
                    if (!pausedCaptcha) {
                        if (isInForeground) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            isInForeground = false
                        }
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun startWebViewKeepAliveLoop(app: PutInAirApp?) {
        app?.keepWebViewAliveForUpload(true)
        if (webKeepAliveJob?.isActive == true) return
        webKeepAliveJob = serviceScope.launch {
            while (isActive) {
                app?.keepWebViewAliveForUpload(true)
                delay(WEBVIEW_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private fun stopWebViewKeepAliveLoop() {
        webKeepAliveJob?.cancel()
        webKeepAliveJob = null
    }

    private fun promoteToForeground(notification: Notification) {
        if (!isInForeground) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID_PROGRESS,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID_PROGRESS, notification)
            }
            isInForeground = true
        } else {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_PROGRESS, notification)
        }
    }

    private fun acquireTransferLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "putair:NativeUploadWakeLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "putair:NativeUploadWifiLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseTransferLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun buildProgressNotification(active: List<UploadRecord>): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val primary = active.firstOrNull()
        val totalBytes = active.sumOf { it.totalBytes }
        val uploadedBytes = active.sumOf { it.uploadedBytes }.coerceAtMost(totalBytes.coerceAtLeast(0L))
        val totalSpeed = active.sumOf { it.speedBps }
        val pct = if (totalBytes > 0L) {
            ((uploadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            ((primary?.progressFraction ?: 0f) * 100f).toInt().coerceIn(0, 100)
        }

        val title = when {
            primary == null -> getString(R.string.notif_title_idle)
            active.size == 1 -> primary.fileName
            else -> "${primary.fileName} (+${active.size - 1} more)"
        }

        val sizeText = if (totalBytes > 0L) "${formatBytes(uploadedBytes)} / ${formatBytes(totalBytes)} • " else ""
        val etaText = primary?.etaSeconds?.takeIf { it > 0L }?.let { " • ETA ${formatEta(it)}" } ?: ""
        val detail = if (primary != null) {
            "${pct}% • $sizeText${formatSpeed(totalSpeed)}$etaText • ${primary.routeBadge}"
        } else {
            getString(R.string.notif_title_idle)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .setProgress(100, pct, primary == null || totalBytes == 0L)

        if (primary != null) {
            val pauseIntent = Intent(this, UploadForegroundService::class.java).apply {
                action = ACTION_PAUSE
                putExtra(EXTRA_UPLOAD_ID, primary.id)
            }
            val cancelIntent = Intent(this, UploadForegroundService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_UPLOAD_ID, primary.id)
            }
            val pausePi = PendingIntent.getService(
                this,
                101,
                pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                this,
                102,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.notif_action_pause), pausePi)
            builder.addAction(0, getString(R.string.notif_action_cancel), cancelPi)
        }

        return builder.build()
    }

    companion object {
        private const val WEBVIEW_KEEPALIVE_INTERVAL_MS = 4_000L

        const val CHANNEL_UPLOADS = "putair_uploads"
        const val CHANNEL_CAPTCHA = "putair_captcha"
        const val NOTIF_ID_PROGRESS = 4001
        const val ACTION_PAUSE = "com.putair.putair.upload.ACTION_PAUSE"
        const val ACTION_RESUME = "com.putair.putair.upload.ACTION_RESUME"
        const val ACTION_CANCEL = "com.putair.putair.upload.ACTION_CANCEL"
        const val EXTRA_UPLOAD_ID = "extra_upload_id"

        fun ensureRunning(context: Context) {
            ensureNotificationChannels(context)
            val intent = Intent(context, UploadForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val uploadsChannel = NotificationChannel(
                CHANNEL_UPLOADS,
                context.getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_desc)
            }
            val captchaChannel = NotificationChannel(
                CHANNEL_CAPTCHA,
                context.getString(R.string.notif_channel_captcha_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_captcha_desc)
            }
            nm.createNotificationChannel(uploadsChannel)
            nm.createNotificationChannel(captchaChannel)
        }
    }
}
