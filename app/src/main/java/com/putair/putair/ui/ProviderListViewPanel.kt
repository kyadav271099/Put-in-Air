package com.putair.putair.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.putair.putair.NativeBridge
import com.putair.putair.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Immutable
private data class ProviderCategoryChip(
    val key: String,
    val label: String
)

private val PROVIDER_CATEGORY_CHIPS = listOf(
    ProviderCategoryChip(key = "", label = "All"),
    ProviderCategoryChip(key = "configured", label = "Configured"),
    ProviderCategoryChip(key = "cloud_drives", label = "Cloud Drives"),
    ProviderCategoryChip(key = "object_storage", label = "Object / S3"),
    ProviderCategoryChip(key = "protocols", label = "Protocols"),
    ProviderCategoryChip(key = "file_hosts", label = "File Hosts"),
    ProviderCategoryChip(key = "virtual", label = "Virtual")
)

private val ProviderDrawerShape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)
private val ProviderSearchBarShape = RoundedCornerShape(24.dp)
private val ProviderChipShape = RoundedCornerShape(10.dp)
private val ProviderIconBadgeShape = RoundedCornerShape(11.dp)

/**
 * Top-Bar Right-Side Cloud Provider List View Layout.
 *
 * Strictly minimal Kotlin UI glue over Rust's `NativeBridge.fmGetProvidersCatalogJson(query, category)`.
 * Zero hardcoded provider lists, zero Kotlin search matching, zero Kotlin sorting, and zero
 * main-thread JSON parsing or nested `Surface` elevation per row (120fps LazyColumn scroll).
 */
