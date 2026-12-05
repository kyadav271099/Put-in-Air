package com.putair.putair.upload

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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.putair.putair.CaptchaChallenge
import com.putair.putair.MainActivity
import com.putair.putair.NativeBridge
import com.putair.putair.PutInAirApp
import com.putair.putair.R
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

private data class RenderedNotificationContent(
    val title: String,
    val subtitle: String,
    val percent: Int,
    val indeterminate: Boolean,
    val primaryUploadId: String?
) {
    val contentKey: String
        get() = "$title|$subtitle|$percent|$indeterminate|${primaryUploadId.orEmpty()}"
}

/**
 * Minimal Android 17 `dataSync` ForegroundService keeping native Rust `fd` uploads AND
 * parked background upload `KeepAliveWebView` JS/WebWorker chunking loops running at full
 * speed across navigation, tab switches, Home-screen minimization (`wm_on_stop_called`),
 * and screen-off / device lock.
 *
 * Hardening guarantees:
 * - Strict **1000ms (1 Hz)** rate limit on `NotificationManager.notify(1001, ...)`—5x below
 *   Android's 5.0/sec shedding threshold—with single-shot trailing coalescing and immediate
 *   bypass ONLY on initial foreground promotion or transfer state transitions (`Started`,
 *   `Completed`, `Failed`, `Paused`, `Cancelled`).
 * - Collects `StateFlow` and constructs `Notification` strictly on `Dispatchers.Default` so
 *   `Choreographer` skips 0 frames on the main thread.
 * - Holds renewable 30-min `PowerManager.PARTIAL_WAKE_LOCK` (refreshed every 10 min) +
 *   `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`) while ANY Rust upload OR parked
 *   WebView session is running.
 * - Registers dynamic `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` receiver to notify Rust
 *   (`NativeBridge.setScreenOffState`) and immediately pulse `KeepAliveWebView` instances.
 * - Monitors `ConnectivityManager.NetworkCallback` to re-assert locks and wake Chromium across
 *   Wi-Fi sleep or Wi-Fi -> 5G transitions while locked.
 * - Pulses active/parked `KeepAliveWebView` instances every 5 seconds (`onResume()`,
 *   `resumeTimers()`, and `window.__putairScreenPulse()`) even after `MainActivity.onStop()`.
 * - Implements Android 17 `onTimeout(startId, fgsType)` to gracefully pause & persist state to
 *   Rust SQLite and release all locks without crashing.
 */
class UploadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notifyLock = Any()
    private val resourceLock = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var webKeepAliveJob: Job? = null
    private var pendingNotifyJob: Job? = null

    private var lastNotifyElapsedMs: Long = 0L
    private var lastRenderedPercent: Int = -1
    private var lastRenderedText: String = ""
    private var lastStateSignature: String = ""
    private var latestPendingActive: List<UploadRecord> = emptyList()
    private var latestPendingStateSignature: String = ""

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
        // CRITICAL Android 12–17 contract: create notification channels and promote to
        // foreground unconditionally at the very top of onCreate() before launching any
        // coroutines or observers that could call stopSelf().
        ensureNotificationChannels(this)
        lastStartCommandElapsedMs = SystemClock.elapsedRealtime()
        promoteToForegroundUnconditional()

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        isScreenOff = pm != null && !pm.isInteractive
        val initialScreenOff = isScreenOff
        serviceScope.launch(Dispatchers.IO) {
            NativeBridge.setScreenOffState(initialScreenOff)
        }

        registerScreenStateReceiver()
        observeNativeTelemetry()
        observeCaptchaChallenges()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // CRITICAL Android 12–17 contract: ALWAYS satisfy Context.startForegroundService()
        // unconditionally at the very top of onStartCommand() BEFORE any action checks,
        // early returns, coroutine launches, or stopSelf() calls.
        ensureNotificationChannels(this)
        lastStartCommandElapsedMs = SystemClock.elapsedRealtime()
        promoteToForegroundUnconditional()

        when (intent?.action) {
            ACTION_STOP -> {
                cancelPendingNotification()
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
                publishRuntimeProof()
                stopSelf()
                return START_NOT_STICKY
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
                // Already promoted unconditionally above; refresh locks if work is present.
                val app = application as? PutInAirApp
                if (hasActiveTransferWork(app)) {
                    registerConnectivityCallback()
                    acquireTransferLocks(forceRenew = false)
                    startWebViewKeepAliveLoop(app)
                }
            }
        }
        return START_STICKY
    }

    private fun promoteToForegroundUnconditional() {
        val active = NativeBridge.uploads.value.filter { it.status == "ACTIVE" }
        val content = computeNotificationContent(active)
        val notification = buildProgressNotification(content)
        val stateSig = buildStateSignature(active, NativeBridge.uploads.value)
        val nowElapsed = SystemClock.elapsedRealtime()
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
            lastNotifyElapsedMs = nowElapsed
            lastRenderedPercent = content.percent
            lastRenderedText = content.contentKey
            lastStateSignature = stateSig
        }
        publishRuntimeProof()
    }

    /**
     * Android 15 / 17 `dataSync` FGS timeout compliance:
     * Gracefully pauses active uploads so Rust persists offsets to SQLite WAL, releases all
     * wake/wifi locks, and stops the foreground service cleanly instead of crashing with
     * `ForegroundServiceDidNotStopInTimeException`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        NativeBridge.pauseAllActiveUploads()
        cancelPendingNotification()
        stopWebViewKeepAliveLoop()
        unregisterConnectivityCallback()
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
        val parkedCount = if (app?.isWebViewRetained() == true) {
            app.webViewHolder.parkedWebViews.value.size
        } else {
            0
        }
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

    /**
     * Pins active process network access on Android 17 / Vivo OriginOS via an explicit
     * `NetworkRequest` (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_NOT_RESTRICTED`) while
     * uploads are active so background sockets are never revoked (`OfflineError`).
     */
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

    private fun observeNativeTelemetry() {
        serviceScope.launch(Dispatchers.Default) {
            val app = application as? PutInAirApp
            val parkedFlow = if (app != null && app.isWebViewRetained()) {
                app.webViewHolder.parkedWebViews
            } else {
                flowOf(emptyList())
            }

            combine(
                NativeBridge.uploads,
                NativeBridge.webUploadActiveCount,
                parkedFlow
            ) { list, webActiveCount, parked ->
                val liveParkedCount = if (app?.isWebViewRetained() == true) {
                    maxOf(parked.size, app.webViewHolder.parkedWebViews.value.size)
                } else {
                    parked.size
                }
                Triple(list, webActiveCount, liveParkedCount)
            }.collectLatest { (list, webActiveCount, parkedCount) ->
                val active = list.filter { it.status == "ACTIVE" }
                val hasActiveWork = active.isNotEmpty() || webActiveCount > 0 || parkedCount > 0

                if (hasActiveWork) {
                    registerConnectivityCallback()
                    acquireTransferLocks(forceRenew = false)
                    startWebViewKeepAliveLoop(app)
                    val stateSig = buildStateSignature(active, list)
                    scheduleOrDispatchNotification(active, stateSig)
                } else {
                    // Allow a brief grace window after start()/onStartCommand() so newly initiated
                    // uploads or Diagnostics loopback tests can register before auto-shutdown.
                    val sinceStartMs = SystemClock.elapsedRealtime() - lastStartCommandElapsedMs
                    if (sinceStartMs < STARTUP_IDLE_GRACE_MS) {
                        delay((STARTUP_IDLE_GRACE_MS - sinceStartMs).coerceAtLeast(100L))
                        if (hasActiveTransferWork(app)) {
                            return@collectLatest
                        }
                    }

                    cancelPendingNotification()
                    stopWebViewKeepAliveLoop()
                    unregisterConnectivityCallback()
                    releaseTransferLocks()
                    app?.keepWebViewAliveForUpload(false)
                    val pausedCaptcha = list.any { it.status == "CAPTCHA_REQUIRED" }
                    if (!pausedCaptcha) {
                        if (isInForeground) {
                            runCatching {
                                ServiceCompat.stopForeground(
                                    this@UploadForegroundService,
                                    ServiceCompat.STOP_FOREGROUND_REMOVE
                                )
                            }
                            isInForeground = false
                        }
                        synchronized(notifyLock) {
                            lastStateSignature = ""
                            lastRenderedText = ""
                            lastRenderedPercent = -1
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

    private fun buildStateSignature(active: List<UploadRecord>, all: List<UploadRecord>): String {
        val activeIds = active.joinToString(",") { "${it.id}:${it.status}" }
        val nonActiveTerminalCount = all.count {
            it.status == "COMPLETED" || it.status == "FAILED" || it.status == "PAUSED" || it.status == "CANCELLED"
        }
        return "$activeIds|term=$nonActiveTerminalCount|screenOff=$isScreenOff"
    }

    /**
     * Hard **1000ms (1 Hz)** throttle on `NotificationManager.notify(1001, ...)` built completely
     * off the main thread (`Dispatchers.Default`).
     * Bypasses the 1-second cooldown ONLY when:
     * 1. Promoting to foreground for the first time (`!isInForeground`), OR
     * 2. Transfer state transitions (`Started`, `Paused`, `Completed`, `Failed`, `Cancelled`,
     *    or active upload set changes).
     * All routine byte/speed progress ticks are coalesced to <= 1 Hz with zero dropped final state.
     */
    private fun scheduleOrDispatchNotification(active: List<UploadRecord>, stateSignature: String) {
        val content = computeNotificationContent(active)
        val nowElapsed = SystemClock.elapsedRealtime()

        var shouldEmitNow = false
        var remainingCooldownMs = 0L

        synchronized(notifyLock) {
            latestPendingActive = active
            latestPendingStateSignature = stateSignature

            val isStateTransition = !isInForeground || (stateSignature != lastStateSignature)
            val contentChanged =
                content.percent != lastRenderedPercent || content.contentKey != lastRenderedText

            if (!isStateTransition && !contentChanged) {
                return
            }

            val elapsed = nowElapsed - lastNotifyElapsedMs
            if (isStateTransition || elapsed >= NOTIFY_MIN_INTERVAL_MS) {
                shouldEmitNow = true
                pendingNotifyJob?.cancel()
                pendingNotifyJob = null
            } else {
                remainingCooldownMs = (NOTIFY_MIN_INTERVAL_MS - elapsed).coerceAtLeast(50L)
                if (pendingNotifyJob?.isActive != true) {
                    pendingNotifyJob = serviceScope.launch(Dispatchers.Default) {
                        delay(remainingCooldownMs)
                        flushCoalescedNotification()
                    }
                }
            }
        }

        if (shouldEmitNow) {
            val notification = buildProgressNotification(content)
            promoteToForegroundImmediate(notification, content, stateSignature)
        }
    }

    private fun flushCoalescedNotification() {
        val snapshot: Pair<List<UploadRecord>, String>? = synchronized(notifyLock) {
            pendingNotifyJob = null
            if (!isInForeground) return@synchronized null
            latestPendingActive to latestPendingStateSignature
        }
        val (active, stateSig) = snapshot ?: return
        val content = computeNotificationContent(active)
        val shouldEmit = synchronized(notifyLock) {
            val changed = content.percent != lastRenderedPercent || content.contentKey != lastRenderedText
            val isStateTransition = stateSig != lastStateSignature
            changed || isStateTransition
        }
        if (shouldEmit) {
            val notification = buildProgressNotification(content)
            promoteToForegroundImmediate(notification, content, stateSig)
        }
    }

    private fun cancelPendingNotification() {
        synchronized(notifyLock) {
            pendingNotifyJob?.cancel()
            pendingNotifyJob = null
            latestPendingActive = emptyList()
            latestPendingStateSignature = ""
        }
    }

    private fun promoteToForegroundImmediate(
        notification: Notification,
        content: RenderedNotificationContent,
        stateSignature: String
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(notifyLock) {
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
            lastNotifyElapsedMs = nowElapsed
            lastRenderedPercent = content.percent
            lastRenderedText = content.contentKey
            lastStateSignature = stateSignature
        }
        publishRuntimeProof()
    }

    private fun computeNotificationContent(activeList: List<UploadRecord>): RenderedNotificationContent {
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

        return RenderedNotificationContent(
            title = title,
            subtitle = subtitle,
            percent = percent,
            indeterminate = primary == null || totalBytes == 0L,
            primaryUploadId = primary?.id
        )
    }

    private fun buildProgressNotification(content: RenderedNotificationContent): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_UPLOADS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(content.title)
            .setContentText(content.subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPi)
            .setProgress(100, content.percent, content.indeterminate)

        content.primaryUploadId?.let { primaryId ->
            val pausePi = PendingIntent.getService(
                this,
                101,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_UPLOAD_ID, primaryId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getService(
                this,
                102,
                Intent(this, UploadForegroundService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_UPLOAD_ID, primaryId)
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
        cancelPendingNotification()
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
        private const val TAG = "UploadForegroundService"
        private const val NOTIFY_MIN_INTERVAL_MS = 1_000L // Hard 1 Hz cap (5x below Android's 5.0/sec limit)
        private const val STARTUP_IDLE_GRACE_MS = 1_500L
        private const val WEBVIEW_KEEPALIVE_INTERVAL_MS = 5_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L // Renewable 30-min WakeLock window
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 10 * 60 * 1000L // Refresh every 10 min while active

        private val _runtimeState = MutableStateFlow(ForegroundServiceProofState())
        val runtimeState: StateFlow<ForegroundServiceProofState> = _runtimeState.asStateFlow()

        const val CHANNEL_UPLOADS = "put_in_air_uploads"
        const val CHANNEL_CAPTCHA = "put_in_air_captcha"
        const val NOTIF_ID_PROGRESS = 1001
        const val NOTIF_ID_CAPTCHA = 1002

        const val ACTION_START = "com.putair.putair.upload.ACTION_START"
        const val ACTION_STOP = "com.putair.putair.upload.ACTION_STOP"
        const val ACTION_PAUSE = "com.putair.putair.upload.ACTION_PAUSE"
        const val ACTION_RESUME = "com.putair.putair.upload.ACTION_RESUME"
        const val ACTION_CANCEL = "com.putair.putair.upload.ACTION_CANCEL"

        const val EXTRA_UPLOAD_ID = "extra_upload_id"
        const val EXTRA_CAPTCHA_URL = "extra_captcha_url"
        const val EXTRA_CAPTCHA_UPLOAD_ID = "extra_captcha_upload_id"

        /**
         * Safely starts [UploadForegroundService] via `ContextCompat.startForegroundService(...)`,
         * catching `ForegroundServiceStartNotAllowedException` gracefully on Android 12–17.
         */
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
         * Ensures the foreground service is running when active transfers exist.
         */
        fun ensureRunning(context: Context) {
            if (_runtimeState.value.serviceActive) return
            start(context)
        }

        /**
         * Stops [UploadForegroundService] safely using `context.stopService(...)`.
         * NEVER calls `startForegroundService(...)` to deliver a stop command.
         */
        fun stop(context: Context) {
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
            channelsInitialized = true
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
