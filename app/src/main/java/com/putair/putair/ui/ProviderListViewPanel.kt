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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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

private val PROVIDER_CATEGORY_CHIPS = StableList(
    listOf(
        ProviderCategoryChip(key = "", label = "All"),
        ProviderCategoryChip(key = "configured", label = "Connected"),
        ProviderCategoryChip(key = "cloud_drives", label = "Cloud Drives"),
        ProviderCategoryChip(key = "object_storage", label = "Object / S3"),
        ProviderCategoryChip(key = "protocols", label = "Protocols"),
        ProviderCategoryChip(key = "file_hosts", label = "File Hosts"),
        ProviderCategoryChip(key = "virtual", label = "Virtual")
    )
)

private val ProviderDrawerShape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)
private val ProviderSearchBarShape = RoundedCornerShape(22.dp)
private val ProviderChipShape = RoundedCornerShape(12.dp)

/**
 * 120fps Right-Side Cloud Provider List View Drawer Overlay.
 *
 * Strictly minimal Kotlin UI glue over Rust `NativeBridge.fmGetProvidersCatalogJson(query, category)`:
 * - Zero hardcoded provider lists, zero Kotlin search matching, zero Kotlin sorting.
 * - All lists wrapped in `@Immutable StableList<T>` and split into tiny skippable sub-composables.
 * - Initial catalog is cached across drawer open/close until `catalogRefreshKey` changes.
 * - Flat single-pass `Row`s with zero nested `Card`/`Surface`/drop shadows per row.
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
    var catalogItems by remember { mutableStateOf<StableList<FmCatalogProviderUi>>(StableList()) }
    var cachedAllItems by remember { mutableStateOf<StableList<FmCatalogProviderUi>>(StableList()) }
    var cachedRefreshKey by remember { mutableLongStateOf(-1L) }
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

    // Load initial provider list once on open and reuse cached list on reopen until accounts change.
    // Debounce live search queries by 120ms off the main thread.
    LaunchedEffect(visible, searchQuery, selectedCategory, catalogRefreshKey) {
        if (!visible) return@LaunchedEffect
        val isUnfiltered = searchQuery.isEmpty() && selectedCategory.isEmpty()
        if (isUnfiltered && cachedAllItems.isNotEmpty && cachedRefreshKey == catalogRefreshKey) {
            catalogItems = cachedAllItems
            totalCatalogCount = cachedAllItems.size
            isLoading = false
            return@LaunchedEffect
        }
        if (searchQuery.isNotEmpty()) {
            delay(120L)
        }
        if (catalogItems.isEmpty) {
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
        if (isUnfiltered && parsed.isNotEmpty) {
            cachedAllItems = parsed
            cachedRefreshKey = catalogRefreshKey
            totalCatalogCount = parsed.size
        }
        isLoading = false
    }

    val onProviderClick = remember(onSelectConfiguredProvider, onConnectProvider) {
        { provider: FmCatalogProviderUi ->
            if (provider.isLocal || provider.accountCount >= 1) {
                onSelectConfiguredProvider(provider.id)
            } else {
                onConnectProvider(provider.id, provider.subProvider)
            }
        }
    }
    val onProviderAddAnother = remember(onConnectProvider) {
        { provider: FmCatalogProviderUi ->
            onConnectProvider(provider.id, provider.subProvider)
        }
    }
    val onResetFilters = remember {
        {
            searchQuery = ""
            selectedCategory = ""
        }
    }
    val onSearchChange = remember { { value: String -> searchQuery = value } }
    val onCategorySelect = remember { { key: String -> selectedCategory = key } }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.46f))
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

        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            val colors = MaterialTheme.colorScheme
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .widthIn(min = 296.dp, max = 420.dp)
                    .fillMaxHeight()
                    .clip(ProviderDrawerShape)
                    .background(colors.surfaceContainerLow)
                    .border(
                        width = 0.75.dp,
                        color = colors.outlineVariant.copy(alpha = 0.35f),
                        shape = ProviderDrawerShape
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("fm_provider_list_panel")
            ) {
                ProviderPanelHeader(
                    countLabel = when {
                        totalCatalogCount > 0 -> "$totalCatalogCount rclone"
                        catalogItems.isNotEmpty -> "${catalogItems.size} rclone"
                        else -> "rclone"
                    },
                    onImportRcloneConf = onImportRcloneConf,
                    onDismiss = onDismiss
                )

                ProviderSearchBar(
                    query = searchQuery,
                    onQueryChange = onSearchChange
                )

                ProviderCategoryChipStrip(
                    chips = PROVIDER_CATEGORY_CHIPS,
                    selectedKey = selectedCategory,
                    onSelectCategory = onCategorySelect
                )

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = colors.outlineVariant.copy(alpha = 0.45f)
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when {
                        isLoading && catalogItems.isEmpty -> {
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

                        catalogItems.isEmpty -> {
                            ProviderEmptyState(
                                isConnectedFilter = selectedCategory == "configured",
                                hasActiveFilters = searchQuery.isNotEmpty() || selectedCategory.isNotEmpty(),
                                onResetFilters = onResetFilters
                            )
                        }

                        else -> {
                            ProviderCatalogList(
                                items = catalogItems,
                                activeProviderId = activeProviderId,
                                onRowClick = onProviderClick,
                                onAddAnother = onProviderAddAnother
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderPanelHeader(
    countLabel: String,
    onImportRcloneConf: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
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
                Text(
                    text = countLabel,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.onPrimaryContainer,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.primaryContainer)
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
            Text(
                text = "Switch connected cloud or link new storage",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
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
                tint = colors.primary,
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
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun ProviderSearchBar(
    query: String,
    onQueryChange: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .height(42.dp)
            .clip(ProviderSearchBarShape)
            .background(colors.surfaceContainerHigh)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            if (query.isEmpty()) {
                Text(
                    text = stringResource(R.string.fm_providers_search_placeholder),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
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
                    .testTag("fm_provider_panel_search_input")
            )
        }
        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable { onQueryChange("") }
                    .testTag("fm_provider_panel_search_clear"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Clear search",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun ProviderCategoryChipStrip(
    chips: StableList<ProviderCategoryChip>,
    selectedKey: String,
    onSelectCategory: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
        contentPadding = PaddingValues(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        itemsIndexed(
            items = chips.items,
            key = { idx, chip -> "${chip.key}#$idx" },
            contentType = { _, _ -> "category_chip" }
        ) { _, chip ->
            val isSelected = selectedKey == chip.key
            Box(
                modifier = Modifier
                    .height(32.dp)
                    .clip(ProviderChipShape)
                    .background(
                        if (isSelected) colors.primaryContainer else colors.surfaceContainerHigh
                    )
                    .border(
                        width = if (isSelected) 0.dp else 0.5.dp,
                        color = if (isSelected) Color.Transparent else colors.outlineVariant.copy(alpha = 0.45f),
                        shape = ProviderChipShape
                    )
                    .clickable { onSelectCategory(chip.key) }
                    .padding(horizontal = 12.dp)
                    .testTag("fm_provider_cat_${chip.key.ifBlank { "all" }}"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = chip.label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ProviderCatalogList(
    items: StableList<FmCatalogProviderUi>,
    activeProviderId: String,
    onRowClick: (FmCatalogProviderUi) -> Unit,
    onAddAnother: (FmCatalogProviderUi) -> Unit
) {
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("fm_provider_list_lazy"),
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        itemsIndexed(
            items = items.items,
            key = { idx, provider -> "${provider.key}#$idx" },
            contentType = { _, _ -> "provider_row" }
        ) { _, provider ->
            ProviderRow(
                provider = provider,
                isSelected = provider.id.equals(activeProviderId, ignoreCase = true),
                onRowClick = onRowClick,
                onAddAnother = onAddAnother
            )
            HorizontalDivider(
                thickness = 0.5.dp,
                color = dividerColor,
                modifier = Modifier.padding(start = 64.dp, end = 14.dp)
            )
        }
    }
}

/**
 * Single-pass flat provider row for 120fps LazyColumn scrolling.
 * Zero nested `Card`/`Surface`/drop shadows; pre-mapped category tint + 2-letter monogram circle.
 */
