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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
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
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.FolderShared
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewModule
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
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
import kotlinx.coroutines.delay

private val TopPillShape = RoundedCornerShape(12.dp)
private val WindowChipShape = RoundedCornerShape(10.dp)
private val EntryIconBadgeShape = RoundedCornerShape(10.dp)
private val GridTileShape = RoundedCornerShape(14.dp)
private val SearchBarShape = RoundedCornerShape(20.dp)

/**
 * 120fps Modular File Manager Screen over Rust `FileManagerEngine` (`NativeBridge.fm*`).
 *
 * - Zero `ModalBottomSheet` calls (all overlays render cleanly in-window inside the root `Box`).
 * - Single `@Immutable FmScreenUiState` managed by `@Stable FileManagerController`.
 * - Every list uses `@Immutable StableList<T>`, stable `key` + `contentType`, and flat rows
 *   with zero nested `Surface`/`Card`/shadows or per-row `DropdownMenu` state.
 */
@Composable
fun FileManagerScreen(
    onOpenUrlInBrowser: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val controller = remember(scope) { FileManagerController(scope) }
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val fmStateVersion by NativeBridge.fmStateVersion.collectAsStateWithLifecycle()
    val fmReady by NativeBridge.fmReadyFlow.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingDownloadTargets by remember { mutableStateOf<List<FmFileEntryUi>?>(null) }

    // SAF multi-file picker for Upload Files
    val uploadFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) controller.uploadSafUris(context, uris)
    }

    // SAF folder picker for Download to Folder…
    val downloadFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        val items = pendingDownloadTargets
        pendingDownloadTargets = null
        if (treeUri != null && !items.isNullOrEmpty()) {
            controller.startDownloadToTree(context, treeUri, items)
        }
    }

    // Re-check All Files Access and Chrome Custom Tabs / external OAuth completion on resume
    DisposableEffect(lifecycleOwner, controller, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                controller.syncAllFilesAccessOnResume()
                controller.checkOAuthStatusOnResume(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Hydrate snapshot from Rust whenever native finishes fmInit or emits fm_state_changed
    LaunchedEffect(fmStateVersion, fmReady, controller) {
        controller.hydrateFromNative()
    }

    // Lock-free 80ms atomic state-version watcher strictly while loading, revalidating,
    // transferring, refreshing, initializing, or authenticating (stops immediately when idle).
    val shouldWatchVersion = uiState.shouldWatchStateVersion
    LaunchedEffect(shouldWatchVersion, controller) {
        if (shouldWatchVersion) {
            controller.checkStateVersionAndHydrateIfChanged()
            while (shouldWatchVersion) {
                delay(80L)
                controller.checkStateVersionAndHydrateIfChanged()
            }
        }
    }

    // Single reactive 250ms OAuth status poller strictly while an OAuth flow is active
    val oauthActive = uiState.oauthActive
    LaunchedEffect(oauthActive, controller, context) {
        while (oauthActive) {
            delay(250L)
            controller.pollOAuthStatusOnce(context)
        }
    }

    // Display transient snackbar messages
    LaunchedEffect(uiState.message) {
        val msg = uiState.message ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(msg.text)
        controller.consumeMessage(msg.id)
    }

    // Back handling: Multi-select -> Search -> Navigate back inside active window
    val handleBack = uiState.isMultiSelect || uiState.searchExpanded || uiState.canGoBackInWindow
    BackHandler(
        enabled = handleBack &&
            uiState.overlay is FmOverlayState.None &&
            uiState.activeOAuthBrowser == null
    ) {
        when {
            uiState.isMultiSelect -> controller.clearSelection()
            uiState.searchExpanded -> controller.closeSearchBar()
            uiState.canGoBackInWindow -> controller.navigateBack()
        }
    }

    val openUploadPicker = remember(uploadFilesLauncher) {
        { uploadFilesLauncher.launch(arrayOf("*/*")) }
    }
    val openDownloadFolderPicker = remember(downloadFolderLauncher) {
        { items: List<FmFileEntryUi> ->
            pendingDownloadTargets = items
            downloadFolderLauncher.launch(null)
        }
    }
    val openAllFilesSettings = remember(context) {
        {
            runCatching {
                context.startActivity(FileManagerStorageGlue.buildAllFilesAccessIntent(context))
            }
            Unit
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            floatingActionButton = {
                val win = uiState.activeWindow
                if (!uiState.isMultiSelect && win != null && !win.needsAccountSetup) {
                    FloatingActionButton(
                        onClick = { controller.openOverlay(FmOverlayState.FabActions) },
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
                FmTopBar(
                    providerType = uiState.activeProviderType,
                    providerName = uiState.activeProviderName,
                    accountLabel = if (uiState.activeWindow?.needsAccountSetup == true) {
                        "Add Account"
                    } else {
                        uiState.activeAccountName.ifBlank { "Account" }
                    },
                    needsSetup = uiState.activeWindow?.needsAccountSetup == true,
                    accountCount = uiState.snapshot.accountsForActiveProvider.size,
                    providerCount = uiState.snapshot.providerCount,
                    onOpenAccounts = { controller.openOverlay(FmOverlayState.AccountSwitcher) },
                    onOpenProviders = { controller.openOverlay(FmOverlayState.ProviderCatalog) }
                )

                FmWindowStrip(
                    windows = uiState.snapshot.windows,
                    activeWindowId = uiState.activeWindowId,
                    onSwitchWindow = controller::switchWindow,
                    onCloseWindow = controller::closeWindow,
                    onCreateWindow = controller::createWindow
                )

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )

                if (uiState.isMultiSelect) {
                    FmSelectionBar(
                        selectedCount = uiState.selectedPaths.size,
                        allSelected = uiState.entries.isNotEmpty &&
                            uiState.selectedPaths.size == uiState.entries.size,
                        onClear = controller::clearSelection,
                        onToggleSelectAll = controller::toggleSelectAll,
                        onDownload = {
                            controller.startQuickDownload(context, controller.selectedEntries().items)
                        },
                        onCopy = {
                            controller.openOverlay(FmOverlayState.CopyMove("copy", controller.selectedEntries()))
                        },
                        onMove = {
                            controller.openOverlay(FmOverlayState.CopyMove("move", controller.selectedEntries()))
                        },
                        onRename = if (uiState.selectedPaths.size == 1) {
                            {
                                controller.selectedEntries().firstOrNull()?.let {
                                    controller.openConfirmDialog(FmConfirmDialogState.Rename(it))
                                }
                            }
                        } else {
                            null
                        },
                        onDelete = {
                            controller.openConfirmDialog(FmConfirmDialogState.Delete(controller.selectedEntries()))
                        }
                    )
                } else {
                    FmPathAndControlsBar(
                        providerType = uiState.activeProviderType,
                        currentPath = uiState.activeWindow?.currentPath.orEmpty(),
                        canGoBack = uiState.canGoBackInWindow,
                        quota = uiState.quota,
                        viewLayout = uiState.snapshot.prefs.viewLayout,
                        searchExpanded = uiState.searchExpanded,
                        canEmptyTrash = uiState.activeProviderType != "local" &&
                            uiState.activeWindow?.needsAccountSetup == false,
                        onBack = controller::navigateBack,
                        onNavigatePath = controller::navigate,
                        onToggleSearch = controller::toggleSearchBar,
                        onOpenSortLayout = { controller.openOverlay(FmOverlayState.SortAndLayout) },
                        onRefresh = { controller.refresh(showSpinner = true) },
                        onEmptyTrash = { controller.openConfirmDialog(FmConfirmDialogState.EmptyTrash) },
                        onOpenConf = {
                            controller.openOverlay(
                                FmOverlayState.AddAccount(AddAccountTab.RCLONE_CONF, uiState.activeProviderType)
                            )
                        },
                        onOpenStorageSettings = openAllFilesSettings
                    )
                }

                FmSearchInlineBar(
                    visible = uiState.searchExpanded && !uiState.isMultiSelect,
                    query = uiState.searchInput,
                    onQueryChange = controller::onSearchInputChanged,
                    onClose = controller::closeSearchBar
                )

                FmClipboardBanner(
                    clipboard = uiState.clipboard,
                    onPasteHere = controller::pasteClipboardHere,
                    onClear = controller::clearClipboard
                )

                FmTransferBanner(
                    activeTransfers = uiState.snapshot.activeTransfers,
                    onCancelTransfer = controller::cancelTransfer
                )

                if (uiState.activeProviderType == "local" && !uiState.hasLocalAllFilesAccess) {
                    FmLocalAccessBanner(onGrantClick = openAllFilesSettings)
                }

                val showTopProgress = (uiState.activeWindow?.isRevalidating == true) ||
                    (uiState.activeWindow?.isLoading == true && !uiState.isRefreshing)
                if (showTopProgress) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }

                val activeWin = uiState.activeWindow
                val errMsg = activeWin?.errorMessage.orEmpty()
                val showErrorBanner = errMsg.isNotBlank() &&
                    uiState.activeErrorKey.isNotBlank() &&
                    uiState.dismissedErrorKey != uiState.activeErrorKey
                if (showErrorBanner && activeWin != null) {
                    FmInlineErrorBanner(
                        message = errMsg,
                        errorCode = activeWin.errorCode,
                        canConfigureClientId = activeWin.errorCanConfigureClientId,
                        isCloudAccount = activeWin.providerType != "local" && activeWin.accountName.isNotBlank(),
                        onRetry = { controller.refresh(showSpinner = true) },
                        onConfigureClientId = {
                            controller.openOverlay(
                                FmOverlayState.OAuthClientConfig(
                                    accountName = activeWin.accountName,
                                    providerId = activeWin.providerType,
                                    providerDisplayName = uiState.activeProviderName
                                )
                            )
                        },
                        onReconnect = {
                            controller.dismissErrorBanner()
                            controller.openOverlay(
                                FmOverlayState.AddAccount(
                                    tab = AddAccountTab.CONFIGURE,
                                    providerId = activeWin.providerType.substringBefore(':'),
                                    subProvider = activeWin.providerType.substringAfter(':', "")
                                )
                            )
                        },
                        onDeleteAccount = {
                            controller.dismissErrorBanner()
                            controller.deleteRemoteAccount(activeWin.accountName)
                        },
                        onDismiss = controller::dismissErrorBanner
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    FmMainBody(
                        uiState = uiState,
                        fmReady = fmReady,
                        controller = controller,
                        onUploadFiles = openUploadPicker
                    )
                }
            }
        }

        // In-Window Overlays (zero ModalBottomSheet / zero extra Android Window)
        FmOverlaysHost(
            uiState = uiState,
            fmStateVersion = fmStateVersion + if (fmReady) 100_000L else 0L,
            controller = controller,
            onOpenUrlInBrowser = onOpenUrlInBrowser,
            onUploadFiles = openUploadPicker,
            onDownloadToFolder = openDownloadFolderPicker
        )
    }

    FmConfirmDialogsHost(
        dialog = uiState.confirmDialog,
        activeAccountName = uiState.activeAccountName,
        controller = controller
    )
}

/**
 * Compact 48dp Top Bar: Left = Account Switcher pill, Right = Cloud Provider pill.
 */
@Composable
private fun FmTopBar(
    providerType: String,
    providerName: String,
    accountLabel: String,
    needsSetup: Boolean,
    accountCount: Int,
    providerCount: Int,
    onOpenAccounts: () -> Unit,
    onOpenProviders: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FmSelectorPill(
            icon = if (providerType == "local") providerDisplayIcon("local") else Icons.Rounded.FolderShared,
            label = accountLabel,
            badgeText = if (accountCount > 1) "$accountCount" else null,
            contentDescription = stringResource(R.string.fm_switch_account_cd),
            highlighted = needsSetup,
            onClick = onOpenAccounts,
            modifier = Modifier
                .weight(1f)
                .testTag("fm_account_switcher_chip")
        )

        FmSelectorPill(
            icon = providerDisplayIcon(providerType),
            label = providerName,
            badgeText = if (providerCount > 1) "$providerCount" else null,
            contentDescription = stringResource(R.string.fm_switch_provider_cd),
            highlighted = false,
            onClick = onOpenProviders,
            modifier = Modifier
                .weight(1f)
                .testTag("fm_provider_switcher_chip")
        )
    }
}

@Composable
private fun FmSelectorPill(
    icon: ImageVector,
    label: String,
    badgeText: String?,
    contentDescription: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(TopPillShape)
            .background(
                if (highlighted) colors.primaryContainer.copy(alpha = 0.72f)
                else colors.surfaceContainerHigh
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = colors.primary,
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
                color = colors.onPrimaryContainer,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.primaryContainer)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            )
        }
        Icon(
            imageVector = Icons.Rounded.ArrowDropDown,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

/**
 * Compact 36dp Multi-Window Strip with active tab highlight, × close, and + new window button.
 */
@Composable
private fun FmWindowStrip(
    windows: StableList<FmWindowUi>,
    activeWindowId: String,
    onSwitchWindow: (String) -> Unit,
    onCloseWindow: (String) -> Unit,
    onCreateWindow: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(colors.surface)
            .padding(start = 10.dp, end = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            itemsIndexed(
                items = windows.items,
                key = { idx, win -> "${win.windowId}#$idx" },
                contentType = { _, _ -> "window_tab" }
            ) { _, win ->
                FmWindowChip(
                    window = win,
                    selected = win.windowId == activeWindowId,
                    showClose = windows.size > 1,
                    onSelect = onSwitchWindow,
                    onClose = onCloseWindow
                )
            }
        }

        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(WindowChipShape)
                .background(colors.primaryContainer)
                .clickable(onClick = onCreateWindow)
                .testTag("fm_new_window_button"),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = stringResource(R.string.fm_new_window_cd),
                tint = colors.onPrimaryContainer,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

@Composable
private fun FmWindowChip(
    window: FmWindowUi,
    selected: Boolean,
    showClose: Boolean,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val bg = if (selected) colors.primaryContainer else colors.surfaceContainerLow
    val fg = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant

    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(WindowChipShape)
            .background(bg)
            .border(
                width = 0.75.dp,
                color = if (selected) colors.primary.copy(alpha = 0.6f)
                else colors.outlineVariant.copy(alpha = 0.45f),
                shape = WindowChipShape
            )
            .clickable { onSelect(window.windowId) }
            .padding(start = 8.dp, end = if (showClose) 3.dp else 9.dp)
            .testTag("fm_window_tab_${window.windowId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = providerDisplayIcon(window.providerType),
            contentDescription = null,
            tint = if (selected) colors.primary else fg,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = "${window.accountName.ifBlank { window.providerType }} • ${window.folderLabel}",
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 144.dp)
        )
        if (showClose) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable { onClose(window.windowId) }
                    .testTag("fm_close_window_${window.windowId}"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.fm_close_window_cd),
                    tint = fg,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

/**
 * Compact Path Breadcrumbs + Controls + Optional Quota Bar.
 * Uses a single fast in-window `FmSortLayoutOverlay` instead of nested DropdownMenus.
 */
@Composable
private fun FmPathAndControlsBar(
    providerType: String,
    currentPath: String,
    canGoBack: Boolean,
    quota: FmQuotaUi,
    viewLayout: String,
    searchExpanded: Boolean,
    canEmptyTrash: Boolean,
    onBack: () -> Unit,
    onNavigatePath: (String) -> Unit,
    onToggleSearch: () -> Unit,
    onOpenSortLayout: () -> Unit,
    onRefresh: () -> Unit,
    onEmptyTrash: () -> Unit,
    onOpenConf: () -> Unit,
    onOpenStorageSettings: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var overflowExpanded by remember { mutableStateOf(false) }
    val breadcrumbs = remember(providerType, currentPath) {
        buildBreadcrumbs(providerType, currentPath)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainerLowest)
    ) {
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
                        color = if (isLast) colors.onSurface else colors.onSurfaceVariant,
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
                            tint = colors.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            IconButton(
                onClick = onToggleSearch,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_search_toggle")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = stringResource(R.string.fm_search_cd),
                    tint = if (searchExpanded) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            IconButton(
                onClick = onOpenSortLayout,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_layout_menu_button")
            ) {
                Icon(
                    imageVector = when (viewLayout) {
                        "compact_list" -> Icons.AutoMirrored.Rounded.ViewList
                        "grid_2" -> Icons.Rounded.GridView
                        "grid_3" -> Icons.Rounded.ViewModule
                        else -> Icons.AutoMirrored.Rounded.Sort
                    },
                    contentDescription = stringResource(R.string.fm_view_layout_cd),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            IconButton(
                onClick = onRefresh,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("fm_refresh_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.fm_refresh_cd),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            Box {
                IconButton(
                    onClick = { overflowExpanded = true },
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("fm_more_options_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.fm_more_options_cd),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
                DropdownMenu(
                    expanded = overflowExpanded,
                    onDismissRequest = { overflowExpanded = false }
                ) {
                    if (canEmptyTrash) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.fm_empty_trash)) },
                            leadingIcon = {
                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                overflowExpanded = false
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
                            overflowExpanded = false
                            onOpenConf()
                        }
                    )
                    if (providerType == "local") {
                        DropdownMenuItem(
                            text = { Text("All Files Access Settings") },
                            leadingIcon = {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                overflowExpanded = false
                                onOpenStorageSettings()
                            }
                        )
                    }
                }
            }
        }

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
                    color = colors.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun FmSelectionBar(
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
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.primaryContainer.copy(alpha = 0.65f))
            .padding(horizontal = 4.dp, vertical = 3.dp)
            .testTag("fm_multiselect_bar"),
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
            modifier = Modifier.size(38.dp).testTag("fm_ms_select_all")
        ) {
            Icon(
                imageVector = Icons.Rounded.SelectAll,
                contentDescription = if (allSelected) "Deselect all" else "Select all",
                modifier = Modifier.size(19.dp)
            )
        }
        IconButton(
            onClick = onDownload,
            modifier = Modifier.size(38.dp).testTag("fm_ms_download")
        ) {
            Icon(Icons.Rounded.Download, contentDescription = "Download selected", modifier = Modifier.size(19.dp))
        }
        IconButton(
            onClick = onCopy,
            modifier = Modifier.size(38.dp).testTag("fm_ms_copy")
        ) {
            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy selected", modifier = Modifier.size(19.dp))
        }
        IconButton(
            onClick = onMove,
            modifier = Modifier.size(38.dp).testTag("fm_ms_move")
        ) {
            Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = "Move selected", modifier = Modifier.size(19.dp))
        }
        if (onRename != null) {
            IconButton(
                onClick = onRename,
                modifier = Modifier.size(38.dp).testTag("fm_ms_rename")
            ) {
                Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "Rename selected", modifier = Modifier.size(19.dp))
            }
        }
        IconButton(
            onClick = onDelete,
            modifier = Modifier.size(38.dp).testTag("fm_ms_delete")
        ) {
            Icon(
                imageVector = Icons.Rounded.Delete,
                contentDescription = "Delete selected",
                tint = colors.error,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun FmSearchInlineBar(
    visible: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AnimatedVisibility(visible = visible) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .height(40.dp)
                .clip(SearchBarShape)
                .background(colors.surfaceContainerHigh)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(17.dp)
            )
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.fm_search_placeholder),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                        maxLines = 1
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fm_search_input")
                )
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close search", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun FmClipboardBanner(
    clipboard: FmClipboardSelection?,
    onPasteHere: () -> Unit,
    onClear: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AnimatedVisibility(visible = clipboard != null) {
        clipboard?.let { clip ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.secondaryContainer.copy(alpha = 0.55f))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("fm_clipboard_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (clip.mode == "move") {
                        Icons.AutoMirrored.Rounded.DriveFileMove
                    } else {
                        Icons.Rounded.ContentPaste
                    },
                    contentDescription = null,
                    tint = colors.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "${clip.items.size} item(s) ready to ${clip.mode}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onPasteHere,
                    modifier = Modifier.testTag("fm_clipboard_paste_here")
                ) {
                    Text(if (clip.mode == "move") "Move Here" else "Paste Here")
                }
                IconButton(onClick = onClear, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Clear clipboard", modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun FmLocalAccessBanner(onGrantClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("fm_local_permission_banner"),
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
                color = colors.onSurfaceVariant
            )
        }
        FilledTonalButton(
            onClick = onGrantClick,
            modifier = Modifier.testTag("fm_grant_all_files_button")
        ) {
            Text(stringResource(R.string.fm_local_access_action), maxLines = 1)
        }
    }
}

