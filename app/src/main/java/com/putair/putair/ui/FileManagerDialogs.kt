package com.putair.putair.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.Tab
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewModule
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.putair.putair.NativeBridge
import com.putair.putair.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val InWindowSheetShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
private val InWindowChipShape = RoundedCornerShape(12.dp)

/**
 * Shared fast in-window Compose bottom sheet container rendered directly inside the root Box.
 * Replaces all `ModalBottomSheet`s so opening/closing sheets NEVER spawns a separate Android
 * Window/Surface or triggers HWUI `CanvasContext` teardown bursts.
 */
@Composable
fun FmInWindowSheetContainer(
    onDismiss: () -> Unit,
    testTag: String,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    BackHandler(enabled = true, onBack = onDismiss)

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.scrim.copy(alpha = 0.46f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(InWindowSheetShape)
                .background(colors.surfaceContainerLow)
                .border(
                    width = 0.75.dp,
                    color = colors.outlineVariant.copy(alpha = 0.35f),
                    shape = InWindowSheetShape
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .navigationBarsPadding()
                .imePadding()
                .padding(bottom = 12.dp)
                .testTag(testTag)
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(colors.outlineVariant.copy(alpha = 0.6f))
                    .align(Alignment.CenterHorizontally)
            )
            content()
        }
    }
}

/**
 * Left Top-Bar In-Window Account Switcher Overlay.
 * Lists ALL configured accounts of the active provider + `+ Add Account` + `rclone.conf`.
 */
@Composable
fun FmAccountSwitcherOverlay(
    providerName: String,
    providerType: String,
    activeAccountName: String,
    accountsForProvider: StableList<FmAccountUi>,
    onSelectAccount: (String) -> Unit,
    onDeleteAccount: (String) -> Unit,
    onAddAccount: () -> Unit,
    onImportExportConf: () -> Unit,
    onDismiss: () -> Unit
) {
    var pendingDeleteAccount by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme

    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_account_switcher_overlay"
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$providerName Accounts",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${accountsForProvider.size} configured account(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close account switcher")
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.45f))

        if (accountsForProvider.isEmpty) {
            Text(
                text = "No accounts configured for $providerName yet.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
            ) {
                itemsIndexed(
                    items = accountsForProvider.items,
                    key = { idx, acct -> "${acct.providerType}:${acct.name}#$idx" },
                    contentType = { _, _ -> "account_row" }
                ) { _, acct ->
                    val isActive = acct.name == activeAccountName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .background(
                                if (isActive) colors.primaryContainer.copy(alpha = 0.24f) else Color.Transparent
                            )
                            .clickable { onSelectAccount(acct.name) }
                            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
                            .testTag("fm_account_item_${acct.name}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isActive) colors.primaryContainer else colors.surfaceContainerHigh
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (providerType == "local") {
                                    providerDisplayIcon("local")
                                } else {
                                    Icons.Rounded.Person
                                },
                                contentDescription = null,
                                tint = if (isActive) colors.primary else colors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = acct.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isActive) colors.primary else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = acct.rootPath.ifBlank { "/" },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (isActive) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Active account",
                                tint = colors.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        if (providerType != "local") {
                            IconButton(
                                onClick = { pendingDeleteAccount = acct.name },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("fm_delete_account_${acct.name}")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Remove account ${acct.name}",
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.45f))

        OverlayActionRow(
            icon = Icons.Rounded.Add,
            title = "+ Add Account",
            subtitle = "Connect another $providerName account",
            tint = colors.primary,
            testTag = "fm_account_menu_add",
            onClick = onAddAccount
        )
        OverlayActionRow(
            icon = Icons.Rounded.SettingsApplications,
            title = "Import / Export rclone.conf",
            subtitle = "Bulk import or backup all cloud remotes",
            tint = colors.onSurfaceVariant,
            testTag = "fm_account_menu_rclone_conf",
            onClick = onImportExportConf
        )
    }

    pendingDeleteAccount?.let { acctToDelete ->
        AlertDialog(
            onDismissRequest = { pendingDeleteAccount = null },
            title = { Text("Remove Account?") },
            text = {
                Text("Disconnect \"$acctToDelete\" from Put in Air? Your cloud files will not be deleted.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteAccount = null
                        onDeleteAccount(acctToDelete)
                    }
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteAccount = null }) { Text("Cancel") }
            }
        )
    }
}

