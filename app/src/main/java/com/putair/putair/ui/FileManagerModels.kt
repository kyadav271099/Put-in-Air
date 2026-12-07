package com.putair.putair.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.vector.ImageVector
import com.putair.putair.NativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Compose-compiler-stable immutable wrappers for collections so every Composable
 * accepting lists, sets, or maps is 100% skippable with zero `java.util.List` instability.
 */
@Immutable
data class StableList<T>(val items: List<T> = emptyList()) {
    val size: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()
    val isNotEmpty: Boolean get() = items.isNotEmpty()
    fun firstOrNull(): T? = items.firstOrNull()
}

@Immutable
data class StableSet<T>(val items: Set<T> = emptySet()) {
    val size: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()
    val isNotEmpty: Boolean get() = items.isNotEmpty()
    operator fun contains(element: T): Boolean = element in items
}

@Immutable
data class StableMap<K, V>(val entries: Map<K, V> = emptyMap()) {
    operator fun get(key: K): V? = entries[key]
}

fun <T> List<T>.toStableList(): StableList<T> =
    if (isEmpty()) StableList(emptyList()) else StableList(this)

fun <T> Set<T>.toStableSet(): StableSet<T> =
    if (isEmpty()) StableSet(emptySet()) else StableSet(this)

fun <K, V> Map<K, V>.toStableMap(): StableMap<K, V> =
    if (isEmpty()) StableMap(emptyMap()) else StableMap(this)

enum class FmFileKind {
    FOLDER,
    IMAGE,
    VIDEO,
    AUDIO,
    PDF,
    ARCHIVE,
    CODE,
    DOCUMENT,
    OTHER
}

@Immutable
data class FmProviderFieldUi(
    val name: String,
    val label: String,
    val help: String,
    val required: Boolean,
    val isPassword: Boolean,
    val defaultValue: String,
    val advanced: Boolean
)

@Immutable
data class FmProviderUi(
    val id: String,
    val name: String,
    val description: String,
    val authType: String,
    val fields: StableList<FmProviderFieldUi> = StableList()
)

@Immutable
data class FmAccountUi(
    val name: String,
    val providerType: String,
    val rootPath: String
)

@Immutable
data class FmFileEntryUi(
    val name: String,
    val path: String,
    val size: Long,
    val modTimeMs: Long,
    val isDir: Boolean,
    val mime: String,
    val readable: Boolean,
    val writable: Boolean,
    val id: String,
    val remoteId: String = "",
    val uniqueKey: String = "",
    val fileKind: FmFileKind = FmFileKind.OTHER,
    val formattedSize: String = "",
    val formattedDate: String = "—",
    val subtitle: String = ""
)

@Immutable
data class FmQuotaUi(
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val trashedBytes: Long = 0L,
    val available: Boolean = false
)

@Immutable
data class FmPrefsUi(
    val viewLayout: String = "detailed_list",
    val sortField: String = "name",
    val sortAsc: Boolean = true,
    val foldersFirst: Boolean = true,
    val showHidden: Boolean = false,
    val lastProviderType: String = "local",
    val lastAccountName: String = "device",
    val updatedAtMs: Long = 0L
)

@Immutable
data class FmWindowUi(
    val windowId: String,
    val providerType: String,
    val accountName: String,
    val currentPath: String,
    val folderLabel: String,
    val backStackSize: Int,
    val entries: StableList<FmFileEntryUi>,
    val quota: FmQuotaUi,
    val searchQuery: String,
    val isLoading: Boolean,
    val isRevalidating: Boolean = false,
    val loadSeq: Long = 0L,
    val needsAccountSetup: Boolean,
    val errorMessage: String,
    val errorCode: String = "",
    val errorCanConfigureClientId: Boolean = false
)

@Immutable
data class FmTransferUi(
    val id: String,
    val jobId: Long,
    val operation: String,
    val srcProviderType: String,
    val srcAccount: String,
    val srcPath: String,
    val dstProviderType: String,
    val dstAccount: String,
    val dstPath: String,
    val displayName: String,
    val isDir: Boolean,
    val status: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val etaSeconds: Long,
    val errorMessage: String
)

@Immutable
data class FmCatalogProviderUi(
    val id: String,
    val rcloneType: String,
    val subProvider: String,
    val displayName: String,
    val description: String,
    val category: String,
    val categoryLabel: String,
    val authKind: String,
    val authType: String,
    val accountCount: Int,
    val rcloneReady: Boolean,
    val isLocal: Boolean = false,
    val monogram: String = "CL",
    val subtitle: String = "",
    val accountPillText: String = "+ Connect"
) {
    val key: String get() = id
}

@Immutable
data class FmSubProviderOptionUi(
    val value: String,
    val label: String
)

@Immutable
data class FmSchemaFieldExampleUi(
    val value: String,
    val help: String,
    val provider: String = ""
)

@Immutable
data class FmSchemaFieldUi(
    val name: String,
    val label: String,
    val help: String,
    val defaultValue: String,
    val isRequired: Boolean,
    val isPassword: Boolean,
    val isAdvanced: Boolean,
    val fieldType: String,
    val providerFilter: String,
    val examples: StableList<FmSchemaFieldExampleUi> = StableList()
)

@Immutable
data class FmProviderSchemaUi(
    val providerId: String,
    val rcloneType: String,
    val subProvider: String,
    val displayName: String,
    val description: String,
    val category: String,
    val categoryLabel: String,
    val authKind: String,
    val authType: String,
    val requiresOAuth: Boolean = false,
    val rcloneReady: Boolean,
    val fromLiveSchema: Boolean,
    val savedClientId: String = "",
    val savedClientSecret: String = "",
    val subProviders: StableList<FmSubProviderOptionUi> = StableList(),
    val fields: StableList<FmSchemaFieldUi> = StableList()
)

@Immutable
data class FmConfigStepOptionUi(
    val name: String,
    val help: String,
    val defaultValue: String,
    val isRequired: Boolean,
    val isPassword: Boolean,
    val exclusive: Boolean,
    val examples: StableList<FmSchemaFieldExampleUi> = StableList()
)

@Immutable
data class FmConfigStepResultUi(
    val ok: Boolean = false,
    val done: Boolean = false,
    val state: String = "",
    val error: String = "",
    val option: FmConfigStepOptionUi? = null,
    val accountName: String = "",
    val providerType: String = "",
    val rcloneType: String = "",
    val subProvider: String = ""
)

@Immutable
data class FmOAuthStatusUi(
    val ok: Boolean = false,
    val status: String = "idle",
    val accountName: String = "",
    val providerType: String = "",
    val authUrl: String = "",
    val authUrlSeq: Long = 0L,
    val error: String = "",
    val nextState: String = "",
    val nextOption: FmConfigStepOptionUi? = null
)

@Immutable
data class FmOAuthBrowserRequest(
    val authUrl: String,
    val authUrlSeq: Long = 0L,
    val accountName: String,
    val providerId: String,
    val providerDisplayName: String,
    val subProvider: String = ""
)

@Immutable
data class FmStateSnapshot(
    val stateVersion: Long = 0L,
    val initialized: Boolean = false,
    val rcloneAvailable: Boolean = false,
    val providerCount: Int = 0,
    val activeProviderId: String = "local",
    val activeProviderDisplayName: String = "",
    val activeRcloneType: String = "local",
    val activeSubProvider: String = "",
    val prefs: FmPrefsUi = FmPrefsUi(),
    val providers: StableList<FmProviderUi> = StableList(),
    val allAccounts: StableList<FmAccountUi> = StableList(),
    val accountsForActiveProvider: StableList<FmAccountUi> = StableList(),
    val activeWindowId: String = "",
    val windows: StableList<FmWindowUi> = StableList(),
    val entries: StableList<FmFileEntryUi> = StableList(),
    val quota: FmQuotaUi = FmQuotaUi(),
    val activeTransfers: StableList<FmTransferUi> = StableList(),
    val activeTransferCount: Int = 0
) {
    val activeWindow: FmWindowUi?
        get() = windows.items.firstOrNull { it.windowId == activeWindowId } ?: windows.firstOrNull()
}

@Immutable
data class FmClipboardSelection(
    val mode: String, // "copy" | "move"
    val srcRemote: String,
    val srcProviderType: String,
    val items: StableList<FmFileEntryUi>
)

@Immutable
data class FmStagedFile(
    val localPath: String,
    val displayName: String,
    val size: Long
)

@Immutable
data class FmTransientMessage(
    val id: Long,
    val text: String
)

/**
 * In-window overlays rendered directly inside [FileManagerScreen]'s root Box.
 * Zero `ModalBottomSheet` windows or HWUI `CanvasContext` teardown bursts.
 */
@Immutable
sealed interface FmOverlayState {
    @Immutable
    data object None : FmOverlayState

    @Immutable
    data object AccountSwitcher : FmOverlayState

    @Immutable
    data object ProviderCatalog : FmOverlayState

    @Immutable
    data object SortAndLayout : FmOverlayState

    @Immutable
    data object FabActions : FmOverlayState

    @Immutable
    data class ItemActions(val entry: FmFileEntryUi) : FmOverlayState