@Composable
private fun FmInlineErrorBanner(
    message: String,
    errorCode: String,
    canConfigureClientId: Boolean,
    isCloudAccount: Boolean,
    onRetry: () -> Unit,
    onConfigureClientId: () -> Unit,
    onReconnect: () -> Unit,
    onDeleteAccount: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val isRateLimit = errorCode == "rate_limit"
    val isAuthOrCredsError = isCloudAccount &&
        (errorCode == "auth_expired" || errorCode == "invalid_credentials")
    val containerColor = if (isRateLimit) colors.secondaryContainer else colors.errorContainer
    val contentColor = if (isRateLimit) colors.onSecondaryContainer else colors.onErrorContainer

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
            .testTag("fm_inline_error_banner"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (isRateLimit) Icons.Rounded.WarningAmber else Icons.Rounded.CloudOff,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(18.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(28.dp)
                    .testTag("fm_error_banner_dismiss")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss error",
                    tint = contentColor,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 26.dp, end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(contentColor.copy(alpha = 0.14f))
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("fm_error_banner_retry"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Retry",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1
                )
            }

            if (isAuthOrCredsError) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.primary)
                        .clickable(onClick = onReconnect)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("fm_error_banner_reconnect"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SettingsApplications,
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Reconnect / Fix",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimary,
                        maxLines = 1
                    )
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(contentColor.copy(alpha = 0.14f))
                        .clickable(onClick = onDeleteAccount)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("fm_error_banner_delete_account"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Delete",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1
                    )
                }
            }

            if (canConfigureClientId) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.primary)
                        .clickable(onClick = onConfigureClientId)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("fm_error_banner_client_id"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SettingsApplications,
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Use Own Client ID",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FmMainBody(
    uiState: FmScreenUiState,
    fmReady: Boolean,
    controller: FileManagerController,
    onUploadFiles: () -> Unit
) {
    val win = uiState.activeWindow
    val onOpenItemActions = remember(controller) {
        { entry: FmFileEntryUi -> controller.openOverlay(FmOverlayState.ItemActions(entry)) }
    }
    val onRefresh = remember(controller) { { controller.refresh(showSpinner = true) } }
    val restoringAccounts = !uiState.snapshot.initialized && !fmReady && uiState.activeProviderType != "local"

    when {
        restoringAccounts -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                    Text(
                        text = "Restoring accounts…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        win?.needsAccountSetup == true -> {
            ConnectAccountEmptyState(
                providerName = uiState.activeProviderName,
                rcloneAvailable = uiState.snapshot.rcloneAvailable,
                onAddAccount = {
                    controller.openOverlay(
                        FmOverlayState.AddAccount(
                            tab = AddAccountTab.CONFIGURE,
                            providerId = uiState.activeProviderType,
                            subProvider = uiState.snapshot.activeSubProvider
                        )
                    )
                },
                onImportConf = {
                    controller.openOverlay(
                        FmOverlayState.AddAccount(
                            tab = AddAccountTab.RCLONE_CONF,
                            providerId = uiState.activeProviderType
                        )
                    )
                },
                onSwitchLocal = { controller.selectProvider("local") }
            )
        }

        else -> {
            val pullState = rememberPullToRefreshState()
            PullToRefreshBox(
                isRefreshing = uiState.isRefreshing,
                onRefresh = onRefresh,
                state = pullState,
                modifier = Modifier.fillMaxSize()
            ) {
                when {
                    uiState.entries.isEmpty && win?.isLoading == true && !uiState.isRefreshing -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(28.dp),
                                    strokeWidth = 2.5.dp
                                )
                                Text(
                                    text = "Loading files…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    uiState.entries.isEmpty && win?.isLoading != true -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                            contentAlignment = Alignment.Center
                        ) {
                            EmptyFolderState(
                                searchActive = uiState.searchInput.isNotBlank(),
                                onUpload = onUploadFiles,
                                onCreateFolder = {
                                    controller.openConfirmDialog(FmConfirmDialogState.CreateFolder)
                                }
                            )
                        }
                    }

                    else -> {
                        when (val layout = uiState.snapshot.prefs.viewLayout) {
                            "grid_2", "grid_3" -> {
                                FmFileGrid(
                                    entries = uiState.entries,
                                    columns = if (layout == "grid_3") 3 else 2,
                                    selectedPaths = uiState.selectedPaths,
                                    isMultiSelect = uiState.isMultiSelect,
                                    onEntryClick = controller::onEntryClick,
                                    onEntryLongClick = controller::onEntryLongClick,
                                    onEntryMoreClick = onOpenItemActions
                                )
                            }

                            else -> {
                                FmFileList(
                                    entries = uiState.entries,
                                    compact = layout == "compact_list",
                                    selectedPaths = uiState.selectedPaths,
                                    isMultiSelect = uiState.isMultiSelect,
                                    onEntryClick = controller::onEntryClick,
                                    onEntryLongClick = controller::onEntryLongClick,
                                    onEntryMoreClick = onOpenItemActions
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 120fps Flat File List (`compact_list` & `detailed_list`).
 * Zero nested `Surface`/`Card`/shadows or per-row `DropdownMenu` state.
 */
@Composable
private fun FmFileList(
    entries: StableList<FmFileEntryUi>,
    compact: Boolean,
    selectedPaths: StableSet<String>,
    isMultiSelect: Boolean,
    onEntryClick: (FmFileEntryUi) -> Unit,
    onEntryLongClick: (FmFileEntryUi) -> Unit,
    onEntryMoreClick: (FmFileEntryUi) -> Unit
) {
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag(if (compact) "fm_entries_compact_list" else "fm_entries_detailed_list"),
        contentPadding = PaddingValues(bottom = 88.dp)
    ) {
        itemsIndexed(
            items = entries.items,
            key = { idx, entry -> "${entry.uniqueKey.ifBlank { entry.path }}#$idx" },
            contentType = { _, entry -> if (entry.isDir) "dir_row" else "file_row" }
        ) { _, entry ->
            FmFileRow(
                entry = entry,
                compact = compact,
                selected = entry.path in selectedPaths,
                isMultiSelect = isMultiSelect,
                onClick = onEntryClick,
                onLongClick = onEntryLongClick,
                onMoreClick = onEntryMoreClick
            )
            HorizontalDivider(
                thickness = 0.5.dp,
                color = dividerColor,
                modifier = Modifier.padding(start = if (compact) 44.dp else 64.dp, end = 12.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FmFileRow(
    entry: FmFileEntryUi,
    compact: Boolean,
    selected: Boolean,
    isMultiSelect: Boolean,
    onClick: (FmFileEntryUi) -> Unit,
    onLongClick: (FmFileEntryUi) -> Unit,
    onMoreClick: (FmFileEntryUi) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val (badgeBg, badgeTint) = fileKindColors(entry.fileKind, selected)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 46.dp else 58.dp)
            .background(
                if (selected) colors.primaryContainer.copy(alpha = 0.28f) else Color.Transparent
            )
            .combinedClickable(
                onClick = { onClick(entry) },
                onLongClick = { onLongClick(entry) }
            )
            .padding(
                start = 12.dp,
                end = 6.dp,
                top = if (compact) 7.dp else 8.dp,
                bottom = if (compact) 7.dp else 8.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (compact) {
            Icon(
                imageVector = if (selected) Icons.Rounded.CheckCircle else fileKindDisplayIcon(entry.fileKind),
                contentDescription = null,
                tint = badgeTint,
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
                    text = entry.formattedSize,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(EntryIconBadgeShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.CheckCircle else fileKindDisplayIcon(entry.fileKind),
                    contentDescription = null,
                    tint = badgeTint,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = entry.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (!isMultiSelect) {
            IconButton(
                onClick = { onMoreClick(entry) },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.fm_item_menu_cd),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * 120fps Flat File Grid (`grid_2` & `grid_3`).
 * Zero nested `Surface` elevation or per-tile `DropdownMenu` state.
 */
@Composable
private fun FmFileGrid(
    entries: StableList<FmFileEntryUi>,
    columns: Int,
    selectedPaths: StableSet<String>,
    isMultiSelect: Boolean,
    onEntryClick: (FmFileEntryUi) -> Unit,
    onEntryLongClick: (FmFileEntryUi) -> Unit,
    onEntryMoreClick: (FmFileEntryUi) -> Unit
) {
    val compact = columns >= 3
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = Modifier
            .fillMaxSize()
            .testTag("fm_entries_grid_$columns"),
        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        itemsIndexed(
            items = entries.items,
            key = { idx, entry -> "${entry.uniqueKey.ifBlank { entry.path }}#$idx" },
            contentType = { _, entry -> if (entry.isDir) "dir_tile" else "file_tile" }
        ) { _, entry ->
            FmFileGridTile(
                entry = entry,
                compact = compact,
                selected = entry.path in selectedPaths,
                isMultiSelect = isMultiSelect,
                onClick = onEntryClick,
                onLongClick = onEntryLongClick,
                onMoreClick = onEntryMoreClick
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FmFileGridTile(
    entry: FmFileEntryUi,
    compact: Boolean,
    selected: Boolean,
    isMultiSelect: Boolean,
    onClick: (FmFileEntryUi) -> Unit,
    onLongClick: (FmFileEntryUi) -> Unit,
    onMoreClick: (FmFileEntryUi) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val (badgeBg, badgeTint) = fileKindColors(entry.fileKind, selected)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GridTileShape)
            .background(
                if (selected) colors.primaryContainer.copy(alpha = 0.32f) else colors.surfaceContainerLow
            )
            .border(
                width = if (selected) 1.25.dp else 0.5.dp,
                color = if (selected) colors.primary else colors.outlineVariant.copy(alpha = 0.4f),
                shape = GridTileShape
            )
            .combinedClickable(
                onClick = { onClick(entry) },
                onLongClick = { onLongClick(entry) }
            )
            .padding(if (compact) 8.dp else 10.dp)
    ) {
        if (!isMultiSelect) {
            IconButton(
                onClick = { onMoreClick(entry) },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.fm_item_menu_cd),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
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
                    .size(if (compact) 38.dp else 44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.CheckCircle else fileKindDisplayIcon(entry.fileKind),
                    contentDescription = null,
                    tint = badgeTint,
                    modifier = Modifier.size(if (compact) 21.dp else 24.dp)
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
                text = entry.formattedSize,
                fontSize = 10.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun fileKindColors(kind: FmFileKind, selected: Boolean): Pair<Color, Color> {
    val colors = MaterialTheme.colorScheme
    if (selected) return colors.primaryContainer to colors.primary
    return when (kind) {
        FmFileKind.FOLDER -> colors.primaryContainer.copy(alpha = 0.65f) to colors.primary
        FmFileKind.IMAGE, FmFileKind.VIDEO -> colors.tertiaryContainer.copy(alpha = 0.65f) to colors.onTertiaryContainer
        FmFileKind.AUDIO, FmFileKind.ARCHIVE -> colors.secondaryContainer.copy(alpha = 0.65f) to colors.onSecondaryContainer
        FmFileKind.PDF -> colors.errorContainer.copy(alpha = 0.6f) to colors.error
        else -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
}

@Composable
private fun FmOverlaysHost(
    uiState: FmScreenUiState,
    fmStateVersion: Long,
    controller: FileManagerController,
    onOpenUrlInBrowser: ((String) -> Unit)?,
    onUploadFiles: () -> Unit,
    onDownloadToFolder: (List<FmFileEntryUi>) -> Unit
) {
    val context = LocalContext.current

    // Right-side Cloud Provider Drawer stays mounted so its cached catalog opens in 0ms
    ProviderListViewPanel(
        visible = uiState.overlay is FmOverlayState.ProviderCatalog,
        activeProviderId = uiState.activeProviderType,
        catalogRefreshKey = fmStateVersion,
        onSelectConfiguredProvider = controller::selectProvider,
        onConnectProvider = { providerId, subProvider ->
            controller.openOverlay(
                FmOverlayState.AddAccount(AddAccountTab.CONFIGURE, providerId, subProvider)
            )
        },
        onImportRcloneConf = {
            controller.openOverlay(
                FmOverlayState.AddAccount(AddAccountTab.RCLONE_CONF, uiState.activeProviderType)
            )
        },
        onDismiss = controller::closeOverlay,
        modifier = Modifier.fillMaxSize()
    )

    when (val ov = uiState.overlay) {
        FmOverlayState.None, FmOverlayState.ProviderCatalog -> Unit

        FmOverlayState.AccountSwitcher -> {
            FmAccountSwitcherOverlay(
                providerName = uiState.activeProviderName,
                providerType = uiState.activeProviderType,
                activeAccountName = uiState.activeAccountName,
                accountsForProvider = uiState.snapshot.accountsForActiveProvider,
                onSelectAccount = controller::selectAccount,
                onDeleteAccount = controller::deleteRemoteAccount,
                onAddAccount = {
                    controller.openOverlay(
                        FmOverlayState.AddAccount(
                            tab = AddAccountTab.CONFIGURE,
                            providerId = uiState.activeProviderType,
                            subProvider = uiState.snapshot.activeSubProvider
                        )
                    )
                },
                onImportExportConf = {
                    controller.openOverlay(
                        FmOverlayState.AddAccount(AddAccountTab.RCLONE_CONF, uiState.activeProviderType)
                    )
                },
                onDismiss = controller::closeOverlay
            )
        }

        FmOverlayState.SortAndLayout -> {
            FmSortLayoutOverlay(
                prefs = uiState.snapshot.prefs,
                onUpdatePrefs = controller::updateViewPrefs,
                onDismiss = controller::closeOverlay
            )
        }

        FmOverlayState.FabActions -> {
            FmFabActionsOverlay(
                clipboard = uiState.clipboard,
                onUploadFiles = {
                    controller.closeOverlay()
                    onUploadFiles()
                },
                onCreateFolder = {
                    controller.closeOverlay()
                    controller.openConfirmDialog(FmConfirmDialogState.CreateFolder)
                },
                onPasteHere = controller::pasteClipboardHere,
                onAddAccount = {
                    controller.openOverlay(
                        FmOverlayState.AddAccount(
                            tab = AddAccountTab.CONFIGURE,
                            providerId = uiState.activeProviderType,
                            subProvider = uiState.snapshot.activeSubProvider
                        )
                    )
                },
                onDismiss = controller::closeOverlay
            )
        }

        is FmOverlayState.ItemActions -> {
            val entry = ov.entry
            FmItemActionsOverlay(
                entry = entry,
                canShareLink = uiState.activeProviderType != "local",
                onDownload = { controller.startQuickDownload(context, listOf(entry)) },
                onDownloadToFolder = {
                    controller.closeOverlay()
                    onDownloadToFolder(listOf(entry))
                },
                onCopy = {
                    controller.openOverlay(FmOverlayState.CopyMove("copy", StableList(listOf(entry))))
                },
                onMove = {
                    controller.openOverlay(FmOverlayState.CopyMove("move", StableList(listOf(entry))))
                },
                onRename = {
                    controller.closeOverlay()
                    controller.openConfirmDialog(FmConfirmDialogState.Rename(entry))
                },
                onShareLink = {
                    controller.requestPublicLink(entry) { url ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Public Link", url))
                    }
                },
                onProperties = { controller.openOverlay(FmOverlayState.Properties(entry)) },
                onDelete = {
                    controller.closeOverlay()
                    controller.openConfirmDialog(FmConfirmDialogState.Delete(StableList(listOf(entry))))
                },
                onDismiss = controller::closeOverlay
            )
        }

        is FmOverlayState.AddAccount -> {
            val existingAccountNames = remember(uiState.snapshot.allAccounts) {
                uiState.snapshot.allAccounts.items.mapTo(HashSet()) { it.name }.toStableSet()
            }
            AddCloudAccountDialog(
                initialProviderId = ov.providerId,
                initialSubProvider = ov.subProvider,
                initialTab = ov.tab,
                existingAccountNames = existingAccountNames,
                oauthBusy = uiState.oauthBusy,
                oauthStatusMessage = uiState.oauthStatusMessage,
                pendingOAuthStep = uiState.pendingOAuthStep,
                oauthErrorNotice = uiState.oauthErrorNotice,
                onStartOAuthLogin = { accountName, providerType, displayName, subProvider, paramsJson ->
                    controller.startOAuthLogin(
                        context = context,
                        accountName = accountName,
                        providerType = providerType,
                        providerDisplayName = displayName,
                        subProvider = subProvider,
                        paramsJson = paramsJson
                    )
                },
                onContinueOAuthStep = { answer ->
                    controller.continueOAuthStep(context, answer)
                },
                onCancelOAuthLogin = {
                    controller.cancelOAuthLogin(context)
                },
                onOpenUrlInBrowser = onOpenUrlInBrowser,
                onDismiss = controller::closeOverlay,
                onAccountAdded = controller::onAccountConnected,
                onConfImported = controller::onRcloneConfImported,
                onMessage = controller::showMessage,
                modifier = Modifier.fillMaxSize()
            )
        }

        is FmOverlayState.CopyMove -> {
            CopyMoveDestinationOverlay(
                mode = ov.mode,
                itemCount = ov.items.size,
                windows = uiState.snapshot.windows,
                allAccounts = uiState.snapshot.allAccounts,
                providers = uiState.snapshot.providers,
                onConfirm = { dstRemote, dstDirPath ->
                    controller.startCopyOrMove(ov.mode, ov.items, dstRemote, dstDirPath)
                },
                onStageClipboard = { controller.stageClipboard(ov.mode, ov.items) },
                onDismiss = controller::closeOverlay
            )
        }

        is FmOverlayState.Properties -> {
            val entry = ov.entry
            EntryPropertiesOverlay(
                entry = entry,
                providerName = uiState.activeProviderName,
                accountName = uiState.activeAccountName,
                onCopyPath = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Path", entry.path))
                    controller.showMessage("Path copied")
                },
                onShareLink = if (uiState.activeProviderType != "local") {
                    {
                        controller.requestPublicLink(entry) { url ->
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Public Link", url))
                        }
                    }
                } else {
                    null
                },
                onDismiss = controller::closeOverlay
            )
        }

        is FmOverlayState.OAuthClientConfig -> {
            FmOAuthClientConfigOverlay(
                accountName = ov.accountName,
                providerId = ov.providerId,
                providerDisplayName = ov.providerDisplayName,
                onSaveAndReconnect = { cid, csec ->
                    controller.updateOAuthClient(
                        context = context,
                        accountName = ov.accountName,
                        providerType = ov.providerId,
                        providerDisplayName = ov.providerDisplayName,
                        clientId = cid,
                        clientSecret = csec
                    )
                },
                onDismiss = controller::closeOverlay
            )
        }
    }

    // Dedicated in-window isolated Incognito OAuth WebView overlay (100% in-app for all cloud providers)
    uiState.activeOAuthBrowser?.let { oauthReq ->
        InAppOAuthBrowserOverlay(
            request = oauthReq,
            oauthStatus = uiState.oauthStatus,
            statusMessage = uiState.oauthStatusMessage,
            onCancel = { controller.cancelOAuthLogin(context) },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun FmConfirmDialogsHost(
    dialog: FmConfirmDialogState,
    activeAccountName: String,
    controller: FileManagerController
) {
    when (dialog) {
        FmConfirmDialogState.None -> Unit
        FmConfirmDialogState.CreateFolder -> {
            CreateFolderDialog(
                onConfirm = controller::createFolder,
                onDismiss = controller::closeConfirmDialog
            )
        }
        is FmConfirmDialogState.Rename -> {
            RenameEntryDialog(
                entry = dialog.entry,
                onConfirm = { newName -> controller.renameEntry(dialog.entry, newName) },
                onDismiss = controller::closeConfirmDialog
            )
        }
        is FmConfirmDialogState.Delete -> {
            DeleteConfirmDialog(
                items = dialog.items,
                onConfirm = { controller.deleteEntries(dialog.items) },
                onDismiss = controller::closeConfirmDialog
            )
        }
        FmConfirmDialogState.EmptyTrash -> {
            EmptyTrashConfirmDialog(
                accountName = activeAccountName,
                onConfirm = controller::emptyTrash,
                onDismiss = controller::closeConfirmDialog
            )
        }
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.CloudOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(48.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.fm_connect_account_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = if (rcloneAvailable) {
                "Connect a $providerName account or import an rclone.conf file to browse and transfer files."
            } else {
                "Connect a $providerName account or import rclone.conf. Cloud engine initializes automatically on device builds with librclone.so."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(
            onClick = onAddAccount,
            modifier = Modifier.testTag("fm_empty_add_account_button")
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Connect $providerName")
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onImportConf) {
                Text("Import rclone.conf")
            }
            TextButton(onClick = onSwitchLocal) {
                Text("Local Storage")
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.FolderOpen,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(46.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = if (searchActive) "No Matching Files" else stringResource(R.string.fm_empty_folder_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (searchActive) {
                "Try a different search query or clear the filter."
            } else {
                stringResource(R.string.fm_empty_folder_body)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (!searchActive) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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

private fun buildBreadcrumbs(providerType: String, currentPath: String): List<Pair<String, String>> {
    if (providerType == "local") {
        val norm = currentPath.trimEnd('/')
        if (norm.isEmpty() || norm == "/" || norm == "/storage/emulated/0") {
            return listOf("Device" to "/storage/emulated/0")
        }
        val rel = norm.removePrefix("/storage/emulated/0").trim('/')
        if (rel.isEmpty()) return listOf("Device" to "/storage/emulated/0")
        val parts = rel.split('/').filter { it.isNotEmpty() }
        val result = ArrayList<Pair<String, String>>(parts.size + 1)
        result.add("Device" to "/storage/emulated/0")
        var acc = "/storage/emulated/0"
        for (p in parts) {
            acc = "$acc/$p"
            result.add(p to acc)
        }
        return result
    }

    val clean = currentPath.trim('/')
    if (clean.isEmpty()) return listOf("Root" to "")
    val parts = clean.split('/').filter { it.isNotEmpty() }
    val result = ArrayList<Pair<String, String>>(parts.size + 1)
    result.add("Root" to "")
    var acc = ""
    for (p in parts) {
        acc = if (acc.isEmpty()) p else "$acc/$p"
        result.add(p to acc)
    }
    return result
}