/**
 * In-window Sort, View Layout, and Display Options overlay.
 * All choices persist directly in Rust SQLite via `fmUpdateViewPrefs`.
 */
@Composable
fun FmSortLayoutOverlay(
    prefs: FmPrefsUi,
    onUpdatePrefs: (layout: String, sortField: String, sortAsc: Boolean, foldersFirst: Boolean, showHidden: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_sort_layout_overlay"
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "View & Sort",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close view and sort")
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.45f))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "LAYOUT",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = colors.primary
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LayoutChoicePill(
                    icon = Icons.AutoMirrored.Rounded.ViewList,
                    label = "Compact",
                    selected = prefs.viewLayout == "compact_list",
                    modifier = Modifier.weight(1f).testTag("fm_layout_compact"),
                    onClick = {
                        onUpdatePrefs("compact_list", prefs.sortField, prefs.sortAsc, prefs.foldersFirst, prefs.showHidden)
                    }
                )
                LayoutChoicePill(
                    icon = Icons.Rounded.ViewAgenda,
                    label = "Detailed",
                    selected = prefs.viewLayout == "detailed_list",
                    modifier = Modifier.weight(1f).testTag("fm_layout_detailed"),
                    onClick = {
                        onUpdatePrefs("detailed_list", prefs.sortField, prefs.sortAsc, prefs.foldersFirst, prefs.showHidden)
                    }
                )
                LayoutChoicePill(
                    icon = Icons.Rounded.GridView,
                    label = "2-Col",
                    selected = prefs.viewLayout == "grid_2",
                    modifier = Modifier.weight(1f).testTag("fm_layout_grid2"),
                    onClick = {
                        onUpdatePrefs("grid_2", prefs.sortField, prefs.sortAsc, prefs.foldersFirst, prefs.showHidden)
                    }
                )
                LayoutChoicePill(
                    icon = Icons.Rounded.ViewModule,
                    label = "3-Col",
                    selected = prefs.viewLayout == "grid_3",
                    modifier = Modifier.weight(1f).testTag("fm_layout_grid3"),
                    onClick = {
                        onUpdatePrefs("grid_3", prefs.sortField, prefs.sortAsc, prefs.foldersFirst, prefs.showHidden)
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "SORT BY",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.primary
                )
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHigh)
                        .clickable {
                            onUpdatePrefs(prefs.viewLayout, prefs.sortField, !prefs.sortAsc, prefs.foldersFirst, prefs.showHidden)
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("fm_sort_order_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = if (prefs.sortAsc) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (prefs.sortAsc) "Ascending" else "Descending",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SortChoicePill("Name", prefs.sortField == "name", Modifier.weight(1f)) {
                    val nextAsc = if (prefs.sortField == "name") !prefs.sortAsc else prefs.sortAsc
                    onUpdatePrefs(prefs.viewLayout, "name", nextAsc, prefs.foldersFirst, prefs.showHidden)
                }
                SortChoicePill("Size", prefs.sortField == "size", Modifier.weight(1f)) {
                    val nextAsc = if (prefs.sortField == "size") !prefs.sortAsc else prefs.sortAsc
                    onUpdatePrefs(prefs.viewLayout, "size", nextAsc, prefs.foldersFirst, prefs.showHidden)
                }
                SortChoicePill("Date", prefs.sortField == "date", Modifier.weight(1f)) {
                    val nextAsc = if (prefs.sortField == "date") !prefs.sortAsc else prefs.sortAsc
                    onUpdatePrefs(prefs.viewLayout, "date", nextAsc, prefs.foldersFirst, prefs.showHidden)
                }
                SortChoicePill("Type", prefs.sortField == "type", Modifier.weight(1f)) {
                    val nextAsc = if (prefs.sortField == "type") !prefs.sortAsc else prefs.sortAsc
                    onUpdatePrefs(prefs.viewLayout, "type", nextAsc, prefs.foldersFirst, prefs.showHidden)
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.4f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onUpdatePrefs(prefs.viewLayout, prefs.sortField, prefs.sortAsc, !prefs.foldersFirst, prefs.showHidden)
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Folders First",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = prefs.foldersFirst,
                    onCheckedChange = {
                        onUpdatePrefs(prefs.viewLayout, prefs.sortField, prefs.sortAsc, it, prefs.showHidden)
                    }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onUpdatePrefs(prefs.viewLayout, prefs.sortField, prefs.sortAsc, prefs.foldersFirst, !prefs.showHidden)
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Show Hidden Files",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = prefs.showHidden,
                    onCheckedChange = {
                        onUpdatePrefs(prefs.viewLayout, prefs.sortField, prefs.sortAsc, prefs.foldersFirst, it)
                    }
                )
            }
        }
    }
}

