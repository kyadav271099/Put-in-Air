package com.putair.putair.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.putair.putair.CaptchaChallenge
import com.putair.putair.FavoriteSite
import com.putair.putair.NativeBridge
import com.putair.putair.UploadRecord
import com.putair.putair.UploadSection
import com.putair.putair.upload.UploadForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * Thin AndroidViewModel wired strictly to [NativeBridge] (Rust + C++20 JNI core).
 * Zero Room, zero OkHttp, and zero DataStore logic lives in Kotlin.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        const val ORBOT_PACKAGE = "org.torproject.android"
        const val ORBOT_SOCKS_HOST = "127.0.0.1"
        const val ORBOT_SOCKS_PORT = 9050
    }

    private val appContext = application.applicationContext

    private val _selectedSection = MutableStateFlow(UploadSection.UPLOADING)
    val selectedSection: StateFlow<UploadSection> = _selectedSection.asStateFlow()

    private val _orbotInstalled = MutableStateFlow(checkOrbotInstalled())
    val orbotInstalled: StateFlow<Boolean> = _orbotInstalled.asStateFlow()

    val uploads: StateFlow<List<UploadRecord>> = NativeBridge.uploads
    val torEnabled: StateFlow<Boolean> = NativeBridge.torEnabled
    val activeCaptcha: StateFlow<CaptchaChallenge?> = NativeBridge.activeCaptcha
    val favorites: StateFlow<List<FavoriteSite>> = NativeBridge.favorites
    val blockedRequestCount: StateFlow<Int> = NativeBridge.blockedRequestCount

    val filteredUploads: StateFlow<List<UploadRecord>> = combine(
        uploads,
        selectedSection
    ) { list, section ->
        val userList = list.filterNot { NativeBridge.isSyntheticProofRecord(it) }
        when (section) {
            UploadSection.UPLOADING -> userList
                .filter {
                    it.status == "ACTIVE" ||
                        it.status == "QUEUED" ||
                        it.status == "PAUSED" ||
                        it.status == "CAPTCHA_REQUIRED"
                }
                .sortedWith(
                    compareByDescending<UploadRecord> { it.status == "ACTIVE" }
                        .thenByDescending { it.updatedAtMs }
                )
            UploadSection.COMPLETED -> userList
                .filter { it.status == "COMPLETED" }
                .sortedByDescending { it.updatedAtMs }
            UploadSection.FAILED -> userList
                .filter { it.status == "FAILED" || it.status == "CANCELLED" }
                .sortedByDescending { it.updatedAtMs }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = emptyList()
    )

    fun selectSection(section: UploadSection) {
        _selectedSection.value = section
    }

    fun refreshOrbotStatus(): Boolean {
        val installed = checkOrbotInstalled()
        _orbotInstalled.value = installed
        return installed
    }

    /**
     * Switches Tor SOCKS5h routing across both Chromium WebView (`ProxyController`)
     * and the Rust `UploadEngine` (`127.0.0.1:9050`).
     * Returns `false` if Tor was requested but Orbot is not installed.
     */
    fun setTorEnabled(enabled: Boolean): Boolean {
        val installed = refreshOrbotStatus()
        if (enabled && !installed) {
            return false
        }
        NativeBridge.setTorMode(enabled, ORBOT_SOCKS_HOST, ORBOT_SOCKS_PORT)
        applyWebViewTorProxy(enabled)
        return true
    }

    fun launchOrbot(): Boolean {
        return runCatching {
            val startIntent = Intent("org.torproject.android.intent.action.START").apply {
                setPackage(ORBOT_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(startIntent)
            true
        }.getOrElse {
            val launch = appContext.packageManager.getLaunchIntentForPackage(ORBOT_PACKAGE)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(launch)
                true
            } else {
                false
            }
        }
    }

    fun openOrbotStorePage() {
        runCatching {
            val market = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=$ORBOT_PACKAGE")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(market)
        }
    }

    fun startDirectUpload(
        targetUrl: String,
        fieldName: String,
        uri: Uri
    ) {
        val cleanUrl = targetUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return
        val safeField = fieldName.trim().ifEmpty { "file" }

        viewModelScope.launch(Dispatchers.IO) {
            val pfd = runCatching {
                appContext.contentResolver.openFileDescriptor(uri, "r")
            }.getOrNull() ?: return@launch

            var displayName = "upload.bin"
            var fileSize = pfd.statSize.coerceAtLeast(0L)
            val mimeType = appContext.contentResolver.getType(uri) ?: "application/octet-stream"

            runCatching {
                appContext.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) {
                            cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                        }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            val queried = cursor.getLong(sizeIdx)
                            if (queried > 0L) fileSize = queried
                        }
                    }
                }
            }

            val reqJson = JSONObject()
                .put("request_id", "direct-${UUID.randomUUID()}")
                .put("aggregation_key", "")
                .put("target_url", cleanUrl)
                .put("method", "POST")
                .put("body_kind", "multipart")
                .put("file_field_name", safeField)
                .put("file_name", displayName)
                .put("mime_type", mimeType)
                .put("file_size_bytes", fileSize)
                .put("parent_total_bytes", fileSize)
                .put("slice_start", 0L)
                .put("headers", JSONObject())
                .put("text_parts", org.json.JSONArray())
                .put("cookies", "")
                .toString()

            val uploadId = NativeBridge.startUpload(reqJson, pfd)
            if (uploadId != null) {
                UploadForegroundService.ensureRunning(appContext)
            }
        }
    }

    fun pauseUpload(uploadId: String) = NativeBridge.pauseUpload(uploadId)

    fun resumeUpload(uploadId: String) = NativeBridge.resumeUpload(uploadId)

    fun cancelUpload(uploadId: String) = NativeBridge.cancelUpload(uploadId)

    fun deleteHistory(uploadId: String) = NativeBridge.deleteHistory(uploadId)

    fun clearCompletedHistory() = NativeBridge.clearCompletedHistory()

    fun resumeAfterCaptcha(uploadId: String, freshCookies: String) =
        NativeBridge.resumeAfterCaptcha(uploadId, freshCookies)

    fun dismissCaptcha() = NativeBridge.dismissCaptchaBanner()

    fun refreshHistory() = NativeBridge.refreshHistoryFromNative("ALL")

    private fun checkOrbotInstalled(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo(ORBOT_PACKAGE, PackageManager.GET_ACTIVITIES)
            true
        }.getOrDefault(false)
    }

    private fun applyWebViewTorProxy(enabled: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
        val executor = { r: Runnable -> r.run() }
        runCatching {
            if (enabled) {
                val config = ProxyConfig.Builder()
                    .addProxyRule("socks5://$ORBOT_SOCKS_HOST:$ORBOT_SOCKS_PORT")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("localhost")
                    .build()
                ProxyController.getInstance().setProxyOverride(config, executor) {}
            } else {
                ProxyController.getInstance().clearProxyOverride(executor) {}
            }
        }
    }
}