    @Immutable
    data class AddAccount(
        val tab: AddAccountTab,
        val providerId: String,
        val subProvider: String = ""
    ) : FmOverlayState

    @Immutable
    data class CopyMove(
        val mode: String,
        val items: StableList<FmFileEntryUi>
    ) : FmOverlayState

    @Immutable
    data class Properties(val entry: FmFileEntryUi) : FmOverlayState

    @Immutable
    data class OAuthClientConfig(
        val accountName: String,
        val providerId: String,
        val providerDisplayName: String
    ) : FmOverlayState
}

@Immutable
sealed interface FmConfirmDialogState {
    @Immutable
    data object None : FmConfirmDialogState

    @Immutable
    data object CreateFolder : FmConfirmDialogState

    @Immutable
    data class Rename(val entry: FmFileEntryUi) : FmConfirmDialogState

    @Immutable
    data class Delete(val items: StableList<FmFileEntryUi>) : FmConfirmDialogState

    @Immutable
    data object EmptyTrash : FmConfirmDialogState
}

/**
 * Single consolidated `@Immutable` UI state for [FileManagerScreen].
 * Replaces 20+ scattered `MutableState`s so every sub-composable is 100% skippable.
 */
@Immutable
data class FmScreenUiState(
    val snapshot: FmStateSnapshot = FmStateSnapshot(),
    val hasLocalAllFilesAccess: Boolean = true,
    val selectedPaths: StableSet<String> = StableSet(),
    val clipboard: FmClipboardSelection? = null,
    val searchExpanded: Boolean = false,
    val searchInput: String = "",
    val overlay: FmOverlayState = FmOverlayState.None,
    val oauthActive: Boolean = false,
    val oauthStatus: String = "idle",
    val oauthBusy: Boolean = false,
    val oauthStatusMessage: String = "",
    val lastOpenedAuthUrlSeq: Long = 0L,
    val activeOAuthAccountName: String = "",
    val activeOAuthProviderId: String = "",
    val activeOAuthDisplayName: String = "",
    val activeOAuthSubProvider: String = "",
    val activeOAuthBrowser: FmOAuthBrowserRequest? = null,
    val pendingOAuthStep: FmOAuthStatusUi? = null,
    val oauthErrorNotice: String? = null,
    val confirmDialog: FmConfirmDialogState = FmConfirmDialogState.None,
    val isRefreshing: Boolean = false,
    val refreshTargetSeq: Long = -1L,
    val dismissedErrorKey: String = "",
    val message: FmTransientMessage? = null
) {
    val activeWindow: FmWindowUi? get() = snapshot.activeWindow
    val activeWindowId: String get() = activeWindow?.windowId ?: snapshot.activeWindowId
    val activeErrorKey: String
        get() = activeWindow?.takeIf { it.errorMessage.isNotBlank() }?.let { win ->
            "${win.windowId}:${win.loadSeq}:${win.errorCode}:${win.errorMessage}"
        }.orEmpty()
    val activeProviderType: String
        get() = activeWindow?.providerType
            ?: snapshot.activeProviderId.ifBlank { snapshot.prefs.lastProviderType }
    val activeAccountName: String
        get() = activeWindow?.accountName ?: snapshot.prefs.lastAccountName
    val entries: StableList<FmFileEntryUi>
        get() = activeWindow?.entries ?: snapshot.entries
    val quota: FmQuotaUi
        get() = activeWindow?.quota ?: snapshot.quota
    val isMultiSelect: Boolean get() = selectedPaths.isNotEmpty
    val activeProviderName: String
        get() = snapshot.activeProviderDisplayName
            .takeIf { it.isNotBlank() && snapshot.activeProviderId.equals(activeProviderType, ignoreCase = true) }
            ?: snapshot.providers.items.firstOrNull { it.id.equals(activeProviderType, ignoreCase = true) }?.name
            ?: activeProviderType.replaceFirstChar { it.uppercase() }
    val canGoBackInWindow: Boolean
        get() {
            val win = activeWindow ?: return false
            return win.backStackSize > 0 ||
                (activeProviderType == "local" &&
                    win.currentPath.trimEnd('/') != "/storage/emulated/0" &&
                    win.currentPath != "/") ||
                (activeProviderType != "local" && win.currentPath.isNotBlank())
        }
    val shouldWatchStateVersion: Boolean
        get() = !snapshot.initialized ||
            activeWindow?.isLoading == true ||
            activeWindow?.isRevalidating == true ||
            snapshot.activeTransfers.isNotEmpty ||
            isRefreshing ||
            oauthActive
}

/**
 * Thin `@Stable` UI state coordinator backed by `MutableStateFlow<FmScreenUiState>`.
 * Dispatches ALL `NativeBridge.fm*` RPCs on `Dispatchers.IO` and ALL JSON parsing on
 * `Dispatchers.Default`. Performs ZERO sorting, filtering, or networking in Kotlin.
 */
