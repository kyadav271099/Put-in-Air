package com.putair.putair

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
import androidx.compose.runtime.Immutable
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Immutable
data class ForegroundServiceProofState(
    val serviceActive: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val keepAliveLoopRunning: Boolean = false
)

/**
 * Minimal Android 17 `dataSync` ForegroundService keeping native Rust uploads AND
 * parked background upload `WebView` JS/WebWorker chunking loops alive across navigation,
 * tab switches, app minimization, and screen-off background execution.
 *
 * - Holds `PowerManager.PARTIAL_WAKE_LOCK` + `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`)
 *   while ANY Rust upload OR parked WebView session is running
 * - Calls `WebViewHolder.ensureActiveForBackgroundUpload()` periodically while active
 * - Displays the single unified file name, total progress %, and live speed
 * - Automatically releases WakeLock/WifiLock and stops foreground once all sessions finish
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webKeepAliveJob: Job? = null
    private var isInForeground = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        observeNativeTelemetry()
        observeCaptchaChallenges()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { NativeBridge.pauseUpload(it) }
            }
            ACTION_RESUME -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { NativeBridge.resumeUpload(it) }
            }
            ACTION_CANCEL -> {
                intent.getStringExtra(EXTRA_UPLOAD_ID)?.let { NativeBridge.cancelUpload(it) }
            }
            else -> {
                val active = NativeBridge.uploads.value.filter { it.status == "ACTIVE" }
                promoteToForeground(buildProgressNotification(active))
            }
        }
        return START_STICKY
    }

    private fun observeNativeTelemetry() {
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
                        publishRuntimeProof()
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun startWebViewKeepAliveLoop(app: PutInAirApp?) {
        app?.keepWebViewAliveForUpload(true)
        if (webKeepAliveJob?.isActive == true) {
            publishRuntimeProof()
            return
        }
        webKeepAliveJob = serviceScope.launch {
            while (isActive) {
                app?.keepWebViewAliveForUpload(true)
                publishRuntimeProof()
                delay(WEBVIEW_KEEPALIVE_INTERVAL_MS)
            }
        }
        publishRuntimeProof()
    }

    private fun stopWebViewKeepAliveLoop() {
        webKeepAliveJob?.cancel()
        webKeepAliveJob = null
        publishRuntimeProof()
    }

    private fun observeCaptchaChallenges() {
        serviceScope.launch {
            NativeBridge.activeCaptcha.collectLatest { challenge ->
                if (challenge != null) {
                    showCaptchaNotification(this@UploadForegroundService, challenge)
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
        publishRuntimeProof()
    }

    private fun buildProgressNotification(activeList: List<UploadRecord>): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val primary = activeList.firstOrNull()
        val totalBytes = activeList.sumOf { it.totalBytes }
        val uploadedBytes = activeList.sumOf { it.uploadedBytes }.coerceAtMost(totalBytes.coerceAtLeast(0L))
        val totalSpeed = activeList.sumOf { it.speedBps }

        val title = when {
            primary == null -> "put in air — preparing encrypted upload…"
            activeList.size == 1 -> primary.fileName
            else -> "${primary.fileName} (+${activeList.size - 1} more)"
        }

        val percent = if (totalBytes > 0L) {
            ((uploadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            ((primary?.progressFraction ?: 0f) * 100f).toInt().coerceIn(0, 100)
        }

        val speedText = formatSpeed(totalSpeed)
        val etaText = primary?.etaSeconds?.takeIf { it > 0L }?.let { " • ETA ${formatEta(it)}" } ?: ""
        val routeText = primary?.routeBadge ?: "Direct"
        val sizeText = if (totalBytes > 0L) "${formatBytes(uploadedBytes)} / ${formatBytes(totalBytes)} • " else ""
        val subtitle = "$percent% • $sizeText$speedText$etaText • $routeText"

        val builder = NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .setProgress(100, percent, primary == null || totalBytes == 0L)

        if (primary != null) {
            val pausePi = PendingIntent.getService(
                this,
                101,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_UPLOAD_ID, primary.id)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                this,
                102,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_UPLOAD_ID, primary.id)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.action_pause), pausePi)
            builder.addAction(0, getString(R.string.action_cancel), cancelPi)
        }

        return builder.build()
    }

    private fun acquireTransferLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "putair:native_upload_wl")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L) // Bounded 4h safety timeout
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
                wifiLock = wm.createWifiLock(mode, "putair:native_upload_wifi")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
        publishRuntimeProof()
    }

    private fun releaseTransferLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        publishRuntimeProof()
    }

    private fun publishRuntimeProof() {
        _runtimeState.value = ForegroundServiceProofState(
            serviceActive = isInForeground,
            wakeLockHeld = wakeLock?.isHeld == true,
            wifiLockHeld = wifiLock?.isHeld == true,
            keepAliveLoopRunning = webKeepAliveJob?.isActive == true
        )
    }

    override fun onDestroy() {
        stopWebViewKeepAliveLoop()
        releaseTransferLocks()
        isInForeground = false
        _runtimeState.value = ForegroundServiceProofState()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val WEBVIEW_KEEPALIVE_INTERVAL_MS = 10_000L

        private val _runtimeState = MutableStateFlow(ForegroundServiceProofState())
        val runtimeState: StateFlow<ForegroundServiceProofState> = _runtimeState.asStateFlow()

        const val CHANNEL_UPLOADS = "put_in_air_uploads"
        const val CHANNEL_CAPTCHA = "put_in_air_captcha"
        const val NOTIF_ID_PROGRESS = 1001
        const val NOTIF_ID_CAPTCHA = 1002

        const val ACTION_START = "com.putair.putair.ACTION_START"
        const val ACTION_PAUSE = "com.putair.putair.ACTION_PAUSE"
        const val ACTION_RESUME = "com.putair.putair.ACTION_RESUME"
        const val ACTION_CANCEL = "com.putair.putair.ACTION_CANCEL"

        const val EXTRA_UPLOAD_ID = "extra_upload_id"
        const val EXTRA_CAPTCHA_URL = "extra_captcha_url"
        const val EXTRA_CAPTCHA_UPLOAD_ID = "extra_captcha_upload_id"

        fun ensureRunning(context: Context) {
            ensureNotificationChannels(context)
            val intent = Intent(context, UploadForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun ensureNotificationChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val uploadChannel = NotificationChannel(
                CHANNEL_UPLOADS,
                context.getString(R.string.notif_channel_uploads_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_uploads_desc)
            }
            val captchaChannel = NotificationChannel(
                CHANNEL_CAPTCHA,
                context.getString(R.string.notif_channel_captcha_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_captcha_desc)
            }
            nm.createNotificationChannel(uploadChannel)
            nm.createNotificationChannel(captchaChannel)
        }

        fun showCaptchaNotification(context: Context, challenge: CaptchaChallenge) {
            ensureNotificationChannels(context)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_CAPTCHA_URL, challenge.hostUrl)
                putExtra(EXTRA_CAPTCHA_UPLOAD_ID, challenge.uploadId)
            }
            val pi = PendingIntent.getActivity(
                context,
                201,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_CAPTCHA)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(context.getString(R.string.captcha_banner_title))
                .setContentText("${challenge.provider} paused upload safely. Tap to verify and auto-resume.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID_CAPTCHA, notif)
        }
    }
}
