package com.putair.putair.browser

import android.view.ViewGroup
import android.webkit.CookieManager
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.BrowserHomeScreen
import com.putair.putair.NativeBridge
import com.putair.putair.PutInAirApp
import com.putair.putair.R
import com.putair.putair.ui.MainViewModel
import com.putair.putair.ui.theme.LocalPutAirColors

@Composable
fun BrowserScreen(
    viewModel: MainViewModel,
    pendingUrlToOpen: String? = null,
    onPendingUrlConsumed: () -> Unit = {},
    onOpenDirectUpload: () -> Unit = {},
    onOpenUploadsTab: () -> Unit = {},
    modifier: Modifier = Modifier,
    isTabVisible: Boolean = true
) {
    val context = LocalContext.current
    val app = context.applicationContext as PutInAirApp
    val holder = app.webViewHolder
    val focusManager = LocalFocusManager.current
    val semanticColors = LocalPutAirColors.current

    val browserState by holder.uiState.collectAsStateWithLifecycle()
    val activeManaged by holder.activeWebView.collectAsStateWithLifecycle()
    val parkedWebViews by holder.parkedWebViews.collectAsStateWithLifecycle()
    val uploads by NativeBridge.uploads.collectAsStateWithLifecycle()
    val torEnabled by viewModel.torEnabled.collectAsStateWithLifecycle()
    val activeCaptcha by viewModel.activeCaptcha.collectAsStateWithLifecycle()
    val blockedCount by viewModel.blockedRequestCount.collectAsStateWithLifecycle()

    val currentManaged = activeManaged ?: remember(holder) { holder.getOrCreateManagedWebView() }
    val activeUploadCount = remember(uploads, parkedWebViews) {
        maxOf(uploads.count { it.status == "ACTIVE" }, parkedWebViews.size)
    }

    var addressInput by remember { mutableStateOf(browserState.currentUrl) }
    var pendingFileCallback by remember { mutableStateOf<android.webkit.ValueCallback<Array<android.net.Uri>>?>(null) }

    LaunchedEffect(isTabVisible, browserState.isOnHomeScreen, currentManaged.webviewId) {
        holder.setBrowserTabVisible(isTabVisible && !browserState.isOnHomeScreen)
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        holder.registerPickedUris(uris)
        pendingFileCallback?.onReceiveValue(uris.toTypedArray())
        pendingFileCallback = null
    }

    DisposableEffect(holder) {
        holder.setFileChooserDelegate { cb ->
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = cb
            filePicker.launch(arrayOf("*/*"))
            true
        }
        onDispose {
            holder.setFileChooserDelegate(null)
        }
    }

    LaunchedEffect(browserState.currentUrl, browserState.isOnHomeScreen) {
        addressInput = if (browserState.isOnHomeScreen) "" else browserState.currentUrl
    }

    LaunchedEffect(pendingUrlToOpen) {
        if (!pendingUrlToOpen.isNullOrBlank()) {
            holder.openUrl(pendingUrlToOpen)
            onPendingUrlConsumed()
        }
    }

    BackHandler(enabled = isTabVisible && !browserState.isOnHomeScreen && browserState.canGoBack) {
        holder.goBack()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { holder.openHome() },
                modifier = Modifier.testTag("browser_home_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Home,
                    contentDescription = stringResource(R.string.browser_home_cd)
                )
            }

            IconButton(
                onClick = { holder.goBack() },
                enabled = browserState.canGoBack,
                modifier = Modifier.testTag("browser_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.browser_back_cd)
                )
            }

            IconButton(
                onClick = { holder.goForward() },
                enabled = browserState.canGoForward,
                modifier = Modifier.testTag("browser_forward_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = stringResource(R.string.browser_forward_cd)
                )
            }

            OutlinedTextField(
                value = addressInput,
                onValueChange = { addressInput = it },
                placeholder = {
                    Text(
                        text = stringResource(R.string.browser_url_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(
                    onGo = {
                        focusManager.clearFocus()
                        if (addressInput.isNotBlank()) {
                            holder.openUrl(addressInput)
                        }
                    }
                ),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("browser_address_input")
            )

            IconButton(
                onClick = {
                    holder.toggleCurrentSiteAdblock(!browserState.siteAdblockEnabled)
                },
                modifier = Modifier.testTag("browser_shields_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = stringResource(R.string.browser_shields_cd),
                    tint = if (browserState.siteAdblockEnabled) {
                        semanticColors.directAccent
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            IconButton(
                onClick = {
                    holder.setDesktopMode(!browserState.desktopMode)
                },
                modifier = Modifier.testTag("browser_desktop_mode_button")
            ) {
                Icon(
                    imageVector = Icons.Default.DesktopWindows,
                    contentDescription = stringResource(R.string.browser_desktop_mode_cd),
                    tint = if (browserState.desktopMode) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            IconButton(
                onClick = { holder.reloadOrStop() },
                modifier = Modifier.testTag("browser_reload_button")
            ) {
                Icon(
                    imageVector = if (browserState.isLoading) Icons.Default.Close else Icons.Default.Refresh,
                    contentDescription = stringResource(
                        if (browserState.isLoading) R.string.browser_stop_cd else R.string.browser_reload_cd
                    )
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (torEnabled) semanticColors.torContainer else semanticColors.directContainer,
                    border = BorderStroke(
                        1.dp,
                        if (torEnabled) semanticColors.torAccent else semanticColors.directAccent
                    )
                ) {
                    Text(
                        text = stringResource(
                            if (torEnabled) R.string.tor_badge_active else R.string.tor_badge_direct
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (torEnabled) semanticColors.torAccent else semanticColors.directAccent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${stringResource(R.string.browser_intercept_active)} • Shields: $blockedCount",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            TextButton(
                onClick = onOpenDirectUpload,
                modifier = Modifier.testTag("browser_direct_upload_button")
            ) {
                Icon(
                    imageVector = Icons.Default.CloudUpload,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.browser_direct_upload_action))
            }
        }

        AnimatedVisibility(visible = activeUploadCount > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Surface(
                    onClick = onOpenUploadsTab,
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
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
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
        }

        if (browserState.isLoading && !browserState.isOnHomeScreen) {
            LinearProgressIndicator(
                progress = { (browserState.progress / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
            )
        }

        activeCaptcha?.let { challenge ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                color = semanticColors.warningContainer,
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.captcha_banner_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = semanticColors.warningAccent,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val cookies = CookieManager.getInstance()
                                .getCookie(challenge.hostUrl)
                                .orEmpty()
                            viewModel.resumeAfterCaptcha(challenge.uploadId, cookies)
                        },
                        modifier = Modifier.testTag("browser_captcha_resume_button")
                    ) {
                        Text(stringResource(R.string.captcha_solved_action))
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            key(currentManaged.webviewId) {
                val webView = currentManaged.webView
                AndroidView(
                    factory = {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView.layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        webView
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (browserState.isOnHomeScreen) 0f else 1f)
                        .graphicsLayer { alpha = if (browserState.isOnHomeScreen) 0f else 1f }
                        .testTag("browser_webview")
                )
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
}