@Stable
class FileManagerController(
    private val scope: CoroutineScope
) {
    private val msgIdCounter = AtomicLong(1L)
    private val oauthPollInFlight = AtomicBoolean(false)
    private val versionCheckInFlight = AtomicBoolean(false)
    private val lastSeenStateVersion = AtomicLong(-1L)
    private var searchDebounceJob: Job? = null
    private var refreshFailsafeJob: Job? = null
    private var lastSyncedWindowId: String = ""

    private val _uiState = MutableStateFlow(
        FmScreenUiState(hasLocalAllFilesAccess = FileManagerStorageGlue.hasAllFilesAccess())
    )
    val uiState: StateFlow<FmScreenUiState> = _uiState.asStateFlow()

    fun showMessage(text: String) {
        if (text.isBlank()) return
        _uiState.update {
            it.copy(message = FmTransientMessage(msgIdCounter.incrementAndGet(), text))
        }
    }

    fun consumeMessage(id: Long) {
        _uiState.update { current ->
            if (current.message?.id == id) current.copy(message = null) else current
        }
    }

    fun syncAllFilesAccessOnResume() {
        val nowGranted = FileManagerStorageGlue.hasAllFilesAccess()
        val prev = _uiState.value
        if (nowGranted == prev.hasLocalAllFilesAccess) return
        _uiState.update { it.copy(hasLocalAllFilesAccess = nowGranted) }
        if (prev.activeProviderType == "local" && prev.activeWindowId.isNotBlank()) {
            refresh(showSpinner = false)
        }
    }

    /**
     * Starts non-blocking Rust OAuth login and enables the single reactive 250ms poller.
     */
    fun startOAuthLogin(
        context: Context,
        accountName: String,
        providerType: String,
        providerDisplayName: String,
        subProvider: String,
        paramsJson: String
    ) {
        val winId = _uiState.value.activeWindowId
        _uiState.update {
            it.copy(
                oauthActive = true,
                oauthStatus = "starting",
                oauthBusy = true,
                oauthStatusMessage = "Starting secure sign-in…",
                lastOpenedAuthUrlSeq = 0L,
                activeOAuthAccountName = accountName,
                activeOAuthProviderId = providerType,
                activeOAuthDisplayName = providerDisplayName.ifBlank { providerType },
                activeOAuthSubProvider = subProvider,
                activeOAuthBrowser = null,
                pendingOAuthStep = null,
                oauthErrorNotice = null
            )
        }
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmStartOAuthLogin(
                    windowId = winId,
                    accountName = accountName,
                    providerType = providerType,
                    paramsJson = paramsJson
                )
            }
            val parsed = withContext(Dispatchers.Default) { parseFmOAuthStatus(raw) }
            applyOAuthStatus(context, parsed)
        }
    }

    /**
     * Patches an existing cloud account with the user's own OAuth `client_id`/`client_secret`,
     * persists the credentials in Rust SQLite WAL, and launches seamless in-app re-authorization
     * without removing the existing account if cancelled.
     */
    fun updateOAuthClient(
        context: Context,
        accountName: String,
        providerType: String,
        providerDisplayName: String,
        clientId: String,
        clientSecret: String
    ) {
        val winId = _uiState.value.activeWindowId
        val cleanAcct = accountName.trim()
        val cleanCid = clientId.trim()
        val cleanCsec = clientSecret.trim()
        if (cleanAcct.isBlank() || cleanCid.isBlank()) {
            showMessage("Enter a valid Client ID to continue")
            return
        }
        _uiState.update {
            it.copy(
                overlay = FmOverlayState.None,
                dismissedErrorKey = "",
                oauthActive = true,
                oauthStatus = "starting",
                oauthBusy = true,
                oauthStatusMessage = "Updating Client ID & reconnecting…",
                lastOpenedAuthUrlSeq = 0L,
                activeOAuthAccountName = cleanAcct,
                activeOAuthProviderId = providerType,
                activeOAuthDisplayName = providerDisplayName.ifBlank { providerType },
                activeOAuthSubProvider = "",
                activeOAuthBrowser = null,
                pendingOAuthStep = null,
                oauthErrorNotice = null
            )
        }
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmUpdateOAuthClient(
                    windowId = winId,
                    accountName = cleanAcct,
                    providerType = providerType,
                    clientId = cleanCid,
                    clientSecret = cleanCsec
                )
            }
            val parsed = withContext(Dispatchers.Default) { parseFmOAuthStatus(raw) }
            applyOAuthStatus(context, parsed)
        }
    }

    fun dismissErrorBanner() {
        _uiState.update { current ->
            val key = current.activeErrorKey
            if (key.isBlank() || current.dismissedErrorKey == key) {
                current
            } else {
                current.copy(dismissedErrorKey = key)
            }
        }
    }

    /**
     * Submits an interactive OAuth step answer (non-blocking in Rust) and re-engages
     * the single reactive poller so any subsequent authUrl, step, or completion fires immediately.
     */
    fun continueOAuthStep(context: Context, answer: String) {
        _uiState.update {
            it.copy(
                oauthActive = true,
                oauthStatus = "starting",
                oauthBusy = true,
                oauthStatusMessage = "Continuing sign-in…",
                pendingOAuthStep = null,
                oauthErrorNotice = null
            )
        }
        scope.launch {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmContinueOAuthStep(answer) }
            val parsed = withContext(Dispatchers.Default) { parseFmOAuthStatus(raw) }
            applyOAuthStatus(context, parsed)
        }
    }

    /**
     * Cancels any active in-app OAuth session cleanly.
     */
    fun cancelOAuthLogin(context: Context) {
        _uiState.update {
            it.copy(
                oauthActive = false,
                oauthStatus = "cancelled",
                oauthBusy = false,
                oauthStatusMessage = "",
                lastOpenedAuthUrlSeq = 0L,
                activeOAuthBrowser = null,
                pendingOAuthStep = null,
                oauthErrorNotice = null
            )
        }
        scope.launch(Dispatchers.IO) {
            NativeBridge.fmCancelOAuthLogin()
        }
    }

    /**
     * Single-flight poll tick driven by `FileManagerScreen`'s reactive `LaunchedEffect(uiState.oauthActive)`
     * and `ON_RESUME`. Never blocks the main thread.
     */
    fun pollOAuthStatusOnce(context: Context) {
        if (!oauthPollInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) { NativeBridge.fmGetOAuthStatusJson() }
                val parsed = withContext(Dispatchers.Default) { parseFmOAuthStatus(raw) }
                applyOAuthStatus(context, parsed)
            } finally {
                oauthPollInFlight.set(false)
            }
        }
    }

    fun clearPendingOAuthStep() {
        _uiState.update {
            if (it.pendingOAuthStep == null && it.oauthErrorNotice == null) {
                it
            } else {
                it.copy(pendingOAuthStep = null, oauthErrorNotice = null)
            }
        }
    }

    fun onOAuthFailed(context: Context, error: String) {
        val cleanErr = error.ifBlank { "OAuth sign-in failed." }
        _uiState.update {
            it.copy(
                oauthActive = false,
                oauthStatus = "error",
                oauthBusy = false,
                oauthStatusMessage = "",
                activeOAuthBrowser = null,
                pendingOAuthStep = null,
                oauthErrorNotice = cleanErr
            )
        }
        showMessage(cleanErr)
    }

    private fun applyOAuthStatus(context: Context, parsed: FmOAuthStatusUi) {
        val cur = _uiState.value
        when (parsed.status) {
            "starting" -> {
                if (cur.oauthActive) {
                    _uiState.update {
                        it.copy(
                            oauthStatus = "starting",
                            oauthBusy = true,
                            oauthStatusMessage = it.oauthStatusMessage.ifBlank { "Starting secure sign-in…" }
                        )
                    }
                }
            }

            "waiting_for_browser" -> {
                if (parsed.authUrl.isNotBlank()) {
                    val isNewUrl = parsed.authUrlSeq != cur.lastOpenedAuthUrlSeq ||
                        cur.activeOAuthBrowser?.authUrl != parsed.authUrl
                    if (isNewUrl) {
                        val resolvedProvider = parsed.providerType.ifBlank { cur.activeOAuthProviderId }
                        val resolvedAccount = parsed.accountName.ifBlank { cur.activeOAuthAccountName }
                        val resolvedDisplay = cur.activeOAuthDisplayName.ifBlank { resolvedProvider }
                        val req = FmOAuthBrowserRequest(
                            authUrl = parsed.authUrl,
                            authUrlSeq = parsed.authUrlSeq,
                            accountName = resolvedAccount,
                            providerId = resolvedProvider,
                            providerDisplayName = resolvedDisplay,
                            subProvider = cur.activeOAuthSubProvider
                        )
                        _uiState.update {
                            it.copy(
                                oauthActive = true,
                                oauthStatus = "waiting_for_browser",
                                oauthBusy = false,
                                oauthStatusMessage = "Waiting for browser authorization…",
                                lastOpenedAuthUrlSeq = parsed.authUrlSeq,
                                activeOAuthBrowser = req,
                                pendingOAuthStep = null,
                                oauthErrorNotice = null
                            )
                        }
                    } else if (cur.oauthBusy) {
                        _uiState.update {
                            it.copy(
                                oauthStatus = "waiting_for_browser",
                                oauthBusy = false,
                                oauthStatusMessage = "Waiting for browser authorization…"
                            )
                        }
                    }
                }
            }

            "exchanging_token" -> {
                _uiState.update {
                    it.copy(
                        oauthActive = true,
                        oauthStatus = "exchanging_token",
                        oauthBusy = true,
                        oauthStatusMessage = "Completing secure sign-in…"
                    )
                }
            }

            "completed" -> {
                val winId = cur.activeWindowId
                val resolvedProvider = parsed.providerType
                    .ifBlank { cur.activeOAuthBrowser?.providerId.orEmpty() }
                    .ifBlank { cur.activeOAuthProviderId }
                val resolvedAccount = parsed.accountName
                    .ifBlank { cur.activeOAuthBrowser?.accountName.orEmpty() }
                    .ifBlank { cur.activeOAuthAccountName }

                _uiState.update {
                    it.copy(
                        overlay = FmOverlayState.None,
                        oauthActive = false,
                        oauthStatus = "completed",
                        oauthBusy = false,
                        oauthStatusMessage = "",
                        lastOpenedAuthUrlSeq = 0L,
                        activeOAuthBrowser = null,
                        pendingOAuthStep = null,
                        oauthErrorNotice = null
                    )
                }
                if (resolvedAccount.isNotBlank()) {
                    showMessage("Connected $resolvedAccount")
                } else {
                    showMessage("Cloud account connected")
                }
                if (winId.isNotBlank() && resolvedAccount.isNotBlank()) {
                    dispatchSnapshot {
                        NativeBridge.fmSelectAccount(winId, resolvedAccount)
                    }
                } else {
                    hydrateFromNative()
                }
            }

            "needs_step" -> {
                _uiState.update { state ->
                    val nextOverlay = if (state.overlay is FmOverlayState.AddAccount) {
                        state.overlay
                    } else {
                        FmOverlayState.AddAccount(
                            tab = AddAccountTab.CONFIGURE,
                            providerId = parsed.providerType
                                .ifBlank { state.activeOAuthBrowser?.providerId.orEmpty() }
                                .ifBlank { state.activeOAuthProviderId.ifBlank { state.activeProviderType } },
                            subProvider = state.activeOAuthBrowser?.subProvider
                                ?: state.activeOAuthSubProvider
                        )
                    }
                    state.copy(
                        overlay = nextOverlay,
                        oauthActive = false,
                        oauthStatus = "needs_step",
                        oauthBusy = false,
                        oauthStatusMessage = "",
                        activeOAuthBrowser = null,
                        pendingOAuthStep = parsed,
                        oauthErrorNotice = null
                    )
                }
            }

            "error" -> {
                if (cur.oauthActive || cur.activeOAuthBrowser != null) {
                    onOAuthFailed(context, parsed.error)
                }
            }

            "cancelled", "idle" -> {
                if (cur.oauthActive || cur.activeOAuthBrowser != null) {
                    _uiState.update {
                        it.copy(
                            oauthActive = false,
                            oauthStatus = parsed.status,
                            oauthBusy = false,
                            oauthStatusMessage = "",
                            activeOAuthBrowser = null
                        )
                    }
                }
            }
        }
    }

    fun checkOAuthStatusOnResume(context: Context) {
        val cur = _uiState.value
        val shouldCheck = cur.oauthActive || cur.activeOAuthBrowser != null
        if (!shouldCheck) return
        pollOAuthStatusOnce(context)
    }

    fun hydrateFromNative() {
        dispatchSnapshot { NativeBridge.fmGetStateJson() }
    }

    fun selectProvider(providerId: String) {
        val winId = _uiState.value.activeWindowId
        closeOverlay()
        if (winId.isBlank()) return
        dispatchSnapshot { NativeBridge.fmSelectProvider(winId, providerId) }
    }

    fun selectAccount(accountName: String) {
        val winId = _uiState.value.activeWindowId
        closeOverlay()
        if (winId.isBlank()) return
        dispatchSnapshot { NativeBridge.fmSelectAccount(winId, accountName) }
    }

    fun onAccountConnected(providerType: String, accountName: String) {
        val winId = _uiState.value.activeWindowId
        _uiState.update {
            it.copy(
                overlay = FmOverlayState.None,
                activeOAuthBrowser = null,
                pendingOAuthStep = null,
                oauthErrorNotice = null
            )
        }
        showMessage("Connected $accountName")
        if (winId.isNotBlank()) {
            dispatchSnapshot {
                NativeBridge.fmSelectProvider(winId, providerType)
                NativeBridge.fmSelectAccount(winId, accountName)
            }
        } else {
            hydrateFromNative()
        }
    }

    fun onRcloneConfImported(count: Int) {
        closeOverlay()
        showMessage("Imported $count remote(s) from rclone.conf")
        hydrateFromNative()
    }

    fun createWindow() {
        dispatchSnapshot { NativeBridge.fmCreateWindow() }
    }

    fun switchWindow(windowId: String) {
        if (windowId == _uiState.value.activeWindowId) return
        dispatchSnapshot { NativeBridge.fmSwitchWindow(windowId) }
    }

    fun closeWindow(windowId: String) {
        dispatchSnapshot { NativeBridge.fmCloseWindow(windowId) }
    }

    fun navigate(path: String) {
        val winId = _uiState.value.activeWindowId
        if (winId.isBlank()) return
        dispatchSnapshot { NativeBridge.fmNavigate(winId, path) }
    }

    fun navigateBack() {
        val winId = _uiState.value.activeWindowId
        if (winId.isBlank()) return
        dispatchSnapshot { NativeBridge.fmNavigateBack(winId) }
    }

    /**
     * Lock-free 80ms version check: reads the Rust `AtomicU64` version via JNI with zero string
     * allocations and only fetches/parses the JSON snapshot when Rust has actually mutated state.
     */
    suspend fun checkStateVersionAndHydrateIfChanged() {
        if (!versionCheckInFlight.compareAndSet(false, true)) return
        try {
            val ver = withContext(Dispatchers.IO) { NativeBridge.fmGetStateVersion() }
            if (ver > 0L && ver != lastSeenStateVersion.get()) {
                val snap = fetchAndParseSnapshot { NativeBridge.fmGetStateJson() }
                lastSeenStateVersion.set(maxOf(ver, snap.stateVersion))
                applySnapshot(snap)
            }
        } finally {
            versionCheckInFlight.set(false)
        }
    }

    fun refresh(showSpinner: Boolean = true) {
        val cur = _uiState.value
        val winId = cur.activeWindowId
        if (winId.isBlank()) return
        if (showSpinner) {
            val baseSeq = cur.activeWindow?.loadSeq ?: 0L
            _uiState.update {
                it.copy(
                    isRefreshing = true,
                    refreshTargetSeq = baseSeq,
                    dismissedErrorKey = ""
                )
            }
            refreshFailsafeJob?.cancel()
            refreshFailsafeJob = scope.launch {
                delay(15_000L)
                _uiState.update { state ->
                    if (state.isRefreshing) {
                        state.copy(isRefreshing = false, refreshTargetSeq = -1L)
                    } else {
                        state
                    }
                }
                hydrateFromNative()
            }
        } else {
            _uiState.update { it.copy(dismissedErrorKey = "") }
        }
        dispatchSnapshot(clearRefreshing = false) { NativeBridge.fmRefresh(winId) }
    }

    fun updateViewPrefs(
        layout: String = _uiState.value.snapshot.prefs.viewLayout,
        sortField: String = _uiState.value.snapshot.prefs.sortField,
        sortAsc: Boolean = _uiState.value.snapshot.prefs.sortAsc,
        foldersFirst: Boolean = _uiState.value.snapshot.prefs.foldersFirst,
        showHidden: Boolean = _uiState.value.snapshot.prefs.showHidden
    ) {
        dispatchSnapshot {
            NativeBridge.fmUpdateViewPrefs(layout, sortField, sortAsc, foldersFirst, showHidden)
        }
    }

    fun toggleSearchBar() {
        val cur = _uiState.value
        val nextExpanded = !cur.searchExpanded
        _uiState.update {
            it.copy(
                searchExpanded = nextExpanded,
                searchInput = if (nextExpanded) it.searchInput else ""
            )
        }
        if (!nextExpanded && cur.searchInput.isNotEmpty() && cur.activeWindowId.isNotBlank()) {
            searchDebounceJob?.cancel()
            val winId = cur.activeWindowId
            dispatchSnapshot { NativeBridge.fmSetSearchQuery(winId, "") }
        }
    }

    fun closeSearchBar() {
        val cur = _uiState.value
        if (!cur.searchExpanded && cur.searchInput.isEmpty()) return
        searchDebounceJob?.cancel()
        _uiState.update { it.copy(searchExpanded = false, searchInput = "") }
        if (cur.activeWindowId.isNotBlank()) {
            val winId = cur.activeWindowId
            dispatchSnapshot { NativeBridge.fmSetSearchQuery(winId, "") }
        }
    }

    fun onSearchInputChanged(query: String) {
        val winId = _uiState.value.activeWindowId
        _uiState.update { it.copy(searchInput = query) }
        if (winId.isBlank()) return
        searchDebounceJob?.cancel()
        searchDebounceJob = scope.launch {
            delay(180L)
            val snap = fetchAndParseSnapshot { NativeBridge.fmSetSearchQuery(winId, query) }
            applySnapshot(snap)
        }
    }

    fun onEntryClick(entry: FmFileEntryUi) {
        val cur = _uiState.value
        when {
            cur.isMultiSelect -> toggleSelection(entry.path)
            entry.isDir -> navigate(entry.path)
            else -> openOverlay(FmOverlayState.Properties(entry))
        }
    }

    fun onEntryLongClick(entry: FmFileEntryUi) {
        toggleSelection(entry.path)
    }

    fun toggleSelection(path: String) {
        _uiState.update { cur ->
            val next = if (path in cur.selectedPaths) {
                cur.selectedPaths.items - path
            } else {
                cur.selectedPaths.items + path
            }
            cur.copy(selectedPaths = next.toStableSet())
        }
    }

    fun toggleSelectAll() {
        _uiState.update { cur ->
            val allEntries = cur.entries.items
            val allSelected = allEntries.isNotEmpty() && cur.selectedPaths.size == allEntries.size
            val next = if (allSelected) emptySet() else allEntries.mapTo(HashSet(allEntries.size)) { it.path }
            cur.copy(selectedPaths = next.toStableSet())
        }
    }

    fun clearSelection() {
        _uiState.update { cur ->
            if (cur.selectedPaths.isEmpty) cur else cur.copy(selectedPaths = StableSet())
        }
    }

    fun selectedEntries(): StableList<FmFileEntryUi> {
        val cur = _uiState.value
        if (cur.selectedPaths.isEmpty) return StableList()
        return cur.entries.items.filter { it.path in cur.selectedPaths }.toStableList()
    }

    fun openOverlay(overlay: FmOverlayState) {
        _uiState.update { it.copy(overlay = overlay) }
    }

    fun closeOverlay() {
        _uiState.update { cur ->
            if (cur.overlay is FmOverlayState.None &&
                cur.pendingOAuthStep == null &&
                cur.oauthErrorNotice == null
            ) {
                cur
            } else {
                cur.copy(
                    overlay = FmOverlayState.None,
                    pendingOAuthStep = null,
                    oauthErrorNotice = null
                )
            }
        }
    }

    fun openConfirmDialog(dialog: FmConfirmDialogState) {
        _uiState.update { it.copy(confirmDialog = dialog) }
    }

    fun closeConfirmDialog() {
        _uiState.update { cur ->
            if (cur.confirmDialog is FmConfirmDialogState.None) {
                cur
            } else {
                cur.copy(confirmDialog = FmConfirmDialogState.None)
            }
        }
    }

    fun stageClipboard(mode: String, items: StableList<FmFileEntryUi>) {
        val cur = _uiState.value
        val srcRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        _uiState.update {
            it.copy(
                clipboard = FmClipboardSelection(
                    mode = mode,
                    srcRemote = srcRemote,
                    srcProviderType = cur.activeProviderType,
                    items = items
                ),
                overlay = FmOverlayState.None,
                selectedPaths = StableSet()
            )
        }
        showMessage(
            "Navigate to any folder or window and tap ${if (mode == "move") "Move Here" else "Paste Here"}"
        )
    }

    fun clearClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun pasteClipboardHere() {
        val cur = _uiState.value
        val clip = cur.clipboard ?: return
        val dstRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        val dstDir = cur.activeWindow?.currentPath.orEmpty()
        closeOverlay()
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmStartTransfer(
                    mode = clip.mode,
                    srcRemote = clip.srcRemote,
                    srcPathsJson = buildEntriesTransferJson(clip.items.items),
                    dstRemote = dstRemote,
                    dstDirPath = dstDir
                )
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                _uiState.update { it.copy(clipboard = null) }
                showMessage("Started ${clip.mode} of ${clip.items.size} item(s)")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Transfer failed" })
            }
        }
    }

    fun startCopyOrMove(
        mode: String,
        items: StableList<FmFileEntryUi>,
        dstRemote: String,
        dstDirPath: String
    ) {
        val cur = _uiState.value
        val srcRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        _uiState.update { it.copy(overlay = FmOverlayState.None, selectedPaths = StableSet()) }
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmStartTransfer(
                    mode = mode,
                    srcRemote = srcRemote,
                    srcPathsJson = buildEntriesTransferJson(items.items),
                    dstRemote = dstRemote,
                    dstDirPath = dstDirPath
                )
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Started $mode of ${items.size} item(s) to $dstRemote")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Transfer failed to start" })
            }
        }
    }

    fun startQuickDownload(context: Context, items: List<FmFileEntryUi>) {
        if (items.isEmpty()) return
        val cur = _uiState.value
        val srcRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        _uiState.update { it.copy(overlay = FmOverlayState.None, selectedPaths = StableSet()) }
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                val dstDir = FileManagerStorageGlue.defaultDownloadDirPath(context)
                NativeBridge.fmStartTransfer(
                    mode = "download",
                    srcRemote = srcRemote,
                    srcPathsJson = buildEntriesTransferJson(items),
                    dstRemote = "local",
                    dstDirPath = dstDir
                )
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Downloading ${items.size} item(s) to PutInAir Downloads")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Download failed" })
            }
        }
    }

    fun startDownloadToTree(context: Context, treeUri: Uri, items: List<FmFileEntryUi>) {
        if (items.isEmpty()) return
        val cur = _uiState.value
        val srcRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                val dstDir = FileManagerStorageGlue.resolveDocumentTreePath(context, treeUri)
                NativeBridge.fmStartTransfer(
                    mode = "download",
                    srcRemote = srcRemote,
                    srcPathsJson = buildEntriesTransferJson(items),
                    dstRemote = "local",
                    dstDirPath = dstDir
                )
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Downloading ${items.size} item(s)…")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Download failed" })
            }
        }
    }

    fun uploadSafUris(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val cur = _uiState.value
        val dstRemote = if (cur.activeProviderType == "local") "device" else cur.activeAccountName
        val dstPath = cur.activeWindow?.currentPath.orEmpty()
        showMessage("Staging ${uris.size} file(s) for upload…")
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                val staged = FileManagerStorageGlue.stageSafUrisForUpload(context, uris)
                if (staged.isEmpty()) {
                    "{\"ok\":false,\"error\":\"Could not read selected files\"}"
                } else {
                    NativeBridge.fmStartTransfer(
                        mode = "upload",
                        srcRemote = "local",
                        srcPathsJson = buildStagedFilesTransferJson(staged),
                        dstRemote = dstRemote,
                        dstDirPath = dstPath
                    )
                }
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Upload started in background")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Upload failed to start" })
            }
        }
    }

    fun cancelTransfer(transferId: String) {
        scope.launch {
            withContext(Dispatchers.IO) { NativeBridge.fmCancelTransfer(transferId) }
            hydrateFromNative()
        }
    }

    fun createFolder(name: String) {
        val winId = _uiState.value.activeWindowId
        closeConfirmDialog()
        if (winId.isBlank()) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmCreateFolder(winId, name) }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Created folder \"$name\"")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Failed to create folder" })
            }
        }
    }

    fun renameEntry(entry: FmFileEntryUi, newName: String) {
        val winId = _uiState.value.activeWindowId
        _uiState.update { it.copy(confirmDialog = FmConfirmDialogState.None, selectedPaths = StableSet()) }
        if (winId.isBlank()) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmRenameEntry(winId, entry.path, newName, entry.isDir)
            }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Renamed to \"$newName\"")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Rename failed" })
            }
        }
    }

    fun deleteEntries(items: StableList<FmFileEntryUi>) {
        val winId = _uiState.value.activeWindowId
        _uiState.update { it.copy(confirmDialog = FmConfirmDialogState.None, selectedPaths = StableSet()) }
        if (winId.isBlank() || items.isEmpty) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmDeleteEntries(winId, buildEntriesTransferJson(items.items))
            }
            val parsed = withContext(Dispatchers.Default) {
                runCatching {
                    val obj = JSONObject(raw)
                    Triple(
                        obj.optBoolean("ok", false),
                        obj.optInt("deleted", items.size),
                        obj.optString("error", "")
                    )
                }.getOrDefault(Triple(false, 0, "Delete failed"))
            }
            if (parsed.first) {
                showMessage("Deleted ${parsed.second} item(s)")
                hydrateFromNative()
            } else {
                showMessage(parsed.third.ifBlank { "Delete failed" })
            }
        }
    }

    fun emptyTrash() {
        val cur = _uiState.value
        val winId = cur.activeWindowId
        val account = cur.activeAccountName
        closeConfirmDialog()
        if (winId.isBlank()) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmEmptyTrash(winId) }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Trash emptied for $account")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Empty trash not supported" })
            }
        }
    }

    fun deleteRemoteAccount(accountName: String) {
        scope.launch {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmDeleteRemote(accountName) }
            val parsed = parseOkError(raw)
            if (parsed.first) {
                showMessage("Disconnected $accountName")
                hydrateFromNative()
            } else {
                showMessage(parsed.second.ifBlank { "Failed to remove account" })
            }
        }
    }

    fun requestPublicLink(entry: FmFileEntryUi, onLinkReady: (String) -> Unit) {
        val winId = _uiState.value.activeWindowId
        closeOverlay()
        if (winId.isBlank()) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) { NativeBridge.fmGetPublicLink(winId, entry.path) }
            val parsed = withContext(Dispatchers.Default) {
                runCatching {
                    val obj = JSONObject(raw)
                    Triple(
                        obj.optBoolean("ok", false),
                        obj.optString("url", ""),
                        obj.optString("error", "")
                    )
                }.getOrDefault(Triple(false, "", "Public link not supported"))
            }
            if (parsed.first && parsed.second.isNotBlank()) {
                onLinkReady(parsed.second)
                showMessage("Public link copied to clipboard")
            } else {
                showMessage(parsed.third.ifBlank { "Public link not supported by this provider" })
            }
        }
    }

    private fun dispatchSnapshot(clearRefreshing: Boolean = false, block: () -> String) {
        scope.launch {
            val snap = fetchAndParseSnapshot(block)
            applySnapshot(snap, clearRefreshing = clearRefreshing)
        }
    }

    private fun applySnapshot(snap: FmStateSnapshot, clearRefreshing: Boolean = false) {
        if (snap.stateVersion > 0L) {
            lastSeenStateVersion.updateAndGet { prev ->
                if (snap.stateVersion > prev) snap.stateVersion else prev
            }
        }
        var stoppedRefresh = false
        _uiState.update { cur ->
            val newWin = snap.activeWindow
            val newWinId = newWin?.windowId ?: snap.activeWindowId
            val windowChanged = newWinId != lastSyncedWindowId && newWinId.isNotBlank()
            if (windowChanged) {
                lastSyncedWindowId = newWinId
            }
            val prevWin = cur.activeWindow
            val winQuery = newWin?.searchQuery.orEmpty()
            val wasLoading = prevWin?.isLoading == true || prevWin?.isRevalidating == true
            val loadingTransitionedOff = wasLoading &&
                newWin != null &&
                !newWin.isLoading &&
                !newWin.isRevalidating
            val hasFreshError = newWin != null &&
                newWin.errorMessage.isNotBlank() &&
                !newWin.isLoading &&
                newWin.errorMessage != prevWin?.errorMessage
            val refreshDone = cur.isRefreshing && (
                clearRefreshing ||
                    windowChanged ||
                    newWin == null ||
                    newWin.needsAccountSetup ||
                    (cur.refreshTargetSeq >= 0L && newWin.loadSeq > cur.refreshTargetSeq) ||
                    loadingTransitionedOff ||
                    hasFreshError ||
                    (!newWin.isLoading && !newWin.isRevalidating && cur.refreshTargetSeq < 0L)
                )
            if (refreshDone) {
                stoppedRefresh = true
            }
            cur.copy(
                snapshot = snap,
                selectedPaths = if (windowChanged) StableSet() else cur.selectedPaths,
                searchInput = if (windowChanged) winQuery else cur.searchInput,
                searchExpanded = if (windowChanged && winQuery.isEmpty()) false else cur.searchExpanded,
                isRefreshing = if (refreshDone) false else cur.isRefreshing,
                refreshTargetSeq = if (refreshDone) -1L else cur.refreshTargetSeq
            )
        }
        if (stoppedRefresh) {
            refreshFailsafeJob?.cancel()
            refreshFailsafeJob = null
        }
    }

    private suspend fun fetchAndParseSnapshot(block: () -> String): FmStateSnapshot =
        withContext(Dispatchers.IO) {
            val raw = block()
            withContext(Dispatchers.Default) {
                parseFmStateSnapshot(raw)
            }
        }

    private suspend fun parseOkError(raw: String): Pair<Boolean, String> =
        withContext(Dispatchers.Default) {
            runCatching {
                val obj = JSONObject(raw)
                obj.optBoolean("ok", false) to obj.optString("error", "")
            }.getOrDefault(false to "")
        }
}

