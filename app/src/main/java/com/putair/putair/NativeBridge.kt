package com.putair.putair

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.runtime.Immutable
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
import java.util.concurrent.atomic.AtomicBoolean

enum class UploadSection(val nativeKey: String) {
    ACTIVE("ACTIVE"),
    QUEUED_PAUSED("QUEUED_PAUSED"),
    COMPLETED("COMPLETED"),
    FAILED("FAILED"),
    ALL("ALL")
}

@Immutable
data class UploadRecord(
    val id: String,
    val requestId: String = "",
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
    val sha256Hex: String = "",
    val sha256Verified: Boolean = false,
    val lastError: String = "",
    val autofixLog: List<String> = emptyList(),
    val updatedAtMs: Long = 0L
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (uploadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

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
    val requestId: String,
    val rawJson: String
)

/**
 * Ultra-thin JNI binding layer connecting the Android OS shell directly to
 * `libputair_cpp.so` (C++20 FdStreamer + 120ms TelemetryEngine) and `libputair_rust.so`
 * (Tokio/Reqwest streaming uploads, Tor SOCKS5h, Brave Adblock 0.13.6, WAL SQLite).
 */
object NativeBridge {
    private const val TAG = "PutAirNativeBridge"

    const val ACTION_PAUSE = 0
    const val ACTION_RESUME = 1
    const val ACTION_CANCEL = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    private val _uploads = MutableStateFlow<List<UploadRecord>>(emptyList())
    val uploads: StateFlow<List<UploadRecord>> = _uploads.asStateFlow()

    private val _torEnabled = MutableStateFlow(false)
    val torEnabled: StateFlow<Boolean> = _torEnabled.asStateFlow()

    private val _activeCaptcha = MutableStateFlow<CaptchaChallenge?>(null)
    val activeCaptcha: StateFlow<CaptchaChallenge?> = _activeCaptcha.asStateFlow()

    private val _jsReplayEvents = MutableSharedFlow<JsReplayEvent>(extraBufferCapacity = 64)
    val jsReplayEvents: SharedFlow<JsReplayEvent> = _jsReplayEvents.asSharedFlow()

    private val _blockedRequestCount = MutableStateFlow(0)
    val blockedRequestCount: StateFlow<Int> = _blockedRequestCount.asStateFlow()

    // Fallback starter patterns ONLY used if .so binaries haven't been compiled via cargo-ndk yet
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
    // -------------------------------------------------------------------------
    private external fun putair_init(dbPath: String, adblockDir: String): Int
    private external fun putair_start_upload(requestJson: String, detachedFd: Int): String
    private external fun putair_pause_resume_cancel(uploadId: String, action: Int): Int
    private external fun putair_resume_after_captcha(uploadId: String, freshCookies: String): Int
    private external fun putair_set_tor_mode(enabled: Boolean, socksHost: String, socksPort: Int): Int
    private external fun putair_adblock_check(url: String, sourceUrl: String, requestType: String): String
    private external fun putair_adblock_cosmetic(url: String): String
    private external fun putair_update_adblock_lists(force: Boolean): Int
    private external fun putair_get_history_json(sectionFilter: String): String
    private external fun putair_delete_history(uploadId: String): Int
    private external fun putair_shutdown()

    /**
     * Deferred off-main-thread native initialization (called after first Compose frame).
     */
    fun initOnIo(context: Context) {
        if (!initialized.compareAndSet(false, true)) return

        val adblockDir = File(context.filesDir, "adblock").apply { mkdirs() }
        extractBundledAdblockAssets(context, adblockDir)
        val dbPath = File(context.filesDir, "putair_history.sqlite").absolutePath

        try {
            System.loadLibrary("putair_rust")
            System.loadLibrary("putair_cpp")
            val rc = putair_init(dbPath, adblockDir.absolutePath)
            isNativeLoaded = (rc == 0)
            if (isNativeLoaded) {
                refreshHistoryFromNative()
                putair_update_adblock_lists(false)
            }
        } catch (err: UnsatisfiedLinkError) {
            isNativeLoaded = false
            Log.w(TAG, "Native .so not bundled yet (run build_native.ps1 with cargo-ndk): ${err.message}")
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

    /**
     * Hands a detached Android `ParcelFileDescriptor` directly to C++20 `FdStreamer` -> Rust `UploadEngine`.
     * Ownership of `pfd` transfers immediately to native code (`detachFd()`).
     */
    fun startUpload(requestJson: String, pfd: ParcelFileDescriptor): String? {
        if (!isNativeLoaded) {
            // Safe preview handling when native .so hasn't been built yet
            runCatching { pfd.close() }
            val parsed = runCatching { JSONObject(requestJson) }.getOrNull() ?: return null
            val previewId = "preview_${System.currentTimeMillis()}"
            val route = if (parsed.optString("target_url").contains(".onion", ignoreCase = true)) {
                "Tor .onion"
            } else if (_torEnabled.value) {
                "Tor"
            } else {
                "Direct"
            }
            val rec = UploadRecord(
                id = previewId,
                requestId = parsed.optString("request_id"),
                fileName = parsed.optString("file_name", "upload.bin"),
                targetUrl = parsed.optString("target_url"),
                httpMethod = parsed.optString("method", "POST"),
                status = "PAUSED",
                routeBadge = route,
                totalBytes = parsed.optLong("file_size_bytes", 0L),
                autofixLog = listOf(
                    "Native libputair_rust.so not compiled yet — run build_native.ps1 (cargo-ndk + NDK CMake) to execute native Rust streaming."
                ),
                updatedAtMs = System.currentTimeMillis()
            )
            _uploads.update { listOf(rec) + it }
            return previewId
        }

        val detachedFd = pfd.detachFd()
        val respRaw = putair_start_upload(requestJson, detachedFd)
        val obj = runCatching { JSONObject(respRaw) }.getOrNull()
        val uploadId = obj?.optString("upload_id")?.takeIf { it.isNotEmpty() }
        if (uploadId != null) {
            scope.launch { refreshHistoryFromNative() }
        }
        return uploadId
    }

    fun pauseUpload(uploadId: String) {
        if (isNativeLoaded) {
            putair_pause_resume_cancel(uploadId, ACTION_PAUSE)
            scope.launch { refreshHistoryFromNative() }
        } else {
            updateLocalStatus(uploadId, "PAUSED")
        }
    }

    fun resumeUpload(uploadId: String) {
        if (isNativeLoaded) {
            putair_pause_resume_cancel(uploadId, ACTION_RESUME)
            scope.launch { refreshHistoryFromNative() }
        } else {
            updateLocalStatus(uploadId, "ACTIVE")
        }
    }

    fun cancelUpload(uploadId: String) {
        if (isNativeLoaded) {
            putair_pause_resume_cancel(uploadId, ACTION_CANCEL)
            scope.launch { refreshHistoryFromNative() }
        } else {
            updateLocalStatus(uploadId, "CANCELLED")
        }
    }

    fun resumeAfterCaptcha(uploadId: String, freshCookies: String) {
        _activeCaptcha.value = null
        if (isNativeLoaded) {
            putair_resume_after_captcha(uploadId, freshCookies)
            scope.launch { refreshHistoryFromNative() }
        } else {
            updateLocalStatus(uploadId, "ACTIVE")
        }
    }

    fun dismissCaptchaBanner() {
        _activeCaptcha.value = null
    }

    fun setTorMode(enabled: Boolean, socksHost: String = "127.0.0.1", socksPort: Int = 9050) {
        _torEnabled.value = enabled
        if (isNativeLoaded) {
            scope.launch {
                putair_set_tor_mode(enabled, socksHost, socksPort)
            }
        }
    }

    fun deleteHistory(uploadId: String) {
        if (isNativeLoaded) {
            scope.launch {
                putair_delete_history(uploadId)
                refreshHistoryFromNative()
            }
        } else {
            _uploads.update { list -> list.filterNot { it.id == uploadId } }
        }
    }

    fun refreshHistoryFromNative(section: UploadSection = UploadSection.ALL) {
        if (!isNativeLoaded) return
        val raw = putair_get_history_json(section.nativeKey)
        val parsed = parseHistoryArray(raw)
        _uploads.value = parsed
    }

    fun adblockCheck(url: String, sourceUrl: String, requestType: String): AdblockDecision {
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

    fun shutdown() {
        if (isNativeLoaded) {
            putair_shutdown()
        }
    }

    /**
     * Static callback invoked by C++20 `TelemetryEngine` (already throttled to >= 120ms for progress).
     */
    @JvmStatic
    fun onNativeEvent(eventJson: String) {
        val obj = runCatching { JSONObject(eventJson) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "progress" -> {
                val id = obj.optString("upload_id")
                val reqId = obj.optString("request_id")
                val uploaded = obj.optLong("uploaded_bytes", 0L)
                val total = obj.optLong("total_bytes", 0L)
                val speed = obj.optLong("speed_bps", 0L)
                val eta = obj.optLong("eta_seconds", 0L)

                _uploads.update { list ->
                    list.map { rec ->
                        if (rec.id == id) {
                            rec.copy(
                                status = "ACTIVE",
                                uploadedBytes = uploaded,
                                totalBytes = maxOf(rec.totalBytes, total),
                                speedBps = speed,
                                etaSeconds = eta,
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
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(reqId, jsMsg))
                }
            }

            "captcha_required" -> {
                val challenge = CaptchaChallenge(
                    uploadId = obj.optString("upload_id"),
                    provider = obj.optString("provider", "Anti-Bot Challenge"),
                    hostUrl = obj.optString("host_url"),
                    reason = obj.optString("reason", "Verification required"),
                    offsetBytes = obj.optLong("offset_bytes", 0L)
                )
                _activeCaptcha.value = challenge
                scope.launch { refreshHistoryFromNative() }
            }

            "complete" -> {
                val reqId = obj.optString("request_id")
                if (reqId.isNotEmpty()) {
                    val jsMsg = JSONObject()
                        .put("requestId", reqId)
                        .put("event", "complete")
                        .put("status", obj.optInt("status", 200))
                        .put("headers", obj.optJSONObject("headers") ?: JSONObject())
                        .put("body", obj.optString("body", ""))
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(reqId, jsMsg))
                }
                scope.launch { refreshHistoryFromNative() }
            }

            "error" -> {
                val reqId = obj.optString("request_id")
                if (reqId.isNotEmpty()) {
                    val jsMsg = JSONObject()
                        .put("requestId", reqId)
                        .put("event", "error")
                        .put("error", obj.optString("error", "Upload failed"))
                        .toString()
                    _jsReplayEvents.tryEmit(JsReplayEvent(reqId, jsMsg))
                }
                scope.launch { refreshHistoryFromNative() }
            }

            "status" -> {
                scope.launch { refreshHistoryFromNative() }
            }
        }
    }

    private fun updateLocalStatus(uploadId: String, newStatus: String) {
        _uploads.update { list ->
            list.map { if (it.id == uploadId) it.copy(status = newStatus, speedBps = 0L) else it }
        }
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
            out.add(
                UploadRecord(
                    id = o.optString("id"),
                    requestId = o.optString("request_id"),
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
                    sha256Hex = o.optString("sha256_hex"),
                    sha256Verified = o.optBoolean("sha256_verified", false),
                    lastError = o.optString("last_error"),
                    autofixLog = logs,
                    updatedAtMs = o.optLong("updated_at_ms", 0L)
                )
            )
        }
        return out
    }
}
