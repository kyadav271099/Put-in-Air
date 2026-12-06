package com.putair.putair.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.FolderShared
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewModule
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.NativeBridge
import com.putair.putair.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Built-in rclone + POSIX File Manager screen.
 * Strictly minimal Kotlin UI glue over Rust `FileManagerEngine` (`NativeBridge.fm*`).
 * Zero sorting, filtering, or networking happens in Kotlin.
 */
private data class AddAccountLaunchRequest(
    val tab: AddAccountTab,
    val providerId: String,
    val subProvider: String = ""
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerScreen(
    onOpenUrlInBrowser: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val fmStateVersion by NativeBridge.fmStateVersion.collectAsStateWithLifecycle()
    var state by remember { mutableStateOf(FmStateSnapshot()) }
    var hasLocalAllFilesAccess by remember {
        mutableStateOf(FileManagerStorageGlue.hasAllFilesAccess())
    }

    // UI overlays & dialog state
    var showAccountSwitcher by remember { mutableStateOf(false) }
    var showProviderSwitcher by remember { mutableStateOf(false) }
    var addAccountRequest by remember { mutableStateOf<AddAccountLaunchRequest?>(null) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var showFabSheet by remember { mutableStateOf(false) }
    var showEmptyTrashDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FmFileEntryUi?>(null) }
    var deleteTargets by remember { mutableStateOf<List<FmFileEntryUi>?>(null) }
    var propertiesTarget by remember { mutableStateOf<FmFileEntryUi?>(null) }
    var copyMoveRequest by remember { mutableStateOf<Pair<String, List<FmFileEntryUi>>?>(null) }
    var clipboardSelection by remember { mutableStateOf<FmClipboardSelection?>(null) }
    var pendingDownloadTargets by remember { mutableStateOf<List<FmFileEntryUi>?>(null) }

    // Inline search & menus
    var searchExpanded by remember { mutableStateOf(false) }
    var searchInput by remember { mutableStateOf("") }
    var layoutMenuExpanded by remember { mutableStateOf(false) }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var overflowMenuExpanded by remember { mutableStateOf(false) }

    // Contextual Multi-Select
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    val isMultiSelect = selectedPaths.isNotEmpty()

    val activeWindow = state.activeWindow
    val activeWindowId = activeWindow?.windowId ?: state.activeWindowId
    val activeProviderType = activeWindow?.providerType ?: state.activeProviderId.ifBlank { state.prefs.lastProviderType }
    val activeAccountName = activeWindow?.accountName ?: state.prefs.lastAccountName
    val entries = activeWindow?.entries ?: state.entries
    val quota = activeWindow?.quota ?: state.quota

    val activeProvider = remember(state.providers, activeProviderType) {
        state.providers.firstOrNull { it.id.equals(activeProviderType, ignoreCase = true) }
    }
    val activeProviderName = state.activeProviderDisplayName
        .takeIf { it.isNotBlank() && state.activeProviderId.equals(activeProviderType, ignoreCase = true) }
        ?: activeProvider?.name
        ?: activeProviderType.replaceFirstChar { it.uppercase() }

    fun showMessage(msg: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg)
        }
    }

    suspend fun fetchAndParseState(block: () -> String): FmStateSnapshot =
        withContext(Dispatchers.IO) {
            val raw = block()
            withContext(Dispatchers.Default) {
                parseFmStateSnapshot(raw)
            }
        }

    fun dispatchStateUpdate(block: () -> String) {
        scope.launch {
            state = fetchAndParseState(block)
        }
    }

    // Re-check All Files Access when returning from Android Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nowGranted = FileManagerStorageGlue.hasAllFilesAccess()
                val changed = nowGranted != hasLocalAllFilesAccess
                hasLocalAllFilesAccess = nowGranted
                if (changed && activeProviderType == "local" && activeWindowId.isNotBlank()) {
                    dispatchStateUpdate { NativeBridge.fmRefresh(activeWindowId) }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Hydrate snapshot from Rust whenever native emits fm_state_changed or on first compose
    LaunchedEffect(fmStateVersion) {
        state = fetchAndParseState { NativeBridge.fmGetStateJson() }
    }

    // Poll Rust every 500ms ONLY while active rclone transfers are running (zero idle polling)
    val shouldPollActiveTransfers = state.activeTransfers.isNotEmpty() &&
        !showProviderSwitcher &&
        addAccountRequest == null
    LaunchedEffect(shouldPollActiveTransfers) {
        while (shouldPollActiveTransfers) {
            delay(500L)
            state = fetchAndParseState { NativeBridge.fmGetStateJson() }
        }
    }

    // Keep search input synced when switching windows and clear selection
    LaunchedEffect(activeWindowId) {
        selectedPaths = emptySet()
        val winQuery = activeWindow?.searchQuery.orEmpty()
        if (searchInput != winQuery) {
            searchInput = winQuery
        }
        if (winQuery.isEmpty() && searchExpanded) {
            searchExpanded = false
        }
    }

    // Debounced live search forwarded straight to Rust (off-main-thread parse)
    LaunchedEffect(searchInput, searchExpanded, activeWindowId) {
        if (activeWindowId.isBlank()) return@LaunchedEffect
        val currentWinQuery = activeWindow?.searchQuery.orEmpty()
        if (searchInput == currentWinQuery) return@LaunchedEffect
        delay(220L)
        state = fetchAndParseState { NativeBridge.fmSetSearchQuery(activeWindowId, searchInput) }
    }

    // SAF multi-file picker for Upload Files
    val uploadFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val dstRemote = if (activeProviderType == "local") "device" else activeAccountName
        val dstPath = activeWindow?.currentPath.orEmpty()
        scope.launch {
            showMessage("Staging ${uris.size} file(s) for upload…")
            val resultJson = withContext(Dispatchers.IO) {
                val staged = FileManagerStorageGlue.stageSafUrisForUpload(context, uris)
                if (staged.isEmpty()) {
                    "{\"ok\":false,\"error\":\"Could not read selected files\"}"
                } else {
                    val pathsJson = buildStagedFilesTransferJson(staged)
                    NativeBridge.fmStartTransfer(
                        mode = "upload",
                        srcRemote = "local",
                        srcPathsJson = pathsJson,
                        dstRemote = dstRemote,
                        dstDirPath = dstPath
                    )
                }
            }
            val obj = runCatching { JSONObject(resultJson) }.getOrNull()
            if (obj?.optBoolean("ok", false) == true) {
                showMessage("Upload started in background")
                dispatchStateUpdate { NativeBridge.fmGetStateJson() }
            } else {
                showMessage(obj?.optString("error").orEmpty().ifBlank { "Upload failed to start" })
            }
        }
    }

    // SAF folder picker for "Download to Folder…"
    val downloadFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        val items = pendingDownloadTargets
        pendingDownloadTargets = null
        if (treeUri == null || items.isNullOrEmpty()) return@rememberLauncherForActivityResult
        val srcRemote = if (activeProviderType == "local") "device" else activeAccountName
        scope.launch {
            val resultJson = withContext(Dispatchers.IO) {
                val dstDir = FileManagerStorageGlue.resolveDocumentTreePath(context, treeUri)
                NativeBridge.fmStartTransfer(
                    mode = "download",
                    srcRemote = srcRemote,
                    srcPathsJson = buildEntriesTransferJson(items),
                    dstRemote = "local",
                    dstDirPath = dstDir
                )
            }
            val obj = runCatching { JSONObject(resultJson) }.getOrNull()
            if (obj?.optBoolean("ok", false) == true) {
                showMessage("Downloading ${items.size} item(s)…")
                dispatchStateUpdate { NativeBridge.fmGetStateJson() }
            } else {
                showMessage(obj?.optString("error").orEmpty().ifBlank { "Download failed" })
            }
        }
    }

    fun startQuickDownload(items: List<FmFileEntryUi>) {
        if (items.isEmpty()) return
        val srcRemote = if (activeProviderType == "local") "device" else activeAccountName
        scope.launch {
            val resultJson = withContext(Dispatchers.IO) {
                val dstDir = FileManagerStorageGlue.defaultDownloadDirPath(context)
                NativeBridge.fmStartTransfer(
                    mode = "download",
                    srcRemote = srcRemote,
                    srcPathsJson = buildEntriesTransferJson(items),
                    dstRemote = "local",
                    dstDirPath = dstDir
                )
            }
            val obj = runCatching { JSONObject(resultJson) }.getOrNull()
            if (obj?.optBoolean("ok", false) == true) {
                showMessage("Downloading ${items.size} item(s) to PutInAir Downloads")
                dispatchStateUpdate { NativeBridge.fmGetStateJson() }
            } else {
                showMessage(obj?.optString("error").orEmpty().ifBlank { "Download failed" })
            }
        }
    }

    fun requestShareLink(entry: FmFileEntryUi) {
        if (activeWindowId.isBlank()) return
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                NativeBridge.fmGetPublicLink(activeWindowId, entry.path)
            }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val url = obj?.optString("url").orEmpty()
            if (obj?.optBoolean("ok", false) == true && url.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Public Link", url))
                showMessage("Public link copied to clipboard")
            } else {
                showMessage(obj?.optString("error").orEmpty().ifBlank { "Public link not supported by this provider" })
            }
        }
    }

    fun updateViewPrefs(
        layout: String = state.prefs.viewLayout,
        sortField: String = state.prefs.sortField,
        sortAsc: Boolean = state.prefs.sortAsc,
        foldersFirst: Boolean = state.prefs.foldersFirst,
        showHidden: Boolean = state.prefs.showHidden
    ) {
        dispatchStateUpdate {
            NativeBridge.fmUpdateViewPrefs(layout, sortField, sortAsc, foldersFirst, showHidden)
        }
    }

    // Back handling: Multi-select -> Search -> Navigate back/up inside active window
    val canGoBackInWindow = activeWindow != null && (
        activeWindow.backStackSize > 0 ||
            (activeProviderType == "local" && activeWindow.currentPath.trimEnd('/') != "/storage/emulated/0" && activeWindow.currentPath != "/") ||
            (activeProviderType != "local" && activeWindow.currentPath.isNotBlank())
        )

    BackHandler(enabled = isMultiSelect || searchExpanded || canGoBackInWindow) {
        when {
            isMultiSelect -> selectedPaths = emptySet()
            searchExpanded -> {
                searchExpanded = false
                searchInput = ""
                if (activeWindowId.isNotBlank()) {
                    dispatchStateUpdate { NativeBridge.fmSetSearchQuery(activeWindowId, "") }
                }
            }
            canGoBackInWindow && activeWindowId.isNotBlank() -> {
                dispatchStateUpdate { NativeBridge.fmNavigateBack(activeWindowId) }
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (!isMultiSelect && activeWindow != null && !activeWindow.needsAccountSetup) {
                FloatingActionButton(
                    onClick = { showFabSheet = true },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.testTag("fm_fab_add")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.fm_fab_add_cd)
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
        ) {
            // =================================================================
            // TOP BAR: Dual List-View (Left: Accounts | Right: Cloud Providers)
            //          + Compact Multi-Window Tab Strip with '+' Icon
            // =================================================================
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Row 1: Compact Provider & Account Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Left Side: Account Switcher Chip
                        val acctCountForProvider = state.accountsForActiveProvider.size
                        CompactTopSelectorChip(
                            icon = if (activeProviderType == "local") {
                                providerDisplayIcon("local")
                            } else {
                                Icons.Rounded.FolderShared
                            },
                            label = if (activeWindow?.needsAccountSetup == true) {
                                "Add Account"
                            } else {
                                activeAccountName.ifBlank { "Account" }
                            },
                            badgeText = if (acctCountForProvider > 1) "$acctCountForProvider" else null,
                            contentDescription = stringResource(R.string.fm_switch_account_cd),
                            highlighted = activeWindow?.needsAccountSetup == true,
                            onClick = { showAccountSwitcher = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("fm_account_switcher_chip")
                        )

                        // Right Side: Cloud Provider Selector Chip
                        CompactTopSelectorChip(
                            icon = providerDisplayIcon(activeProviderType),
                            label = activeProviderName,
                            badgeText = if (state.providerCount > 1) "${state.providerCount}" else null,
                            contentDescription = stringResource(R.string.fm_switch_provider_cd),
                            highlighted = false,
                            onClick = { showProviderSwitcher = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("fm_provider_switcher_chip")
                        )
                    }

                    // Row 2: Compact Multi-Window Tab Strip with '+' Button
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LazyRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            items(state.windows, key = { it.windowId }) { win ->
                                val isCurrent = win.windowId == activeWindowId
                                val folderLabel = win.currentPath
                                    .trimEnd('/')
                                    .substringAfterLast('/')
                                    .ifBlank { "Root" }
                                CompactWindowChip(
                                    window = win,
                                    folderLabel = folderLabel,
                                    selected = isCurrent,
                                    showClose = state.windows.size > 1,
                                    onSelect = {
                                        if (!isCurrent) {
                                            dispatchStateUpdate { NativeBridge.fmSwitchWindow(win.windowId) }
                                        }
                                    },
                                    onClose = {
                                        dispatchStateUpdate { NativeBridge.fmCloseWindow(win.windowId) }
                                    }
                                )
                            }
                        }

                        // Prominent '+' button to open a new independent File Manager window
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    dispatchStateUpdate { NativeBridge.fmCreateWindow() }
                                }
                                .testTag("fm_new_window_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = stringResource(R.string.fm_new_window_cd),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }

            // =================================================================
            // CONTEXTUAL MULTI-SELECT BAR OR COMPACT CONTROLS & PATH BAR
            // =================================================================
            if (isMultiSelect) {
                val selectedEntries = remember(entries, selectedPaths) {
                    entries.filter { it.path in selectedPaths }
                }
                MultiSelectActionBar(
                    selectedCount = selectedEntries.size,
                    allSelected = selectedEntries.size == entries.size && entries.isNotEmpty(),
                    onClear = { selectedPaths = emptySet() },
                    onToggleSelectAll = {
                        selectedPaths = if (selectedEntries.size == entries.size) {
                            emptySet()
                        } else {
                            entries.map { it.path }.toSet()
                        }
                    },
                    onDownload = {
                        startQuickDownload(selectedEntries)
                        selectedPaths = emptySet()
                    },
                    onCopy = {
                        copyMoveRequest = "copy" to selectedEntries
                    },
                    onMove = {
                        copyMoveRequest = "move" to selectedEntries
                    },
                    onRename = if (selectedEntries.size == 1) {
                        { renameTarget = selectedEntries.first() }
                    } else {
                        null
                    },
                    onDelete = {
                        deleteTargets = selectedEntries
                    }
                )
            } else {
                // Path Breadcrumbs + Quota + Inline Actions
                CompactControlsAndPathBar(
                    providerType = activeProviderType,
                    currentPath = activeWindow?.currentPath.orEmpty(),
                    canGoBack = canGoBackInWindow,
                    quota = quota,
                    prefs = state.prefs,
                    searchExpanded = searchExpanded,
                    layoutMenuExpanded = layoutMenuExpanded,
                    sortMenuExpanded = sortMenuExpanded,
                    overflowMenuExpanded = overflowMenuExpanded,
                    onBack = {
                        if (activeWindowId.isNotBlank()) {
                            dispatchStateUpdate { NativeBridge.fmNavigateBack(activeWindowId) }
                        }
                    },
                    onNavigatePath = { path ->
                        if (activeWindowId.isNotBlank()) {
                            dispatchStateUpdate { NativeBridge.fmNavigate(activeWindowId, path) }
                        }
                    },
                    onToggleSearch = {
                        searchExpanded = !searchExpanded
                        if (!searchExpanded && searchInput.isNotEmpty()) {
                            searchInput = ""
                            if (activeWindowId.isNotBlank()) {
                                dispatchStateUpdate { NativeBridge.fmSetSearchQuery(activeWindowId, "") }
                            }
                        }
                    },
                    onLayoutMenuToggle = { layoutMenuExpanded = it },
                    onSortMenuToggle = { sortMenuExpanded = it },
                    onOverflowMenuToggle = { overflowMenuExpanded = it },
                    onUpdateViewPrefs = { layout, sortField, sortAsc, foldersFirst, showHidden ->
                        updateViewPrefs(layout, sortField, sortAsc, foldersFirst, showHidden)
                    },
                    onRefresh = {
                        if (activeWindowId.isNotBlank()) {
                            dispatchStateUpdate { NativeBridge.fmRefresh(activeWindowId) }
                        }
                    },
                    onEmptyTrash = if (activeProviderType != "local" && activeWindow?.needsAccountSetup == false) {
                        { showEmptyTrashDialog = true }
                    } else {
                        null
                    },
                    onOpenConf = {
                        addAccountRequest = AddAccountLaunchRequest(
                            tab = AddAccountTab.RCLONE_CONF,
                            providerId = activeProviderType
                        )
                    },
                    onOpenStorageSettings = if (activeProviderType == "local") {
                        {
                            runCatching {
                                context.startActivity(FileManagerStorageGlue.buildAllFilesAccessIntent(context))
                            }
                        }
                    } else {
                        null
                    }
                )
            }

            // Expandable Search Bar
            AnimatedVisibility(visible = searchExpanded && !isMultiSelect) {
                OutlinedTextField(
                    value = searchInput,
                    onValueChange = { searchInput = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.fm_search_placeholder),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                searchInput = ""
                                searchExpanded = false
                                if (activeWindowId.isNotBlank()) {
                                    dispatchStateUpdate { NativeBridge.fmSetSearchQuery(activeWindowId, "") }
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close search")
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .testTag("fm_search_input")
                )
            }

            // Active Clipboard Banner (when items are staged for Paste/Move Here)
            AnimatedVisibility(visible = clipboardSelection != null) {
                clipboardSelection?.let { clip ->
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("fm_clipboard_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (clip.mode == "move") Icons.Rounded.DriveFileMove else Icons.Rounded.ContentPaste,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "${clip.items.size} item(s) ready to ${clip.mode}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    val dstRemote = if (activeProviderType == "local") "device" else activeAccountName
                                    val dstDir = activeWindow?.currentPath.orEmpty()
                                    scope.launch {
                                        val raw = withContext(Dispatchers.IO) {
                                            NativeBridge.fmStartTransfer(
                                                mode = clip.mode,
                                                srcRemote = clip.srcRemote,
                                                srcPathsJson = buildEntriesTransferJson(clip.items),
                                                dstRemote = dstRemote,
                                                dstDirPath = dstDir
                                            )
                                        }
                                        val obj = runCatching { JSONObject(raw) }.getOrNull()
                                        if (obj?.optBoolean("ok", false) == true) {
                                            clipboardSelection = null
                                            showMessage("Started ${clip.mode} of ${clip.items.size} item(s)")
                                            dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                                        } else {
                                            showMessage(obj?.optString("error").orEmpty().ifBlank { "Transfer failed" })
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("fm_clipboard_paste_here")
                            ) {
                                Text(if (clip.mode == "move") "Move Here" else "Paste Here")
                            }
                            IconButton(
                                onClick = { clipboardSelection = null },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear clipboard", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }

            // Inline Collapsible Transfer Progress Banner (active rclone transfers)
            TransferProgressBanner(
                activeTransfers = state.activeTransfers,
                onCancelTransfer = { id ->
                    scope.launch {
                        withContext(Dispatchers.IO) { NativeBridge.fmCancelTransfer(id) }
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    }
                }
            )

            // Optional Local Storage MANAGE_EXTERNAL_STORAGE prompt banner
            if (activeProviderType == "local" && !hasLocalAllFilesAccess) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .testTag("fm_local_permission_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.fm_local_access_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = stringResource(R.string.fm_local_access_body),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(FileManagerStorageGlue.buildAllFilesAccessIntent(context))
                                }
                            },
                            modifier = Modifier.testTag("fm_grant_all_files_button")
                        ) {
                            Text(stringResource(R.string.fm_local_access_action), maxLines = 1)
                        }
                    }
                }
            }

            // Loading progress hairline
            if (activeWindow?.isLoading == true) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }

            // Inline error banner
            val errMsg = activeWindow?.errorMessage.orEmpty()
            if (errMsg.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // =================================================================
            // MAIN CONTENT: Account Setup / Empty / 4 Rust-Persisted Layouts
            // =================================================================
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                when {
                    activeWindow?.needsAccountSetup == true -> {
                        ConnectAccountEmptyState(
                            providerName = activeProviderName,
                            rcloneAvailable = state.rcloneAvailable,
                            onAddAccount = {
                                addAccountRequest = AddAccountLaunchRequest(
                                    tab = AddAccountTab.CONFIGURE,
                                    providerId = activeProviderType,
                                    subProvider = state.activeSubProvider
                                )
                            },
                            onImportConf = {
                                addAccountRequest = AddAccountLaunchRequest(
                                    tab = AddAccountTab.RCLONE_CONF,
                                    providerId = activeProviderType
                                )
                            },
                            onSwitchLocal = {
                                if (activeWindowId.isNotBlank()) {
                                    dispatchStateUpdate { NativeBridge.fmSelectProvider(activeWindowId, "local") }
                                }
                            }
                        )
                    }

                    entries.isEmpty() && activeWindow?.isLoading != true -> {
                        EmptyFolderState(
                            searchActive = searchInput.isNotBlank(),
                            onUpload = { uploadFilesLauncher.launch(arrayOf("*/*")) },
                            onCreateFolder = { showCreateFolderDialog = true }
                        )
                    }

                    else -> {
                        val onItemClick: (FmFileEntryUi) -> Unit = { entry ->
                            if (isMultiSelect) {
                                selectedPaths = if (entry.path in selectedPaths) {
                                    selectedPaths - entry.path
                                } else {
                                    selectedPaths + entry.path
                                }
                            } else if (entry.isDir) {
                                if (activeWindowId.isNotBlank()) {
                                    dispatchStateUpdate { NativeBridge.fmNavigate(activeWindowId, entry.path) }
                                }
                            } else {
                                propertiesTarget = entry
                            }
                        }

                        val onItemLongClick: (FmFileEntryUi) -> Unit = { entry ->
                            selectedPaths = if (entry.path in selectedPaths) {
                                selectedPaths - entry.path
                            } else {
                                selectedPaths + entry.path
                            }
                        }

                        val itemActionCallbacks = FmItemCallbacks(
                            onDownload = { startQuickDownload(listOf(it)) },
                            onDownloadToFolder = {
                                pendingDownloadTargets = listOf(it)
                                downloadFolderLauncher.launch(null)
                            },
                            onCopy = { copyMoveRequest = "copy" to listOf(it) },
                            onMove = { copyMoveRequest = "move" to listOf(it) },
                            onRename = { renameTarget = it },
                            onShareLink = if (activeProviderType != "local") {
                                { requestShareLink(it) }
                            } else {
                                null
                            },
                            onProperties = { propertiesTarget = it },
                            onDelete = { deleteTargets = listOf(it) }
                        )

                        when (state.prefs.viewLayout) {
                            "compact_list" -> {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("fm_entries_compact_list"),
                                    contentPadding = PaddingValues(bottom = 84.dp)
                                ) {
                                    items(entries, key = { it.path }) { entry ->
                                        CompactFileRow(
                                            entry = entry,
                                            selected = entry.path in selectedPaths,
                                            isMultiSelect = isMultiSelect,
                                            onClick = { onItemClick(entry) },
                                            onLongClick = { onItemLongClick(entry) },
                                            callbacks = itemActionCallbacks
                                        )
                                        HorizontalDivider(
                                            thickness = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                        )
                                    }
                                }
                            }

                            "grid_2", "grid_3" -> {
                                val columns = if (state.prefs.viewLayout == "grid_3") 3 else 2
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(columns),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("fm_entries_grid_$columns"),
                                    contentPadding = PaddingValues(
                                        start = 10.dp,
                                        end = 10.dp,
                                        top = 8.dp,
                                        bottom = 88.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(entries, key = { it.path }) { entry ->
                                        FileGridTile(
                                            entry = entry,
                                            compact = columns == 3,
                                            selected = entry.path in selectedPaths,
                                            isMultiSelect = isMultiSelect,
                                            onClick = { onItemClick(entry) },
                                            onLongClick = { onItemLongClick(entry) },
                                            callbacks = itemActionCallbacks
                                        )
                                    }
                                }
                            }

                            else -> {
                                // Default: "detailed_list"
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("fm_entries_detailed_list"),
                                    contentPadding = PaddingValues(
                                        start = 8.dp,
                                        end = 8.dp,
                                        top = 4.dp,
                                        bottom = 88.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    items(entries, key = { it.path }) { entry ->
                                        DetailedFileRow(
                                            entry = entry,
                                            selected = entry.path in selectedPaths,
                                            isMultiSelect = isMultiSelect,
                                            onClick = { onItemClick(entry) },
                                            onLongClick = { onItemLongClick(entry) },
                                            callbacks = itemActionCallbacks
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

        // Top-Bar Right-Side Cloud Provider List View Overlay (full Rust rclone catalog)
        ProviderListViewPanel(
            visible = showProviderSwitcher,
            activeProviderId = activeProviderType,
            catalogRefreshKey = fmStateVersion,
            onSelectConfiguredProvider = { providerId ->
                showProviderSwitcher = false
                if (activeWindowId.isNotBlank()) {
                    dispatchStateUpdate { NativeBridge.fmSelectProvider(activeWindowId, providerId) }
                }
            },
            onConnectProvider = { providerId, subProvider ->
                showProviderSwitcher = false
                addAccountRequest = AddAccountLaunchRequest(
                    tab = AddAccountTab.CONFIGURE,
                    providerId = providerId,
                    subProvider = subProvider
                )
            },
            onImportRcloneConf = {
                showProviderSwitcher = false
                addAccountRequest = AddAccountLaunchRequest(
                    tab = AddAccountTab.RCLONE_CONF,
                    providerId = activeProviderType
                )
            },
            onDismiss = { showProviderSwitcher = false },
            modifier = Modifier.fillMaxSize()
        )

        // In-Window Cloud Account Setup / Login Overlay (shares MainActivity's adjustResize window;
        // hiding the soft keyboard or pressing Back while IME is open NEVER destroys this screen)
        addAccountRequest?.let { req ->
            AddCloudAccountDialog(
                initialProviderId = req.providerId,
                initialSubProvider = req.subProvider,
                initialTab = req.tab,
                onOpenUrlInBrowser = onOpenUrlInBrowser,
                onDismiss = { addAccountRequest = null },
                onAccountAdded = { providerType, acctName ->
                    addAccountRequest = null
                    showMessage("Connected $acctName")
                    if (activeWindowId.isNotBlank()) {
                        dispatchStateUpdate {
                            NativeBridge.fmSelectProvider(activeWindowId, providerType)
                            NativeBridge.fmSelectAccount(activeWindowId, acctName)
                        }
                    } else {
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    }
                },
                onConfImported = { count ->
                    addAccountRequest = null
                    showMessage("Imported $count remote(s) from rclone.conf")
                    dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                },
                onMessage = { showMessage(it) },
                modifier = Modifier.fillMaxSize()
            )
        }
    }

    // =========================================================================
    // MODAL SHEETS & DIALOGS
    // =========================================================================

    if (showAccountSwitcher) {
        AccountSwitcherSheet(
            providerName = activeProviderName,
            providerType = activeProviderType,
            activeAccountName = activeAccountName,
            accountsForProvider = state.accountsForActiveProvider,
            onSelectAccount = { acctName ->
                showAccountSwitcher = false
                if (activeWindowId.isNotBlank()) {
                    dispatchStateUpdate { NativeBridge.fmSelectAccount(activeWindowId, acctName) }
                }
            },
            onDeleteAccount = { acctName ->
                scope.launch {
                    val raw = withContext(Dispatchers.IO) { NativeBridge.fmDeleteRemote(acctName) }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        showMessage("Disconnected $acctName")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Failed to remove account" })
                    }
                }
            },
            onAddAccount = {
                showAccountSwitcher = false
                addAccountRequest = AddAccountLaunchRequest(
                    tab = AddAccountTab.CONFIGURE,
                    providerId = activeProviderType,
                    subProvider = state.activeSubProvider
                )
            },
            onImportExportConf = {
                showAccountSwitcher = false
                addAccountRequest = AddAccountLaunchRequest(
                    tab = AddAccountTab.RCLONE_CONF,
                    providerId = activeProviderType
                )
            },
            onDismiss = { showAccountSwitcher = false }
        )
    }

    if (showFabSheet) {
        val fabSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showFabSheet = false },
            sheetState = fabSheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = "File Actions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.fm_upload_files)) },
                    supportingContent = { Text("Pick local files via Android SAF to upload here") },
                    leadingContent = {
                        Icon(
                            Icons.Rounded.UploadFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    modifier = Modifier
                        .clickable {
                            showFabSheet = false
                            uploadFilesLauncher.launch(arrayOf("*/*"))
                        }
                        .testTag("fm_action_upload_files")
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.fm_new_folder)) },
                    supportingContent = { Text("Create a subfolder in the current directory") },
                    leadingContent = {
                        Icon(
                            Icons.Rounded.CreateNewFolder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    modifier = Modifier
                        .clickable {
                            showFabSheet = false
                            showCreateFolderDialog = true
                        }
                        .testTag("fm_action_new_folder")
                )
                clipboardSelection?.let { clip ->
                    ListItem(
                        headlineContent = {
                            Text(
                                if (clip.mode == "move") {
                                    "Move ${clip.items.size} Staged Item(s) Here"
                                } else {
                                    "Paste ${clip.items.size} Staged Item(s) Here"
                                }
                            )
                        },
                        leadingContent = {
                            Icon(
                                Icons.Rounded.ContentPaste,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                        },
                        modifier = Modifier
                            .clickable {
                                showFabSheet = false
                                val dstRemote = if (activeProviderType == "local") "device" else activeAccountName
                                val dstDir = activeWindow?.currentPath.orEmpty()
                                scope.launch {
                                    val raw = withContext(Dispatchers.IO) {
                                        NativeBridge.fmStartTransfer(
                                            mode = clip.mode,
                                            srcRemote = clip.srcRemote,
                                            srcPathsJson = buildEntriesTransferJson(clip.items),
                                            dstRemote = dstRemote,
                                            dstDirPath = dstDir
                                        )
                                    }
                                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                                    if (obj?.optBoolean("ok", false) == true) {
                                        clipboardSelection = null
                                        showMessage("Transfer started")
                                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                                    } else {
                                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Transfer failed" })
                                    }
                                }
                            }
                            .testTag("fm_action_paste_here")
                    )
                }
                ListItem(
                    headlineContent = { Text(stringResource(R.string.fm_add_account)) },
                    supportingContent = { Text("Connect a cloud storage remote or import rclone.conf") },
                    leadingContent = {
                        Icon(
                            Icons.Rounded.PersonAdd,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    modifier = Modifier
                        .clickable {
                            showFabSheet = false
                            addAccountRequest = AddAccountLaunchRequest(
                                tab = AddAccountTab.CONFIGURE,
                                providerId = activeProviderType,
                                subProvider = state.activeSubProvider
                            )
                        }
                        .testTag("fm_action_add_account")
                )
            }
        }
    }

    if (showCreateFolderDialog) {
        CreateFolderDialog(
            onConfirm = { name ->
                showCreateFolderDialog = false
                if (activeWindowId.isBlank()) return@CreateFolderDialog
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        NativeBridge.fmCreateFolder(activeWindowId, name)
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        showMessage("Created folder \"$name\"")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Failed to create folder" })
                    }
                }
            },
            onDismiss = { showCreateFolderDialog = false }
        )
    }

    renameTarget?.let { entry ->
        RenameEntryDialog(
            entry = entry,
            onConfirm = { newName ->
                renameTarget = null
                selectedPaths = emptySet()
                if (activeWindowId.isBlank()) return@RenameEntryDialog
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        NativeBridge.fmRenameEntry(activeWindowId, entry.path, newName, entry.isDir)
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        showMessage("Renamed to \"$newName\"")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Rename failed" })
                    }
                }
            },
            onDismiss = { renameTarget = null }
        )
    }

    deleteTargets?.let { items ->
        DeleteConfirmDialog(
            items = items,
            onConfirm = {
                deleteTargets = null
                selectedPaths = emptySet()
                if (activeWindowId.isBlank()) return@DeleteConfirmDialog
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        NativeBridge.fmDeleteEntries(activeWindowId, buildEntriesTransferJson(items))
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        val deleted = obj.optInt("deleted", items.size)
                        showMessage("Deleted $deleted item(s)")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Delete failed" })
                    }
                }
            },
            onDismiss = { deleteTargets = null }
        )
    }

    if (showEmptyTrashDialog) {
        EmptyTrashConfirmDialog(
            accountName = activeAccountName,
            onConfirm = {
                showEmptyTrashDialog = false
                if (activeWindowId.isBlank()) return@EmptyTrashConfirmDialog
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        NativeBridge.fmEmptyTrash(activeWindowId)
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        showMessage("Trash emptied for $activeAccountName")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Empty trash not supported" })
                    }
                }
            },
            onDismiss = { showEmptyTrashDialog = false }
        )
    }

    copyMoveRequest?.let { (mode, items) ->
        val srcRemote = if (activeProviderType == "local") "device" else activeAccountName
        CopyMoveDestinationSheet(
            mode = mode,
            itemCount = items.size,
            windows = state.windows,
            allAccounts = state.allAccounts,
            providers = state.providers,
            onConfirm = { dstRemote, dstDirPath ->
                copyMoveRequest = null
                selectedPaths = emptySet()
                scope.launch {
                    val raw = withContext(Dispatchers.IO) {
                        NativeBridge.fmStartTransfer(
                            mode = mode,
                            srcRemote = srcRemote,
                            srcPathsJson = buildEntriesTransferJson(items),
                            dstRemote = dstRemote,
                            dstDirPath = dstDirPath
                        )
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    if (obj?.optBoolean("ok", false) == true) {
                        showMessage("Started $mode of ${items.size} item(s) to $dstRemote")
                        dispatchStateUpdate { NativeBridge.fmGetStateJson() }
                    } else {
                        showMessage(obj?.optString("error").orEmpty().ifBlank { "Transfer failed to start" })
                    }
                }
            },
            onStageClipboard = {
                clipboardSelection = FmClipboardSelection(
                    mode = mode,
                    srcRemote = srcRemote,
                    srcProviderType = activeProviderType,
                    items = items
                )
                copyMoveRequest = null
                selectedPaths = emptySet()
                showMessage("Navigate to any folder or window and tap ${if (mode == "move") "Move Here" else "Paste Here"}")
            },
            onDismiss = { copyMoveRequest = null }
        )
    }

    propertiesTarget?.let { entry ->
        EntryPropertiesSheet(
            entry = entry,
            providerName = activeProviderName,
            accountName = activeAccountName,
            onCopyPath = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Path", entry.path))
                showMessage("Path copied")
            },
            onShareLink = if (activeProviderType != "local") {
                {
                    propertiesTarget = null
                    requestShareLink(entry)
                }
            } else {
                null
            },
            onDismiss = { propertiesTarget = null }
        )
    }
}

