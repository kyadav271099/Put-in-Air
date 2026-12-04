package com.putair.putair

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.ui.theme.LocalPutAirColors

/**
 * Fast, clean Browser Home Screen (Speed Dial) displaying persistent favorites with
 * auto-fetched cached website icons (120fps LruCache) and Material 3 monogram fallbacks.
 * Tap any tile to open; long-press to Edit or Delete; tap `+ Add` to pin a new site.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BrowserHomeScreen(
    onOpenFavorite: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semanticColors = LocalPutAirColors.current
    val favorites by NativeBridge.favorites.collectAsStateWithLifecycle()
    val torEnabled by NativeBridge.torEnabled.collectAsStateWithLifecycle()
    val blockedCount by NativeBridge.blockedRequestCount.collectAsStateWithLifecycle()

    var editingFavorite by remember { mutableStateOf<FavoriteSite?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("browser_home_screen")
    ) {
        // Compact Brand & Telemetry Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "put in air",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "Speed Dial • Background Upload Browser",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (torEnabled) semanticColors.torContainer else semanticColors.directContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = if (torEnabled) Icons.Default.Security else Icons.Default.Public,
                        contentDescription = null,
                        tint = if (torEnabled) semanticColors.torAccent else semanticColors.directAccent,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (torEnabled) "Tor" else "Direct",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (torEnabled) semanticColors.onTorContainer else semanticColors.directAccent
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Compact Shields Status Pill
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, semanticColors.cardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "$blockedCount ads & trackers blocked • Long-press any tile to edit",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = "Favorites",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(12.dp))

        // 120fps Speed Dial Grid + "+ Add" tile
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 84.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxSize()
                .testTag("favorites_speed_dial_grid")
        ) {
            items(
                items = favorites,
                key = { it.id }
            ) { fav ->
                FavoriteTile(
                    favorite = fav,
                    onClick = { onOpenFavorite(fav.url) },
                    onLongClick = { editingFavorite = fav }
                )
            }

            item(key = "add_favorite_tile") {
                AddFavoriteTile(onClick = { showAddDialog = true })
            }
        }
    }

    if (showAddDialog) {
        FavoriteEditorDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { title, url ->
                val saved = NativeBridge.upsertFavorite(title = title, url = url)
                NativeBridge.fetchFaviconAsync(context, saved.id, saved.url)
                showAddDialog = false
            },
            onDelete = null
        )
    }

    editingFavorite?.let { target ->
        FavoriteEditorDialog(
            initial = target,
            onDismiss = { editingFavorite = null },
            onSave = { title, url ->
                val saved = NativeBridge.upsertFavorite(
                    id = target.id,
                    title = title,
                    url = url,
                    iconPath = if (NativeBridge.normalizeHost(url) == NativeBridge.normalizeHost(target.url)) {
                        target.iconPath
                    } else "",
                    position = target.position
                )
                if (saved.iconPath.isBlank()) {
                    NativeBridge.fetchFaviconAsync(context, saved.id, saved.url)
                }
                editingFavorite = null
            },
            onDelete = {
                NativeBridge.deleteFavorite(target.id)
                editingFavorite = null
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FavoriteTile(
    favorite: FavoriteSite,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val semanticColors = LocalPutAirColors.current
    val cachedIcon = remember(favorite.iconPath) {
        FaviconCache.getCachedImageBitmap(favorite.iconPath)
    }
    val initialChar = remember(favorite.title, favorite.url) {
        favorite.title.trim().firstOrNull()?.uppercaseChar()?.toString()
            ?: NativeBridge.normalizeHost(favorite.url).firstOrNull()?.uppercaseChar()?.toString()
            ?: "W"
    }

    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(vertical = 6.dp, horizontal = 4.dp)
            .testTag("favorite_tile_${favorite.id}"),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, semanticColors.cardBorder),
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (cachedIcon != null) {
                    Image(
                        bitmap = cachedIcon,
                        contentDescription = favorite.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                } else {
                    // Crisp Material 3 monogram badge fallback
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = initialChar,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = favorite.title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AddFavoriteTile(onClick: () -> Unit) {
    val semanticColors = LocalPutAirColors.current
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp)
            .testTag("add_favorite_tile"),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, semanticColors.cardBorder),
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "Add favorite",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Add",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1
        )
    }
}

@Composable
fun FavoriteEditorDialog(
    initial: FavoriteSite?,
    onDismiss: () -> Unit,
    onSave: (title: String, url: String) -> Unit,
    onDelete: (() -> Unit)?
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var url by remember(initial) { mutableStateOf(initial?.url ?: "https://") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = if (initial == null) "Add Favorite" else "Edit Favorite")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Name") },
                    placeholder = { Text("e.g. Spacebyte") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("favorite_name_input")
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("URL") },
                    placeholder = { Text("https://spacebyte.in") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("favorite_url_input")
                )
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("favorite_delete_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanUrl = url.trim()
                    if (cleanUrl.isNotEmpty() && cleanUrl != "https://") {
                        onSave(title.trim(), cleanUrl)
                    }
                },
                enabled = url.trim().length > 3 && url.trim() != "https://",
                modifier = Modifier.testTag("favorite_save_button")
            ) {
                Text("Save")
            }
        }
    )
}
