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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Thin Android 17 `dataSync` foreground service wired strictly to [NativeBridge].
 * Holds `PARTIAL_WAKE_LOCK` and `WifiLock` while Rust background uploads are active.
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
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
        releaseTransferLocks()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeNativeUploads() {
        serviceScope.launch {
            NativeBridge.uploads.collectLatest { list ->
                val app = application as? PutInAirApp
                val active = list.filter { it.status == "ACTIVE" }
                if (active.isNotEmpty()) {
                    acquireTransferLocks()
                    app?.keepWebViewAliveForUpload(true)
                    promoteToForeground(buildProgressNotification(active))
                } else {
                    releaseTransferLocks()
                    app?.keepWebViewAliveForUpload(false)
                    if (isInForeground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        isInForeground = false
                    }
                    stopSelf()
                }
            }
        }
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
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "putair:NativeUploadWakeLock")
                .apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }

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

    private fun releaseTransferLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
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
        val totalBytes = active.sumOf { it.totalBytes }.coerceAtLeast(1L)
        val uploadedBytes = active.sumOf { it.uploadedBytes }.coerceIn(0L, totalBytes)
        val totalSpeed = active.sumOf { it.speedBps }
        val pct = ((uploadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)

        val title = when {
            active.isEmpty() -> getString(R.string.notif_title_idle)
            active.size == 1 -> primary?.fileName ?: getString(R.string.notif_title_uploading, 1)
            else -> getString(R.string.notif_title_uploading, active.size)
        }

        val detail = if (primary != null) {
            "${pct}% • ${formatSpeed(totalSpeed)} • ${primary.routeBadge}"
        } else {
            getString(R.string.notif_title_idle)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(active.isNotEmpty())
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .setProgress(100, pct, active.isEmpty())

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

    private fun formatSpeed(bps: Long): String {
        if (bps <= 0L) return "0 B/s"
        val kb = bps / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format("%.2f MB/s", mb)
            kb >= 1.0 -> String.format("%.1f KB/s", kb)
            else -> "$bps B/s"
        }
    }

    companion object {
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