private val DATE_FORMAT_THREAD_LOCAL = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat =
        SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault())
}

/**
 * Pure deserialization of the Rust `putair_fm_get_state_json()` snapshot.
 * Runs off the main thread and pre-computes display strings/kinds so 120fps scrolling
 * performs zero date formatting or string allocations per frame.
 */
fun parseFmStateSnapshot(rawJson: String): FmStateSnapshot {
    if (rawJson.isBlank()) return FmStateSnapshot()
    return runCatching {
        val root = JSONObject(rawJson)
        val stateVersion = root.optLong("stateVersion", 0L)
        val initialized = root.optBoolean("initialized", false)
        val rcloneAvailable = root.optBoolean("rcloneAvailable", false)
        val activeProviderId = root.optString("activeProviderId", "")
        val activeProviderDisplayName = root.optString("activeProviderDisplayName", "")
        val activeRcloneType = root.optString("activeRcloneType", "")
        val activeSubProvider = root.optString("activeSubProvider", "")
        val prefsObj = root.optJSONObject("prefs")
        val prefs = if (prefsObj != null) {
            FmPrefsUi(
                viewLayout = prefsObj.optString("viewLayout", "detailed_list"),
                sortField = prefsObj.optString("sortField", "name"),
                sortAsc = prefsObj.optBoolean("sortAsc", true),
                foldersFirst = prefsObj.optBoolean("foldersFirst", true),
                showHidden = prefsObj.optBoolean("showHidden", false),
                lastProviderType = prefsObj.optString("lastProviderType", "local"),
                lastAccountName = prefsObj.optString("lastAccountName", "device"),
                updatedAtMs = prefsObj.optLong("updatedAtMs", 0L)
            )
        } else {
            FmPrefsUi()
        }

        val providers = parseProvidersArray(root.optJSONArray("providers"))
        val providerCount = root.optInt("providerCount", providers.size).coerceAtLeast(providers.size)
        val allAccounts = parseAccountsArray(
            root.optJSONArray("allAccounts") ?: root.optJSONArray("accounts")
        )
        val activeProviderAccounts = parseAccountsArray(
            root.optJSONArray("accountsForActiveProvider")
                ?: root.optJSONArray("activeProviderAccounts")
        )
        val activeWindowId = root.optString("activeWindowId", "")
        val windows = parseWindowsArray(root.optJSONArray("windows"))
        val topEntries = parseEntriesArray(root.optJSONArray("entries"))
        val topQuota = parseQuotaObject(root.optJSONObject("quota"))
        val activeTransfers = parseTransfersArray(root.optJSONArray("activeTransfers"))
        val activeTransferCount = root.optInt("activeTransferCount", activeTransfers.size)

        FmStateSnapshot(
            stateVersion = stateVersion,
            initialized = initialized,
            rcloneAvailable = rcloneAvailable,
            providerCount = providerCount,
            activeProviderId = activeProviderId.ifBlank { prefs.lastProviderType },
            activeProviderDisplayName = activeProviderDisplayName,
            activeRcloneType = activeRcloneType.ifBlank {
                activeProviderId.substringBefore(':').ifBlank { prefs.lastProviderType }
            },
            activeSubProvider = activeSubProvider,
            prefs = prefs,
            providers = providers,
            allAccounts = allAccounts,
            accountsForActiveProvider = activeProviderAccounts,
            activeWindowId = activeWindowId,
            windows = windows,
            entries = topEntries,
            quota = topQuota,
            activeTransfers = activeTransfers,
            activeTransferCount = activeTransferCount
        )
    }.getOrDefault(FmStateSnapshot())
}