@Composable
private fun LayoutChoicePill(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .clip(InWindowChipShape)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerHigh)
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) colors.primary else colors.outlineVariant.copy(alpha = 0.45f),
                shape = InWindowChipShape
            )
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun SortChoicePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(InWindowChipShape)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerHigh)
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) colors.primary else colors.outlineVariant.copy(alpha = 0.45f),
                shape = InWindowChipShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            maxLines = 1
        )
    }
}

/**
 * In-window FAB Actions overlay (Upload Files, New Folder, Paste/Move Here, Add Account).
 */
@Composable
fun FmFabActionsOverlay(
    clipboard: FmClipboardSelection?,
    onUploadFiles: () -> Unit,
    onCreateFolder: () -> Unit,
    onPasteHere: () -> Unit,
    onAddAccount: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_fab_actions_overlay"
    ) {
        Text(
            text = "File Actions",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.4f))

        OverlayActionRow(
            icon = Icons.Rounded.UploadFile,
            title = stringResource(R.string.fm_upload_files),
            subtitle = "Pick local files via Android SAF to upload here",
            tint = colors.primary,
            testTag = "fm_action_upload_files",
            onClick = onUploadFiles
        )
        OverlayActionRow(
            icon = Icons.Rounded.CreateNewFolder,
            title = stringResource(R.string.fm_new_folder),
            subtitle = "Create a subfolder in the current directory",
            tint = colors.primary,
            testTag = "fm_action_new_folder",
            onClick = onCreateFolder
        )
        if (clipboard != null) {
            OverlayActionRow(
                icon = Icons.Rounded.ContentPaste,
                title = if (clipboard.mode == "move") {
                    "Move ${clipboard.items.size} Staged Item(s) Here"
                } else {
                    "Paste ${clipboard.items.size} Staged Item(s) Here"
                },
                subtitle = "From ${clipboard.srcRemote}",
                tint = colors.secondary,
                testTag = "fm_action_paste_here",
                onClick = onPasteHere
            )
        }
        OverlayActionRow(
            icon = Icons.Rounded.PersonAdd,
            title = stringResource(R.string.fm_add_account),
            subtitle = "Connect a cloud storage remote or import rclone.conf",
            tint = colors.onSurfaceVariant,
            testTag = "fm_action_add_account",
            onClick = onAddAccount
        )
    }
}

/**
 * In-window per-item File Actions overlay.
 * Replaces per-row DropdownMenus so scrolling file lists allocates ZERO menu state per row.
 */