private data class FmItemCallbacks(
    val onDownload: (FmFileEntryUi) -> Unit,
    val onDownloadToFolder: (FmFileEntryUi) -> Unit,
    val onCopy: (FmFileEntryUi) -> Unit,
    val onMove: (FmFileEntryUi) -> Unit,
    val onRename: (FmFileEntryUi) -> Unit,
    val onShareLink: ((FmFileEntryUi) -> Unit)?,
    val onProperties: (FmFileEntryUi) -> Unit,
    val onDelete: (FmFileEntryUi) -> Unit
)

@Composable
private fun CompactTopSelectorChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    badgeText: String?,
    contentDescription: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (!badgeText.isNullOrBlank()) {
                Text(
                    text = badgeText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
            Icon(
                imageVector = Icons.Rounded.ArrowDropDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CompactWindowChip(
    window: FmWindowUi,
    folderLabel: String,
    selected: Boolean,
    showClose: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val fg = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = bg,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(
                width = 0.75.dp,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                },
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onSelect)
            .testTag("fm_window_tab_${window.windowId}")
    ) {
        Row(
            modifier = Modifier.padding(
                start = 8.dp,
                end = if (showClose) 4.dp else 10.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = providerDisplayIcon(window.providerType),
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else fg,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = "${window.accountName.ifBlank { window.providerType }} • $folderLabel",
                color = fg,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 148.dp)
            )
            if (showClose) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClose)
                        .testTag("fm_close_window_${window.windowId}"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.fm_close_window_cd),
                        tint = fg,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactControlsAndPathBar(
    providerType: String,
    currentPath: String,
    canGoBack: Boolean,
    quota: FmQuotaUi,
    prefs: FmPrefsUi,
    searchExpanded: Boolean,
    layoutMenuExpanded: Boolean,
    sortMenuExpanded: Boolean,
    overflowMenuExpanded: Boolean,
    onBack: () -> Unit,
    onNavigatePath: (String) -> Unit,
    onToggleSearch: () -> Unit,
    onLayoutMenuToggle: (Boolean) -> Unit,
    onSortMenuToggle: (Boolean) -> Unit,
    onOverflowMenuToggle: (Boolean) -> Unit,
    onUpdateViewPrefs: (String, String, Boolean, Boolean, Boolean) -> Unit,
    onRefresh: () -> Unit,
    onEmptyTrash: (() -> Unit)?,
    onOpenConf: () -> Unit,
    onOpenStorageSettings: (() -> Unit)?
) {
    val breadcrumbs = remember(providerType, currentPath) {
        buildBreadcrumbs(providerType, currentPath)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
    ) {
        // Row A: Back + Clickable Breadcrumbs + Inline Action Icons
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                enabled = canGoBack,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.fm_back_cd),
                    modifier = Modifier.size(18.dp)
                )
            }

            // Clickable breadcrumb strip
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                breadcrumbs.forEachIndexed { idx, (label, path) ->
                    val isLast = idx == breadcrumbs.lastIndex
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isLast) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onNavigatePath(path) }
                            .padding(horizontal = 5.dp, vertical = 4.dp)
                    )
                    if (!isLast) {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Search toggle
            IconButton(
                onClick = onToggleSearch,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_search_toggle")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = stringResource(R.string.fm_search_cd),
                    tint = if (searchExpanded) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp)
                )
            }

            // View / Layout Menu
            Box {
                IconButton(
                    onClick = { onLayoutMenuToggle(true) },
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("fm_layout_menu_button")
                ) {
                    Icon(
                        imageVector = when (prefs.viewLayout) {
                            "compact_list" -> Icons.AutoMirrored.Rounded.ViewList
                            "grid_2" -> Icons.Rounded.GridView
                            "grid_3" -> Icons.Rounded.ViewModule
                            else -> Icons.Rounded.ViewAgenda
                        },
                        contentDescription = stringResource(R.string.fm_view_layout_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                DropdownMenu(
                    expanded = layoutMenuExpanded,
                    onDismissRequest = { onLayoutMenuToggle(false) }
                ) {
                    val layoutOptions = listOf(
                        "compact_list" to "Compact List",
                        "detailed_list" to "Detailed List",
                        "grid_2" to "Grid (2 Columns)",
                        "grid_3" to "Grid (3 Columns)"
                    )
                    layoutOptions.forEach { (id, title) ->
                        DropdownMenuItem(
                            text = { Text(title) },
                            trailingIcon = if (prefs.viewLayout == id) {
                                {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onLayoutMenuToggle(false)
                                onUpdateViewPrefs(
                                    id,
                                    prefs.sortField,
                                    prefs.sortAsc,
                                    prefs.foldersFirst,
                                    prefs.showHidden
                                )
                            }
                        )
                    }
                }
            }

            // Sort By Menu
            Box {
                IconButton(
                    onClick = { onSortMenuToggle(true) },
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("fm_sort_menu_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Sort,
                        contentDescription = stringResource(R.string.fm_sort_by_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { onSortMenuToggle(false) }
                ) {
                    val sortFields = listOf(
                        "name" to "Name",
                        "size" to "Size",
                        "date" to "Date Modified",
                        "type" to "File Type"
                    )
                    sortFields.forEach { (field, title) ->
                        val active = prefs.sortField == field
                        DropdownMenuItem(
                            text = { Text(title) },
                            trailingIcon = if (active) {
                                {
                                    Icon(
                                        imageVector = if (prefs.sortAsc) {
                                            Icons.Rounded.ArrowUpward
                                        } else {
                                            Icons.Rounded.ArrowDownward
                                        },
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onSortMenuToggle(false)
                                val nextAsc = if (active) !prefs.sortAsc else prefs.sortAsc
                                onUpdateViewPrefs(
                                    prefs.viewLayout,
                                    field,
                                    nextAsc,
                                    prefs.foldersFirst,
                                    prefs.showHidden
                                )
                            }
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(if (prefs.sortAsc) "Order: Ascending" else "Order: Descending") },
                        leadingIcon = {
                            Icon(
                                imageVector = if (prefs.sortAsc) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        onClick = {
                            onSortMenuToggle(false)
                            onUpdateViewPrefs(
                                prefs.viewLayout,
                                prefs.sortField,
                                !prefs.sortAsc,
                                prefs.foldersFirst,
                                prefs.showHidden
                            )
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Folders First") },
                        trailingIcon = {
                            Checkbox(
                                checked = prefs.foldersFirst,
                                onCheckedChange = null
                            )
                        },
                        onClick = {
                            onSortMenuToggle(false)
                            onUpdateViewPrefs(
                                prefs.viewLayout,
                                prefs.sortField,
                                prefs.sortAsc,
                                !prefs.foldersFirst,
                                prefs.showHidden
                            )
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Show Hidden Files") },
                        trailingIcon = {
                            Checkbox(
                                checked = prefs.showHidden,
                                onCheckedChange = null
                            )
                        },
                        onClick = {
                            onSortMenuToggle(false)
                            onUpdateViewPrefs(
                                prefs.viewLayout,
                                prefs.sortField,
                                prefs.sortAsc,
                                prefs.foldersFirst,
                                !prefs.showHidden
                            )
                        }
                    )
                }
            }

            // Refresh
            IconButton(
                onClick = onRefresh,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_refresh_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.fm_refresh_cd),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            // Overflow (Empty Trash, rclone.conf, Storage Settings)
            Box {
                IconButton(
                    onClick = { onOverflowMenuToggle(true) },
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("fm_more_options_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.fm_more_options_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                DropdownMenu(
                    expanded = overflowMenuExpanded,
                    onDismissRequest = { onOverflowMenuToggle(false) }
                ) {
                    if (onEmptyTrash != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.fm_empty_trash)) },
                            leadingIcon = {
                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                onOverflowMenuToggle(false)
                                onEmptyTrash()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.fm_import_export_conf)) },
                        leadingIcon = {
                            Icon(Icons.Rounded.SettingsApplications, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        onClick = {
                            onOverflowMenuToggle(false)
                            onOpenConf()
                        }
                    )
                    if (onOpenStorageSettings != null) {
                        DropdownMenuItem(
                            text = { Text("All Files Access Settings") },
                            leadingIcon = {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                onOverflowMenuToggle(false)
                                onOpenStorageSettings()
                            }
                        )
                    }
                }
            }
        }

        // Row B: Mini Storage Quota Bar (only when available)
        if (quota.available && quota.totalBytes > 0L) {
            val fraction = (quota.usedBytes.toFloat() / quota.totalBytes.toFloat()).coerceIn(0f, 1f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .weight(1f)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                )
                Text(
                    text = "${formatFmBytes(quota.usedBytes)} / ${formatFmBytes(quota.totalBytes)}",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MultiSelectActionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onClear: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onDownload: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onRename: (() -> Unit)?,
    onDelete: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("fm_multiselect_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClear, modifier = Modifier.size(38.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Exit multi-select", modifier = Modifier.size(20.dp))
            }
            Text(
                text = "$selectedCount selected",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onToggleSelectAll,
                modifier = Modifier
                    .size(38.dp)
                    .testTag("fm_ms_select_all")
            ) {
                Icon(
                    imageVector = Icons.Rounded.SelectAll,
                    contentDescription = if (allSelected) "Deselect all" else "Select all",
                    modifier = Modifier.size(19.dp)
                )
            }
            IconButton(
                onClick = onDownload,
                modifier = Modifier
                    .size(38.dp)
                    .testTag("fm_ms_download")
            ) {
                Icon(Icons.Rounded.Download, contentDescription = "Download selected", modifier = Modifier.size(19.dp))
            }
            IconButton(
                onClick = onCopy,
                modifier = Modifier
                    .size(38.dp)
                    .testTag("fm_ms_copy")
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy selected", modifier = Modifier.size(19.dp))
            }
            IconButton(
                onClick = onMove,
                modifier = Modifier
                    .size(38.dp)
                    .testTag("fm_ms_move")
            ) {
                Icon(Icons.Rounded.DriveFileMove, contentDescription = "Move selected", modifier = Modifier.size(19.dp))
            }
            if (onRename != null) {
                IconButton(
                    onClick = onRename,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag("fm_ms_rename")
                ) {
                    Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "Rename selected", modifier = Modifier.size(19.dp))
                }
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(38.dp)
                    .testTag("fm_ms_delete")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = "Delete selected",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactFileRow(
    entry: FmFileEntryUi,
    selected: Boolean,
    isMultiSelect: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    callbacks: FmItemCallbacks
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.background
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = if (selected) Icons.Rounded.CheckCircle else fileEntryDisplayIcon(entry),
            contentDescription = null,
            tint = when {
                selected -> MaterialTheme.colorScheme.primary
                entry.isDir -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = entry.name,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!entry.isDir) {
            Text(
                text = formatFmBytes(entry.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!isMultiSelect) {
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.fm_item_menu_cd),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                EntryOverflowMenu(
                    entry = entry,
                    expanded = menuExpanded,
                    onDismiss = { menuExpanded = false },
                    callbacks = callbacks
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailedFileRow(
    entry: FmFileEntryUi,
    selected: Boolean,
    isMultiSelect: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    callbacks: FmItemCallbacks
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.32f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (selected || entry.isDir) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.CheckCircle else fileEntryDisplayIcon(entry),
                    contentDescription = null,
                    tint = if (selected || entry.isDir) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = buildString {
                    if (entry.isDir) {
                        append("Folder")
                    } else {
                        append(formatFmBytes(entry.size))
                    }
                    if (entry.modTimeMs > 0L) {
                        append(" • ")
                        append(formatFmDate(entry.modTimeMs))
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!isMultiSelect) {
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.fm_item_menu_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    EntryOverflowMenu(
                        entry = entry,
                        expanded = menuExpanded,
                        onDismiss = { menuExpanded = false },
                        callbacks = callbacks
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileGridTile(
    entry: FmFileEntryUi,
    compact: Boolean,
    selected: Boolean,
    isMultiSelect: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    callbacks: FmItemCallbacks
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .border(
                width = if (selected) 1.25.dp else 0.5.dp,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                },
                shape = RoundedCornerShape(14.dp)
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Box(modifier = Modifier.padding(if (compact) 8.dp else 10.dp)) {
            if (!isMultiSelect) {
                Box(modifier = Modifier.align(Alignment.TopEnd)) {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.fm_item_menu_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    EntryOverflowMenu(
                        entry = entry,
                        expanded = menuExpanded,
                        onDismiss = { menuExpanded = false },
                        callbacks = callbacks
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (compact) 4.dp else 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(if (compact) 38.dp else 46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (selected || entry.isDir) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (selected) Icons.Rounded.CheckCircle else fileEntryDisplayIcon(entry),
                        contentDescription = null,
                        tint = if (selected || entry.isDir) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(if (compact) 22.dp else 26.dp)
                    )
                }
                Text(
                    text = entry.name,
                    style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (entry.isDir) "Folder" else formatFmBytes(entry.size),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun EntryOverflowMenu(
    entry: FmFileEntryUi,
    expanded: Boolean,
    onDismiss: () -> Unit,
    callbacks: FmItemCallbacks
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss
    ) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_download)) },
            leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onDownload(entry)
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_download_to_folder)) },
            leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onDownloadToFolder(entry)
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_copy_to)) },
            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onCopy(entry)
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_move_to)) },
            leadingIcon = { Icon(Icons.Rounded.DriveFileMove, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onMove(entry)
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_rename)) },
            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onRename(entry)
            }
        )
        if (callbacks.onShareLink != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.fm_share_link)) },
                leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    onDismiss()
                    callbacks.onShareLink.invoke(entry)
                }
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.fm_properties)) },
            leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = {
                onDismiss()
                callbacks.onProperties(entry)
            }
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
            leadingIcon = {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            },
            onClick = {
                onDismiss()
                callbacks.onDelete(entry)
            }
        )
    }
}

