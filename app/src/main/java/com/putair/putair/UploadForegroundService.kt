package com.putair.putair

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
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
    val keepAliveLoopRunning: Boolean = false,
    val screenOff: Boolean = false,
    val networkValidated: Boolean = true
)

/**
 * Minimal Android 17 `dataSync` ForegroundService keeping native Rust `fd` uploads AND
 * parked background upload `KeepAliveWebView` JS/WebWorker chunking loops running at full
 * speed across navigation, tab switches, Home-screen minimization, and screen-off / device lock.
 *
 * - Holds renewable 30-min `PowerManager.PARTIAL_WAKE_LOCK` (refreshed every 10 min) +
 *   `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`) while ANY Rust upload OR parked
 *   WebView session is running.
 * - Registers dynamic `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` receiver to notify Rust
 *   (`NativeBridge.setScreenOffState`) and immediately pulse `KeepAliveWebView` instances.
 * - Monitors `ConnectivityManager.NetworkCallback` to re-assert locks and wake Chromium across
 *   Wi-Fi sleep or Wi-Fi -> 5G transitions while locked.
 * - Implements Android 17 `onTimeout(startId, fgsType)` to gracefully pause & persist state to
 *   Rust SQLite and release all locks without crashing.
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webKeepAliveJob: Job? = null

    @Volatile
    private var lastWakeLockAcquireElapsedMs: Long = 0L

    @Volatile
    private var isInForeground: Boolean = false

    @Volatile
    private var isScreenOff: Boolean = false

    @Volatile
    private var isNetworkValidated: Boolean = true

    @Volatile
    private var screenReceiverRegistered: Boolean = false

    @Volatile
    private var networkCallbackRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val app = application as? PutInAirApp
            when (action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff = true
                    NativeBridge.setScreenOffState(true)
                    if (hasActiveTransferWork(app)) {
                        acquireTransferLocks(forceRenew = true)
                        startWebViewKeepAliveLoop(app)
                        if (app?.isWebViewRetained() == true) {
                            app.webViewHolder.pulseActiveUploadWebViews()
                        }
                    }
                    publishRuntimeProof()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOff = false
                    NativeBridge.setScreenOffState(false)
                    publishRuntimeProof()
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            isNetworkValidated = true
            val app = application as? PutInAirApp
            if (hasActiveTransferWork(app)) {
                acquireTransferLocks(forceRenew = false)
                if (app?.isWebViewRetained() == true) {
                    app.webViewHolder.pulseActiveUploadWebViews()
                }
            }
            publishRuntimeProof()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            isNetworkValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val app = application as? PutInAirApp
            if (isNetworkValidated && hasActiveTransferWork(app)) {
                acquireTransferLocks(forceRenew = false)
            }
            publishRuntimeProof()
        }

        override fun onLost(network: Network) {
            isNetworkValidated = false
            publishRuntimeProof()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        isScreenOff = pm != null && !pm.isInteractive
        NativeBridge.setScreenOffState(isScreenOff)

        registerScreenStateReceiver()
        registerConnectivityCallback()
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

    /**
     * Android 15 / 17 `dataSync` FGS timeout compliance:
     * Gracefully pauses active uploads so Rust persists offsets to SQLite WAL, releases all
     * wake/wifi locks, and stops the foreground service cleanly instead of crashing with
     * `ForegroundServiceDidNotStopInTimeException`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        NativeBridge.pauseAllActiveUploads()
        stopWebViewKeepAliveLoop()
        releaseTransferLocks()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)
        if (isInForeground) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isInForeground = false
        }
        publishRuntimeProof()
        stopSelf()
    }

    private fun hasActiveTransferWork(app: PutInAirApp?): Boolean {
        val parkedCount = app?.webViewHolder?.parkedWebViews?.value?.size ?: 0
        return NativeBridge.hasActiveUploadsOrSessions() || parkedCount > 0
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenStateReceiver) }
        screenReceiverRegistered = false
    }

    private fun registerConnectivityCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterConnectivityCallback() {
        if (!networkCallbackRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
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
                    acquireTransferLocks(forceRenew = false)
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
        if (app?.isWebViewRetained() == true) {
            app.webViewHolder.pulseActiveUploadWebViews()
        }
        if (webKeepAliveJob?.isActive == true) {
            publishRuntimeProof()
            return
        }
        webKeepAliveJob = serviceScope.launch {
            while (isActive) {
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nowElapsed - lastWakeLockAcquireElapsedMs >= WAKE_LOCK_RENEW_INTERVAL_MS) {
                    acquireTransferLocks(forceRenew = true)
                }
                if (app?.isWebViewRetained() == true) {
                    app.webViewHolder.pulseActiveUploadWebViews()
                }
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
        val screenSuffix = if (isScreenOff) " • Screen-Off Active" else ""
        val subtitle = "$percent% • $sizeText$speedText$etaText • $routeText$screenSuffix"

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

    private fun acquireTransferLocks(forceRenew: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "putair:native_upload_wl")
                    .apply { setReferenceCounted(false) }
            }
            val needsRenew = forceRenew ||
                wakeLock?.isHeld != true ||
                (nowElapsed - lastWakeLockAcquireElapsedMs) >= WAKE_LOCK_RENEW_INTERVAL_MS
            if (needsRenew) {
                wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
                lastWakeLockAcquireElapsedMs = nowElapsed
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
        lastWakeLockAcquireElapsedMs = 0L
        publishRuntimeProof()
    }

    private fun publishRuntimeProof() {
        _runtimeState.value = ForegroundServiceProofState(
            serviceActive = isInForeground,
            wakeLockHeld = wakeLock?.isHeld == true,
            wifiLockHeld = wifiLock?.isHeld == true,
            keepAliveLoopRunning = webKeepAliveJob?.isActive == true,
            screenOff = isScreenOff,
            networkValidated = isNetworkValidated
        )
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        unregisterConnectivityCallback()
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
        private const val WEBVIEW_KEEPALIVE_INTERVAL_MS = 5_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L // Renewable 30-min WakeLock window
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 10 * 60 * 1000L // Refresh every 10 min while active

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
