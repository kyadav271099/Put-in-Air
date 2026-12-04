package com.putair.putair

import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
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
import com.putair.putair.ui.theme.LocalPutAirColors
import kotlinx.coroutines.Dispatchers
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
    var showShieldsSheet by remember { mutableStateOf(false) }
    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    // Ensure at least one active foreground ManagedWebView exists
    val currentManaged = activeManaged ?: remember(holder) { holder.getOrCreateManagedWebView() }

    // Keep the foreground WebView touch-gated when hidden behind another tab or Home screen
    LaunchedEffect(isTabVisible, browserState.isOnHomeScreen, currentManaged.webviewId) {
        holder.setBrowserTabVisible(isTabVisible && !browserState.isOnHomeScreen)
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
    BackHandler(enabled = isTabVisible && !browserState.isOnHomeScreen && browserState.canGoBack) {
        holder.goBack()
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
        // Compact Chromium Browser Toolbar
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

                    // Focus-safe Address Bar
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 10.dp),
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
                            onValueChange = { addressField = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    val typed = addressField.text.trim()
                                    focusManager.clearFocus()
                                    if (typed.isNotEmpty()) {
                                        holder.openUrl(typed)
                                    }
                                }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { focusState ->
                                    val focused = focusState.isFocused
                                    if (focused && !isAddressBarFocused) {
                                        addressField = addressField.copy(
                                            selection = TextRange(0, addressField.text.length)
                                        )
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
                    }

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

            val liveDeck = if (allLiveWebViews.isEmpty()) listOf(currentManaged) else allLiveWebViews
            liveDeck.forEach { managed ->
                val isForegroundActive =
                    managed.webviewId == currentManaged.webviewId && !browserState.isOnHomeScreen
                key(managed.webviewId) {
                    val webView = managed.webView
                    AndroidView(
                        factory = {
                            (webView.parent as? ViewGroup)?.removeView(webView)
                            webView.layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            webView.visibility = android.view.View.VISIBLE
                            webView.onResume()
                            webView.resumeTimers()
                            webView
                        },
                        update = { wv ->
                            if (wv.visibility != android.view.View.VISIBLE) {
                                wv.visibility = android.view.View.VISIBLE
                            }
                            if (wv.isFocusable != isForegroundActive) {
                                wv.isFocusable = isForegroundActive
                            }
                            if (wv.isFocusableInTouchMode != isForegroundActive) {
                                wv.isFocusableInTouchMode = isForegroundActive
                            }
                            if (wv.isClickable != isForegroundActive) {
                                wv.isClickable = isForegroundActive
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