@Composable
private fun ConnectAccountEmptyState(
    providerName: String,
    rcloneAvailable: Boolean,
    onAddAccount: () -> Unit,
    onImportConf: () -> Unit,
    onSwitchLocal: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 1.dp,
            modifier = Modifier.widthIn(max = 420.dp)
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (rcloneAvailable) Icons.Rounded.FolderShared else Icons.Rounded.CloudOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
                Text(
                    text = "Connect $providerName",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (rcloneAvailable) {
                        stringResource(R.string.fm_connect_account_body)
                    } else {
                        "Connect credentials or import rclone.conf. Cloud operations require librclone.so built into the APK."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onAddAccount,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fm_empty_connect_account")
                ) {
                    Text("+ Connect $providerName Account")
                }
                OutlinedButton(
                    onClick = onImportConf,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fm_empty_import_conf")
                ) {
                    Text(stringResource(R.string.fm_import_export_conf))
                }
                TextButton(onClick = onSwitchLocal) {
                    Text("Switch to Device Storage")
                }
            }
        }
    }
}

@Composable
private fun EmptyFolderState(
    searchActive: Boolean,
    onUpload: () -> Unit,
    onCreateFolder: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.FolderOpen,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(44.dp)
            )
            Text(
                text = if (searchActive) "No Matching Files" else stringResource(R.string.fm_empty_folder_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (searchActive) {
                    "Try a different filter query in this folder."
                } else {
                    stringResource(R.string.fm_empty_folder_body)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!searchActive) {
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(onClick = onUpload) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Upload")
                    }
                    OutlinedButton(onClick = onCreateFolder) {
                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New Folder")
                    }
                }
            }
        }
    }
}