@Composable
private fun ProviderRow(
    provider: FmCatalogProviderUi,
    isSelected: Boolean,
    onRowClick: (FmCatalogProviderUi) -> Unit,
    onAddAnother: (FmCatalogProviderUi) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val badgeBg = when {
        isSelected -> colors.primaryContainer
        provider.isLocal -> colors.secondaryContainer
        provider.category == "cloud_drives" -> colors.primaryContainer.copy(alpha = 0.55f)
        provider.category == "object_storage" -> colors.tertiaryContainer.copy(alpha = 0.7f)
        provider.category == "protocols" -> colors.secondaryContainer.copy(alpha = 0.65f)
        provider.category == "virtual" -> colors.surfaceContainerHighest
        else -> colors.surfaceContainerHigh
    }
    val badgeFg = when {
        isSelected -> colors.onPrimaryContainer
        provider.isLocal -> colors.onSecondaryContainer
        provider.category == "cloud_drives" -> colors.primary
        provider.category == "object_storage" -> colors.onTertiaryContainer
        provider.category == "protocols" -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .background(
                if (isSelected) colors.primaryContainer.copy(alpha = 0.22f) else Color.Transparent
            )
            .clickable { onRowClick(provider) }
            .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
            .testTag("fm_provider_row_${provider.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Pre-computed 2-letter monogram circle (zero icon-vector parsing overhead during scroll)
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(badgeBg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = provider.monogram,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = badgeFg,
                maxLines = 1
            )
        }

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
                text = provider.subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        when {
            provider.isLocal -> {
                Text(
                    text = provider.accountPillText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSecondaryContainer,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.secondaryContainer.copy(alpha = 0.75f))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            provider.accountCount > 0 -> {
                Text(
                    text = provider.accountPillText,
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
                        .clickable { onAddAnother(provider) }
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
                Text(
                    text = provider.accountPillText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHigh)
                        .border(
                            width = 0.75.dp,
                            color = colors.outlineVariant.copy(alpha = 0.65f),
                            shape = CircleShape
                        )
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                )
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

@Composable
private fun ProviderEmptyState(
    isConnectedFilter: Boolean,
    hasActiveFilters: Boolean,
    onResetFilters: () -> Unit
) {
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
            text = if (isConnectedFilter) "No Connected Cloud Accounts" else "No Matching Providers",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (isConnectedFilter) {
                "Switch to All to connect any rclone cloud storage provider or import rclone.conf."
            } else {
                "Try searching by provider name, protocol (S3, WebDAV, SFTP), or vendor alias (R2, Nextcloud, Wasabi)."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (hasActiveFilters) {
            Spacer(modifier = Modifier.height(10.dp))
            TextButton(
                onClick = onResetFilters,
                modifier = Modifier.testTag("fm_provider_panel_reset_filters")
            ) {
                Text("Show All Providers")
            }
        }
    }
}
