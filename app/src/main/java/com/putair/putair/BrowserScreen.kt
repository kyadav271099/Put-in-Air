package com.putair.putair

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ContentPasteGo
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.putair.putair.ui.theme.LocalPutAirColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Minimal Chromium Browser UI shell backed by [WebViewHolder]:
 * - Seamless WebView swapping via `key(activeManaged.webviewId)` when an active JS chunker is
 *   parked into `BackgroundUploadWebViewPool` on cross-host navigation or Home navigation
 * - Compact non-intrusive background upload status chip jumping straight to the Uploads tab
 * - Real-time focus-safe address bar + working Back/Forward + persistent per-site Brave AdBlock
 * - Speed Dial BrowserHomeScreen with Favorites + cached auto-fetched icons
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    pendingUrlToOpen: String?,
    onPendingUrlConsumed: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenUploadsTab: () -> Unit = {},
    isTabVisible: Boolean = true
) {
    val context = LocalContext.current
    val app = context.applicationContext as PutInAirApp
    val holder = app.webViewHolder
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val semanticColors = LocalPutAirColors.current
    val scope = rememberCoroutineScope()

    val browserState by holder.uiState.collectAsStateWithLifecycle()
    val activeManaged by holder.activeWebView.collectAsStateWithLifecycle()
    val parkedWebViews by holder.parkedWebViews.collectAsStateWithLifecycle()
    val allLiveWebViews by holder.allLiveWebViews.collectAsStateWithLifecycle()
    val poolNotice by holder.poolNotice.collectAsStateWithLifecycle()
    val activeNativeUploadCount by remember {
        NativeBridge.uploads
            .map { list -> list.count { it.status == "ACTIVE" } }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0)
    val torEnabled by NativeBridge.torEnabled.collectAsStateWithLifecycle()
    val blockedCount by NativeBridge.blockedRequestCount.collectAsStateWithLifecycle()
    val activeCaptcha by NativeBridge.activeCaptcha.collectAsStateWithLifecycle()
    val favorites by NativeBridge.favorites.collectAsStateWithLifecycle()

    val activeUploadCount = remember(activeNativeUploadCount, parkedWebViews) {
        maxOf(activeNativeUploadCount, parkedWebViews.size)
    }

    var addressField by remember { mutableStateOf(TextFieldValue("")) }
    var isAddressBarFocused by remember { mutableStateOf(false) }
    var addressEditedSinceFocus by remember { mutableStateOf(false) }
    var clipboardText by remember { mutableStateOf("") }
    var showShieldsSheet by remember { mutableStateOf(false) }
    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    // Pull-to-refresh state synced with WebView loading/progress/error callbacks
    var isPullRefreshing by remember { mutableStateOf(false) }
    var pullRefreshToken by remember { mutableIntStateOf(0) }
    var sawLoadingDuringPull by remember { mutableStateOf(false) }

    // Ensure at least one active foreground ManagedWebView exists
    val currentManaged = activeManaged ?: remember(holder) { holder.getOrCreateManagedWebView() }

    val exitAddressBarEditMode: () -> Unit = {
        val restored = if (browserState.isOnHomeScreen) "" else browserState.currentUrl
        addressField = TextFieldValue(
            text = restored,
            selection = TextRange(restored.length)
        )
        isAddressBarFocused = false
        addressEditedSinceFocus = false
        keyboardController?.hide()
        focusManager.clearFocus()
    }

    val submitAddressInput: (String) -> Unit = { rawInput ->
        val typed = rawInput.trim()
        isAddressBarFocused = false
        addressEditedSinceFocus = false
        keyboardController?.hide()
        focusManager.clearFocus()
        if (typed.isNotEmpty()) {
            // Routes through WebViewHolder.openUrl which preserves parked KeepAliveWebView uploads
            holder.openUrl(typed)
        }
    }

    // Keep the foreground WebView touch-gated when hidden behind another tab or Home screen
    LaunchedEffect(isTabVisible, browserState.isOnHomeScreen, currentManaged.webviewId) {
        holder.setBrowserTabVisible(isTabVisible && !browserState.isOnHomeScreen)
    }

    // Clear pull-to-refresh spinner cleanly on onPageFinished / progress >= 90 / error / Home switch
    LaunchedEffect(
        isPullRefreshing,
        browserState.isLoading,
        browserState.progress,
        browserState.isOnHomeScreen,
        currentManaged.webviewId
    ) {
        if (!isPullRefreshing) return@LaunchedEffect
        if (browserState.isOnHomeScreen) {
            isPullRefreshing = false
            sawLoadingDuringPull = false
            return@LaunchedEffect
        }
        if (browserState.isLoading && browserState.progress < 90) {
            sawLoadingDuringPull = true
        } else if (sawLoadingDuringPull && (!browserState.isLoading || browserState.progress >= 90)) {
            isPullRefreshing = false
            sawLoadingDuringPull = false
        }
    }

    // Safety guard so pull-to-refresh never remains stuck on cached/instant reloads or stalled hosts
    LaunchedEffect(pullRefreshToken) {
        if (pullRefreshToken == 0) return@LaunchedEffect
        delay(1_800L)
        if (isPullRefreshing && !sawLoadingDuringPull && (!browserState.isLoading || browserState.progress >= 90)) {
            isPullRefreshing = false
            return@LaunchedEffect
        }
        delay(10_200L)
        if (isPullRefreshing) {
            isPullRefreshing = false
            sawLoadingDuringPull = false
        }
    }

    // Focus-safe address bar sync: NEVER overwrite while user is typing
    LaunchedEffect(browserState.currentUrl, browserState.isOnHomeScreen, isAddressBarFocused) {
        if (!isAddressBarFocused) {
            val targetText = if (browserState.isOnHomeScreen) "" else browserState.currentUrl
            if (addressField.text != targetText) {
                addressField = TextFieldValue(
                    text = targetText,
                    selection = TextRange(targetText.length)
                )
            }
        }
    }

    // Guarantee full-URL select-all on next frame after tap focus (overrides tap cursor collapse)
    LaunchedEffect(isAddressBarFocused) {
        if (isAddressBarFocused) {
            clipboardText = readClipboardText(context)
            withFrameNanos { }
            if (isAddressBarFocused && !addressEditedSinceFocus && addressField.text.isNotEmpty()) {
                addressField = addressField.copy(
                    selection = TextRange(0, addressField.text.length)
                )
            }
        }
    }

    // Open incoming CAPTCHA URL or external URL immediately
    LaunchedEffect(pendingUrlToOpen) {
        if (!pendingUrlToOpen.isNullOrBlank()) {
            holder.openUrl(pendingUrlToOpen)
            onPendingUrlConsumed()
        }
    }

    // Wire native system file chooser to WebViewHolder's SelectedFileRegistry
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val cb = filePathCallback
        filePathCallback = null
        if (uris.isEmpty()) {
            cb?.onReceiveValue(null)
            return@rememberLauncherForActivityResult
        }
        holder.registerPickedUris(uris)
        cb?.onReceiveValue(uris.toTypedArray())
    }

    DisposableEffect(holder) {
        holder.setFileChooserDelegate { cb ->
            filePathCallback?.onReceiveValue(null)
            filePathCallback = cb
            filePickerLauncher.launch(arrayOf("*/*"))
            true
        }
        onDispose {
            holder.setFileChooserDelegate(null)
        }
    }

    // System Back button navigates inside WebView ONLY when Browser tab is visible
    BackHandler(enabled = isTabVisible && !isAddressBarFocused && !browserState.isOnHomeScreen && browserState.canGoBack) {
        holder.goBack()
    }

    // System Back exits expanded address bar edit mode cleanly
    BackHandler(enabled = isTabVisible && isAddressBarFocused) {
        exitAddressBarEditMode()
    }

    // Check whether the currently open website is already starred in Favorites
    val currentFavoriteMatch = remember(favorites, browserState.currentUrl, browserState.isOnHomeScreen) {
        if (browserState.isOnHomeScreen || browserState.currentUrl.isBlank()) null
        else {
            val currentHost = NativeBridge.normalizeHost(browserState.currentUrl)
            favorites.firstOrNull {
                it.url.equals(browserState.currentUrl, ignoreCase = true) ||
                    (currentHost.isNotEmpty() && NativeBridge.normalizeHost(it.url) == currentHost)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding()
    ) {
        // Chrome / Brave-Style Expanding Chromium Browser Toolbar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left navigation buttons smoothly hide when address bar expands
                    AnimatedVisibility(
                        visible = !isAddressBarFocused,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { holder.goBack() },
                                enabled = browserState.canGoBack,
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("browser_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.browser_back_cd),
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            IconButton(
                                onClick = { holder.goForward() },
                                enabled = browserState.canGoForward,
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("browser_forward_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = stringResource(R.string.browser_forward_cd),
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            IconButton(
                                onClick = {
                                    focusManager.clearFocus()
                                    holder.openHome()
                                },
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("browser_home_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Home,
                                    contentDescription = stringResource(R.string.browser_home_cd),
                                    tint = if (browserState.isOnHomeScreen) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    // Exit edit mode back-arrow when address bar is expanded
                    AnimatedVisibility(
                        visible = isAddressBarFocused,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        IconButton(
                            onClick = exitAddressBarEditMode,
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("browser_url_cancel_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.browser_url_cancel_cd),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // Expanding Focus-Safe Address Bar with Auto-Select All & Clear (X)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = if (isAddressBarFocused) 4.dp else 0.dp)
                            .height(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(start = 10.dp, end = if (isAddressBarFocused && addressField.text.isNotEmpty()) 2.dp else 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isOnion = browserState.currentUrl.contains(".onion", ignoreCase = true)
                        Icon(
                            imageVector = if (torEnabled || isOnion) Icons.Default.Security else Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (torEnabled || isOnion) semanticColors.torAccent else semanticColors.directAccent,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        BasicTextField(
                            value = addressField,
                            onValueChange = { updated ->
                                if (isAddressBarFocused && updated.text != addressField.text) {
                                    addressEditedSinceFocus = true
                                }
                                addressField = updated
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(
                                onGo = { submitAddressInput(addressField.text) }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { focusState ->
                                    val focused = focusState.isFocused
                                    if (focused && !isAddressBarFocused) {
                                        val liveUrl = if (browserState.isOnHomeScreen) "" else browserState.currentUrl
                                        val initialText = if (liveUrl.isNotEmpty()) liveUrl else addressField.text
                                        addressEditedSinceFocus = false
                                        addressField = TextFieldValue(
                                            text = initialText,
                                            selection = TextRange(0, initialText.length)
                                        )
                                        clipboardText = readClipboardText(context)
                                    } else if (!focused) {
                                        addressEditedSinceFocus = false
                                    }
                                    isAddressBarFocused = focused
                                }
                                .testTag("browser_url_input"),
                            decorationBox = { inner ->
                                if (addressField.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.browser_url_placeholder),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                inner()
                            }
                        )
                        if (isAddressBarFocused && addressField.text.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    addressEditedSinceFocus = true
                                    addressField = TextFieldValue(text = "", selection = TextRange(0))
                                },
                                modifier = Modifier
                                    .size(34.dp)
                                    .testTag("browser_url_clear_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.browser_url_clear_cd),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Right toolbar buttons (Star, Brave Shields, Reload/Stop) smoothly hide when focused
                    AnimatedVisibility(
                        visible = !isAddressBarFocused,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Star / Add to Favorites button
                            if (!browserState.isOnHomeScreen && browserState.currentUrl.startsWith("http")) {
                                IconButton(
                                    onClick = {
                                        val existing = currentFavoriteMatch
                                        if (existing != null) {
                                            NativeBridge.deleteFavorite(existing.id)
                                        } else {
                                            val url = browserState.currentUrl
                                            val title = browserState.pageTitle.ifBlank { browserState.currentHost }
                                            val liveBitmap = holder.currentFaviconBitmap
                                            val created = NativeBridge.upsertFavorite(title = title, url = url)
                                            if (liveBitmap != null) {
                                                scope.launch(Dispatchers.IO) {
                                                    val path = FaviconCache.saveBitmapForUrl(context, url, liveBitmap)
                                                    if (path != null) {
                                                        NativeBridge.updateFavoriteIconLocal(created.id, path)
                                                    }
                                                }
                                            } else {
                                                NativeBridge.fetchFaviconAsync(context, created.id, url)
                                            }
                                        }
                                    },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .testTag("browser_star_button")
                                ) {
                                    Icon(
                                        imageVector = if (currentFavoriteMatch != null) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                        contentDescription = if (currentFavoriteMatch != null) "Remove favorite" else "Add to favorites",
                                        tint = if (currentFavoriteMatch != null) {
                                            semanticColors.warningAccent
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }

                            // Brave Shields Icon reflecting persistent per-site AdBlock state
                            IconButton(
                                onClick = { showShieldsSheet = true },
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("browser_shields_button")
                            ) {
                                val shieldsActiveHere = browserState.isOnHomeScreen || browserState.siteAdblockEnabled
                                BadgedBox(
                                    badge = {
                                        if (blockedCount > 0 && shieldsActiveHere) {
                                            Badge { Text(if (blockedCount > 99) "99+" else "$blockedCount") }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (shieldsActiveHere) Icons.Filled.Shield else Icons.Outlined.Shield,
                                        contentDescription = stringResource(R.string.browser_shields_cd),
                                        tint = if (shieldsActiveHere) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }

                            if (!browserState.isOnHomeScreen) {
                                IconButton(
                                    onClick = { holder.reloadOrStop() },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .testTag("browser_reload_button")
                                ) {
                                    Icon(
                                        imageVector = if (browserState.isLoading) Icons.Default.Close else Icons.Default.Refresh,
                                        contentDescription = stringResource(
                                            if (browserState.isLoading) R.string.browser_stop_cd else R.string.browser_reload_cd
                                        ),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Instant Copy Link / Paste & Go / Paste into Bar Action Strip when address bar is focused
                val canCopyCurrentUrl = !browserState.isOnHomeScreen && browserState.currentUrl.isNotBlank()
                val hasClipboardText = clipboardText.isNotBlank()
                AnimatedVisibility(
                    visible = isAddressBarFocused && (canCopyCurrentUrl || hasClipboardText),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_address_quick_actions")
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                            if (canCopyCurrentUrl) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("URL", browserState.currentUrl))
                                            clipboardText = browserState.currentUrl
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.browser_link_copied),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                                        .testTag("browser_copy_link_button"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = stringResource(R.string.browser_copy_link),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.browser_copy_link),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = browserState.currentUrl,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            if (hasClipboardText) {
                                if (canCopyCurrentUrl) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                        modifier = Modifier.padding(horizontal = 14.dp)
                                    )
                                }
                                val isClippedUrl = looksLikeNavigableUrl(clipboardText)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { submitAddressInput(clipboardText) }
                                            .padding(vertical = 6.dp)
                                            .testTag("browser_paste_and_go_button"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ContentPasteGo,
                                            contentDescription = stringResource(
                                                if (isClippedUrl) R.string.browser_paste_and_go
                                                else R.string.browser_paste_and_search
                                            ),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = stringResource(
                                                    if (isClippedUrl) R.string.browser_paste_and_go
                                                    else R.string.browser_paste_and_search
                                                ),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = clipboardText,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }

                                    TextButton(
                                        onClick = {
                                            addressEditedSinceFocus = true
                                            addressField = TextFieldValue(
                                                text = clipboardText,
                                                selection = TextRange(clipboardText.length)
                                            )
                                        },
                                        modifier = Modifier.testTag("browser_paste_into_bar_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ContentPaste,
                                            contentDescription = stringResource(R.string.browser_paste_into_bar),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.browser_paste_into_bar))
                                    }
                                }
                            }
                        }
                    }
                }

                if (!browserState.isOnHomeScreen && browserState.isLoading && browserState.progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { browserState.progress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }
            }
        }

        // Compact non-intrusive background upload status chip (taps straight to Uploads tab)
        AnimatedVisibility(visible = activeUploadCount > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start
            ) {
                Surface(
                    onClick = onOpenUploadsTab,
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier.testTag("browser_bg_upload_chip")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudUpload,
                            contentDescription = stringResource(R.string.browser_bg_upload_cd),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (activeUploadCount == 1) {
                                stringResource(R.string.browser_bg_upload_singular)
                            } else {
                                stringResource(R.string.browser_bg_upload_plural, activeUploadCount)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Pool cap notice when recycling oldest idle parked WebView (max 2 concurrent)
        AnimatedVisibility(visible = poolNotice != null) {
            poolNotice?.let { notice ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { holder.dismissPoolNotice() },
                            modifier = Modifier
                                .size(32.dp)
                                .testTag("browser_pool_notice_dismiss")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.action_dismiss),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }

        // CAPTCHA Verification Banner inside Browser
        AnimatedVisibility(visible = activeCaptcha != null) {
            activeCaptcha?.let { ch ->
                Surface(
                    color = semanticColors.warningContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = semanticColors.warningAccent
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${ch.provider} — Verify to Resume Upload",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Complete the challenge below. Upload resumes from ${formatBytes(ch.offsetBytes)}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                val cookies = CookieManager.getInstance().getCookie(ch.hostUrl).orEmpty()
                                NativeBridge.resumeAfterCaptcha(ch.uploadId, cookies)
                            },
                            modifier = Modifier.testTag("captcha_resume_now_button")
                        ) {
                            Text(stringResource(R.string.captcha_solved_action))
                        }
                    }
                }
            }
        }

        // Main Content Canvas: Single zero-detach deck hosting BOTH parked & active foreground WebViews
        // so parking an uploading WebView NEVER removes it from its Window parent or fires onDetachedFromWindow().
        // Parked WebViews remain View.VISIBLE with alpha = 0.01f at zIndex(-1f) behind an opaque
        // background layer at zIndex(0f) so Chromium never suspends their JS timers or WebWorkers.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            // Opaque backdrop at zIndex(0f) completely masks zIndex(-1f) parked WebViews (alpha = 0.01f)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(0f)
                    .background(MaterialTheme.colorScheme.background)
            )

            val spinnerAccentArgb = MaterialTheme.colorScheme.primary.toArgb()
            val spinnerBgArgb = MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
            val liveDeck = if (allLiveWebViews.isEmpty()) listOf(currentManaged) else allLiveWebViews
            liveDeck.forEach { managed ->
                val isForegroundActive =
                    managed.webviewId == currentManaged.webviewId && !browserState.isOnHomeScreen
                val pullToRefreshEnabled = isForegroundActive && !isAddressBarFocused && !browserState.isOnHomeScreen
                val showSpinner = isForegroundActive && isPullRefreshing && !browserState.isOnHomeScreen
                key(managed.webviewId) {
                    val webView = managed.webView
                    AndroidView(
                        factory = { ctx ->
                            (webView.parent as? ViewGroup)?.removeView(webView)
                            webView.layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            webView.visibility = View.VISIBLE
                            webView.onResume()
                            webView.resumeTimers()

                            SwipeRefreshLayout(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setColorSchemeColors(spinnerAccentArgb)
                                setProgressBackgroundColorSchemeColor(spinnerBgArgb)
                                // Only allow pull-to-refresh when WebView is scrolled to very top
                                setOnChildScrollUpCallback { _, _ ->
                                    webView.scrollY > 0 || webView.canScrollVertically(-1)
                                }
                                setOnRefreshListener {
                                    isPullRefreshing = true
                                    sawLoadingDuringPull = false
                                    pullRefreshToken += 1
                                    webView.reload()
                                }
                                addView(webView)
                            }
                        },
                        update = { swipeLayout ->
                            swipeLayout.setColorSchemeColors(spinnerAccentArgb)
                            swipeLayout.setProgressBackgroundColorSchemeColor(spinnerBgArgb)
                            if (swipeLayout.isEnabled != pullToRefreshEnabled) {
                                swipeLayout.isEnabled = pullToRefreshEnabled
                            }
                            if (swipeLayout.isRefreshing != showSpinner) {
                                swipeLayout.isRefreshing = showSpinner
                            }
                            if (webView.visibility != View.VISIBLE) {
                                webView.visibility = View.VISIBLE
                            }
                            if (webView.isFocusable != isForegroundActive) {
                                webView.isFocusable = isForegroundActive
                            }
                            if (webView.isFocusableInTouchMode != isForegroundActive) {
                                webView.isFocusableInTouchMode = isForegroundActive
                            }
                            if (webView.isClickable != isForegroundActive) {
                                webView.isClickable = isForegroundActive
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(if (isForegroundActive) 1f else -1f)
                            .graphicsLayer { alpha = if (isForegroundActive) 1f else 0.01f }
                            .testTag(
                                if (managed.webviewId == currentManaged.webviewId) {
                                    "chromium_webview"
                                } else {
                                    "parked_webview_${managed.webviewId}"
                                }
                            )
                    )
                }
            }

            if (browserState.isOnHomeScreen) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(2f)
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    BrowserHomeScreen(
                        onOpenFavorite = { url -> holder.openUrl(url) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }

    if (showShieldsSheet) {
        ModalBottomSheet(onDismissRequest = { showShieldsSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val currentHost = browserState.currentHost
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (currentHost.isNotEmpty() && !browserState.isOnHomeScreen) {
                                "AdBlock for $currentHost"
                            } else {
                                stringResource(R.string.shields_title)
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = if (currentHost.isNotEmpty() && !browserState.isOnHomeScreen) {
                                if (browserState.siteAdblockEnabled) {
                                    "Blocking ads & trackers on $currentHost"
                                } else {
                                    "Disabled for $currentHost (persists until turned ON)"
                                }
                            } else {
                                "$blockedCount trackers & ads blocked • Upload/CAPTCHA safe"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (currentHost.isNotEmpty() && !browserState.isOnHomeScreen) {
                        Switch(
                            checked = browserState.siteAdblockEnabled,
                            onCheckedChange = { enabled ->
                                holder.toggleCurrentSiteAdblock(enabled)
                            },
                            modifier = Modifier.testTag("shields_site_switch")
                        )
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.DesktopWindows,
                            contentDescription = stringResource(R.string.browser_desktop_mode_cd),
                            tint = if (browserState.desktopMode) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(20.dp)
                        )
                        Column {
                            Text(
                                text = stringResource(R.string.browser_desktop_mode),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = if (browserState.desktopMode) {
                                    "Chrome Desktop identity (Linux x86_64)"
                                } else {
                                    "Chrome Mobile identity (zero WebView tokens)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = browserState.desktopMode,
                        onCheckedChange = { enabled -> holder.setDesktopMode(enabled) },
                        modifier = Modifier.testTag("browser_desktop_mode_switch")
                    )
                }

                HorizontalDivider()

                Text(
                    text = if (NativeBridge.isNativeLoaded) {
                        "Engine: Brave adblock-rust 0.13.6 (WAL SQLite site overrides)"
                    } else {
                        "Engine: Preview fallback (persisted per-site overrides active)"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = {
                            NativeBridge.updateAdblockLists(force = true)
                            showShieldsSheet = false
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.shields_update_lists))
                    }
                    Button(
                        onClick = {
                            NativeBridge.resetBlockedCounter()
                            holder.reloadOrStop()
                            showShieldsSheet = false
                        },
                        enabled = !browserState.isOnHomeScreen,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reload Clean")
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

/**
 * Strips common tracking query params (`utm_*`, `fbclid`, `gclid`, `mc_eid`) and upgrades
 * clearnet HTTP to HTTPS while preserving `.onion` and loopback addresses untouched.
 */
fun sanitizeBrowserUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "https://duckduckgo.com"
    val withScheme = when {
        trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
        trimmed.contains(".onion", ignoreCase = true) -> "http://$trimmed"
        trimmed.contains('.') && !trimmed.contains(' ') -> "https://$trimmed"
        else -> "https://duckduckgo.com/?q=${Uri.encode(trimmed)}"
    }
    val parsed = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return withScheme
    val host = parsed.host?.lowercase().orEmpty()
    val isOnionOrLoopback = host.endsWith(".onion") || host == "127.0.0.1" || host == "localhost"
    val scheme = if (!isOnionOrLoopback && parsed.scheme.equals("http", ignoreCase = true)) "https" else parsed.scheme

    val strippedParams = setOf("fbclid", "gclid", "dclid", "msclkid", "mc_eid", "igshid", "ref_src")
    val builder = parsed.buildUpon().scheme(scheme).clearQuery()
    parsed.queryParameterNames.forEach { key ->
        val lk = key.lowercase()
        if (!lk.startsWith("utm_") && lk !in strippedParams) {
            parsed.getQueryParameters(key).forEach { value ->
                builder.appendQueryParameter(key, value)
            }
        }
    }
    return builder.build().toString()
}

private fun readClipboardText(context: Context): String {
    return runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@runCatching ""
        if (!cm.hasPrimaryClip()) return@runCatching ""
        val clip = cm.primaryClip ?: return@runCatching ""
        if (clip.itemCount <= 0) return@runCatching ""
        clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
    }.getOrDefault("")
}

private fun looksLikeNavigableUrl(text: String): Boolean {
    val t = text.trim()
    if (t.isEmpty()) return false
    return t.startsWith("http://", ignoreCase = true) ||
        t.startsWith("https://", ignoreCase = true) ||
        (!t.contains(' ') && (t.contains('.') || t.contains(".onion", ignoreCase = true)))
}