/**
 * Pure display helper splitting a path string into clickable `(label, targetPath)` breadcrumb pairs.
 */
private fun buildBreadcrumbs(providerType: String, rawPath: String): List<Pair<String, String>> {
    if (providerType == "local") {
        val clean = rawPath.trim().ifBlank { "/storage/emulated/0" }
        val base = "/storage/emulated/0"
        if (clean == base || clean.startsWith("$base/")) {
            val rel = clean.removePrefix(base).trim('/')
            val out = mutableListOf("Storage" to base)
            if (rel.isNotEmpty()) {
                var acc = base
                rel.split('/').filter { it.isNotBlank() }.forEach { seg ->
                    acc = "$acc/$seg"
                    out.add(seg to acc)
                }
            }
            return out
        }
        val out = mutableListOf("/" to "/")
        var acc = ""
        clean.trim('/').split('/').filter { it.isNotBlank() }.forEach { seg ->
            acc = "$acc/$seg"
            out.add(seg to acc)
        }
        return out
    } else {
        val out = mutableListOf("Root" to "")
        val clean = rawPath.trim().trim('/')
        if (clean.isNotEmpty()) {
            var acc = ""
            clean.split('/').filter { it.isNotBlank() }.forEach { seg ->
                acc = if (acc.isEmpty()) seg else "$acc/$seg"
                out.add(seg to acc)
            }
        }
        return out
    }
}