@Composable
fun ProviderListViewPanel(
    visible: Boolean,
    activeProviderId: String,
    catalogRefreshKey: Long,
    onSelectConfiguredProvider: (providerId: String) -> Unit,
    onConnectProvider: (providerId: String, subProvider: String) -> Unit,
    onImportRcloneConf: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("") }
    var catalogItems by remember { mutableStateOf<List<FmCatalogProviderUi>>(emptyList()) }
    var totalCatalogCount by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }

    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    BackHandler(enabled = visible) {
        if (imeVisible) {
            keyboardController?.hide()
            focusManager.clearFocus()
        } else {
            onDismiss()
        }
    }

    // Single coalesced off-main-thread query + JSON parse whenever panel opens, refreshes, or filters change
    LaunchedEffect(visible, searchQuery, selectedCategory, catalogRefreshKey) {
        if (!visible) return@LaunchedEffect
        if (searchQuery.isNotEmpty()) {
            delay(150L)
        }
        if (catalogItems.isEmpty()) {
            isLoading = true
        }
        val query = searchQuery
        val category = selectedCategory
        val parsed = withContext(Dispatchers.IO) {
            val raw = NativeBridge.fmGetProvidersCatalogJson(query, category)
            withContext(Dispatchers.Default) {
                parseFmCatalogProviders(raw)
            }
        }
        catalogItems = parsed
        if (query.isEmpty() && category.isEmpty() && parsed.isNotEmpty()) {
            totalCatalogCount = parsed.size
        }
        isLoading = false
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Dimmed backdrop scrim
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.48f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            if (imeVisible) {
                                keyboardController?.hide()
                                focusManager.clearFocus()
                            } else {
                                onDismiss()
                            }
                        }
                    )
                    .testTag("fm_provider_panel_scrim")
            )
        }

        // Right-aligned full-height Material 3 Expressive List View Drawer Panel (~84% width on phones)
        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp,
                shadowElevation = 10.dp,
                shape = ProviderDrawerShape,
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .widthIn(min = 296.dp, max = 420.dp)
                    .fillMaxHeight()
                    .testTag("fm_provider_list_panel")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    // ---------------------------------------------------------
                    // Compact Header: Title + Live Count Pill + Import + Close
                    // ---------------------------------------------------------
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.fm_providers_panel_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val countLabel = when {
                                    totalCatalogCount > 0 -> "$totalCatalogCount rclone"
                                    catalogItems.isNotEmpty() -> "${catalogItems.size} rclone"
                                    else -> "rclone"
                                }
                                Text(
                                    text = countLabel,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer)
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                            Text(
                                text = "Tap configured to switch or connect new",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        IconButton(
                            onClick = onImportRcloneConf,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("fm_provider_panel_import_conf")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FileUpload,
                                contentDescription = stringResource(R.string.fm_providers_import_conf_cd),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("fm_provider_panel_close")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.fm_providers_close_cd),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // ---------------------------------------------------------
                    // Compact Pill Search Bar (native Rust query, 150ms debounce)
                    // ---------------------------------------------------------
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                            .height(42.dp)
                            .clip(ProviderSearchBarShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.fm_providers_search_placeholder),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fm_provider_panel_search_input")
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable { searchQuery = "" }
                                    .testTag("fm_provider_panel_search_clear"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Clear search",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    // ---------------------------------------------------------
                    // Compact Horizontal Category Filter Chips
                    // ---------------------------------------------------------
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 6.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(
                            items = PROVIDER_CATEGORY_CHIPS,
                            key = { it.key },
                            contentType = { "category_chip" }
                        ) { chip ->
                            val isSelected = selectedCategory == chip.key
                            FilterChip(
                                selected = isSelected,
                                onClick = { selectedCategory = chip.key },
                                label = {
                                    Text(
                                        text = chip.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1
                                    )
                                },
                                shape = ProviderChipShape,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier
                                    .height(32.dp)
                                    .testTag("fm_provider_cat_${chip.key.ifBlank { "all" }}")
                            )
                        }
                    }

                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )

                    // ---------------------------------------------------------
                    // Pure 120fps Flattened List View Layout (LazyColumn)
                    // ---------------------------------------------------------
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    ) {
                        when {
                            isLoading && catalogItems.isEmpty() -> {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.5.dp,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }

                            catalogItems.isEmpty() -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 24.dp),
                                    verticalArrangement = Arrangement.Center,
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        modifier = Modifier.size(40.dp)
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = if (selectedCategory == "configured") {
                                            "No Configured Cloud Accounts"
                                        } else {
                                            "No Matching Providers"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = if (selectedCategory == "configured") {
                                            "Switch to All to connect any rclone cloud storage provider or import rclone.conf."
                                        } else {
                                            "Try searching by provider name, protocol (S3, WebDAV, SFTP), or vendor alias (R2, Nextcloud, Wasabi)."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (searchQuery.isNotEmpty() || selectedCategory.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(10.dp))
                                        TextButton(
                                            onClick = {
                                                searchQuery = ""
                                                selectedCategory = ""
                                            },
                                            modifier = Modifier.testTag("fm_provider_panel_reset_filters")
                                        ) {
                                            Text("Show All Providers")
                                        }
                                    }
                                }
                            }

                            else -> {
                                val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("fm_provider_list_lazy"),
                                    contentPadding = PaddingValues(vertical = 6.dp)
                                ) {
                                    items(
                                        items = catalogItems,
                                        key = { it.id },
                                        contentType = { "provider_row" }
                                    ) { provider ->
                                        val isLocal = provider.id.equals("local", ignoreCase = true)
                                        val isSelected = provider.id.equals(activeProviderId, ignoreCase = true)
                                        ProviderListItemRow(
                                            provider = provider,
                                            isLocal = isLocal,
                                            isSelected = isSelected,
                                            onRowClick = {
                                                if (isLocal || provider.accountCount >= 1) {
                                                    onSelectConfiguredProvider(provider.id)
                                                } else {
                                                    onConnectProvider(provider.id, provider.subProvider)
                                                }
                                            },
                                            onAddAnotherAccount = {
                                                onConnectProvider(provider.id, provider.subProvider)
                                            }
                                        )
                                        HorizontalDivider(
                                            thickness = 0.5.dp,
                                            color = dividerColor,
                                            modifier = Modifier.padding(start = 64.dp, end = 14.dp)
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
}

/**
 * Ultra-flat single-pass provider row for 120fps LazyColumn scrolling.
 * Zero nested `Surface`/`Card`/shadows or per-frame shape allocations.
 */
@Composable
private fun ProviderListItemRow(
    provider: FmCatalogProviderUi,
    isLocal: Boolean,
    isSelected: Boolean,
    onRowClick: () -> Unit,
    onAddAnotherAccount: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val badgeBg = when {
        isSelected -> colors.primaryContainer
        provider.category == "cloud_drives" -> colors.primaryContainer.copy(alpha = 0.55f)
        provider.category == "object_storage" -> colors.tertiaryContainer.copy(alpha = 0.65f)
        provider.category == "protocols" -> colors.secondaryContainer.copy(alpha = 0.65f)
        provider.category == "virtual" -> colors.surfaceContainerHighest
        else -> colors.surfaceContainerHigh
    }
    val badgeFg = when {
        isSelected -> colors.onPrimaryContainer
        provider.category == "cloud_drives" -> colors.primary
        provider.category == "object_storage" -> colors.onTertiaryContainer
        provider.category == "protocols" -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }

    val rowModifier = if (isSelected) {
        Modifier
            .fillMaxWidth()
            .background(colors.primaryContainer.copy(alpha = 0.22f))
    } else {
        Modifier.fillMaxWidth()
    }

    Row(
        modifier = rowModifier
            .clickable(onClick = onRowClick)
            .padding(start = 14.dp, end = 10.dp, top = 9.dp, bottom = 9.dp)
            .testTag("fm_provider_row_${provider.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Lightweight Tonal Provider Icon Badge
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(ProviderIconBadgeShape)
                .background(badgeBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = providerDisplayIcon(provider.id),
                contentDescription = null,
                tint = badgeFg,
                modifier = Modifier.size(19.dp)
            )
        }

        // 2. Display Name (1 line) + concise Rust-truncated subtitle (1 line)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                text = provider.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = provider.description.ifBlank { provider.categoryLabel.ifBlank { provider.rcloneType } },
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // 3. Lightweight flat status pill + optional "+ Add Another" + check icon
        when {
            isLocal -> {
                Text(
                    text = "Device",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSecondaryContainer,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.secondaryContainer.copy(alpha = 0.7f))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            provider.accountCount > 0 -> {
                Text(
                    text = if (provider.accountCount == 1) "1 acct" else "${provider.accountCount} accts",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.onPrimaryContainer,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.primaryContainer)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHighest)
                        .clickable(onClick = onAddAnotherAccount)
                        .testTag("fm_provider_add_another_${provider.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PersonAdd,
                        contentDescription = stringResource(
                            R.string.fm_providers_add_another_cd,
                            provider.displayName
                        ),
                        tint = colors.primary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            else -> {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHigh)
                        .border(
                            width = 0.75.dp,
                            color = colors.outlineVariant.copy(alpha = 0.65f),
                            shape = CircleShape
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = "Connect",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                        maxLines = 1
                    )
                }
            }
        }

        if (isSelected) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = "Active provider",
                tint = colors.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