@Composable
fun FmItemActionsOverlay(
    entry: FmFileEntryUi,
    canShareLink: Boolean,
    onDownload: () -> Unit,
    onDownloadToFolder: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onShareLink: () -> Unit,
    onProperties: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_item_actions_overlay"
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = fileKindDisplayIcon(entry.fileKind),
                contentDescription = null,
                tint = if (entry.isDir) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = entry.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close actions")
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.4f))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
        ) {
            OverlayActionRow(
                icon = Icons.Rounded.Download,
                title = stringResource(R.string.fm_download),
                tint = colors.primary,
                testTag = "fm_item_action_download",
                onClick = onDownload
            )
            OverlayActionRow(
                icon = Icons.Rounded.FolderOpen,
                title = stringResource(R.string.fm_download_to_folder),
                tint = colors.onSurfaceVariant,
                testTag = "fm_item_action_download_folder",
                onClick = onDownloadToFolder
            )
            OverlayActionRow(
                icon = Icons.Rounded.ContentCopy,
                title = stringResource(R.string.fm_copy_to),
                tint = colors.onSurfaceVariant,
                testTag = "fm_item_action_copy",
                onClick = onCopy
            )
            OverlayActionRow(
                icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                title = stringResource(R.string.fm_move_to),
                tint = colors.onSurfaceVariant,
                testTag = "fm_item_action_move",
                onClick = onMove
            )
            OverlayActionRow(
                icon = Icons.Rounded.DriveFileRenameOutline,
                title = stringResource(R.string.fm_rename),
                tint = colors.onSurfaceVariant,
                testTag = "fm_item_action_rename",
                onClick = onRename
            )
            if (canShareLink) {
                OverlayActionRow(
                    icon = Icons.Rounded.Link,
                    title = stringResource(R.string.fm_share_link),
                    tint = colors.primary,
                    testTag = "fm_item_action_share",
                    onClick = onShareLink
                )
            }
            OverlayActionRow(
                icon = Icons.Rounded.Info,
                title = stringResource(R.string.fm_properties),
                tint = colors.onSurfaceVariant,
                testTag = "fm_item_action_properties",
                onClick = onProperties
            )
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.35f))
            OverlayActionRow(
                icon = Icons.Rounded.Delete,
                title = "Delete",
                tint = colors.error,
                titleColor = colors.error,
                testTag = "fm_item_action_delete",
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun OverlayActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    tint: Color,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * In-window Copy / Move destination picker supporting Cross-Window and Cloud-to-Cloud transfers.
 */
@Composable
fun CopyMoveDestinationOverlay(
    mode: String,
    itemCount: Int,
    windows: StableList<FmWindowUi>,
    allAccounts: StableList<FmAccountUi>,
    providers: StableList<FmProviderUi>,
    onConfirm: (dstRemote: String, dstDirPath: String) -> Unit,
    onStageClipboard: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var selectedRemote by remember(allAccounts) {
        mutableStateOf(windows.firstOrNull()?.accountName ?: allAccounts.firstOrNull()?.name ?: "device")
    }
    var targetPath by remember(windows) {
        mutableStateOf(windows.firstOrNull()?.currentPath.orEmpty())
    }
    val providerNames = remember(providers) { providers.items.associate { it.id to it.name } }

    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_copy_move_overlay"
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (mode == "move") {
                            Icons.AutoMirrored.Rounded.DriveFileMove
                        } else {
                            Icons.Rounded.ContentCopy
                        },
                        contentDescription = null,
                        tint = colors.primary
                    )
                    Text(
                        text = if (mode == "move") "Move $itemCount item(s) to…" else "Copy $itemCount item(s) to…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                TextButton(
                    onClick = onStageClipboard,
                    modifier = Modifier.testTag("fm_stage_clipboard_btn")
                ) {
                    Text("Stage & Browse")
                }
            }

            if (windows.isNotEmpty) {
                Text(
                    text = "OPEN WINDOWS",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                    fontWeight = FontWeight.SemiBold
                )
                windows.items.forEach { win ->
                    val isChosen = selectedRemote == win.accountName && targetPath == win.currentPath
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isChosen) colors.primaryContainer.copy(alpha = 0.35f)
                                else colors.surfaceContainerHigh
                            )
                            .clickable {
                                selectedRemote = win.accountName
                                targetPath = win.currentPath
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                            .testTag("fm_dest_window_${win.windowId}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tab,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${providerNames[win.providerType] ?: win.providerType} • ${win.accountName}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = win.currentPath.ifBlank { "/" },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (isChosen) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected destination",
                                tint = colors.primary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            Text(
                text = "ALL CONFIGURED CLOUD ACCOUNTS",
                style = MaterialTheme.typography.labelSmall,
                color = colors.primary,
                fontWeight = FontWeight.SemiBold
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(
                    items = allAccounts.items,
                    key = { idx, acct -> "${acct.providerType}:${acct.name}#$idx" },
                    contentType = { _, _ -> "dest_account" }
                ) { _, acct ->
                    val isChosen = selectedRemote == acct.name
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isChosen) colors.primaryContainer.copy(alpha = 0.35f)
                                else colors.surfaceContainerHigh.copy(alpha = 0.65f)
                            )
                            .clickable {
                                selectedRemote = acct.name
                                targetPath = acct.rootPath
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                            .testTag("fm_dest_account_${acct.name}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = providerDisplayIcon(acct.providerType),
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "${acct.name} (${providerNames[acct.providerType] ?: acct.providerType})",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (isChosen) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = targetPath,
                onValueChange = { targetPath = it },
                label = { Text("Destination Folder Path") },
                placeholder = { Text("Leave blank for remote root") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_dest_path_input")
            )

            Button(
                onClick = { onConfirm(selectedRemote, targetPath.trim()) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("fm_confirm_copy_move_button")
            ) {
                Text(if (mode == "move") "Move to $selectedRemote" else "Copy to $selectedRemote")
            }
        }
    }
}

/**
 * In-window Entry Properties overlay.
 */
@Composable
fun EntryPropertiesOverlay(
    entry: FmFileEntryUi,
    providerName: String,
    accountName: String,
    onCopyPath: () -> Unit,
    onShareLink: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_properties_overlay"
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = fileKindDisplayIcon(entry.fileKind),
                    contentDescription = null,
                    tint = if (entry.isDir) colors.primary else colors.onSurface,
                    modifier = Modifier.size(26.dp)
                )
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close properties")
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.5f))

            PropertyRow("Type", if (entry.isDir) "Folder" else entry.mime.ifBlank { "File" })
            PropertyRow(
                "Size",
                if (entry.isDir) "Directory" else "${entry.formattedSize} (${entry.size} bytes)"
            )
            PropertyRow("Modified", entry.formattedDate)
            PropertyRow("Remote", "$providerName • $accountName")
            PropertyRow("Path", entry.path.ifBlank { "/" }, monospace = true)
            if (entry.id.isNotBlank()) {
                PropertyRow("Remote ID", entry.id, monospace = true)
            }
            PropertyRow(
                "Permissions",
                "${if (entry.readable) "Readable" else "Not Readable"} • ${if (entry.writable) "Writable" else "Read-only"}"
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onCopyPath,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("fm_props_copy_path")
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy Path")
                }
                if (onShareLink != null) {
                    Button(
                        onClick = onShareLink,
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fm_props_share_link")
                    ) {
                        Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share Link")
                    }
                }
            }
        }
    }
}

