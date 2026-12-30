package com.putair.putair

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.runtime.Immutable
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

enum class UploadSection(val nativeKey: String) {
    UPLOADING("UPLOADING"),
    COMPLETED("COMPLETED"),
    FAILED("FAILED")
}

@Immutable
data class NativeBridgeStatus(
    val isBound: Boolean,
    val versionSummary: String? = null,
    val errorDetail: String? = null
)

@Immutable
data class UploadRecord(
    val id: String,
    val requestId: String = "",
    val webviewId: String = "",
    val parentSessionId: String = "",
    val fileName: String,
    val targetUrl: String,
    val httpMethod: String = "POST",
    val status: String = "ACTIVE",
    val routeBadge: String = "Direct",
    val totalBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val speedBps: Long = 0L,
    val avgSpeedBps: Long = 0L,
    val etaSeconds: Long = 0L,
    val chunkIndex: Int = 1,
    val totalChunks: Int = 1,
    val chunkCount: Int = 1,
    val sha256Hex: String = "",
    val sha256Verified: Boolean = false,
    val lastError: String = "",
    val finalResponse: String = "",
    val autofixLog: List<String> = emptyList(),
    val bytesUploadedWhileParked: Long = 0L,
    val bytesUploadedWhileScreenOff: Long = 0L,
    val lastChunkTimestampMs: Long = 0L,
    val isParked: Boolean = false,
    val isScreenOff: Boolean = false,
    val updatedAtMs: Long = 0L
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (uploadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

@Immutable
data class BackgroundSessionProof(
    val uploadId: String,
    val webviewId: String,
    val isParked: Boolean,
    val uploadedBytes: Long,
    val totalBytes: Long,
    val bytesUploadedWhileParked: Long,
    val bytesUploadedWhileScreenOff: Long = 0L,
    val lastChunkTimestampMs: Long,
    val chunkCount: Int
)

@Immutable
data class BackgroundProofSnapshot(
    val parkedWebViewIds: List<String> = emptyList(),
    val parkedWebViewCount: Int = 0,
    val activeSessionCount: Int = 0,
    val activeParkedSessionCount: Int = 0,
    val totalBytesUploadedWhileParked: Long = 0L,
    val screenIsOff: Boolean = false,
    val totalBytesUploadedWhileScreenOff: Long = 0L,
    val lastChunkTimestampMs: Long = 0L,
    val sessions: List<BackgroundSessionProof> = emptyList()
)

@Immutable
data class FavoriteSite(
    val id: String,
    val title: String,
    val url: String,
    val iconPath: String = "",
    val position: Int = 0
)

@Immutable
data class CaptchaChallenge(
    val uploadId: String,
    val provider: String,
    val hostUrl: String,
    val reason: String,
    val offsetBytes: Long = 0L
)

@Immutable
data class AdblockDecision(
    val matched: Boolean,
    val important: Boolean = false,
    val allowlistedReason: String? = null
)

@Immutable
data class CosmeticPayload(
    val hideSelectors: List<String> = emptyList(),
    val injectedScript: String = ""
)

@Immutable
data class JsReplayEvent(
    val webviewId: String,
    val requestId: String,
    val rawJson: String
)

@Immutable
data class PickedFileMeta(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val timestampMs: Long
)

@Immutable
data class NotificationSummary(
    val activeCount: Int = 0,
    val title: String = "put in air",
    val text: String = "Preparing upload…",
    val percent: Int = 0,
    val indeterminate: Boolean = true,
    val lastCompletedName: String = "",
    val primaryUploadId: String = ""
)

/**
 * Thin JNI binding layer connecting the Android OS shell directly to
 * `libputair_rust.so` (Tokio/Reqwest streaming uploads, Tor SOCKS5h, Brave Adblock 0.13.6, WAL SQLite)
 * and `libputair_cpp.so` (C++20 FdStreamer + 120ms TelemetryEngine).
 */
object NativeBridge {
    private const val TAG = "PutAirNativeBridge"
    private const val PREFS_PREVIEW_FALLBACK = "putair_preview_store"
    private const val KEY_SITE_ADBLOCK_JSON = "site_adblock_json"
    private const val KEY_FAVORITES_JSON = "favorites_json"
    private const val JS_HEARTBEAT_TTL_MS = 35_000L

    const val ACTION_PAUSE = 0
    const val ACTION_RESUME = 1
    const val ACTION_CANCEL = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Any()

    @Volatile
    private var initAttempted: Boolean = false

    @Volatile
    private var appContext: Context? = null

    private const val NETWORK_PREFS = "putair_network"
    private const val KEY_TOR_ENABLED = "tor_enabled"

    /** Call before any WebView or network client exists, so nothing connects without Tor first. */
    fun restoreTorPreference(context: Context) {
        val app = context.applicationContext
        appContext = app
        _torEnabled.value = app.getSharedPreferences(NETWORK_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TOR_ENABLED, false)
    }

    @Volatile
    private var previewPrefs: SharedPreferences? = null

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var lastLoadError: String? = null
        private set

    @Volatile
    var nativeVersionInfo: String? = null
        private set

    // Instant lock-free read cache for per-site AdBlock toggles (strictly persisted in SQLite)
    private val siteAdblockCache = ConcurrentHashMap<String, Boolean>()

    // Tracks per-WebView JS chunk heartbeat counts -> (activeCount, timestampMs)
    private val webviewJsHeartbeats = ConcurrentHashMap<String, Pair<Int, Long>>()

    // Tracks locally parked WebView IDs so Compose cards and fallback snapshots stay synchronized
    private val parkedWebViewIdsLocal = ConcurrentHashMap.newKeySet<String>()

    // Tracks latest OS-picked file metadata per WebView -> PickedFileMeta(id, name, sizeBytes, timestampMs)
    private val pickedFilesByWebView = ConcurrentHashMap<String, PickedFileMeta>()

    // Throttles verbose PutAirUpload progress/observation logcat lines to once every 2s per WebView
    private val lastExternalProgressLogMs = ConcurrentHashMap<String, Long>()
    private val lastNativeObservedLogMs = ConcurrentHashMap<String, Long>()

    private val _siteAdblockVersion = MutableStateFlow(0)
    val siteAdblockVersion: StateFlow<Int> = _siteAdblockVersion.asStateFlow()

    private val _uploads = MutableStateFlow<List<UploadRecord>>(emptyList())
    val uploads: StateFlow<List<UploadRecord>> = _uploads.asStateFlow()

    private val _webUploadActiveCount = MutableStateFlow(0)
    val webUploadActiveCount: StateFlow<Int> = _webUploadActiveCount.asStateFlow()

    private val _parkedWebViewCount = MutableStateFlow(0)
    val parkedWebViewCount: StateFlow<Int> = _parkedWebViewCount.asStateFlow()

    private val _webviewSessionDoneEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val webviewSessionDoneEvents: SharedFlow<String> = _webviewSessionDoneEvents.asSharedFlow()

    private val _favorites = MutableStateFlow<List<FavoriteSite>>(emptyList())
    val favorites: StateFlow<List<FavoriteSite>> = _favorites.asStateFlow()

    private val _torEnabled = MutableStateFlow(false)
    val torEnabled: StateFlow<Boolean> = _torEnabled.asStateFlow()

    private val _activeCaptcha = MutableStateFlow<CaptchaChallenge?>(null)
    val activeCaptcha: StateFlow<CaptchaChallenge?> = _activeCaptcha.asStateFlow()

    private val _jsReplayEvents = MutableSharedFlow<JsReplayEvent>(extraBufferCapacity = 128)
    val jsReplayEvents: SharedFlow<JsReplayEvent> = _jsReplayEvents.asSharedFlow()

    private val _blockedRequestCount = MutableStateFlow(0)
    val blockedRequestCount: StateFlow<Int> = _blockedRequestCount.asStateFlow()

    private val _screenIsOff = MutableStateFlow(false)
    val screenIsOff: StateFlow<Boolean> = _screenIsOff.asStateFlow()

    private val _fmStateVersion = MutableStateFlow(0L)
    val fmStateVersion: StateFlow<Long> = _fmStateVersion.asStateFlow()

    private val _fmReadyFlow = MutableStateFlow(false)
    val fmReadyFlow: StateFlow<Boolean> = _fmReadyFlow.asStateFlow()

    private val _fmEvents = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val fmEvents: SharedFlow<String> = _fmEvents.asSharedFlow()

    private val fallbackAdHosts = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com", "taboola.com",
        "outbrain.com", "amazon-adsystem.com", "ads.yahoo.com", "adnxs.com"
    )
    private val fallbackCaptchaAllow = setOf(
        "challenges.cloudflare.com", "turnstile.cloudflare.com",
        "js.hcaptcha.com", "hcaptcha.com", "www.recaptcha.net", "recaptcha.net"
    )

    // -------------------------------------------------------------------------
    // JNI external declarations implemented in app/src/main/cpp/jni_bridge.cpp
    // Symbol mapping: Java_com_putair_putair_NativeBridge_<mangledName>
    // -------------------------------------------------------------------------
    private external fun nativePing(): String
    private external fun putair_init(dbPath: String, adblockDir: String): Int
    private external fun putair_start_upload(requestJson: String, detachedFd: Int): String
    private external fun putair_report_external_upload_progress(
        webviewId: String,
        pickedFileId: String,
        fileName: String,
        targetUrl: String,
        deltaBytes: Long,
        bodySize: Long,
        expectedTotalBytes: Long,
        isSingleShot: Boolean,
        isDone: Boolean,
        isFailed: Boolean
    ): String
    private external fun putair_on_native_upload_observed(
        webviewId: String,
        url: String,
        method: String,
        contentLength: Long,
        contentRange: String
    ): String
    private external fun putair_observe_http_upload(
        webviewId: String,
        method: String,
        url: String,
        contentLength: Long,
        contentType: String,
        contentRange: String,
        uploadOffset: Long
    ): String
    private external fun putair_has_any_active_upload(): Boolean
    private external fun putair_has_pending_picked_file(): Boolean
    private external fun putair_active_session_count(): Int
    private external fun putair_get_active_upload_count(): Int
    private external fun putair_get_notification_summary_json(): String
    private external fun putair_register_picked_file(
        webviewId: String,
        pickedFileId: String,
        fileName: String,
        totalBytes: Long
    ): Int
    private external fun putair_clear_picked_file(webviewId: String): Int
    private external fun putair_has_pending_picked_file_for_webview(webviewId: String): Boolean
    private external fun putair_set_webview_host(webviewId: String, host: String): Int
    private external fun putair_notify_session_heartbeat(
        webviewId: String,
        sessionId: String,
        activeCount: Int
    ): Int
    external fun hasActiveJsSession(webviewId: String): Boolean
    private external fun putair_mark_webview_parked(webviewId: String, isParked: Boolean): Int
    private external fun putair_set_screen_off(isScreenOff: Boolean): Int
    private external fun putair_get_background_proof_json(): String
    private external fun putair_pause_resume_cancel(uploadId: String, action: Int): Int
    private external fun putair_resume_after_captcha(uploadId: String, freshCookies: String): Int
    private external fun putair_set_tor_mode(enabled: Boolean, socksHost: String, socksPort: Int): Int
    private external fun putair_adblock_check(url: String, sourceUrl: String, requestType: String): String
    private external fun putair_adblock_cosmetic(url: String): String
    private external fun putair_update_adblock_lists(force: Boolean): Int
    private external fun putair_set_site_adblock(host: String, enabled: Boolean): Int
    private external fun putair_is_site_adblock_enabled(host: String): Boolean
    private external fun putair_get_all_site_adblock_json(): String
    private external fun putair_get_favorites_json(): String
    private external fun putair_upsert_favorite(id: String, title: String, url: String, iconPath: String, position: Int): String
    private external fun putair_delete_favorite(id: String): Int
    private external fun putair_fetch_favicon_async(favoriteId: String, pageUrl: String, destPath: String): Int
    private external fun putair_get_history_json(sectionFilter: String): String
    private external fun putair_delete_history(uploadId: String): Int

    // Built-in rclone + POSIX File Manager JNI methods (1:1 with jni_bridge.cpp)
    private external fun putair_fm_init(configDir: String, cacheDir: String, proxyUrl: String): Boolean
    private external fun putair_fm_get_state_version(): Long
    private external fun putair_fm_get_state_json(): String
    private external fun putair_fm_create_window(providerType: String, accountName: String, path: String): String
    private external fun putair_fm_switch_window(windowId: String): String
    private external fun putair_fm_close_window(windowId: String): String
    private external fun putair_fm_select_provider(windowId: String, providerType: String): String
    private external fun putair_fm_select_account(windowId: String, accountName: String): String
    private external fun putair_fm_navigate(windowId: String, path: String): String
    private external fun putair_fm_navigate_back(windowId: String): String
    private external fun putair_fm_refresh(windowId: String): String
    private external fun putair_fm_update_view_prefs(
        layout: String,
        sortField: String,
        sortAsc: Boolean,
        foldersFirst: Boolean,
        showHidden: Boolean
    ): String
    private external fun putair_fm_set_search_query(windowId: String, query: String): String
    private external fun putair_fm_create_remote(accountName: String, providerType: String, paramsJson: String): String
    private external fun putair_fm_delete_remote(accountName: String): String
    private external fun putair_fm_import_rclone_conf(confContent: String): String
    private external fun putair_fm_export_rclone_conf(): String
    private external fun putair_fm_create_folder(windowId: String, folderName: String): String
    private external fun putair_fm_rename_entry(
        windowId: String,
        oldPath: String,
        newName: String,
        isDir: Boolean
    ): String
    private external fun putair_fm_delete_entries(windowId: String, pathsJson: String): String
    private external fun putair_fm_start_transfer(
        mode: String,
        srcRemote: String,
        srcPathsJson: String,
        dstRemote: String,
        dstDirPath: String
    ): String
    private external fun putair_fm_cancel_transfer(jobId: String): Boolean
    private external fun putair_fm_get_public_link(windowId: String, itemPath: String): String
    private external fun putair_fm_empty_trash(windowId: String): String
    private external fun putair_fm_apply_proxy(proxyUrl: String): Boolean
    private external fun putair_fm_get_providers_catalog_json(searchQuery: String, category: String): String
    private external fun putair_fm_get_provider_schema_json(providerId: String, subProvider: String): String
    private external fun putair_fm_config_step(
        accountName: String,
        providerType: String,
        paramsJson: String,
        state: String,
        result: String
    ): String
    private external fun putair_fm_start_oauth_login(
        windowId: String,
        accountName: String,
        providerType: String,
        paramsJson: String
    ): String
    private external fun putair_fm_get_oauth_status_json(): String
    private external fun putair_fm_continue_oauth_step(result: String): String
    private external fun putair_fm_cancel_oauth_login(): Boolean
    private external fun putair_fm_update_oauth_client(
        windowId: String,
        accountName: String,
        providerType: String,
        clientId: String,
        clientSecret: String
    ): String

    private external fun putair_shutdown()

    /**
     * Normalizes hostnames consistently with Rust `history_db::normalize_host`
     * (lowercase, strip leading `www.`).
     */
    fun normalizeHost(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val withoutScheme = if (trimmed.contains("://")) {
            trimmed.substringAfter("://")
        } else {
            trimmed
        }
        val authority = withoutScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfter('@')
        val hostOnly = if (authority.startsWith("[")) {
            authority.substringAfter('[').substringBefore(']')
        } else {
            authority.substringBefore(':')
        }
        return hostOnly.lowercase().removePrefix("www.")
    }

    /**
     * Lock-free O(1) (<0.01ms) check backed by C++20 `std::atomic` flags updated directly by
     * Rust `UploadEngine`. Safe to call on the main thread during `onPause()` / `onStop()` /
     * `BackHandler` without acquiring any mutex or scanning upload lists.
     */
    fun hasAnyActiveUpload(): Boolean {
        if (isNativeLoaded) {
            return runCatching { putair_has_any_active_upload() }.getOrDefault(false) ||
                _webUploadActiveCount.value > 0
        }
        return _webUploadActiveCount.value > 0 ||
            _uploads.value.any { it.status == "ACTIVE" }
    }

    fun hasActiveUploadsOrSessions(): Boolean = hasAnyActiveUpload()

    /**
     * Lock-free O(1) (<0.01ms) check backed by C++20 `std::atomic` indicating whether Rust
     * currently holds a fresh OS-picked file or active upload session. Gates HTTP upload
     * observation in `shouldInterceptRequest` / `ServiceWorkerClient` with near-zero overhead.
     */
    fun hasPendingPickedFile(): Boolean {
        if (isNativeLoaded) {
            return runCatching { putair_has_pending_picked_file() }.getOrDefault(false)
        }
        return hasFreshPickedFile("")
    }

    fun activeSessionCount(): Int {
        if (isNativeLoaded) {
            return runCatching { putair_active_session_count() }.getOrDefault(0)
        }
        return _uploads.value.count { it.status == "ACTIVE" }
    }

    /**
     * Lock-free O(1) (<0.01ms) active upload count backed by C++20 `std::atomic<uint32_t>`.
     * Safe to poll from `UploadForegroundService` and `WebViewHolder` with zero mutex blocking.
     */
    fun getActiveUploadCount(): Int {
        if (isNativeLoaded) {
            return runCatching { putair_get_active_upload_count() }.getOrDefault(0).coerceAtLeast(0)
        }
        return _uploads.value.count { it.status == "ACTIVE" }
    }

    /**
     * Fetches the Rust-formatted foreground notification summary JSON containing live
     * `activeCount`, `title`, `text`, `percent`, `indeterminate`, `lastCompletedName`, and `primaryUploadId`.
     */
    fun getNotificationSummaryJson(): String {
        if (isNativeLoaded) {
            return runCatching { putair_get_notification_summary_json() }.getOrDefault("")
        }
        val active = _uploads.value.filter { it.status == "ACTIVE" }
        val lastDone = _uploads.value.firstOrNull { it.status == "COMPLETED" }?.fileName.orEmpty()
        val primary = active.firstOrNull()
        val total = active.sumOf { it.totalBytes }
        val uploaded = active.sumOf { it.uploadedBytes }.coerceAtMost(total.coerceAtLeast(0L))
        val speed = active.sumOf { it.speedBps }
        val pct = if (total > 0L) ((uploaded * 100L) / total).toInt().coerceIn(0, 100) else 0
        val title = when {
            primary == null -> "put in air"
            active.size == 1 -> "Uploading ${primary.fileName}"
            else -> "Uploading ${active.size} files — ${primary.fileName}"
        }
        val text = if (total > 0L) {
            "$pct% • ${formatBytes(uploaded)} / ${formatBytes(total)} • ${formatSpeed(speed)}"
        } else {
            "Uploading in background…"
        }
        return JSONObject()
            .put("activeCount", active.size)
            .put("title", title)
            .put("text", text)
            .put("percent", pct)
            .put("indeterminate", primary == null || total <= 0L)
            .put("lastCompletedName", lastDone)
            .put("primaryUploadId", primary?.id.orEmpty())
            .toString()
    }

    fun getNotificationSummary(): NotificationSummary {
        val raw = getNotificationSummaryJson()
        if (raw.isBlank()) return NotificationSummary()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return NotificationSummary()
        return NotificationSummary(
            activeCount = obj.optInt("activeCount", 0).coerceAtLeast(0),
            title = obj.optString("title", "put in air").ifBlank { "put in air" },
            text = obj.optString("text", "Uploading in background…"),
            percent = obj.optInt("percent", 0).coerceIn(0, 100),
            indeterminate = obj.optBoolean("indeterminate", true),
            lastCompletedName = obj.optString("lastCompletedName", ""),
            primaryUploadId = obj.optString("primaryUploadId", "")
        )
    }

    /**
     * Safe Kotlin query checking whether `webviewId` currently has an active JS-chunked
     * upload session requiring the WebView to be parked on navigation.
     * Delegates directly to Rust `putair_has_active_js_session` when native libs are loaded,
     * and also honors a fresh in-flight JS heartbeat so rapid website switches right after
     * `startUniversalUpload` dispatches on `Dispatchers.IO` never race with Rust registration.
     */
    fun isJsSessionActive(webviewId: String): Boolean {
        val clean = webviewId.trim()
        if (clean.isEmpty()) return false
        if (isNativeLoaded && runCatching { hasActiveJsSession(clean) }.getOrDefault(false)) {
            return true
        }
        val hb = webviewJsHeartbeats[clean]
        val now = System.currentTimeMillis()
        if (hb != null && hb.first > 0 && (now - hb.second) <= JS_HEARTBEAT_TTL_MS) {
            return true
        }
        return _uploads.value.any {
            it.webviewId == clean && it.status == "ACTIVE" && it.chunkCount > 1
        }
    }

    /**
     * Synchronously records in-memory that `webviewId` just accepted a chunked upload handoff
     * before the `Dispatchers.IO` FD/JNI launch finishes, eliminating any race window on rapid
     * website switches.
     */
    fun markJsSessionStarting(webviewId: String) {
        val clean = webviewId.trim()
        if (clean.isEmpty()) return
        val prevCount = webviewJsHeartbeats[clean]?.first ?: 0
        webviewJsHeartbeats[clean] = maxOf(1, prevCount) to System.currentTimeMillis()
        recomputeTotalWebActiveCount()
    }

    /**
     * Emits a synthetic JS error callback to `window.__putAirNativeCallback` when an async
     * `Dispatchers.IO` upload handoff fails to open its file descriptor or start in Rust.
     */
    fun emitSyntheticJsError(webviewId: String, requestId: String, errorMessage: String) {
        if (requestId.isBlank()) return
        val jsMsg = JSONObject()
            .put("requestId", requestId)
            .put("event", "error")
            .put("error", errorMessage.ifBlank { "Upload dispatch failed" })
            .toString()
        _jsReplayEvents.tryEmit(JsReplayEvent(webviewId, requestId, jsMsg))
    }

    /**
     * Synchronously informs Rust `UploadEngine` that `webviewId` has been parked in
     * `BackgroundUploadWebViewPool` (user switched websites/tabs) or unparked.
     * Every subsequent byte transferred for that WebView increments `bytes_uploaded_while_parked`.
     */
    fun markWebViewParked(webviewId: String, isParked: Boolean): Boolean {
        val clean = webviewId.trim()
        if (clean.isEmpty()) return false
        if (isParked) {
            parkedWebViewIdsLocal.add(clean)
        } else {
            parkedWebViewIdsLocal.remove(clean)
        }
        _parkedWebViewCount.value = parkedWebViewIdsLocal.size
        _uploads.update { list ->
            list.map { rec ->
                if (rec.webviewId == clean) rec.copy(isParked = isParked) else rec
            }
        }
        if (isNativeLoaded) {
            return runCatching { putair_mark_webview_parked(clean, isParked) == 0 }.getOrDefault(false)
        }
        return true
    }

    fun isWebViewMarkedParked(webviewId: String): Boolean {
        val clean = webviewId.trim()
        return clean.isNotEmpty() && parkedWebViewIdsLocal.contains(clean)
    }

    /**
     * Invoked from `WebViewClient.onRenderProcessGone` when Chromium's child renderer process
     * crashes or is OOM-killed. Clears stale JS heartbeat and parked state for [webviewId] and
     * notifies Rust so parked session tracking recovers cleanly without crashing the app.
     */
    fun onWebViewRenderProcessGone(webviewId: String, didCrash: Boolean): Boolean {
        val clean = webviewId.trim()
        if (clean.isEmpty()) return false
        val hadActiveSession = isJsSessionActive(clean) ||
            _uploads.value.any { it.webviewId == clean && it.status == "ACTIVE" }
        webviewJsHeartbeats.remove(clean)
        parkedWebViewIdsLocal.remove(clean)
        _parkedWebViewCount.value = parkedWebViewIdsLocal.size
        recomputeTotalWebActiveCount()
        _uploads.update { list ->
            list.map { rec ->
                if (rec.webviewId == clean) rec.copy(isParked = false) else rec
            }
        }
        Log.w(
            TAG,
            "WebView renderer gone (webviewId=$clean, cause=${if (didCrash) "CRASH" else "OOM_OR_SYSTEM_KILL"}, hadActiveSession=$hadActiveSession)"
        )
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_mark_webview_parked(clean, false) }
                runCatching { putair_notify_session_heartbeat(clean, "", 0) }
                refreshHistoryFromNative()
            }
        }
        return hadActiveSession
    }

    /**
     * Synchronously informs Rust `UploadEngine` whether the Android display is locked/off so
     * Rust tracks verifiable `bytes_uploaded_while_screen_off` across all active sessions.
     */
    fun setScreenOffState(isOff: Boolean): Boolean {
        _screenIsOff.value = isOff
        _uploads.update { list ->
            list.map { rec ->
                if (rec.status == "ACTIVE") rec.copy(isScreenOff = isOff) else rec
            }
        }
        if (isNativeLoaded) {
            return runCatching { putair_set_screen_off(isOff) == 0 }.getOrDefault(false)
        }
        return true
    }

    /**
     * Fetches the live Rust background-transfer proof snapshot (`putair_get_background_proof_json`),
     * proving parked WebViews and Rust streams continue advancing bytes after switching websites
     * or while the Android screen is turned off and locked.
     */
    fun getBackgroundProofSnapshot(): BackgroundProofSnapshot {
        if (isNativeLoaded) {
            val raw = runCatching { putair_get_background_proof_json() }.getOrDefault("")
            parseBackgroundProofSnapshot(raw)?.let { return it }
        }
        val active = _uploads.value.filter { it.status == "ACTIVE" }
        val parkedIds = parkedWebViewIdsLocal.toList().sorted()
        val sessions = active.map { rec ->
            val parked = rec.isParked || (rec.webviewId.isNotEmpty() && parkedWebViewIdsLocal.contains(rec.webviewId))
            BackgroundSessionProof(
                uploadId = rec.id,
                webviewId = rec.webviewId,
                isParked = parked,
                uploadedBytes = rec.uploadedBytes,
                totalBytes = rec.totalBytes,
                bytesUploadedWhileParked = rec.bytesUploadedWhileParked,
                bytesUploadedWhileScreenOff = rec.bytesUploadedWhileScreenOff,
                lastChunkTimestampMs = rec.lastChunkTimestampMs,
                chunkCount = rec.chunkCount
            )
        }
        return BackgroundProofSnapshot(
            parkedWebViewIds = parkedIds,
            parkedWebViewCount = parkedIds.size,
            activeSessionCount = active.size,
            activeParkedSessionCount = sessions.count { it.isParked },
            totalBytesUploadedWhileParked = _uploads.value.sumOf { it.bytesUploadedWhileParked },
            screenIsOff = _screenIsOff.value,
            totalBytesUploadedWhileScreenOff = _uploads.value.sumOf { it.bytesUploadedWhileScreenOff },
            lastChunkTimestampMs = _uploads.value.maxOfOrNull { it.lastChunkTimestampMs } ?: 0L,
            sessions = sessions
        )
    }

    /**
     * Forwards JS chunk session heartbeat from `universal_upload_hook.js` to both
     * the reactive foreground-service state and Rust `UploadEngine::notify_web_heartbeat`.
     */
    fun onWebUploadHeartbeat(webviewId: String, sessionId: String, activeCount: Int) {
        val cleanWvid = webviewId.trim()
        val clamped = activeCount.coerceAtLeast(0)
        if (cleanWvid.isNotEmpty()) {
            if (clamped > 0) {
                webviewJsHeartbeats[cleanWvid] = clamped to System.currentTimeMillis()
            } else {
                webviewJsHeartbeats.remove(cleanWvid)
            }
        }
        recomputeTotalWebActiveCount()

        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_notify_session_heartbeat(cleanWvid, sessionId, clamped) }
            }
        } else if (clamped == 0 && cleanWvid.isNotEmpty()) {
            val hasRemaining = _uploads.value.any {
                it.webviewId == cleanWvid && it.status == "ACTIVE"
            }
            if (!hasRemaining) {
                _webviewSessionDoneEvents.tryEmit(cleanWvid)
            }
        }
    }

    /**
     * Native parking safety net triggered from `WebViewClient.shouldInterceptRequest` when an
     * isolated WebWorker posts directly to a known cloud storage host after a recent file pick.
     * Guarantees `isJsSessionActive(webviewId) == true` so switching websites parks the WebView.
     */
    fun onNativeUploadHeartbeat(webviewId: String) {
        val cleanWvid = webviewId.trim()
        if (cleanWvid.isEmpty()) return
        markJsSessionStarting(cleanWvid)
        onWebUploadHeartbeat(cleanWvid, "native_worker", 1)
    }

    private fun recomputeTotalWebActiveCount() {
        val now = System.currentTimeMillis()
        var total = 0
        val iter = webviewJsHeartbeats.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.second > JS_HEARTBEAT_TTL_MS) {
                iter.remove()
            } else {
                total += entry.value.first
            }
        }
        _webUploadActiveCount.value = total
    }

    /**
     * Loads `libputair_rust.so` strictly before `libputair_cpp.so`, invokes the real
     * JNI `nativePing()` handshake to verify symbol binding, and initializes the Rust core.
     * Any `UnsatisfiedLinkError` or other `Throwable` is preserved verbatim in `lastLoadError`.
     */
    fun initOnIo(context: Context) {
        synchronized(initLock) {
            if (isNativeLoaded) return
            appContext = context.applicationContext
            previewPrefs = context.applicationContext.getSharedPreferences(
                PREFS_PREVIEW_FALLBACK,
                Context.MODE_PRIVATE
            )

            val adblockDir = File(context.filesDir, "adblock").apply { mkdirs() }
            extractBundledAdblockAssets(context, adblockDir)
            val dbPath = File(context.filesDir, "putair_history.sqlite").absolutePath

            initAttempted = true

            val missingReason = detectMissingNativeLibraryReason(context, "libputair_rust.so")
            if (missingReason != null) {
                isNativeLoaded = false
                nativeVersionInfo = null
                lastLoadError = missingReason
                hydratePreviewFallbacks()
                Log.w(TAG, missingReason)
                return
            }

            try {
                // Strict dependency load order: Rust core first, then C++20 JNI bridge
                System.loadLibrary("putair_rust")
                System.loadLibrary("putair_cpp")

                val pingResponse = nativePing()
                if (pingResponse.isBlank() || pingResponse.startsWith("ERROR:")) {
                    isNativeLoaded = false
                    nativeVersionInfo = null
                    lastLoadError = "JNI handshake failed: $pingResponse"
                    hydratePreviewFallbacks()
                    Log.e(TAG, lastLoadError!!)
                    return
                }

                val rc = putair_init(dbPath, adblockDir.absolutePath)
                if (rc != 0) {
                    isNativeLoaded = false
                    nativeVersionInfo = pingResponse
                    lastLoadError = "putair_init returned error code $rc (ping=$pingResponse)"
                    hydratePreviewFallbacks()
                    Log.e(TAG, lastLoadError!!)
                    return
                }

                nativeVersionInfo = pingResponse
                lastLoadError = null
                isNativeLoaded = true
                // Restore Tor before anything in the native core reaches the network.
                if (_torEnabled.value) putair_set_tor_mode(true, "127.0.0.1", 9050)
                Log.i(TAG, "Native bridge verified: $pingResponse")

                hydrateSiteAdblockFromNative()
                refreshFavoritesFromNative()
                refreshHistoryFromNative()
                putair_update_adblock_lists(false)
            } catch (err: Throwable) {
                isNativeLoaded = false
                nativeVersionInfo = null
                val causeSuffix = err.cause?.let { " | cause=${it.javaClass.simpleName}: ${it.message}" }.orEmpty()
                lastLoadError = "${err.javaClass.simpleName}: ${err.message ?: "unknown linker failure"}$causeSuffix"
                hydratePreviewFallbacks()
                Log.e(TAG, "Native JNI load/bind failed: $lastLoadError", err)
            }
        }
    }

    private fun detectMissingNativeLibraryReason(context: Context, libName: String): String? {
        val appInfo = context.applicationInfo
        val nativeDir = appInfo.nativeLibraryDir
        if (!nativeDir.isNullOrEmpty() && File(nativeDir, libName).exists()) {
            return null
        }

        val apkPaths = buildList {
            if (!appInfo.sourceDir.isNullOrEmpty()) add(appInfo.sourceDir)
            appInfo.splitSourceDirs?.forEach { if (!it.isNullOrEmpty()) add(it) }
        }
        val bundledAbis = LinkedHashSet<String>()
        for (apkPath in apkPaths) {
            runCatching {
                ZipFile(apkPath).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (name.startsWith("lib/") && name.endsWith("/$libName")) {
                            val abi = name.removePrefix("lib/").substringBefore('/')
                            if (abi.isNotEmpty()) bundledAbis.add(abi)
                        }
                    }
                }
            }
        }

        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        if (bundledAbis.any { it in supportedAbis }) {
            return null
        }

        return if (bundledAbis.isEmpty()) {
            "$libName not bundled in this APK (device ABIs: ${supportedAbis.joinToString()}). Build via .github/workflows/android-build.yml or build_native.ps1 (cargo-ndk + NDK CMake)."
        } else {
            "ABI mismatch: $libName is bundled for [${bundledAbis.joinToString()}], but device requires [${supportedAbis.joinToString()}]."
        }
    }

    fun verifyNativeBridge(context: Context? = null): NativeBridgeStatus {
        val ctx = context ?: appContext
        if (!isNativeLoaded && ctx != null) {
            initOnIo(ctx)
        }
        if (!isNativeLoaded) {
            val detail = lastLoadError
                ?: if (!initAttempted) {
                    "Native bridge not initialized yet."
                } else {
                    "Native libraries failed to load (unknown error)."
                }
            return NativeBridgeStatus(
                isBound = false,
                versionSummary = nativeVersionInfo,
                errorDetail = detail
            )
        }

        return try {
            val livePing = nativePing()
            if (livePing.isBlank() || livePing.startsWith("ERROR:")) {
                val errMsg = "nativePing() handshake returned invalid response: $livePing"
                lastLoadError = errMsg
                NativeBridgeStatus(isBound = false, versionSummary = null, errorDetail = errMsg)
            } else {
                nativeVersionInfo = livePing
                lastLoadError = null
                NativeBridgeStatus(isBound = true, versionSummary = livePing, errorDetail = null)
            }
        } catch (err: Throwable) {
            val errMsg = "${err.javaClass.simpleName}: ${err.message ?: "nativePing() invocation failed"}"
            isNativeLoaded = false
            lastLoadError = errMsg
            Log.e(TAG, "Live nativePing() verification failed: $errMsg", err)
            NativeBridgeStatus(isBound = false, versionSummary = null, errorDetail = errMsg)
        }
    }

    private fun extractBundledAdblockAssets(context: Context, targetDir: File) {
        val bundled = listOf(
            "easylist.txt", "easyprivacy.txt", "ublock_filters.txt",
            "brave_unbreak.txt", "peter_lowe.txt", "fanboy_annoyances.txt", "resources.json"
        )
        for (name in bundled) {
            val dst = File(targetDir, name)
            if (!dst.exists() || dst.length() == 0L) {
                runCatching {
                    context.assets.open("adblock/$name").use { input ->
                        dst.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Persistent Per-Site AdBlock Toggle (NEVER resets on reload/restart)
    // -------------------------------------------------------------------------
    fun setSiteAdblock(rawHostOrUrl: String, enabled: Boolean) {
        val host = normalizeHost(rawHostOrUrl)
        if (host.isEmpty()) return
        siteAdblockCache[host] = enabled
        _siteAdblockVersion.update { it + 1 }

        if (isNativeLoaded) {
            scope.launch { putair_set_site_adblock(host, enabled) }
        } else {
            persistPreviewSiteAdblock()
        }
    }

    fun isSiteAdblockEnabled(rawHostOrUrl: String): Boolean {
        val host = normalizeHost(rawHostOrUrl)
        if (host.isEmpty()) return true
        siteAdblockCache[host]?.let { return it }
        if (isNativeLoaded) {
            val persisted = putair_is_site_adblock_enabled(host)
            siteAdblockCache[host] = persisted
            return persisted
        }
        return true
    }

    private fun hydrateSiteAdblockFromNative() {
        val raw = runCatching { putair_get_all_site_adblock_json() }.getOrDefault("{}")
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val host = keys.next()
            siteAdblockCache[host] = obj.optBoolean(host, true)
        }
        _siteAdblockVersion.update { it + 1 }
    }

    // -------------------------------------------------------------------------
    // Persistent Browser Home Screen Favorites + Tor-Aware Favicon Fetch
    // -------------------------------------------------------------------------
    fun upsertFavorite(
        title: String,
        url: String,
        id: String = "",
        iconPath: String = "",
        position: Int = -1
    ): FavoriteSite {
        val cleanTitle = title.trim().ifEmpty { normalizeHost(url).ifEmpty { "Site" } }
        val cleanUrl = sanitizeBrowserUrl(url)

        if (isNativeLoaded) {
            val raw = putair_upsert_favorite(id, cleanTitle, cleanUrl, iconPath, position)
            val parsed = parseSingleFavorite(raw) ?: FavoriteSite(
                id = id.ifEmpty { UUID.randomUUID().toString() },
                title = cleanTitle,
                url = cleanUrl,
                iconPath = iconPath,
                position = if (position < 0) _favorites.value.size else position
            )
            refreshFavoritesFromNative()
            return parsed
        } else {
            val finalId = id.ifEmpty { UUID.randomUUID().toString() }
            val existing = _favorites.value
            val resolvedPos = if (position >= 0) position else (existing.maxOfOrNull { it.position } ?: -1) + 1
            val item = FavoriteSite(
                id = finalId,
                title = cleanTitle,
                url = cleanUrl,
                iconPath = iconPath.ifEmpty { existing.firstOrNull { it.id == finalId }?.iconPath.orEmpty() },
                position = resolvedPos
            )
            _favorites.update { list ->
                val idx = list.indexOfFirst { it.id == finalId }
                if (idx >= 0) list.toMutableList().apply { set(idx, item) }
                else list + item
            }
            persistPreviewFavorites()
            return item
        }
    }

    fun deleteFavorite(id: String) {
        if (isNativeLoaded) {
            scope.launch {
                putair_delete_favorite(id)
                refreshFavoritesFromNative()
            }
        } else {
            _favorites.update { list -> list.filterNot { it.id == id } }
            persistPreviewFavorites()
        }
    }

    fun updateFavoriteIconLocal(favoriteId: String, iconPath: String) {
        val current = _favorites.value.firstOrNull { it.id == favoriteId } ?: return
        upsertFavorite(
            title = current.title,
            url = current.url,
            id = current.id,
            iconPath = iconPath,
            position = current.position
        )
    }

    fun fetchFaviconAsync(context: Context, favoriteId: String, pageUrl: String) {
        val destFile = FaviconCache.fileForUrl(context, pageUrl)
        if (destFile.exists() && destFile.length() >= 32L) {
            updateFavoriteIconLocal(favoriteId, destFile.absolutePath)
            return
        }
        if (isNativeLoaded) {
            scope.launch {
                putair_fetch_favicon_async(favoriteId, pageUrl, destFile.absolutePath)
            }
        } else {
            scope.launch {
                val saved = FaviconCache.fetchPreviewFavicon(context, pageUrl, destFile)
                if (saved != null) {
                    updateFavoriteIconLocal(favoriteId, saved)
                }
            }
        }
    }

    fun refreshFavoritesFromNative() {
        if (!isNativeLoaded) return
        val raw = putair_get_favorites_json()
        _favorites.value = parseFavoritesArray(raw)
    }

    // -------------------------------------------------------------------------
    // Uploads & AdBlock
    // -------------------------------------------------------------------------
    fun startUpload(requestJson: String, pfd: ParcelFileDescriptor): String? {
        if (!isNativeLoaded) {
            runCatching { pfd.close() }
            val parsed = runCatching { JSONObject(requestJson) }.getOrNull() ?: return null
            val wvid = parsed.optString("webview_id")
            val sessionKey = parsed.optString("parent_session_id")
                .ifEmpty { parsed.optString("aggregation_key") }
            val existing = if (sessionKey.isNotEmpty()) {
                _uploads.value.firstOrNull {
                    it.parentSessionId == sessionKey && (wvid.isEmpty() || it.webviewId == wvid)
                }
            } else null

            val total = parsed.optLong(
                "expected_total_bytes",
                parsed.optLong("parent_total_bytes", parsed.optLong("file_size_bytes", 0L))
            )
            if (existing != null) {
                val merged = existing.copy(
                    chunkCount = existing.chunkCount + 1,
                    totalBytes = maxOf(existing.totalBytes, total),
                    updatedAtMs = System.currentTimeMillis()
                )
                _uploads.update { list -> list.map { if (it.id == existing.id) merged else it } }
                return existing.id
            }

            val previewId = "preview_${System.currentTimeMillis()}"
            val route = if (parsed.optString("target_url").contains(".onion", ignoreCase = true)) {
                "Tor .onion"
            } else if (_torEnabled.value) {
                "Tor"
            } else {
                "Direct"
            }
            val displayName = parsed.optString("real_file_name")
                .ifEmpty { parsed.optString("file_name", "upload.bin") }
            val reason = lastLoadError ?: "Native libputair_rust.so / libputair_cpp.so not loaded."
            val rec = UploadRecord(
                id = previewId,
                requestId = parsed.optString("request_id"),
                webviewId = wvid,
                parentSessionId = sessionKey,
                fileName = displayName,
                targetUrl = parsed.optString("target_url"),
                httpMethod = parsed.optString("method", "POST"),
                status = "PAUSED",
                routeBadge = route,
                totalBytes = total,
                lastError = reason,
                autofixLog = listOf("Native upload unavailable: $reason"),
                updatedAtMs = System.currentTimeMillis()
            )
            _uploads.update { listOf(rec) + it }
            return previewId
        }

        val detachedFd = pfd.detachFd()
        val respRaw = putair_start_upload(requestJson, detachedFd)
        val obj = runCatching { JSONObject(respRaw) }.getOrNull()
        val uploadId = obj?.optString("upload_id")?.takeIf { it.isNotEmpty() }
        if (uploadId != null && uploadId != "passthrough") {
            scope.launch { refreshHistoryFromNative() }
        }
        return uploadId
    }

    /**
     * Ingests real-time incremental `deltaBytes` from observed browser XHR/Fetch uploads
     * (Mode B: Mega.nz `*.userstorage.mega.co.nz` encrypted chunks, SpaceByte S3/R2 `PUT`s,
     * Proton Drive, presigned cloud portals) into Rust `UploadEngine::report_external_upload_progress`.
     * Strictly keyed by `(webviewId, pickedFileId)` so 1 picked file produces exactly 1 card.
     */
    fun reportExternalUploadProgress(
        webviewId: String,
        pickedFileId: String,
        fileName: String,
        targetUrl: String,
        deltaBytes: Long,
        bodySize: Long,
        expectedTotalBytes: Long,
        isSingleShot: Boolean,
        isDone: Boolean,
        isFailed: Boolean = false
    ): String? {
        val cleanWvid = webviewId.trim()
        val latestMeta = getLatestPickedFileMeta(cleanWvid)
        val resolvedPicked = pickedFileId.trim().ifBlank {
            latestMeta?.id.orEmpty()
        }
        val resolvedName = fileName.trim().ifBlank {
            latestMeta?.name.orEmpty().ifBlank { "upload.bin" }
        }
        val safeDelta = deltaBytes.coerceAtLeast(0L)
        val safeBody = bodySize.coerceAtLeast(0L)
        val pickedSize = latestMeta?.sizeBytes ?: 0L
        val safeExpectedTotal = maxOf(expectedTotalBytes.coerceAtLeast(0L), pickedSize, safeBody, safeDelta)
        val now = System.currentTimeMillis()
        val logKey = "${cleanWvid}_${resolvedPicked.ifBlank { resolvedName }}"

        if (!isNativeLoaded) {
            if (resolvedPicked.isEmpty() && safeExpectedTotal < 65_536L) {
                return null
            }
            if (cleanWvid.isNotEmpty() && !isDone && !isFailed) {
                val prevCount = webviewJsHeartbeats[cleanWvid]?.first ?: 0
                webviewJsHeartbeats[cleanWvid] = maxOf(1, prevCount) to now
                recomputeTotalWebActiveCount()
            }
            val sessKey = if (resolvedPicked.isNotEmpty()) "ext::$resolvedPicked" else ""
            val existing = _uploads.value.firstOrNull { rec ->
                rec.status != "CANCELLED" && (
                    (sessKey.isNotEmpty() && rec.parentSessionId == sessKey) ||
                        (cleanWvid.isNotEmpty() && rec.webviewId == cleanWvid &&
                            resolvedName.isNotBlank() && rec.fileName.equals(resolvedName, ignoreCase = true))
                    )
            }
            val prevUploaded = existing?.uploadedBytes ?: 0L
            val accumulated = prevUploaded + safeDelta
            val mergedTotal = maxOf(existing?.totalBytes ?: 0L, safeExpectedTotal, accumulated)
            val completedNow = !isFailed && isDone && (
                isSingleShot || mergedTotal == 0L || accumulated >= (mergedTotal * 99L) / 100L
                )
            val finalStatus = when {
                isFailed -> "FAILED"
                completedNow -> "COMPLETED"
                else -> "ACTIVE"
            }
            val finalUploaded = if (completedNow) mergedTotal else accumulated.coerceAtMost(mergedTotal)
            if (existing != null) {
                val updated = existing.copy(
                    status = finalStatus,
                    uploadedBytes = finalUploaded,
                    totalBytes = mergedTotal,
                    chunkCount = existing.chunkCount + if (safeDelta > 0L) 1 else 0,
                    speedBps = if (completedNow || isFailed) 0L else existing.speedBps,
                    etaSeconds = if (completedNow || isFailed) 0L else existing.etaSeconds,
                    lastChunkTimestampMs = now,
                    updatedAtMs = now
                )
                _uploads.update { list -> list.map { if (it.id == existing.id) updated else it } }
                if ((completedNow || isFailed) && cleanWvid.isNotEmpty()) {
                    lastExternalProgressLogMs.remove(logKey)
                    webviewJsHeartbeats.remove(cleanWvid)
                    recomputeTotalWebActiveCount()
                    _webviewSessionDoneEvents.tryEmit(cleanWvid)
                    Log.i(
                        "PutAirUpload",
                        "upload_completed id=${existing.id} wvid=$cleanWvid status=$finalStatus uploaded=$finalUploaded total=$mergedTotal"
                    )
                }
                return existing.id
            }
            val previewId = "ext_${UUID.randomUUID().toString().take(8)}"
            val route = if (targetUrl.contains(".onion", ignoreCase = true)) {
                "Tor .onion"
            } else if (_torEnabled.value) {
                "Tor"
            } else {
                "Direct"
            }
            val rec = UploadRecord(
                id = previewId,
                requestId = sessKey,
                webviewId = cleanWvid,
                parentSessionId = sessKey,
                fileName = resolvedName,
                targetUrl = targetUrl,
                httpMethod = "PUT",
                status = finalStatus,
                routeBadge = route,
                totalBytes = mergedTotal,
                uploadedBytes = finalUploaded,
                lastChunkTimestampMs = now,
                updatedAtMs = now
            )
            _uploads.update { listOf(rec) + it }
            if (completedNow || isFailed) {
                lastExternalProgressLogMs.remove(logKey)
                Log.i(
                    "PutAirUpload",
                    "upload_completed id=$previewId wvid=$cleanWvid status=$finalStatus uploaded=$finalUploaded total=$mergedTotal"
                )
            }
            return previewId
        }

        val respRaw = runCatching {
            putair_report_external_upload_progress(
                cleanWvid,
                resolvedPicked,
                resolvedName,
                targetUrl,
                safeDelta,
                safeBody,
                safeExpectedTotal,
                isSingleShot,
                isDone,
                isFailed
            )
        }.getOrDefault("")
        val obj = runCatching { JSONObject(respRaw) }.getOrNull()
        val uploadId = obj?.optString("upload_id")?.takeIf { it.isNotEmpty() }
        val status = obj?.optString("status").orEmpty()
        if (uploadId != null) {
            if (cleanWvid.isNotEmpty() && !isDone && !isFailed) {
                val prevCount = webviewJsHeartbeats[cleanWvid]?.first ?: 0
                webviewJsHeartbeats[cleanWvid] = maxOf(1, prevCount) to now
                recomputeTotalWebActiveCount()
            }
            val prevLog = lastExternalProgressLogMs[logKey] ?: 0L
            if (!isDone && !isFailed && (prevLog == 0L || (now - prevLog) >= 2_000L)) {
                lastExternalProgressLogMs[logKey] = now
                Log.i(
                    "PutAirUpload",
                    "external_progress wvid=$cleanWvid pickedFileId=$resolvedPicked name=$resolvedName delta=$safeDelta body=$safeBody expected=$safeExpectedTotal singleShot=$isSingleShot"
                )
            }
            val isNewCard = _uploads.value.none { it.id == uploadId }
            if (isNewCard || isDone || isFailed || status == "COMPLETED" || status == "FAILED") {
                scope.launch { refreshHistoryFromNative() }
            }
            if (status == "COMPLETED" || status == "FAILED") {
                lastExternalProgressLogMs.remove(logKey)
                Log.i(
                    "PutAirUpload",
                    "upload_completed id=$uploadId wvid=$cleanWvid status=$status uploaded=${obj?.optLong("uploaded_bytes", 0L)} total=${obj?.optLong("total_bytes", safeExpectedTotal)}"
                )
            }
        }
        return uploadId
    }

    /**
     * Thin JNI pass-through forwarding raw HTTP `POST`/`PUT`/`PATCH` request metadata observed
     * from `WebViewClient.shouldInterceptRequest` or `ServiceWorkerClient.shouldInterceptRequest`
     * straight into Rust `putair_observe_http_upload`.
     *
     * ALL URL/host/header classification, thumbnail/analytics filtering, TUS `Upload-Offset` /
     * `Content-Range` parsing, omitted `Content-Length` handling, and `(webview_id, picked_file_id)`
     * 1-file deduplication execute exclusively inside Rust (`rust_core/src/upload_engine.rs`).
     */
    fun observeHttpUpload(
        webviewId: String,
        method: String,
        url: String,
        contentLength: Long,
        contentType: String,
        contentRange: String,
        uploadOffset: Long
    ): String? {
        val cleanWvid = webviewId.trim()
        if (url.isBlank()) return null
        val cleanMethod = method.trim().ifBlank { "POST" }.uppercase()
        val now = System.currentTimeMillis()

        if (!isNativeLoaded) {
            val meta = getLatestPickedFileMeta(cleanWvid) ?: return null
            val sessKey = "ext::${meta.id}"
            val existing = _uploads.value.firstOrNull { rec ->
                rec.status != "CANCELLED" && rec.parentSessionId == sessKey
            }
            val parsedRange = parseContentRangePreview(contentRange)
            val safeLen = contentLength.coerceAtLeast(0L)
            val safeOffset = uploadOffset.coerceAtLeast(0L)
            val total = maxOf(existing?.totalBytes ?: 0L, meta.sizeBytes, parsedRange?.third ?: 0L, safeLen)
            val monotonicUploaded = maxOf(
                existing?.uploadedBytes ?: 0L,
                parsedRange?.first ?: 0L,
                safeOffset
            ).coerceAtMost(total)
            if (cleanWvid.isNotEmpty()) {
                markJsSessionStarting(cleanWvid)
            }
            if (existing != null) {
                val updated = existing.copy(
                    status = if (existing.status == "COMPLETED") existing.status else "ACTIVE",
                    totalBytes = total,
                    uploadedBytes = monotonicUploaded,
                    lastChunkTimestampMs = now,
                    updatedAtMs = now
                )
                _uploads.update { list -> list.map { if (it.id == existing.id) updated else it } }
                return existing.id
            }
            val previewId = "obs_${UUID.randomUUID().toString().take(8)}"
            val route = if (url.contains(".onion", ignoreCase = true)) {
                "Tor .onion"
            } else if (_torEnabled.value) {
                "Tor"
            } else {
                "Direct"
            }
            val rec = UploadRecord(
                id = previewId,
                requestId = sessKey,
                webviewId = cleanWvid,
                parentSessionId = sessKey,
                fileName = meta.name.ifBlank { "upload.bin" },
                targetUrl = url,
                httpMethod = cleanMethod,
                status = "ACTIVE",
                routeBadge = route,
                totalBytes = total,
                uploadedBytes = monotonicUploaded,
                lastChunkTimestampMs = now,
                updatedAtMs = now
            )
            _uploads.update { listOf(rec) + it }
            return previewId
        }

        val respRaw = runCatching {
            putair_observe_http_upload(
                cleanWvid,
                cleanMethod,
                url,
                contentLength,
                contentType,
                contentRange,
                uploadOffset
            )
        }.getOrDefault("")
        val obj = runCatching { JSONObject(respRaw) }.getOrNull() ?: return null
        if (obj.optBoolean("ignored", false)) {
            return null
        }
        val uploadId = obj.optString("upload_id").takeIf { it.isNotEmpty() } ?: return null
        val ownerWvid = cleanWvid.ifEmpty {
            _uploads.value.firstOrNull { it.id == uploadId }?.webviewId.orEmpty()
        }
        if (ownerWvid.isNotEmpty()) {
            markJsSessionStarting(ownerWvid)
        }
        val logKey = ownerWvid.ifEmpty { uploadId }
        val prevLog = lastNativeObservedLogMs[logKey] ?: 0L
        if (prevLog == 0L || (now - prevLog) >= 2_000L) {
            lastNativeObservedLogMs[logKey] = now
            Log.i(
                "PutAirUpload",
                "native_observed id=$uploadId wvid=${ownerWvid.ifEmpty { "sw" }} method=$cleanMethod len=$contentLength offset=$uploadOffset range=${contentRange.ifBlank { "-" }} url=${url.take(120)}"
            )
        }
        val isNewCard = _uploads.value.none { it.id == uploadId }
        if (isNewCard) {
            scope.launch { refreshHistoryFromNative() }
        }
        return uploadId
    }

    fun onNativeUploadRequestObserved(
        webviewId: String,
        url: String,
        method: String,
        contentLength: Long,
        contentRange: String
    ): String? = observeHttpUpload(
        webviewId = webviewId,
        method = method,
        url = url,
        contentLength = contentLength,
        contentType = "",
        contentRange = contentRange,
        uploadOffset = -1L
    )

    private fun parseContentRangePreview(raw: String): Triple<Long, Long, Long>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val afterSpace = trimmed.substringAfter(' ', trimmed).trim()
        val parts = afterSpace.split('/')
        if (parts.size != 2) return null
        val total = parts[1].trim().toLongOrNull() ?: 0L
        val bounds = parts[0].trim().split('-')
        if (bounds.size != 2) return null
        val start = bounds[0].trim().toLongOrNull() ?: return null
        val end = bounds[1].trim().toLongOrNull() ?: return null
        return Triple(start, end, total)
    }

    /**
     * Registers OS-picked file metadata (`ContentResolver` display name, size, and unique
     * `pickedFileId`) in Rust `UploadEngine` so detached `<input type="file">` uploads
     * (SpaceByte, Mega.nz) strictly bind to 1 card and always resolve real filename + size.
     * Safe to call from `Dispatchers.IO`.
     */
    fun registerPickedFile(
        webviewId: String,
        pickedFileId: String,
        fileName: String,
        fileSizeBytes: Long
    ) {
        val cleanWvid = webviewId.trim()
        if (cleanWvid.isEmpty()) return
        val cleanPid = pickedFileId.trim().ifEmpty { UUID.randomUUID().toString() }
        val cleanName = fileName.trim()
        val safeSize = fileSizeBytes.coerceAtLeast(0L)
        if (cleanName.isEmpty() && safeSize <= 0L) return
        val now = System.currentTimeMillis()
        val meta = PickedFileMeta(
            id = cleanPid,
            name = cleanName,
            sizeBytes = safeSize,
            timestampMs = now
        )
        pickedFilesByWebView[cleanWvid] = meta
        if (isNativeLoaded) {
            runCatching { putair_register_picked_file(cleanWvid, cleanPid, cleanName, safeSize) }
        }
    }

    /**
     * Immediately clears any pending picked file bound to [webviewId] in both Kotlin and Rust
     * (e.g., on cross-origin navigation when no upload is active, or on upload completion).
     */
    fun clearPickedFile(webviewId: String) {
        val cleanWvid = webviewId.trim()
        if (cleanWvid.isEmpty()) return
        pickedFilesByWebView.remove(cleanWvid)
        if (isNativeLoaded) {
            runCatching { putair_clear_picked_file(cleanWvid) }
        }
    }

    /**
     * Records the current normalized host for [webviewId] in Rust so Gate 4 rejects any
     * cross-origin requests if the tab navigates away from the file-picker origin host.
     */
    fun setWebViewHost(webviewId: String, hostOrUrl: String) {
        val cleanWvid = webviewId.trim()
        val host = normalizeHost(hostOrUrl)
        if (cleanWvid.isEmpty() || host.isEmpty()) return
        if (isNativeLoaded) {
            runCatching { putair_set_webview_host(cleanWvid, host) }
        }
    }

    fun getLatestPickedFileMeta(webviewId: String): PickedFileMeta? {
        val cleanWvid = webviewId.trim()
        if (cleanWvid.isEmpty()) return null
        val entry = pickedFilesByWebView[cleanWvid] ?: return null
        val now = System.currentTimeMillis()
        return if ((now - entry.timestampMs) <= 3L * 60L * 1000L) {
            entry
        } else {
            pickedFilesByWebView.remove(cleanWvid, entry)
            null
        }
    }

    fun hasFreshPickedFile(webviewId: String, maxAgeMs: Long = 3L * 60L * 1000L): Boolean {
        val meta = getLatestPickedFileMeta(webviewId) ?: return false
        return (System.currentTimeMillis() - meta.timestampMs) <= maxAgeMs
    }

    /**
     * Authoritative per-WebView gate for `WebViewClient.shouldInterceptRequest`.
     * Fast-rejects globally via C++20 lock-free atomic when zero picked files exist anywhere,
     * then queries Rust `putair_has_pending_picked_file_for_webview(webviewId)` for exact
     * per-WebView ownership so other tabs (e.g. DuckDuckGo) NEVER invoke `observeHttpUpload`.
     */
    fun hasPendingPickedFileForWebView(webviewId: String): Boolean {
        val cleanWvid = webviewId.trim()
        if (cleanWvid.isEmpty()) return false
        if (isNativeLoaded) {
            if (!hasPendingPickedFile()) return false
            return runCatching { putair_has_pending_picked_file_for_webview(cleanWvid) }
                .getOrDefault(false)
        }
        return hasFreshPickedFile(cleanWvid)
    }

    fun hasPickedFile(webviewId: String): Boolean = hasPendingPickedFileForWebView(webviewId)

    fun getLatestPickedFile(webviewId: String): Pair<String, Long>? {
        val meta = getLatestPickedFileMeta(webviewId) ?: return null
        return meta.name to meta.sizeBytes
    }

    fun pauseUpload(uploadId: String) {
        updateLocalStatus(uploadId, "PAUSED")
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_pause_resume_cancel(uploadId, ACTION_PAUSE) }
                refreshHistoryFromNative()
            }
        }
    }

    /**
     * Gracefully pauses all ACTIVE uploads and persists their byte offsets to Rust SQLite WAL.
     * Invoked by Android 17 `UploadForegroundService.onTimeout(...)` so the service can stop
     * cleanly without throwing `ForegroundServiceDidNotStopInTimeException`.
     */
    fun pauseAllActiveUploads() {
        val activeIds = _uploads.value
            .filter { it.status == "ACTIVE" }
            .map { it.id }
        if (activeIds.isEmpty()) return
        for (id in activeIds) {
            updateLocalStatus(id, "PAUSED")
        }
        if (isNativeLoaded) {
            for (id in activeIds) {
                runCatching { putair_pause_resume_cancel(id, ACTION_PAUSE) }
            }
            scope.launch { refreshHistoryFromNative() }
        }
    }

    fun resumeUpload(uploadId: String) {
        updateLocalStatus(uploadId, "ACTIVE")
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_pause_resume_cancel(uploadId, ACTION_RESUME) }
                refreshHistoryFromNative()
            }
        }
    }

    fun cancelUpload(uploadId: String) {
        val targetWvid = _uploads.value.firstOrNull { it.id == uploadId }?.webviewId.orEmpty()
        _uploads.update { list -> list.filterNot { it.id == uploadId } }
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_pause_resume_cancel(uploadId, ACTION_CANCEL) }
                refreshHistoryFromNative()
            }
        } else if (targetWvid.isNotEmpty() && !isJsSessionActive(targetWvid)) {
            _webviewSessionDoneEvents.tryEmit(targetWvid)
        }
    }

    /**
     * Synchronously cancels any active native session and deletes its SQLite row.
     * Must be invoked from a background thread (e.g., Diagnostics proof test cleanup).
     */
    fun cancelAndDeleteSync(uploadId: String) {
        if (uploadId.isBlank()) return
        _uploads.update { list -> list.filterNot { it.id == uploadId } }
        if (isNativeLoaded) {
            runCatching { putair_delete_history(uploadId) }
        }
    }

    fun resumeAfterCaptcha(uploadId: String, freshCookies: String) {
        _activeCaptcha.value = null
        updateLocalStatus(uploadId, "ACTIVE")
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_resume_after_captcha(uploadId, freshCookies) }
                refreshHistoryFromNative()
            }
        }
    }

    fun dismissCaptchaBanner() {
        _activeCaptcha.value = null
    }

    fun setTorMode(enabled: Boolean, socksHost: String = "127.0.0.1", socksPort: Int = 9050) {
        appContext?.getSharedPreferences(NETWORK_PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_TOR_ENABLED, enabled)?.apply()
        _torEnabled.value = enabled
        if (isNativeLoaded) {
            scope.launch { putair_set_tor_mode(enabled, socksHost, socksPort) }
        }
    }

    fun deleteHistory(uploadId: String) {
        _uploads.update { list -> list.filterNot { it.id == uploadId } }
        if (isNativeLoaded) {
            scope.launch {
                runCatching { putair_delete_history(uploadId) }
                refreshHistoryFromNative()
            }
        }
    }

    fun clearCompletedHistory() {
        val completedIds = _uploads.value
            .filter { it.status == "COMPLETED" }
            .map { it.id }
        if (completedIds.isEmpty()) return
        val idSet = completedIds.toHashSet()
        _uploads.update { list -> list.filterNot { it.id in idSet } }
        if (isNativeLoaded) {
            scope.launch {
                for (id in completedIds) {
                    runCatching { putair_delete_history(id) }
                }
                refreshHistoryFromNative()
            }
        }
    }

    fun refreshHistoryFromNative(sectionKey: String = "ALL") {
        if (!isNativeLoaded) return
        val raw = putair_get_history_json(sectionKey)
        val freshList = parseHistoryArray(raw)
        val existingById = _uploads.value.associateBy { it.id }
        _uploads.value = freshList.map { fresh ->
            val existing = existingById[fresh.id]
            if (existing != null && fresh.status == "ACTIVE" && existing.status == "ACTIVE") {
                val mergedTotal = maxOf(fresh.totalBytes, existing.totalBytes)
                val mergedUploaded = maxOf(fresh.uploadedBytes, existing.uploadedBytes).let { up ->
                    if (mergedTotal > 0L) up.coerceAtMost(mergedTotal) else up
                }
                fresh.copy(
                    uploadedBytes = mergedUploaded,
                    totalBytes = mergedTotal,
                    speedBps = if (existing.speedBps > 0L) existing.speedBps else fresh.speedBps,
                    etaSeconds = if (existing.etaSeconds > 0L) existing.etaSeconds else fresh.etaSeconds,
                    isParked = fresh.isParked || existing.isParked,
                    isScreenOff = fresh.isScreenOff || existing.isScreenOff || _screenIsOff.value,
                    bytesUploadedWhileParked = maxOf(fresh.bytesUploadedWhileParked, existing.bytesUploadedWhileParked),
                    bytesUploadedWhileScreenOff = maxOf(fresh.bytesUploadedWhileScreenOff, existing.bytesUploadedWhileScreenOff),
                    lastChunkTimestampMs = maxOf(fresh.lastChunkTimestampMs, existing.lastChunkTimestampMs)
                )
            } else {
                fresh
            }
        }
    }

    fun refreshHistoryFromNative(section: UploadSection) {
        refreshHistoryFromNative(section.nativeKey)
    }

    fun isSyntheticProofRecord(record: UploadRecord): Boolean {
        return record.fileName.startsWith("bg_proof_") ||
            record.fileName.startsWith("truncated_") ||
            record.targetUrl.startsWith("http://127.0.0.1:") ||
            record.targetUrl.startsWith("http://localhost:")
    }

    fun adblockCheck(url: String, sourceUrl: String, requestType: String): AdblockDecision {
        if ((sourceUrl.isNotEmpty() && !isSiteAdblockEnabled(sourceUrl)) || !isSiteAdblockEnabled(url)) {
            return AdblockDecision(matched = false, allowlistedReason = "site_adblock_disabled_by_user")
        }

        val decision = if (isNativeLoaded) {
            val raw = putair_adblock_check(url, sourceUrl, requestType)
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            AdblockDecision(
                matched = obj?.optBoolean("matched", false) == true,
                important = obj?.optBoolean("important", false) == true,
                allowlistedReason = obj?.optString("allowlisted_reason")?.takeIf { it.isNotEmpty() }
            )
        } else {
            val lower = url.lowercase()
            when {
                fallbackCaptchaAllow.any { lower.contains(it) } ->
                    AdblockDecision(matched = false, allowlistedReason = "captcha_challenge_allowlist")
                fallbackAdHosts.any { lower.contains(it) } ->
                    AdblockDecision(matched = true)
                else -> AdblockDecision(matched = false)
            }
        }
        if (decision.matched) {
            _blockedRequestCount.update { it + 1 }
        }
        return decision
    }

    fun adblockCosmetic(url: String): CosmeticPayload {
        if (!isSiteAdblockEnabled(url)) {
            return CosmeticPayload()
        }
        if (!isNativeLoaded) {
            return CosmeticPayload(
                hideSelectors = listOf(".adsbygoogle", "[id^='google_ads_']", ".ad-banner", ".sponsored-ad"),
                injectedScript = ""
            )
        }
        val raw = putair_adblock_cosmetic(url)
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return CosmeticPayload()
        val selectors = mutableListOf<String>()
        val arr = obj.optJSONArray("hide_selectors")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotEmpty()) selectors.add(s)
            }
        }
        return CosmeticPayload(
            hideSelectors = selectors,
            injectedScript = obj.optString("injected_script", "")
        )
    }

    fun updateAdblockLists(force: Boolean = true) {
        if (isNativeLoaded) {
            scope.launch { putair_update_adblock_lists(force) }
        }
    }

    fun resetBlockedCounter() {
        _blockedRequestCount.value = 0
    }

    // -------------------------------------------------------------------------
    // Built-in rclone + POSIX File Manager Coarse-Grained Native API
    // -------------------------------------------------------------------------
    private fun fmEmptyStateJson(): String =
        "{\"initialized\":false,\"rcloneAvailable\":false,\"activeProviderId\":\"local\"," +
            "\"activeProviderDisplayName\":\"Local Device Storage\"," +
            "\"activeRcloneType\":\"local\",\"activeSubProvider\":\"\",\"providerAccountCounts\":{}," +
            "\"windows\":[],\"activeWindowId\":\"\"," +
            "\"providers\":[],\"accountsForActiveProvider\":[],\"activeProviderAccounts\":[]," +
            "\"allAccounts\":[],\"accounts\":[],\"entries\":[]," +
            "\"quota\":{\"totalBytes\":0,\"usedBytes\":0,\"freeBytes\":0,\"trashedBytes\":0,\"available\":false}," +
            "\"prefs\":{\"viewLayout\":\"detailed_list\",\"sortField\":\"name\",\"sortAsc\":true," +
            "\"foldersFirst\":true,\"showHidden\":false,\"lastProviderType\":\"local\"," +
            "\"lastAccountName\":\"device\",\"updatedAtMs\":0}," +
            "\"activeTransfers\":[],\"transfers\":[],\"activeTransferCount\":0}"

    fun fmInit(configDir: String, cacheDir: String, proxyUrl: String = ""): Boolean {
        if (!isNativeLoaded) {
            _fmReadyFlow.value = true
            return false
        }
        val ok = runCatching { putair_fm_init(configDir, cacheDir, proxyUrl) }.getOrDefault(false)
        if (!ok) {
            _fmReadyFlow.value = true
        }
        return ok
    }

    fun fmGetStateVersion(): Long {
        if (!isNativeLoaded) return 0L
        return runCatching { putair_fm_get_state_version() }.getOrDefault(0L)
    }

    fun fmGetStateJson(): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_get_state_json() }.getOrDefault(fmEmptyStateJson())
    }

    fun fmCreateWindow(providerType: String = "", accountName: String = "", path: String = ""): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_create_window(providerType, accountName, path) }
            .getOrDefault(fmEmptyStateJson())
    }

    fun fmSwitchWindow(windowId: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_switch_window(windowId) }.getOrDefault(fmEmptyStateJson())
    }

    fun fmCloseWindow(windowId: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_close_window(windowId) }.getOrDefault(fmEmptyStateJson())
    }

    fun fmSelectProvider(windowId: String, providerType: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_select_provider(windowId, providerType) }
            .getOrDefault(fmEmptyStateJson())
    }

    fun fmSelectAccount(windowId: String, accountName: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_select_account(windowId, accountName) }
            .getOrDefault(fmEmptyStateJson())
    }

    fun fmNavigate(windowId: String, path: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_navigate(windowId, path) }.getOrDefault(fmEmptyStateJson())
    }

    fun fmNavigateBack(windowId: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_navigate_back(windowId) }.getOrDefault(fmEmptyStateJson())
    }

    fun fmRefresh(windowId: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_refresh(windowId) }.getOrDefault(fmEmptyStateJson())
    }

    fun fmUpdateViewPrefs(
        layout: String,
        sortField: String,
        sortAsc: Boolean,
        foldersFirst: Boolean,
        showHidden: Boolean
    ): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching {
            putair_fm_update_view_prefs(layout, sortField, sortAsc, foldersFirst, showHidden)
        }.getOrDefault(fmEmptyStateJson())
    }

    fun fmSetSearchQuery(windowId: String, query: String): String {
        if (!isNativeLoaded) return fmEmptyStateJson()
        return runCatching { putair_fm_set_search_query(windowId, query) }
            .getOrDefault(fmEmptyStateJson())
    }

    fun fmCreateRemote(accountName: String, providerType: String, paramsJson: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_create_remote(accountName, providerType, paramsJson) }
            .getOrDefault("{\"ok\":false,\"error\":\"Native call failed\"}")
    }

    fun fmDeleteRemote(accountName: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_delete_remote(accountName) }
            .getOrDefault("{\"ok\":false,\"error\":\"Native call failed\"}")
    }

    fun fmImportRcloneConf(confContent: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"imported\":[],\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_import_rclone_conf(confContent) }
            .getOrDefault("{\"ok\":false,\"imported\":[],\"error\":\"Native call failed\"}")
    }

    fun fmExportRcloneConf(): String {
        if (!isNativeLoaded) return ""
        return runCatching { putair_fm_export_rclone_conf() }.getOrDefault("")
    }

    fun fmCreateFolder(windowId: String, folderName: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_create_folder(windowId, folderName) }
            .getOrDefault("{\"ok\":false,\"error\":\"Native call failed\"}")
    }

    fun fmRenameEntry(windowId: String, oldPath: String, newName: String, isDir: Boolean): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_rename_entry(windowId, oldPath, newName, isDir) }
            .getOrDefault("{\"ok\":false,\"error\":\"Native call failed\"}")
    }

    fun fmDeleteEntries(windowId: String, pathsJson: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"deleted\":0,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_delete_entries(windowId, pathsJson) }
            .getOrDefault("{\"ok\":false,\"deleted\":0,\"error\":\"Native call failed\"}")
    }

    fun fmStartTransfer(
        mode: String,
        srcRemote: String,
        srcPathsJson: String,
        dstRemote: String,
        dstDirPath: String
    ): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"jobId\":\"\",\"error\":\"Native library not loaded\"}"
        val result = runCatching {
            putair_fm_start_transfer(mode, srcRemote, srcPathsJson, dstRemote, dstDirPath)
        }.getOrDefault("{\"ok\":false,\"jobId\":\"\",\"error\":\"Native call failed\"}")
        val ok = runCatching { JSONObject(result).optBoolean("ok", false) }.getOrDefault(false)
        if (ok) {
            appContext?.let { ctx -> UploadForegroundService.ensureRunning(ctx) }
        }
        return result
    }

    fun fmCancelTransfer(jobId: String): Boolean {
        if (!isNativeLoaded) return false
        return runCatching { putair_fm_cancel_transfer(jobId) }.getOrDefault(false)
    }

    fun fmGetPublicLink(windowId: String, itemPath: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"url\":\"\",\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_get_public_link(windowId, itemPath) }
            .getOrDefault("{\"ok\":false,\"url\":\"\",\"error\":\"Native call failed\"}")
    }

    fun fmEmptyTrash(windowId: String): String {
        if (!isNativeLoaded) return "{\"ok\":false,\"error\":\"Native library not loaded\"}"
        return runCatching { putair_fm_empty_trash(windowId) }
            .getOrDefault("{\"ok\":false,\"error\":\"Native call failed\"}")
    }

    fun fmApplyProxy(proxyUrl: String): Boolean {
        if (!isNativeLoaded) return false
        return runCatching { putair_fm_apply_proxy(proxyUrl) }.getOrDefault(false)
    }

    fun fmGetProvidersCatalogJson(searchQuery: String = "", category: String = ""): String {
        if (!isNativeLoaded) return "[]"
        return runCatching { putair_fm_get_providers_catalog_json(searchQuery, category) }
            .getOrDefault("[]")
    }

    fun fmGetProviderSchemaJson(providerId: String, subProvider: String = ""): String {
        if (!isNativeLoaded) return "{\"fields\":[],\"subProviders\":[]}"
        return runCatching { putair_fm_get_provider_schema_json(providerId, subProvider) }
            .getOrDefault("{\"fields\":[],\"subProviders\":[]}")
    }

    fun fmConfigStep(
        accountName: String,
        providerType: String,
        paramsJson: String,
        state: String = "",
        result: String = ""
    ): String {
        if (!isNativeLoaded) {
            return "{\"ok\":false,\"done\":false,\"state\":\"\",\"error\":\"Native library not loaded\",\"option\":null}"
        }
        return runCatching {
            putair_fm_config_step(accountName, providerType, paramsJson, state, result)
        }.getOrDefault(
            "{\"ok\":false,\"done\":false,\"state\":\"\",\"error\":\"Native call failed\",\"option\":null}"
        )
    }

    fun fmStartOAuthLogin(
        windowId: String,
        accountName: String,
        providerType: String,
        paramsJson: String = "{}"
    ): String {
        if (!isNativeLoaded) {
            return "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native library not loaded\",\"nextState\":\"\",\"nextOption\":null}"
        }
        return runCatching {
            putair_fm_start_oauth_login(windowId, accountName, providerType, paramsJson)
        }.getOrDefault(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native call failed\",\"nextState\":\"\",\"nextOption\":null}"
        )
    }

    fun fmGetOAuthStatusJson(): String {
        if (!isNativeLoaded) {
            return "{\"ok\":true,\"status\":\"idle\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"\",\"nextState\":\"\",\"nextOption\":null}"
        }
        return runCatching { putair_fm_get_oauth_status_json() }.getOrDefault(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native call failed\",\"nextState\":\"\",\"nextOption\":null}"
        )
    }

    fun fmContinueOAuthStep(result: String): String {
        if (!isNativeLoaded) {
            return "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native library not loaded\",\"nextState\":\"\",\"nextOption\":null}"
        }
        return runCatching { putair_fm_continue_oauth_step(result) }.getOrDefault(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native call failed\",\"nextState\":\"\",\"nextOption\":null}"
        )
    }

    fun fmCancelOAuthLogin(): Boolean {
        if (!isNativeLoaded) return false
        return runCatching { putair_fm_cancel_oauth_login() }.getOrDefault(false)
    }

    fun fmUpdateOAuthClient(
        windowId: String,
        accountName: String,
        providerType: String,
        clientId: String,
        clientSecret: String
    ): String {
        if (!isNativeLoaded) {
            return "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native library not loaded\",\"nextState\":\"\",\"nextOption\":null}"
        }
        return runCatching {
            putair_fm_update_oauth_client(windowId, accountName, providerType, clientId, clientSecret)
        }.getOrDefault(
            "{\"ok\":false,\"status\":\"error\",\"accountName\":\"\",\"providerType\":\"\",\"authUrl\":\"\",\"authUrlSeq\":0,\"error\":\"Native call failed\",\"nextState\":\"\",\"nextOption\":null}"
        )
    }

    fun shutdown() {
        webviewJsHeartbeats.clear()
        _webUploadActiveCount.value = 0
        if (isNativeLoaded) {
            putair_shutdown()
        }
    }

    @JvmStatic
    fun onNativeEvent(eventJson: String) {
        val obj = runCatching { JSONObject(eventJson) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "progress" -> {
                val id = obj.optString("upload_id")
                val wvid = obj.optString("webview_id")
                val reqId = obj.optString("request_id")
                val uploaded = obj.optLong("uploaded_bytes", 0L).coerceAtLeast(0L)
                val total = obj.optLong("total_bytes", 0L).coerceAtLeast(0L)
                val speed = obj.optLong("speed_bps", 0L).coerceAtLeast(0L)
                val eta = obj.optLong("eta_seconds", 0L).coerceAtLeast(0L)
                val isRollback = obj.optBoolean("rollback", false)
                val isParked = obj.optBoolean("is_parked", wvid.isNotEmpty() && parkedWebViewIdsLocal.contains(wvid))
                val parkedBytes = obj.optLong("bytes_uploaded_while_parked", 0L)
                val isScreenOff = obj.optBoolean("is_screen_off", _screenIsOff.value)
                val screenOffBytes = obj.optLong("bytes_uploaded_while_screen_off", 0L)
                val lastChunkTs = obj.optLong("last_chunk_timestamp_ms", System.currentTimeMillis())

                _uploads.update { list ->
                    list.map { rec ->
                        if (rec.id == id && rec.status != "COMPLETED" && rec.status != "FAILED") {
                            val nextTotal = if (isRollback) {
                                maxOf(rec.totalBytes, total)
                            } else {
                                maxOf(rec.totalBytes, total, uploaded)
                            }
                            val rawUploaded = if (isRollback) {
                                uploaded
                            } else {
                                maxOf(rec.uploadedBytes, uploaded)
                            }
                            val nextUploaded = if (nextTotal > 0L) {
                                rawUploaded.coerceIn(0L, nextTotal)
                            } else {
                                rawUploaded.coerceAtLeast(0L)
                            }
                            rec.copy(
                                status = "ACTIVE",
                                uploadedBytes = nextUploaded,
                                totalBytes = nextTotal,
                                speedBps = speed,
                                etaSeconds = eta,
                                isParked = isParked || rec.isParked,
                                isScreenOff = isScreenOff,
                                bytesUploadedWhileParked = maxOf(rec.bytesUploadedWhileParked, parkedBytes),
                                bytesUploadedWhileScreenOff = maxOf(rec.bytesUploadedWhileScreenOff, screenOffBytes),
                                lastChunkTimestampMs = maxOf(rec.lastChunkTimestampMs, lastChunkTs),
                                updatedAtMs = System.currentTimeMillis()
                            )
                        } else rec
                    }
                }

                if (reqId.isNotEmpty()) {
                    val jsMsg = JSONObject()
                        .put("requestId", reqId)
                        .put("event", "progress")
                        .put("loaded", uploaded)
                        .put("total", total)
                        .put("chunkLoaded", obj.optLong("chunk_loaded", uploaded))
                        .put("chunkTotal", obj.optLong("chunk_total", total))
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(wvid, reqId, jsMsg))
                }
            }

            "captcha_required" -> {
                _activeCaptcha.value = CaptchaChallenge(
                    uploadId = obj.optString("upload_id"),
                    provider = obj.optString("provider", "Anti-Bot Challenge"),
                    hostUrl = obj.optString("host_url"),
                    reason = obj.optString("reason", "Verification required"),
                    offsetBytes = obj.optLong("offset_bytes", 0L)
                )
                scope.launch { refreshHistoryFromNative() }
            }

            "complete" -> {
                val id = obj.optString("upload_id")
                val wvid = obj.optString("webview_id")
                val reqId = obj.optString("request_id")
                val sessionCompleted = obj.optBoolean("session_completed", true)
                val uploaded = obj.optLong("uploaded_bytes", -1L)
                val total = obj.optLong("total_bytes", -1L)
                val isParked = obj.optBoolean("is_parked", wvid.isNotEmpty() && parkedWebViewIdsLocal.contains(wvid))
                val parkedBytes = obj.optLong("bytes_uploaded_while_parked", 0L)
                val isScreenOff = obj.optBoolean("is_screen_off", _screenIsOff.value)
                val screenOffBytes = obj.optLong("bytes_uploaded_while_screen_off", 0L)
                val lastChunkTs = obj.optLong("last_chunk_timestamp_ms", System.currentTimeMillis())

                if (id.isNotEmpty() && uploaded >= 0L) {
                    _uploads.update { list ->
                        list.map { rec ->
                            if (rec.id == id) {
                                val nextTotal = maxOf(rec.totalBytes, total, uploaded)
                                val nextUploaded = if (sessionCompleted) {
                                    nextTotal
                                } else {
                                    maxOf(rec.uploadedBytes, uploaded)
                                }
                                rec.copy(
                                    status = if (sessionCompleted) "COMPLETED" else "ACTIVE",
                                    uploadedBytes = nextUploaded,
                                    totalBytes = nextTotal,
                                    speedBps = if (sessionCompleted) 0L else rec.speedBps,
                                    etaSeconds = if (sessionCompleted) 0L else rec.etaSeconds,
                                    isParked = if (sessionCompleted) false else (isParked || rec.isParked),
                                    isScreenOff = isScreenOff,
                                    bytesUploadedWhileParked = maxOf(rec.bytesUploadedWhileParked, parkedBytes),
                                    bytesUploadedWhileScreenOff = maxOf(rec.bytesUploadedWhileScreenOff, screenOffBytes),
                                    lastChunkTimestampMs = maxOf(rec.lastChunkTimestampMs, lastChunkTs),
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            } else rec
                        }
                    }
                }

                if (reqId.isNotEmpty()) {
                    val jsMsg = JSONObject()
                        .put("requestId", reqId)
                        .put("event", "complete")
                        .put("status", obj.optInt("status", 200))
                        .put("statusText", obj.optString("statusText", "OK"))
                        .put("responseUrl", obj.optString("responseUrl", ""))
                        .put("headers", obj.optJSONObject("headers") ?: JSONObject())
                        .put("body", obj.optString("body", ""))
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(wvid, reqId, jsMsg))
                }
                if (sessionCompleted) {
                    if (wvid.isNotEmpty()) {
                        pickedFilesByWebView.remove(wvid)
                    }
                    scope.launch { refreshHistoryFromNative() }
                }
            }

            "error" -> {
                val wvid = obj.optString("webview_id")
                val reqId = obj.optString("request_id")
                if (wvid.isNotEmpty()) {
                    pickedFilesByWebView.remove(wvid)
                }
                if (reqId.isNotEmpty()) {
                    val jsMsg = JSONObject()
                        .put("requestId", reqId)
                        .put("event", "error")
                        .put("error", obj.optString("error", "Upload failed"))
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(wvid, reqId, jsMsg))
                }
                scope.launch { refreshHistoryFromNative() }
            }

            "WEBVIEW_SESSION_DONE" -> {
                val wvid = obj.optString("webview_id")
                if (wvid.isNotEmpty()) {
                    pickedFilesByWebView.remove(wvid)
                    webviewJsHeartbeats.remove(wvid)
                    parkedWebViewIdsLocal.remove(wvid)
                    recomputeTotalWebActiveCount()
                    _webviewSessionDoneEvents.tryEmit(wvid)
                }
            }

            "favicon_ready" -> {
                val iconPath = obj.optString("icon_path")
                if (iconPath.isNotEmpty()) {
                    FaviconCache.invalidate(iconPath)
                }
                scope.launch { refreshFavoritesFromNative() }
            }

            "status" -> {
                val id = obj.optString("upload_id")
                val status = obj.optString("status")
                if (id.isNotEmpty()) {
                    when (status) {
                        "DELETED", "CANCELLED" -> {
                            val removed = _uploads.value.firstOrNull { it.id == id }
                            if (!removed?.webviewId.isNullOrEmpty()) {
                                pickedFilesByWebView.remove(removed!!.webviewId)
                            }
                            _uploads.update { list -> list.filterNot { it.id == id } }
                        }
                        "COMPLETED" -> {
                            val finished = _uploads.value.firstOrNull { it.id == id }
                            if (!finished?.webviewId.isNullOrEmpty()) {
                                pickedFilesByWebView.remove(finished!!.webviewId)
                            }
                            val fullBytes = maxOf(finished?.uploadedBytes ?: 0L, finished?.totalBytes ?: 0L)
                            Log.i(
                                "PutAirUpload",
                                "upload_done id=$id wvid=${finished?.webviewId.orEmpty()} status=COMPLETED uploaded=$fullBytes total=$fullBytes"
                            )
                            _uploads.update { list ->
                                list.map { rec ->
                                    if (rec.id == id) {
                                        val recFull = maxOf(rec.uploadedBytes, rec.totalBytes)
                                        rec.copy(
                                            status = "COMPLETED",
                                            uploadedBytes = recFull,
                                            totalBytes = recFull,
                                            speedBps = 0L,
                                            etaSeconds = 0L,
                                            isParked = false,
                                            updatedAtMs = System.currentTimeMillis()
                                        )
                                    } else rec
                                }
                            }
                        }
                        "FAILED" -> {
                            val failed = _uploads.value.firstOrNull { it.id == id }
                            if (!failed?.webviewId.isNullOrEmpty()) {
                                pickedFilesByWebView.remove(failed!!.webviewId)
                            }
                            Log.i(
                                "PutAirUpload",
                                "upload_done id=$id wvid=${failed?.webviewId.orEmpty()} status=FAILED uploaded=${failed?.uploadedBytes ?: 0L} total=${failed?.totalBytes ?: 0L}"
                            )
                            updateLocalStatus(id, status)
                        }
                        "PAUSED", "ACTIVE" -> {
                            updateLocalStatus(id, status)
                        }
                    }
                }
                scope.launch { refreshHistoryFromNative() }
            }

            "fm_state_changed" -> {
                val reason = obj.optString("reason", "")
                if (reason == "fm_initialized" || reason == "catalog_updated") {
                    _fmReadyFlow.value = true
                }
                _fmStateVersion.update { it + 1L }
                _fmEvents.tryEmit(eventJson)
                val activeFmTransfers = obj.optInt("activeTransferCount", 0)
                if (activeFmTransfers > 0) {
                    appContext?.let { ctx -> UploadForegroundService.ensureRunning(ctx) }
                }
            }
        }
    }

    private fun updateLocalStatus(uploadId: String, newStatus: String) {
        _uploads.update { list ->
            list.map { if (it.id == uploadId) it.copy(status = newStatus, speedBps = 0L) else it }
        }
    }

    private fun hydratePreviewFallbacks() {
        val prefs = previewPrefs ?: return
        runCatching {
            val adJson = JSONObject(prefs.getString(KEY_SITE_ADBLOCK_JSON, "{}") ?: "{}")
            val keys = adJson.keys()
            while (keys.hasNext()) {
                val host = keys.next()
                siteAdblockCache[host] = adJson.optBoolean(host, true)
            }
            _siteAdblockVersion.update { it + 1 }
        }
        runCatching {
            val favRaw = prefs.getString(KEY_FAVORITES_JSON, "[]") ?: "[]"
            _favorites.value = parseFavoritesArray(favRaw)
        }
    }

    private fun persistPreviewSiteAdblock() {
        val prefs = previewPrefs ?: return
        val obj = JSONObject()
        siteAdblockCache.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_SITE_ADBLOCK_JSON, obj.toString()).apply()
    }

    private fun persistPreviewFavorites() {
        val prefs = previewPrefs ?: return
        val arr = JSONArray()
        _favorites.value.forEach { fav ->
            arr.put(
                JSONObject()
                    .put("id", fav.id)
                    .put("title", fav.title)
                    .put("url", fav.url)
                    .put("icon_path", fav.iconPath)
                    .put("position", fav.position)
            )
        }
        prefs.edit().putString(KEY_FAVORITES_JSON, arr.toString()).apply()
    }

    private fun parseSingleFavorite(rawJson: String): FavoriteSite? {
        val o = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val id = o.optString("id")
        if (id.isEmpty()) return null
        return FavoriteSite(
            id = id,
            title = o.optString("title"),
            url = o.optString("url"),
            iconPath = o.optString("icon_path"),
            position = o.optInt("position", 0)
        )
    }

    private fun parseFavoritesArray(rawJson: String): List<FavoriteSite> {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        val out = ArrayList<FavoriteSite>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isNotEmpty()) {
                out.add(
                    FavoriteSite(
                        id = id,
                        title = o.optString("title"),
                        url = o.optString("url"),
                        iconPath = o.optString("icon_path"),
                        position = o.optInt("position", i)
                    )
                )
            }
        }
        return out.sortedBy { it.position }
    }

    private fun parseHistoryArray(rawJson: String): List<UploadRecord> {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        val out = ArrayList<UploadRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val logs = mutableListOf<String>()
            val logArr = o.optJSONArray("autofix_log")
            if (logArr != null) {
                for (j in 0 until logArr.length()) {
                    logs.add(logArr.optString(j))
                }
            }
            val parsedWvid = o.optString("webview_id")
            out.add(
                UploadRecord(
                    id = o.optString("id"),
                    requestId = o.optString("request_id"),
                    webviewId = parsedWvid,
                    parentSessionId = o.optString("parent_session_id"),
                    fileName = o.optString("file_name", "upload.bin"),
                    targetUrl = o.optString("target_url"),
                    httpMethod = o.optString("http_method", "POST"),
                    status = o.optString("status", "ACTIVE"),
                    routeBadge = o.optString("route_badge", "Direct"),
                    totalBytes = o.optLong("total_bytes", 0L),
                    uploadedBytes = o.optLong("uploaded_bytes", 0L),
                    speedBps = o.optLong("speed_bps", 0L),
                    avgSpeedBps = o.optLong("avg_speed_bps", 0L),
                    etaSeconds = o.optLong("eta_seconds", 0L),
                    chunkIndex = o.optInt("chunk_index", 1),
                    totalChunks = o.optInt("total_chunks", 1),
                    chunkCount = o.optInt("chunk_count", 1),
                    sha256Hex = o.optString("sha256_hex"),
                    sha256Verified = o.optBoolean("sha256_verified", false),
                    lastError = o.optString("last_error"),
                    finalResponse = o.optString("final_response"),
                    autofixLog = logs,
                    bytesUploadedWhileParked = o.optLong("bytes_uploaded_while_parked", 0L),
                    bytesUploadedWhileScreenOff = o.optLong("bytes_uploaded_while_screen_off", 0L),
                    lastChunkTimestampMs = o.optLong("last_chunk_timestamp_ms", 0L),
                    isParked = parsedWvid.isNotEmpty() && parkedWebViewIdsLocal.contains(parsedWvid),
                    isScreenOff = o.optString("status", "ACTIVE") == "ACTIVE" && _screenIsOff.value,
                    updatedAtMs = o.optLong("updated_at_ms", 0L)
                )
            )
        }
        return out
    }

    private fun parseBackgroundProofSnapshot(rawJson: String): BackgroundProofSnapshot? {
        if (rawJson.isBlank()) return null
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val ids = mutableListOf<String>()
        val idsArr = obj.optJSONArray("parked_webview_ids")
        if (idsArr != null) {
            for (i in 0 until idsArr.length()) {
                val id = idsArr.optString(i)
                if (id.isNotEmpty()) ids.add(id)
            }
        }
        val sessions = mutableListOf<BackgroundSessionProof>()
        val sessArr = obj.optJSONArray("sessions")
        if (sessArr != null) {
            for (i in 0 until sessArr.length()) {
                val s = sessArr.optJSONObject(i) ?: continue
                sessions.add(
                    BackgroundSessionProof(
                        uploadId = s.optString("upload_id"),
                        webviewId = s.optString("webview_id"),
                        isParked = s.optBoolean("is_parked", false),
                        uploadedBytes = s.optLong("uploaded_bytes", 0L),
                        totalBytes = s.optLong("total_bytes", 0L),
                        bytesUploadedWhileParked = s.optLong("bytes_uploaded_while_parked", 0L),
                        bytesUploadedWhileScreenOff = s.optLong("bytes_uploaded_while_screen_off", 0L),
                        lastChunkTimestampMs = s.optLong("last_chunk_timestamp_ms", 0L),
                        chunkCount = s.optInt("chunk_count", 1)
                    )
                )
            }
        }
        return BackgroundProofSnapshot(
            parkedWebViewIds = ids,
            parkedWebViewCount = obj.optInt("parked_webview_count", ids.size),
            activeSessionCount = obj.optInt("active_session_count", sessions.size),
            activeParkedSessionCount = obj.optInt("active_parked_session_count", sessions.count { it.isParked }),
            totalBytesUploadedWhileParked = obj.optLong("total_bytes_uploaded_while_parked", 0L),
            screenIsOff = obj.optBoolean("screen_is_off", _screenIsOff.value),
            totalBytesUploadedWhileScreenOff = obj.optLong("total_bytes_uploaded_while_screen_off", 0L),
            lastChunkTimestampMs = obj.optLong("last_chunk_timestamp_ms", 0L),
            sessions = sessions
        )
    }
}