/**
 * Pure deserialization of Rust `putair_fm_get_providers_catalog_json(searchQuery, category)`.
 * Preserves Rust's exact pre-sorted order and pre-computes 2-letter monograms + pill labels.
 */
fun parseFmCatalogProviders(rawJson: String): StableList<FmCatalogProviderUi> {
    if (rawJson.isBlank()) return StableList()
    return runCatching {
        val arr = JSONArray(rawJson)
        val out = ArrayList<FmCatalogProviderUi>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            if (id.isBlank()) continue
            val category = obj.optString("category", "")
            val authKind = obj.optString("authKind", "credentials")
            val rcloneType = obj.optString("rcloneType", "").ifBlank { id.substringBefore(':') }
            val authType = obj.optString("authType", "").ifBlank {
                when (authKind) {
                    "local" -> "local"
                    "oauth2" -> "oauth"
                    "s3" -> "s3"
                    "protocol" -> "webdav"
                    else -> "credentials"
                }
            }
            val categoryLabel = obj.optString("categoryLabel", "").ifBlank {
                when (category) {
                    "cloud_drives" -> "Cloud Drives"
                    "object_storage" -> "Object Storage & S3"
                    "protocols" -> "Protocols & Self-Hosted"
                    "file_hosts" -> "File Hosts & Media"
                    "virtual" -> "Virtual & Encrypted"
                    else -> ""
                }
            }
            val displayName = obj.optString("displayName", obj.optString("name", id))
            val description = obj.optString("description", "")
            val accountCount = obj.optInt("accountCount", 0).coerceAtLeast(0)
            val isLocal = id.equals("local", ignoreCase = true)
            val accountPill = when {
                isLocal -> "Device"
                accountCount == 1 -> "1 account"
                accountCount > 1 -> "$accountCount accounts"
                else -> "+ Connect"
            }
            out.add(
                FmCatalogProviderUi(
                    id = id,
                    rcloneType = rcloneType,
                    subProvider = obj.optString("subProvider", ""),
                    displayName = displayName,
                    description = description,
                    category = category,
                    categoryLabel = categoryLabel,
                    authKind = authKind,
                    authType = authType,
                    accountCount = accountCount,
                    rcloneReady = obj.optBoolean("rcloneReady", true),
                    isLocal = isLocal,
                    monogram = computeProviderMonogram(displayName, rcloneType),
                    subtitle = description.ifBlank { categoryLabel.ifBlank { rcloneType } },
                    accountPillText = accountPill
                )
            )
        }
        out.toStableList()
    }.getOrDefault(StableList())
}