@Composable
private fun PropertyRow(
    label: String,
    value: String,
    monospace: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = if (monospace) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
fun CreateFolderDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var folderName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
        title = { Text("New Folder") },
        text = {
            OutlinedTextField(
                value = folderName,
                onValueChange = { folderName = it },
                label = { Text("Folder name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_new_folder_input")
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = folderName.trim()
                    if (trimmed.isNotEmpty()) onConfirm(trimmed)
                },
                enabled = folderName.trim().isNotEmpty(),
                modifier = Modifier.testTag("fm_new_folder_confirm")
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun RenameEntryDialog(
    entry: FmFileEntryUi,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var newName by remember(entry) { mutableStateOf(entry.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text("New name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_rename_input")
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = newName.trim()
                    if (trimmed.isNotEmpty() && trimmed != entry.name) {
                        onConfirm(trimmed)
                    } else {
                        onDismiss()
                    }
                },
                enabled = newName.trim().isNotEmpty(),
                modifier = Modifier.testTag("fm_rename_confirm")
            ) {
                Text("Rename")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun DeleteConfirmDialog(
    items: StableList<FmFileEntryUi>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val label = if (items.size == 1) {
        "\"${items.firstOrNull()?.name.orEmpty()}\""
    } else {
        "${items.size} selected items"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete Permanently?") },
        text = { Text("Delete $label from this storage location?") },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("fm_delete_confirm")
            ) {
                Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun EmptyTrashConfirmDialog(
    accountName: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Empty Cloud Trash?") },
        text = { Text("Permanently empty trash / recycle bin for \"$accountName\"?") },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("fm_empty_trash_confirm")
            ) {
                Text("Empty Trash", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/**
 * Collapsible inline transfer progress banner displaying active rclone transfers.
 * Accepts `@Immutable StableList<FmTransferUi>` for full Compose skipping.
 */
@Composable
fun FmTransferBanner(
    activeTransfers: StableList<FmTransferUi>,
    onCancelTransfer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(true) }
    val colors = MaterialTheme.colorScheme

    AnimatedVisibility(visible = activeTransfers.isNotEmpty, modifier = modifier) {
        val totalSpeed = remember(activeTransfers) { activeTransfers.items.sumOf { it.speedBps } }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(colors.surfaceContainerHigh)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("fm_transfer_banner")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.CloudSync,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "${activeTransfers.size} active transfer(s)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (totalSpeed > 0L) {
                    Text(
                        text = formatFmSpeed(totalSpeed),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse transfers" else "Expand transfers",
                    modifier = Modifier.size(18.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    activeTransfers.items.forEach { transfer ->
                        FmTransferRow(transfer = transfer, onCancel = onCancelTransfer)
                    }
                }
            }
        }
    }
}

@Composable
private fun FmTransferRow(
    transfer: FmTransferUi,
    onCancel: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val pct = if (transfer.totalBytes > 0L) {
        (transfer.bytesTransferred.toFloat() / transfer.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        -1f
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = transfer.operation.uppercase(),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = colors.onPrimaryContainer,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(colors.primaryContainer)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            )
            Text(
                text = transfer.displayName.ifBlank { transfer.srcPath },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = if (pct >= 0f) "${(pct * 100).toInt()}%" else "…",
                style = MaterialTheme.typography.labelSmall,
                color = colors.primary,
                fontWeight = FontWeight.SemiBold
            )
            IconButton(
                onClick = { onCancel(transfer.id) },
                modifier = Modifier
                    .size(28.dp)
                    .testTag("fm_cancel_transfer_${transfer.id}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cancel,
                    contentDescription = "Cancel transfer",
                    tint = colors.error,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        if (pct >= 0f) {
            LinearProgressIndicator(
                progress = { pct },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
            )
        }

        val speedText = if (transfer.speedBps > 0L) formatFmSpeed(transfer.speedBps) else ""
        val etaText = formatFmEta(transfer.etaSeconds)
        val sizeText = if (transfer.totalBytes > 0L) {
            "${formatFmBytes(transfer.bytesTransferred)} / ${formatFmBytes(transfer.totalBytes)}"
        } else if (transfer.bytesTransferred > 0L) {
            formatFmBytes(transfer.bytesTransferred)
        } else {
            transfer.status
        }
        val metaLine = listOf(sizeText, speedText, etaText).filter { it.isNotBlank() }.joinToString(" • ")
        if (metaLine.isNotBlank()) {
            Text(
                text = metaLine,
                fontSize = 10.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * In-window quick-patch sheet for setting a user's own OAuth Client ID & Client Secret
 * on an existing cloud account (e.g., Google Drive) to bypass shared rate limits.
 * Pre-fills any previously persisted credentials from Rust SQLite WAL on `Dispatchers.IO`.
 */
@Composable
fun FmOAuthClientConfigOverlay(
    accountName: String,
    providerId: String,
    providerDisplayName: String,
    onSaveAndReconnect: (clientId: String, clientSecret: String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var clientId by remember(providerId, accountName) { mutableStateOf("") }
    var clientSecret by remember(providerId, accountName) { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var loadingSaved by remember(providerId) { mutableStateOf(true) }

    LaunchedEffect(providerId) {
        loadingSaved = true
        val saved = withContext(Dispatchers.IO) {
            val raw = NativeBridge.fmGetProviderSchemaJson(providerId, "")
            parseFmProviderSchema(raw)
        }
        if (saved != null) {
            if (clientId.isBlank() && saved.savedClientId.isNotBlank()) {
                clientId = saved.savedClientId
            }
            if (clientSecret.isBlank() && saved.savedClientSecret.isNotBlank()) {
                clientSecret = saved.savedClientSecret
            }
        }
        loadingSaved = false
    }

    FmInWindowSheetContainer(
        onDismiss = onDismiss,
        testTag = "fm_oauth_client_config_sheet"
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(colors.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SettingsApplications,
                        contentDescription = null,
                        tint = colors.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Use Own $providerDisplayName Client ID",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Account: $accountName",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("fm_oauth_client_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close"
                    )
                }
            }

            Text(
                text = "Adding your own Google Cloud OAuth Desktop Client ID avoids shared API rate limits and is saved permanently for future accounts.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )

            if (loadingSaved) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }

            OutlinedTextField(
                value = clientId,
                onValueChange = { clientId = it },
                label = { Text("OAuth Client ID") },
                placeholder = { Text("1234567890-xxxx.apps.googleusercontent.com") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_oauth_client_id_input")
            )

            OutlinedTextField(
                value = clientSecret,
                onValueChange = { clientSecret = it },
                label = { Text("OAuth Client Secret (Optional)") },
                placeholder = { Text("GOCSPX-...") },
                singleLine = true,
                visualTransformation = if (showSecret) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showSecret = !showSecret }) {
                        Icon(
                            imageVector = if (showSecret) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = if (showSecret) "Hide secret" else "Show secret"
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_oauth_client_secret_input")
            )

            Text(
                text = "Create a Desktop App OAuth client in Google Cloud Console (Drive API enabled). Your existing account stays intact if you cancel.",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("fm_oauth_client_cancel_button")
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = {
                        onSaveAndReconnect(clientId.trim(), clientSecret.trim())
                    },
                    enabled = clientId.trim().isNotEmpty(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("fm_oauth_client_save_button")
                ) {
                    Text("Save & Reconnect")
                }
            }
        }
    }
}
