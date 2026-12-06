package com.putair.putair.upload

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.putair.putair.CaptchaChallenge
import com.putair.putair.MainActivity
import com.putair.putair.NativeBridge
import com.putair.putair.NotificationSummary
import com.putair.putair.PutInAirApp
import com.putair.putair.R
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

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
 * Minimal Android 17 `dataSync` ForegroundService rendering live Rust-formatted upload
 * progress notifications (`NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE`) while keeping
 * native Rust `fd` streams and parked `KeepAliveWebView` uploaders alive across website
 * switches, Home-screen backgrounding, and screen-off / device lock.
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notifyLock = Any()
    private val resourceLock = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webKeepAliveJob: Job? = null
    private var notificationTickerJob: Job? = null

    private var lastTickLogElapsedMs: Long = 0L
    private var lastRenderedKey: String = ""

    @Volatile
    private var sawActiveUpload: Boolean = false

    @Volatile
    private var lastSeenActiveFileTitle: String = ""

    @Volatile
    private var lastWakeLockAcquireElapsedMs: Long = 0L

    @Volatile
    private var lastStartCommandElapsedMs: Long = 0L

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
                        registerConnectivityCallback()
                        acquireTransferLocks(forceRenew = true)
                        startWebViewKeepAliveLoop(app)
                        if (app?.isWebViewRetained() == true) {
                            app.webViewHolder.pulseActiveUploadWebViews(force = true)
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
                    app.webViewHolder.pulseActiveUploadWebViews(force = true)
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
        isStartingOrRunning.set(true)
        ensureNotificationChannels(this)
        lastStartCommandElapsedMs = SystemClock.elapsedRealtime()
        promoteToForegroundImmediate()

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        isScreenOff = pm != null && !pm.isInteractive
        val initialScreenOff = isScreenOff
        serviceScope.launch(Dispatchers.IO) {
            NativeBridge.setScreenOffState(initialScreenOff)
        }

        registerScreenStateReceiver()
        observeCaptchaChallenges()
        startNotificationTickerLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // CRITICAL Android 12–17 contract: satisfy startForegroundService() immediately
        // before any action checks or coroutine launches.
        isStartingOrRunning.set(true)
        ensureNotificationChannels(this)
        lastStartCommandElapsedMs = SystemClock.elapsedRealtime()
        val summary = promoteToForegroundImmediate()
        Log.i(UPLOAD_LOG_TAG, "fgs_start activeCount=${maxOf(summary.activeCount, NativeBridge.getActiveUploadCount())}")

        when (intent?.action) {
            ACTION_STOP -> {
                oauthKeepAliveUntilMs = 0L
                oauthKeepAliveProvider = ""
                stopForegroundAndCleanup(postCompletion = false, completedName = "")
                return START_NOT_STICKY
            }
            ACTION_OAUTH_KEEPALIVE_START -> {
                val provider = intent.getStringExtra(EXTRA_OAUTH_PROVIDER).orEmpty().ifBlank { "Cloud" }
                oauthKeepAliveProvider = provider
                oauthKeepAliveUntilMs = SystemClock.elapsedRealtime() + OAUTH_KEEPALIVE_MAX_MS
                promoteToForegroundImmediate()
                acquireTransferLocks(forceRenew = false)
                startNotificationTickerLoop()
            }
            ACTION_OAUTH_KEEPALIVE_STOP -> {
                oauthKeepAliveUntilMs = 0L
                oauthKeepAliveProvider = ""
                val app = application as? PutInAirApp
                val pausedCaptcha = NativeBridge.uploads.value.any { it.status == "CAPTCHA_REQUIRED" }
                if (!hasActiveTransferWork(app) && !pausedCaptcha) {
                    stopForegroundAndCleanup(postCompletion = false, completedName = "")
                    return START_NOT_STICKY
                }
                promoteToForegroundImmediate()
            }
            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) {
                    serviceScope.launch { NativeBridge.pauseUpload(id) }
                }
            }
            ACTION_RESUME -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) {
                    serviceScope.launch { NativeBridge.resumeUpload(id) }
                }
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_UPLOAD_ID)
                if (!id.isNullOrBlank()) {
                    serviceScope.launch { NativeBridge.cancelUpload(id) }
                }
            }
            else -> {
                val app = application as? PutInAirApp
                if (hasActiveTransferWork(app)) {
                    registerConnectivityCallback()
                    acquireTransferLocks(forceRenew = false)
                    startWebViewKeepAliveLoop(app)
                }
                startNotificationTickerLoop()
            }
        }
        return START_STICKY
    }

    private fun promoteToForegroundImmediate(): NotificationSummary {
        val summary = NativeBridge.getNotificationSummary()
        val hasUploads = summary.activeCount > 0 || NativeBridge.getActiveUploadCount() > 0
        if (summary.activeCount > 0) {
            sawActiveUpload = true
            lastSeenActiveFileTitle = summary.title
        }
        val useOAuthNotif = !hasUploads && isOAuthKeepAliveActive()
        val notification = if (useOAuthNotif) {
            buildOAuthKeepAliveNotification(oauthKeepAliveProvider)
        } else {
            buildProgressNotification(summary)
        }
        val renderedKey = if (useOAuthNotif) {
            "oauth|${oauthKeepAliveProvider}"
        } else {
            summaryKey(summary)
        }
        synchronized(notifyLock) {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NOTIF_ID_PROGRESS,
                notification,
                fgsType
            )
            isInForeground = true
            lastRenderedKey = renderedKey
        }
        publishRuntimeProof()
        return summary
    }

    /**
     * Android 15 / 17 `dataSync` FGS timeout compliance:
     * Gracefully pauses active uploads so Rust persists offsets to SQLite WAL, releases all
     * wake/wifi locks, and stops cleanly without throwing `ForegroundServiceDidNotStopInTimeException`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        NativeBridge.pauseAllActiveUploads()
        stopForegroundAndCleanup(postCompletion = false, completedName = "")
    }

    private fun currentParkedCount(app: PutInAirApp?): Int {
        return if (app?.isWebViewRetained() == true) {
            app.webViewHolder.parkedCount()
        } else {
            0
        }
    }

    private fun hasActiveTransferWork(app: PutInAirApp?): Boolean {
        return NativeBridge.getActiveUploadCount() > 0 ||
            NativeBridge.hasAnyActiveUpload() ||
            currentParkedCount(app) > 0
    }

    private fun startNotificationTickerLoop() {
        if (notificationTickerJob?.isActive == true) return
        notificationTickerJob = serviceScope.launch(Dispatchers.Default) {
            val app = application as? PutInAirApp
            while (isActive) {
                val nativeActiveCount = NativeBridge.getActiveUploadCount()
                val parkedCount = currentParkedCount(app)
                val summary = NativeBridge.getNotificationSummary()
                val effectiveActive = maxOf(nativeActiveCount, summary.activeCount)

                if (effectiveActive > 0 || parkedCount > 0) {
                    if (effectiveActive > 0) {
                        sawActiveUpload = true
                        if (summary.title.isNotBlank()) {
                            lastSeenActiveFileTitle = summary.title
                        }
                    }
                    registerConnectivityCallback()
                    acquireTransferLocks(forceRenew = false)
                    startWebViewKeepAliveLoop(app)
                    pushProgressNotification(summary)
                } else if (isOAuthKeepAliveActive()) {
                    acquireTransferLocks(forceRenew = false)
                    pushOAuthKeepAliveNotification(oauthKeepAliveProvider)
                } else {
                    val sinceStartMs = SystemClock.elapsedRealtime() - lastStartCommandElapsedMs
                    val pausedCaptcha = NativeBridge.uploads.value.any { it.status == "CAPTCHA_REQUIRED" }
                    if (sinceStartMs >= STARTUP_IDLE_GRACE_MS && !pausedCaptcha) {
                        val completedName = summary.lastCompletedName
                            .ifBlank {
                                NativeBridge.uploads.value
                                    .firstOrNull { it.status == "COMPLETED" }
                                    ?.fileName
                                    .orEmpty()
                            }
                            .ifBlank { lastSeenActiveFileTitle.removePrefix("Uploading ").trim() }
                        stopForegroundAndCleanup(
                            postCompletion = sawActiveUpload && completedName.isNotBlank(),
                            completedName = completedName
                        )
                        return@launch
                    }
                }
                delay(NOTIFY_REFRESH_INTERVAL_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushOAuthKeepAliveNotification(providerName: String) {
        val nextKey = "oauth|$providerName"
        val notification = buildOAuthKeepAliveNotification(providerName)
        synchronized(notifyLock) {
            if (!isInForeground) {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID_PROGRESS, notification, fgsType)
                isInForeground = true
                lastRenderedKey = nextKey
            } else if (nextKey != lastRenderedKey) {
                if (canPostNotifications(this)) {
                    runCatching {
                        NotificationManagerCompat.from(this).notify(NOTIF_ID_PROGRESS, notification)
                    }
                }
                lastRenderedKey = nextKey
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pushProgressNotification(summary: NotificationSummary) {
        val nextKey = summaryKey(summary)
        val notification = buildProgressNotification(summary)
        val nowElapsed = SystemClock.elapsedRealtime()
        var shouldLogTick = false

        synchronized(notifyLock) {
            if (!isInForeground) {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID_PROGRESS, notification, fgsType)
                isInForeground = true
                lastRenderedKey = nextKey
            } else if (nextKey != lastRenderedKey) {
                if (canPostNotifications(this)) {
                    runCatching {
                        NotificationManagerCompat.from(this).notify(NOTIF_ID_PROGRESS, notification)
                    }
                }
                lastRenderedKey = nextKey
            }
            if (lastTickLogElapsedMs == 0L || (nowElapsed - lastTickLogElapsedMs) >= TICK_LOG_INTERVAL_MS) {
                lastTickLogElapsedMs = nowElapsed
                shouldLogTick = true
            }
        }
        if (shouldLogTick) {
            Log.i(UPLOAD_LOG_TAG, "fgs_tick pct=${summary.percent} title=${summary.title}")
        }
    }

    private fun stopForegroundAndCleanup(postCompletion: Boolean, completedName: String) {
        notificationTickerJob?.cancel()
        notificationTickerJob = null
        stopWebViewKeepAliveLoop()
        unregisterConnectivityCallback()
        releaseTransferLocks()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)

        if (isInForeground) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            isInForeground = false
        }
        synchronized(notifyLock) {
            lastRenderedKey = ""
        }
        if (postCompletion && completedName.isNotBlank()) {
            showCompletionNotification(this, completedName)
        }
        sawActiveUpload = false
        lastSeenActiveFileTitle = ""
        oauthKeepAliveUntilMs = 0L
        oauthKeepAliveProvider = ""
        isStartingOrRunning.set(false)
        Log.i(UPLOAD_LOG_TAG, "fgs_stop")
        publishRuntimeProof()
        stopSelf()
    }

    private fun summaryKey(summary: NotificationSummary): String {
        return "${summary.activeCount}|${summary.title}|${summary.text}|${summary.percent}|${summary.indeterminate}|${summary.primaryUploadId}"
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
        synchronized(resourceLock) {
            if (networkCallbackRegistered) return
            runCatching {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .build()
                cm.registerNetworkCallback(request, networkCallback)
                networkCallbackRegistered = true
            }
        }
    }

    private fun unregisterConnectivityCallback() {
        synchronized(resourceLock) {
            if (!networkCallbackRegistered) return
            runCatching {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(networkCallback)
            }
            networkCallbackRegistered = false
        }
    }

    private fun startWebViewKeepAliveLoop(app: PutInAirApp?) {
        app?.keepWebViewAliveForUpload(true)
        if (webKeepAliveJob?.isActive == true) {
            publishRuntimeProof()
            return
        }
        if (app?.isWebViewRetained() == true) {
            app.webViewHolder.pulseActiveUploadWebViews(force = false)
        }
        webKeepAliveJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(WEBVIEW_KEEPALIVE_INTERVAL_MS)
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nowElapsed - lastWakeLockAcquireElapsedMs >= WAKE_LOCK_RENEW_INTERVAL_MS) {
                    acquireTransferLocks(forceRenew = true)
                }
                if (app?.isWebViewRetained() == true) {
                    app.webViewHolder.pulseActiveUploadWebViews(force = true)
                }
                publishRuntimeProof()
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
        serviceScope.launch(Dispatchers.Default) {
            NativeBridge.activeCaptcha.collectLatest { challenge ->
                if (challenge != null) {
                    showCaptchaNotification(this@UploadForegroundService, challenge)
                }
            }
        }
    }

    private fun buildProgressNotification(summary: NotificationSummary): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(R.drawable.ic_notification_upload)
            .setContentTitle(summary.title)
            .setContentText(summary.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPi)
            .setProgress(100, summary.percent, summary.indeterminate)

        if (summary.primaryUploadId.isNotBlank()) {
            val pausePi = PendingIntent.getService(
                this,
                101,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_UPLOAD_ID, summary.primaryUploadId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                this,
                102,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_UPLOAD_ID, summary.primaryUploadId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.action_pause), pausePi)
            builder.addAction(0, getString(R.string.action_cancel), cancelPi)
        }

        return builder.build()
    }

    private fun buildOAuthKeepAliveNotification(providerName: String): Notification {
        val label = providerName.ifBlank { "Cloud" }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(R.drawable.ic_notification_upload)
            .setContentTitle(getString(R.string.notif_oauth_keepalive_title, label))
            .setContentText(getString(R.string.notif_oauth_keepalive_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPi)
            .setProgress(0, 0, true)
            .build()
    }

    private fun acquireTransferLocks(forceRenew: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(resourceLock) {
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
        }
        publishRuntimeProof()
    }

    private fun releaseTransferLocks() {
        synchronized(resourceLock) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
            lastWakeLockAcquireElapsedMs = 0L
        }
        publishRuntimeProof()
    }

    private fun publishRuntimeProof() {
        val next = ForegroundServiceProofState(
            serviceActive = isInForeground,
            wakeLockHeld = wakeLock?.isHeld == true,
            wifiLockHeld = wifiLock?.isHeld == true,
            keepAliveLoopRunning = webKeepAliveJob?.isActive == true,
            screenOff = isScreenOff,
            networkValidated = isNetworkValidated
        )
        if (_runtimeState.value != next) {
            _runtimeState.value = next
        }
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        unregisterConnectivityCallback()
        notificationTickerJob?.cancel()
        notificationTickerJob = null
        stopWebViewKeepAliveLoop()
        releaseTransferLocks()
        isInForeground = false
        isStartingOrRunning.set(false)
        _runtimeState.value = ForegroundServiceProofState()
        (application as? PutInAirApp)?.keepWebViewAliveForUpload(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "UploadForegroundService"
        private const val UPLOAD_LOG_TAG = "PutAirUpload"
        private const val NOTIFY_REFRESH_INTERVAL_MS = 1_000L // Hard 1 Hz cap
        private const val TICK_LOG_INTERVAL_MS = 5_000L
        private const val STARTUP_IDLE_GRACE_MS = 1_500L
        private const val WEBVIEW_KEEPALIVE_INTERVAL_MS = 5_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L // Renewable 30-min WakeLock window
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 10 * 60 * 1000L // Refresh every 10 min
        private const val OAUTH_KEEPALIVE_MAX_MS = 3 * 60 * 1000L // 3-min max Custom Tabs OAuth window

        private val isStartingOrRunning = AtomicBoolean(false)

        @Volatile
        private var oauthKeepAliveUntilMs: Long = 0L

        @Volatile
        private var oauthKeepAliveProvider: String = ""

        private fun isOAuthKeepAliveActive(): Boolean {
            val until = oauthKeepAliveUntilMs
            return until > 0L && SystemClock.elapsedRealtime() < until
        }

        private val _runtimeState = MutableStateFlow(ForegroundServiceProofState())
        val runtimeState: StateFlow<ForegroundServiceProofState> = _runtimeState.asStateFlow()

        const val CHANNEL_UPLOADS = "putair_active_uploads"
        const val CHANNEL_COMPLETED = "putair_upload_completed"
        const val CHANNEL_CAPTCHA = "put_in_air_captcha"
        const val NOTIF_ID_PROGRESS = 1001
        const val NOTIF_ID_CAPTCHA = 1002
        const val NOTIF_ID_COMPLETED = 1003

        const val ACTION_START = "com.putair.putair.upload.ACTION_START"
        const val ACTION_STOP = "com.putair.putair.upload.ACTION_STOP"
        const val ACTION_PAUSE = "com.putair.putair.upload.ACTION_PAUSE"
        const val ACTION_RESUME = "com.putair.putair.upload.ACTION_RESUME"
        const val ACTION_CANCEL = "com.putair.putair.upload.ACTION_CANCEL"
        const val ACTION_OAUTH_KEEPALIVE_START = "com.putair.putair.upload.ACTION_OAUTH_KEEPALIVE_START"
        const val ACTION_OAUTH_KEEPALIVE_STOP = "com.putair.putair.upload.ACTION_OAUTH_KEEPALIVE_STOP"

        const val EXTRA_UPLOAD_ID = "extra_upload_id"
        const val EXTRA_CAPTCHA_URL = "extra_captcha_url"
        const val EXTRA_CAPTCHA_UPLOAD_ID = "extra_captcha_upload_id"
        const val EXTRA_OAUTH_PROVIDER = "extra_oauth_provider"

        fun canPostNotifications(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext
            ensureNotificationChannels(appCtx)
            val intent = Intent(appCtx, UploadForegroundService::class.java).apply {
                action = ACTION_START
            }
            return try {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            } catch (e: Throwable) {
                isStartingOrRunning.set(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    Log.w(TAG, "Foreground service start deferred by OS background restriction: ${e.message}")
                } else {
                    Log.w(TAG, "Unable to start UploadForegroundService: ${e.message}")
                }
                false
            }
        }

        /**
         * Keeps the process & `librclone.so` loopback socket (`127.0.0.1:53682`) alive while
         * Chrome Custom Tabs is open for Google/OAuth2 authorization (auto-expires after 3 min).
         */
        fun startForOAuthKeepAlive(context: Context, providerName: String): Boolean {
            val appCtx = context.applicationContext
            ensureNotificationChannels(appCtx)
            oauthKeepAliveProvider = providerName.ifBlank { "Cloud" }
            oauthKeepAliveUntilMs = SystemClock.elapsedRealtime() + OAUTH_KEEPALIVE_MAX_MS
            val intent = Intent(appCtx, UploadForegroundService::class.java).apply {
                action = ACTION_OAUTH_KEEPALIVE_START
                putExtra(EXTRA_OAUTH_PROVIDER, oauthKeepAliveProvider)
            }
            return try {
                isStartingOrRunning.set(true)
                ContextCompat.startForegroundService(appCtx, intent)
                true
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to start OAuth keep-alive FGS: ${e.message}")
                false
            }
        }

        fun stopOAuthKeepAlive(context: Context) {
            val wasActive = oauthKeepAliveUntilMs > 0L
            oauthKeepAliveUntilMs = 0L
            oauthKeepAliveProvider = ""
            if (!wasActive) return
            if (!isStartingOrRunning.get() && !_runtimeState.value.serviceActive) return
            val appCtx = context.applicationContext
            runCatching {
                val intent = Intent(appCtx, UploadForegroundService::class.java).apply {
                    action = ACTION_OAUTH_KEEPALIVE_STOP
                }
                appCtx.startService(intent)
            }
        }

        fun ensureRunning(context: Context) {
            if (_runtimeState.value.serviceActive) {
                isStartingOrRunning.set(true)
                return
            }
            if (!isStartingOrRunning.compareAndSet(false, true)) return
            if (!start(context)) {
                isStartingOrRunning.set(false)
            }
        }

        fun stop(context: Context) {
            oauthKeepAliveUntilMs = 0L
            oauthKeepAliveProvider = ""
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, UploadForegroundService::class.java))
            }
        }

        @Volatile
        private var channelsInitialized: Boolean = false

        fun ensureNotificationChannels(context: Context) {
            if (channelsInitialized) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val uploadChannel = NotificationChannel(
                CHANNEL_UPLOADS,
                context.getString(R.string.notif_channel_uploads_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_uploads_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val completedChannel = NotificationChannel(
                CHANNEL_COMPLETED,
                context.getString(R.string.notif_channel_completed_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_completed_desc)
            }
            val captchaChannel = NotificationChannel(
                CHANNEL_CAPTCHA,
                context.getString(R.string.notif_channel_captcha_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_captcha_desc)
            }
            nm.createNotificationChannel(uploadChannel)
            nm.createNotificationChannel(completedChannel)
            nm.createNotificationChannel(captchaChannel)
            channelsInitialized = true
        }

        @SuppressLint("MissingPermission")
        fun showCompletionNotification(context: Context, fileName: String) {
            if (!canPostNotifications(context)) return
            ensureNotificationChannels(context)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                202,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_COMPLETED)
                .setSmallIcon(R.drawable.ic_notification_upload)
                .setContentTitle(context.getString(R.string.notif_upload_complete_title))
                .setContentText(fileName)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(NOTIF_ID_COMPLETED, notif)
            }
        }

        @SuppressLint("MissingPermission")
        fun showCaptchaNotification(context: Context, challenge: CaptchaChallenge) {
            if (!canPostNotifications(context)) return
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
                .setSmallIcon(R.drawable.ic_notification_upload)
                .setContentTitle(context.getString(R.string.captcha_banner_title))
                .setContentText("${challenge.provider} paused upload safely. Tap to verify and auto-resume.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(NOTIF_ID_CAPTCHA, notif)
            }
        }
    }
}