private fun computeProviderMonogram(displayName: String, fallback: String): String {
    val words = displayName.trim().split(' ', '-', '/', '_', '(').filter { it.isNotEmpty() }
    val raw = when {
        words.size >= 2 -> "${words[0][0]}${words[1][0]}"
        words.size == 1 && words[0].length >= 2 -> words[0].substring(0, 2)
        words.size == 1 -> words[0]
        else -> fallback.take(2)
    }
    return raw.uppercase(Locale.US).ifBlank { "CL" }
}

/**
 * Pure deserialization of Rust `putair_fm_get_provider_schema_json(providerId, subProvider)`.
 */
fun parseFmProviderSchema(rawJson: String): FmProviderSchemaUi? {
    if (rawJson.isBlank()) return null
    return runCatching {
        val obj = JSONObject(rawJson)
        val providerId = obj.optString("providerId", "")
        val rcloneType = obj.optString("rcloneType", providerId.substringBefore(':'))
        if (providerId.isBlank() && rcloneType.isBlank()) return@runCatching null

        val subArr = obj.optJSONArray("subProviders")
        val subProviders = ArrayList<FmSubProviderOptionUi>(subArr?.length() ?: 0)
        if (subArr != null) {
            for (i in 0 until subArr.length()) {
                val item = subArr.optJSONObject(i) ?: continue
                val value = item.optString("value", "")
                if (value.isNotBlank()) {
                    subProviders.add(
                        FmSubProviderOptionUi(
                            value = value,
                            label = item.optString("label", value).ifBlank { value }
                        )
                    )
                }
            }
        }

        val fieldsArr = obj.optJSONArray("fields")
        val fields = ArrayList<FmSchemaFieldUi>(fieldsArr?.length() ?: 0)
        if (fieldsArr != null) {
            for (i in 0 until fieldsArr.length()) {
                val f = fieldsArr.optJSONObject(i) ?: continue
                val fName = f.optString("name", "")
                if (fName.isBlank()) continue
                val exArr = f.optJSONArray("examples")
                val examples = ArrayList<FmSchemaFieldExampleUi>(exArr?.length() ?: 0)
                if (exArr != null) {
                    for (j in 0 until exArr.length()) {
                        val ex = exArr.optJSONObject(j) ?: continue
                        val exVal = ex.optString("value", "")
                        if (exVal.isNotEmpty() || ex.optString("help", "").isNotEmpty()) {
                            examples.add(
                                FmSchemaFieldExampleUi(
                                    value = exVal,
                                    help = ex.optString("help", ""),
                                    provider = ex.optString("provider", "")
                                )
                            )
                        }
                    }
                }
                fields.add(
                    FmSchemaFieldUi(
                        name = fName,
                        label = f.optString("label", fName).ifBlank { fName },
                        help = f.optString("help", ""),
                        defaultValue = f.optString("defaultValue", ""),
                        isRequired = f.optBoolean("isRequired", f.optBoolean("required", false)),
                        isPassword = f.optBoolean("isPassword", false),
                        isAdvanced = f.optBoolean("isAdvanced", f.optBoolean("advanced", false)),
                        fieldType = f.optString("fieldType", "string"),
                        providerFilter = f.optString("providerFilter", ""),
                        examples = examples.toStableList()
                    )
                )
            }
        }

        val authKind = obj.optString("authKind", "credentials")
        val authType = obj.optString("authType", "credentials")
        val requiresOAuth = obj.optBoolean(
            "requiresOAuth",
            authKind.equals("oauth2", ignoreCase = true) || authType.equals("oauth", ignoreCase = true)
        )
        FmProviderSchemaUi(
            providerId = providerId.ifBlank { rcloneType },
            rcloneType = rcloneType,
            subProvider = obj.optString("subProvider", ""),
            displayName = obj.optString("displayName", rcloneType),
            description = obj.optString("description", ""),
            category = obj.optString("category", ""),
            categoryLabel = obj.optString("categoryLabel", ""),
            authKind = authKind,
            authType = authType,
            requiresOAuth = requiresOAuth,
            rcloneReady = obj.optBoolean("rcloneReady", true),
            fromLiveSchema = obj.optBoolean("fromLiveSchema", false),
            savedClientId = obj.optString("savedClientId", ""),
            savedClientSecret = obj.optString("savedClientSecret", ""),
            subProviders = subProviders.toStableList(),
            fields = fields.toStableList()
        )
    }.getOrNull()
}

