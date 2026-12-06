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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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

/**
 * Top-Bar Right-Side Cloud Provider List View Layout.
 *
 * Strictly minimal Kotlin UI glue over Rust's `NativeBridge.fmGetProvidersCatalogJson(query, category)`.
 * Zero hardcoded provider lists, zero Kotlin search matching, and zero Kotlin sorting.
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

    BackHandler(enabled = visible) {
        onDismiss()
    }

    // Fetch total rclone catalog count once when panel opens or accounts refresh
    LaunchedEffect(visible, catalogRefreshKey) {
        if (!visible) return@LaunchedEffect
        val allRaw = withContext(Dispatchers.IO) {
            NativeBridge.fmGetProvidersCatalogJson("", "")
        }
        val allParsed = parseFmCatalogProviders(allRaw)
        if (allParsed.isNotEmpty()) {
            totalCatalogCount = allParsed.size
            if (searchQuery.isEmpty() && selectedCategory.isEmpty()) {
                catalogItems = allParsed
            }
        }
    }

    // Query Rust provider catalog natively on Dispatchers.IO whenever search or category changes
    LaunchedEffect(visible, searchQuery, selectedCategory, catalogRefreshKey) {
        if (!visible) return@LaunchedEffect
        if (searchQuery.isNotEmpty()) {
            delay(110L)
        }
        isLoading = true
        val raw = withContext(Dispatchers.IO) {
            NativeBridge.fmGetProvidersCatalogJson(searchQuery, selectedCategory)
        }
        val parsed = parseFmCatalogProviders(raw)
        catalogItems = parsed
        if (searchQuery.isEmpty() && selectedCategory.isEmpty() && parsed.isNotEmpty()) {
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
                        onClick = onDismiss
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
                shadowElevation = 14.dp,
                shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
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
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = CircleShape
                                ) {
                                    Text(
                                        text = countLabel,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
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
                    // Compact Pill Search Bar (native Rust query)
                    // ---------------------------------------------------------
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                            .height(42.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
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
                        items(PROVIDER_CATEGORY_CHIPS, key = { it.key }) { chip ->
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
                                shape = RoundedCornerShape(10.dp),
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
                    // Pure List View Layout (LazyColumn)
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
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("fm_provider_list_lazy"),
                                    contentPadding = PaddingValues(vertical = 6.dp)
                                ) {
                                    items(catalogItems, key = { it.id }) { provider ->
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
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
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

@Composable
private fun ProviderListItemRow(
    provider: FmCatalogProviderUi,
    isLocal: Boolean,
    isSelected: Boolean,
    onRowClick: () -> Unit,
    onAddAnotherAccount: () -> Unit
) {
    val badgeBg = when {
        isSelected -> MaterialTheme.colorScheme.primaryContainer
        provider.category == "cloud_drives" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        provider.category == "object_storage" -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
        provider.category == "protocols" -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
        provider.category == "virtual" -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val badgeFg = when {
        isSelected -> MaterialTheme.colorScheme.onPrimaryContainer
        provider.category == "cloud_drives" -> MaterialTheme.colorScheme.primary
        provider.category == "object_storage" -> MaterialTheme.colorScheme.onTertiaryContainer
        provider.category == "protocols" -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val rowBg = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f)
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg)
            .clickable(onClick = onRowClick)
            .padding(start = 14.dp, end = 10.dp, top = 9.dp, bottom = 9.dp)
            .testTag("fm_provider_row_${provider.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Category / Provider Icon Badge
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(badgeBg)
                .then(
                    if (isSelected) {
                        Modifier.border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(11.dp)
                        )
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = providerDisplayIcon(provider.id),
                contentDescription = null,
                tint = badgeFg,
                modifier = Modifier.size(19.dp)
            )
        }

        // 2. Display Name (bold, 1 line) + concise description/protocol subtitle (1 line)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                text = provider.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val subtitle = buildString {
                if (provider.description.isNotBlank()) {
                    append(provider.description)
                } else if (provider.categoryLabel.isNotBlank()) {
                    append(provider.categoryLabel)
                } else {
                    append(provider.rcloneType)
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

        // 3. Right-aligned Status Pill (Configured account count or "+ Connect") + Add Another + Check
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            when {
                isLocal -> {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        shape = CircleShape
                    ) {
                        Text(
                            text = "Device",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                provider.accountCount > 0 -> {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape
                    ) {
                        val acctLabel = if (provider.accountCount == 1) {
                            "1 account"
                        } else {
                            "${provider.accountCount} accounts"
                        }
                        Text(
                            text = acctLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    // Compact "+ Add Another Account" action right from the list
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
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
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }

                else -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = CircleShape,
                        modifier = Modifier
                            .border(
                                width = 0.75.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                                shape = CircleShape
                            )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = "Connect",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            if (isSelected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Active provider",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
