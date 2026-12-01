package com.putair.putair.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.putair.putair.PutInAirApp
import com.putair.putair.data.ChunkEntity
import com.putair.putair.data.UploadEntity
import com.putair.putair.tor.TorConnectionState
import com.putair.putair.upload.UploadDispatchRequest
import com.putair.putair.upload.UploadForegroundService
import com.putair.putair.upload.UploadTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class UploadFilterTab(val index: Int) {
    ACTIVE(0),
    QUEUED_PAUSED(1),
    COMPLETED(2),
    FAILED(3),
    ALL(4)
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as PutInAirApp
    private val repository = app.uploadRepository
    private val orbotProxyManager = app.orbotProxyManager
    private val uploadEngine = app.uploadEngine

    val allUploads: StateFlow<List<UploadEntity>> = repository.allUploads.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val activeUploads: StateFlow<List<UploadEntity>> = repository.activeUploads.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val queuedAndPausedUploads: StateFlow<List<UploadEntity>> = repository.queuedAndPausedUploads.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val completedUploads: StateFlow<List<UploadEntity>> = repository.completedUploads.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val failedUploads: StateFlow<List<UploadEntity>> = repository.failedUploads.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val chunksByUploadId: StateFlow>> = repository.chunksByUploadId.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyMap()
    )

    val liveTelemetry: StateFlow> = uploadEngine.telemetry
    val isTorEnabled: StateFlow<Boolean> = orbotProxyManager.isTorEnabled
    val torConnectionState: StateFlow<TorConnectionState> = orbotProxyManager.connectionState
    val activeProxyEndpoint: StateFlow<String?> = orbotProxyManager.activeProxyEndpoint

    private val _selectedTab = MutableStateFlow(UploadFilterTab.ACTIVE)
    val selectedTab: StateFlow<UploadFilterTab> = _selectedTab.asStateFlow()

    private val _showOrbotGuideDialog = MutableStateFlow(false)
    val showOrbotGuideDialog: StateFlow<Boolean> = _showOrbotGuideDialog.asStateFlow()

    private val _showQuickUploadDialog = MutableStateFlow(false)
    val showQuickUploadDialog: StateFlow<Boolean> = _showQuickUploadDialog.asStateFlow()

    fun selectTab(tab: UploadFilterTab) {
        _selectedTab.value = tab
    }

    fun toggleTorMode(enabled: Boolean) {
        viewModelScope.launch {
            val state = orbotProxyManager.setTorEnabled(enabled)
            if (enabled && (state == TorConnectionState.ORBOT_NOT_INSTALLED || state == TorConnectionState.ORBOT_OFF)) {
                _showOrbotGuideDialog.value = true
            }
        }
    }

    fun refreshTorStatus() {
        viewModelScope.launch {
            orbotProxyManager.refreshStatus()
        }
    }

    fun dismissOrbotGuideDialog() {
        _showOrbotGuideDialog.value = false
    }

    fun openQuickUploadDialog() {
        _showQuickUploadDialog.value = true
    }

    fun dismissQuickUploadDialog() {
        _showQuickUploadDialog.value = false
    }

    fun launchOrbotApp() {
        val intent = orbotProxyManager.buildLaunchOrbotIntent()
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { app.startActivity(intent) }
        } else {
            openOrbotInstallPage()
        }
    }

    fun openOrbotInstallPage() {
        val intent = orbotProxyManager.buildInstallOrbotIntent().apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }
    }

    fun dispatchBackgroundUpload(request: UploadDispatchRequest) {
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                request.fileUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        UploadForegroundService.dispatchUpload(app, request)
        _selectedTab.value = UploadFilterTab.ACTIVE
    }

    fun dispatchQuickUpload(
        fileUri: Uri,
        targetUrl: String,
        httpMethod: String,
        formFieldName: String,
        chunkSizeBytes: Long
    ) {
        val normalizedUrl = targetUrl.trim().let {
            if (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) {
                it
            } else if (it.lowercase().endsWith(".onion")) {
                "http://$it"
            } else {
                "https://$it"
            }
        }
        dispatchBackgroundUpload(
            UploadDispatchRequest(
                fileUri = fileUri,
                targetUrl = normalizedUrl,
                httpMethod = httpMethod,
                formFieldName = formFieldName.ifBlank { "file" },
                chunkSizeBytes = chunkSizeBytes
            )
        )
        _showQuickUploadDialog.value = false
    }

    fun pauseUpload(uploadId: String) {
        UploadForegroundService.sendControlAction(app, UploadForegroundService.ACTION_PAUSE, uploadId)
    }

    fun resumeUpload(uploadId: String) {
        UploadForegroundService.sendControlAction(app, UploadForegroundService.ACTION_RESUME, uploadId)
    }

    fun retryUpload(uploadId: String) {
        UploadForegroundService.sendControlAction(app, UploadForegroundService.ACTION_RETRY, uploadId)
    }

    fun retryFailedChunksOnly(uploadId: String, failedChunkIndices: List<Int>) {
        if (failedChunkIndices.isEmpty()) {
            retryUpload(uploadId)
            return
        }
        UploadForegroundService.sendControlAction(
            context = app,
            action = UploadForegroundService.ACTION_RETRY_CHUNKS,
            uploadId = uploadId,
            chunkIndices = failedChunkIndices
        )
    }

    fun cancelUpload(uploadId: String) {
        UploadForegroundService.sendControlAction(app, UploadForegroundService.ACTION_CANCEL, uploadId)
    }

    fun deleteUpload(uploadId: String) {
        viewModelScope.launch {
            repository.deleteUpload(uploadId)
        }
    }

    fun clearFinishedHistory() {
        viewModelScope.launch {
            repository.clearFinishedHistory()
        }
    }
}