private fun parseConfigStepOption(optObj: JSONObject?): FmConfigStepOptionUi? {
    if (optObj == null) return null
    val exArr = optObj.optJSONArray("examples")
    val examples = ArrayList<FmSchemaFieldExampleUi>(exArr?.length() ?: 0)
    if (exArr != null) {
        for (i in 0 until exArr.length()) {
            val ex = exArr.optJSONObject(i) ?: continue
            examples.add(
                FmSchemaFieldExampleUi(
                    value = ex.optString("value", ""),
                    help = ex.optString("help", "")
                )
            )
        }
    }
    return FmConfigStepOptionUi(
        name = optObj.optString("name", ""),
        help = optObj.optString("help", ""),
        defaultValue = optObj.optString("defaultValue", ""),
        isRequired = optObj.optBoolean("isRequired", false),
        isPassword = optObj.optBoolean("isPassword", false),
        exclusive = optObj.optBoolean("exclusive", false),
        examples = examples.toStableList()
    )
}

/**
 * Pure deserialization of Rust `putair_fm_config_step(...)`.
 */
fun parseFmConfigStepResult(rawJson: String): FmConfigStepResultUi {
    if (rawJson.isBlank()) {
        return FmConfigStepResultUi(ok = false, done = false, error = "Empty response from native engine")
    }
    return runCatching {
        val obj = JSONObject(rawJson)
        val option = parseConfigStepOption(obj.optJSONObject("option"))
        FmConfigStepResultUi(
            ok = obj.optBoolean("ok", false),
            done = obj.optBoolean("done", false),
            state = obj.optString("state", ""),
            error = obj.optString("error", ""),
            option = option,
            accountName = obj.optString("accountName", ""),
            providerType = obj.optString("providerType", ""),
            rcloneType = obj.optString("rcloneType", ""),
            subProvider = obj.optString("subProvider", "")
        )
    }.getOrElse {
        FmConfigStepResultUi(ok = false, done = false, error = "Invalid response from native engine")
    }
}

/**
 * Pure deserialization of Rust `putair_fm_start_oauth_login(...)`,
 * `putair_fm_get_oauth_status_json()`, and `putair_fm_continue_oauth_step(...)`.
 */
fun parseFmOAuthStatus(rawJson: String): FmOAuthStatusUi {
    if (rawJson.isBlank()) {
        return FmOAuthStatusUi(ok = false, status = "idle")
    }
    return runCatching {
        val obj = JSONObject(rawJson)
        FmOAuthStatusUi(
            ok = obj.optBoolean("ok", false),
            status = obj.optString("status", "idle"),
            accountName = obj.optString("accountName", ""),
            providerType = obj.optString("providerType", ""),
            authUrl = obj.optString("authUrl", ""),
            authUrlSeq = obj.optLong("authUrlSeq", 0L),
            error = obj.optString("error", ""),
            nextState = obj.optString("nextState", ""),
            nextOption = parseConfigStepOption(obj.optJSONObject("nextOption"))
        )
    }.getOrElse {
        FmOAuthStatusUi(ok = false, status = "error", error = "Invalid OAuth status payload")
    }
}

private fun parseProvidersArray(arr: JSONArray?): StableList<FmProviderUi> {
    if (arr == null || arr.length() == 0) return StableList()
    val out = ArrayList<FmProviderUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val fieldsArr = obj.optJSONArray("fields")
        val fields = ArrayList<FmProviderFieldUi>(fieldsArr?.length() ?: 0)
        if (fieldsArr != null) {
            for (j in 0 until fieldsArr.length()) {
                val f = fieldsArr.optJSONObject(j) ?: continue
                fields.add(
                    FmProviderFieldUi(
                        name = f.optString("name", ""),
                        label = f.optString("label", f.optString("name", "")),
                        help = f.optString("help", ""),
                        required = f.optBoolean("required", false),
                        isPassword = f.optBoolean("isPassword", false),
                        defaultValue = f.optString("defaultValue", ""),
                        advanced = f.optBoolean("advanced", false)
                    )
                )
            }
        }
        out.add(
            FmProviderUi(
                id = obj.optString("id", ""),
                name = obj.optString("name", obj.optString("id", "")),
                description = obj.optString("description", ""),
                authType = obj.optString("authType", "credentials"),
                fields = fields.toStableList()
            )
        )
    }
    return out.toStableList()
}

private fun parseAccountsArray(arr: JSONArray?): StableList<FmAccountUi> {
    if (arr == null || arr.length() == 0) return StableList()
    val out = ArrayList<FmAccountUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            FmAccountUi(
                name = obj.optString("name", ""),
                providerType = obj.optString("providerType", ""),
                rootPath = obj.optString("rootPath", "")
            )
        )
    }
    return out.toStableList()
}

private fun parseEntriesArray(arr: JSONArray?): StableList<FmFileEntryUi> {
    if (arr == null || arr.length() == 0) return StableList()
    val out = ArrayList<FmFileEntryUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val name = obj.optString("name", "")
        val isDir = obj.optBoolean("isDir", false)
        val size = obj.optLong("size", 0L)
        val modTimeMs = obj.optLong("modTimeMs", 0L)
        val mime = obj.optString("mime", "")
        val formattedSize = if (isDir) "Folder" else formatFmBytes(size)
        val formattedDate = formatFmDate(modTimeMs)
        val subtitle = if (modTimeMs > 0L) "$formattedSize • $formattedDate" else formattedSize
        val id = obj.optString("id", "")
        val remoteId = obj.optString("remoteId", "").ifBlank { id }
        val uniqueKey = obj.optString("uniqueKey", "")
        out.add(
            FmFileEntryUi(
                name = name,
                path = obj.optString("path", ""),
                size = size,
                modTimeMs = modTimeMs,
                isDir = isDir,
                mime = mime,
                readable = obj.optBoolean("readable", true),
                writable = obj.optBoolean("writable", true),
                id = id,
                remoteId = remoteId,
                uniqueKey = uniqueKey,
                fileKind = classifyFileKind(name, mime, isDir),
                formattedSize = formattedSize,
                formattedDate = formattedDate,
                subtitle = subtitle
            )
        )
    }
    return out.toStableList()
}

private fun classifyFileKind(name: String, mimeRaw: String, isDir: Boolean): FmFileKind {
    if (isDir) return FmFileKind.FOLDER
    val mime = mimeRaw.lowercase(Locale.US)
    val dotIdx = name.lastIndexOf('.')
    val ext = if (dotIdx >= 0 && dotIdx < name.lastIndex) {
        name.substring(dotIdx + 1).lowercase(Locale.US)
    } else {
        ""
    }
    return when {
        mime.startsWith("image/") || ext in IMAGE_EXTS -> FmFileKind.IMAGE
        mime.startsWith("video/") || ext in VIDEO_EXTS -> FmFileKind.VIDEO
        mime.startsWith("audio/") || ext in AUDIO_EXTS -> FmFileKind.AUDIO
        mime == "application/pdf" || ext == "pdf" -> FmFileKind.PDF
        ext in ARCHIVE_EXTS -> FmFileKind.ARCHIVE
        ext in CODE_EXTS -> FmFileKind.CODE
        mime.startsWith("text/") || ext in DOC_EXTS -> FmFileKind.DOCUMENT
        else -> FmFileKind.OTHER
    }
}

private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "svg", "avif")
private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "ts")
private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "m4a", "opus", "aac")
private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "7z", "rar", "xz", "zst", "apk")
private val CODE_EXTS = setOf(
    "kt", "rs", "cpp", "hpp", "c", "h", "json", "xml", "yaml", "yml", "toml",
    "sh", "py", "js", "ts", "html", "css", "md"
)
private val DOC_EXTS = setOf("txt", "doc", "docx", "csv", "log", "conf")

private fun parseQuotaObject(obj: JSONObject?): FmQuotaUi {
    if (obj == null) return FmQuotaUi()
    return FmQuotaUi(
        totalBytes = obj.optLong("totalBytes", 0L),
        usedBytes = obj.optLong("usedBytes", 0L),
        freeBytes = obj.optLong("freeBytes", 0L),
        trashedBytes = obj.optLong("trashedBytes", 0L),
        available = obj.optBoolean("available", false)
    )
}

private fun parseWindowsArray(arr: JSONArray?): StableList<FmWindowUi> {
    if (arr == null || arr.length() == 0) return StableList()
    val out = ArrayList<FmWindowUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val backStack = obj.optJSONArray("backStack")
        val currentPath = obj.optString("currentPath", "")
        val folderLabel = currentPath.trimEnd('/').substringAfterLast('/').ifBlank { "Root" }
        out.add(
            FmWindowUi(
                windowId = obj.optString("windowId", ""),
                providerType = obj.optString("providerType", "local"),
                accountName = obj.optString("accountName", "device"),
                currentPath = currentPath,
                folderLabel = folderLabel,
                backStackSize = backStack?.length() ?: 0,
                entries = parseEntriesArray(obj.optJSONArray("entries")),
                quota = parseQuotaObject(obj.optJSONObject("quota")),
                searchQuery = obj.optString("searchQuery", ""),
                isLoading = obj.optBoolean("isLoading", false),
                isRevalidating = obj.optBoolean("isRevalidating", false),
                loadSeq = obj.optLong("loadSeq", 0L),
                needsAccountSetup = obj.optBoolean("needsAccountSetup", false),
                errorMessage = obj.optString("errorMessage", ""),
                errorCode = obj.optString("errorCode", ""),
                errorCanConfigureClientId = obj.optBoolean("errorCanConfigureClientId", false)
            )
        )
    }
    return out.toStableList()
}

private fun parseTransfersArray(arr: JSONArray?): StableList<FmTransferUi> {
    if (arr == null || arr.length() == 0) return StableList()
    val out = ArrayList<FmTransferUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            FmTransferUi(
                id = obj.optString("id", ""),
                jobId = obj.optLong("jobId", 0L),
                operation = obj.optString("operation", "copy"),
                srcProviderType = obj.optString("srcProviderType", ""),
                srcAccount = obj.optString("srcAccount", ""),
                srcPath = obj.optString("srcPath", ""),
                dstProviderType = obj.optString("dstProviderType", ""),
                dstAccount = obj.optString("dstAccount", ""),
                dstPath = obj.optString("dstPath", ""),
                displayName = obj.optString("displayName", ""),
                isDir = obj.optBoolean("isDir", false),
                status = obj.optString("status", "ACTIVE"),
                bytesTransferred = obj.optLong("bytesTransferred", 0L),
                totalBytes = obj.optLong("totalBytes", 0L),
                speedBps = obj.optLong("speedBps", 0L),
                etaSeconds = obj.optLong("etaSeconds", 0L),
                errorMessage = obj.optString("errorMessage", "")
            )
        )
    }
    return out.toStableList()
}

fun buildEntriesTransferJson(items: List<FmFileEntryUi>): String {
    val arr = JSONArray()
    items.forEach { item ->
        arr.put(
            JSONObject()
                .put("path", item.path)
                .put("name", item.name)
                .put("isDir", item.isDir)
                .put("size", item.size)
        )
    }
    return arr.toString()
}

fun buildStagedFilesTransferJson(files: List<FmStagedFile>): String {
    val arr = JSONArray()
    files.forEach { f ->
        arr.put(
            JSONObject()
                .put("path", f.localPath)
                .put("name", f.displayName)
                .put("isDir", false)
                .put("size", f.size)
        )
    }
    return arr.toString()
}

fun formatFmBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIdx = 0
    while (value >= 1024.0 && unitIdx < units.lastIndex) {
        value /= 1024.0
        unitIdx++
    }
    return if (unitIdx == 0) {
        "$bytes B"
    } else if (value >= 100.0) {
        String.format(Locale.US, "%.0f %s", value, units[unitIdx])
    } else {
        String.format(Locale.US, "%.1f %s", value, units[unitIdx])
    }
}

fun formatFmSpeed(speedBps: Long): String {
    if (speedBps <= 0L) return "0 B/s"
    return "${formatFmBytes(speedBps)}/s"
}

fun formatFmEta(etaSeconds: Long): String {
    if (etaSeconds <= 0L) return ""
    val h = etaSeconds / 3600L
    val m = (etaSeconds % 3600L) / 60L
    val s = etaSeconds % 60L
    return when {
        h > 0L -> "${h}h ${m}m"
        m > 0L -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

fun formatFmDate(modTimeMs: Long): String {
    if (modTimeMs <= 0L) return "—"
    return runCatching {
        DATE_FORMAT_THREAD_LOCAL.get()?.format(Date(modTimeMs)) ?: "—"
    }.getOrDefault("—")
}

fun providerDisplayIcon(providerType: String): ImageVector {
    val base = providerType.substringBefore(':').lowercase(Locale.US)
    return when (base) {
        "local" -> Icons.Rounded.PhoneAndroid
        "s3", "b2", "storj", "googlecloudstorage", "gcs", "azureblob", "azurefiles",
        "oracleobjectstorage", "swift", "qingstor", "netstorage", "ulozto", "doi" -> Icons.Rounded.Storage
        "sftp", "ftp", "smb", "webdav", "http", "hdfs", "nfs", "sia", "tardigrade" -> Icons.Rounded.Dns
        "protondrive", "mega", "crypt", "filen", "internxt", "hasher", "archive" -> Icons.Rounded.Security
        else -> Icons.Rounded.Cloud
    }
}

fun fileKindDisplayIcon(kind: FmFileKind): ImageVector = when (kind) {
    FmFileKind.FOLDER -> Icons.Rounded.Folder
    FmFileKind.IMAGE -> Icons.Rounded.Image
    FmFileKind.VIDEO -> Icons.Rounded.VideoFile
    FmFileKind.AUDIO -> Icons.Rounded.AudioFile
    FmFileKind.PDF -> Icons.Rounded.PictureAsPdf
    FmFileKind.ARCHIVE -> Icons.Rounded.Archive
    FmFileKind.CODE -> Icons.Rounded.Code
    FmFileKind.DOCUMENT -> Icons.Rounded.Description
    FmFileKind.OTHER -> Icons.Rounded.InsertDriveFile
}

fun fileEntryDisplayIcon(entry: FmFileEntryUi): ImageVector = fileKindDisplayIcon(entry.fileKind)

/**
 * Minimal Android OS Storage / SAF framework glue.
 * All file listing, sorting, and rclone execution stay in Rust/C++20.
 */
object FileManagerStorageGlue {

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun buildAllFilesAccessIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun defaultDownloadDirPath(context: Context): String {
        val publicDir = File("/storage/emulated/0/Download/PutInAir")
        if (hasAllFilesAccess()) {
            runCatching { publicDir.mkdirs() }
            if (publicDir.exists() && publicDir.canWrite()) {
                return publicDir.absolutePath
            }
        }
        val appExternal = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (appExternal != null) {
            val dir = File(appExternal, "PutInAir").apply { mkdirs() }
            return dir.absolutePath
        }
        return File(context.filesDir, "downloads").apply { mkdirs() }.absolutePath
    }

    fun resolveDocumentTreePath(context: Context, treeUri: Uri): String {
        val resolved = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val split = docId.split(":")
            if (split.size >= 2 && split[0].equals("primary", ignoreCase = true)) {
                val rel = split[1].trim('/')
                val target = if (rel.isEmpty()) {
                    "/storage/emulated/0"
                } else {
                    "/storage/emulated/0/$rel"
                }
                val f = File(target)
                if (f.exists() && f.canWrite()) target else null
            } else {
                null
            }
        }.getOrNull()
        return resolved ?: defaultDownloadDirPath(context)
    }

    fun stageSafUrisForUpload(context: Context, uris: List<Uri>): List<FmStagedFile> {
        if (uris.isEmpty()) return emptyList()
        val stagingRoot = File(context.cacheDir, "fm_upload_staging").apply { mkdirs() }
        val batchDir = File(stagingRoot, "batch_${System.currentTimeMillis()}").apply { mkdirs() }
        val resolver = context.contentResolver
        val out = ArrayList<FmStagedFile>(uris.size)

        uris.forEachIndexed { idx, uri ->
            val displayName = queryDisplayName(context, uri) ?: "upload_${idx + 1}.bin"
            val safeName = displayName.replace(Regex("[/\\\\:*?\"<>|]"), "_").ifBlank {
                "upload_${idx + 1}.bin"
            }
            val dest = File(batchDir, safeName)
            val copiedBytes = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                } ?: -1L
            }.getOrDefault(-1L)

            if (copiedBytes >= 0L && dest.exists()) {
                out.add(
                    FmStagedFile(
                        localPath = dest.absolutePath,
                        displayName = safeName,
                        size = dest.length()
                    )
                )
            }
        }
        return out
    }

    fun readTextFromUri(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    fun writeTextToUri(context: Context, uri: Uri, content: String): Boolean {
        return runCatching {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(content)
            } != null
        }.getOrDefault(false)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
