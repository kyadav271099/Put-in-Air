package com.putair.putair.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.putair.putair.NativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class AddAccountTab {
    CONFIGURE,
    RCLONE_CONF
}

private val OAUTH_URL_REGEX = Regex("https?://[^\\s\"'<>\\])]+")
private val LoginOverlaySheetShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)

/**
 * In-window Material 3 Expressive overlay for connecting any rclone cloud storage provider
 * or importing/exporting `rclone.conf`.
 *
 * Rendered directly inside `FileManagerScreen`'s root `Box` (NO `ModalBottomSheet` or separate
 * `Dialog` window!) so it shares `MainActivity`'s `windowSoftInputMode="adjustResize"`.
 * Minimizing the soft keyboard or pressing Back while the IME is visible ONLY hides the IME
 * and NEVER destroys the login screen or typed credentials.
 *
 * Strictly minimal Kotlin glue:
 * - Loads provider fields dynamically from `NativeBridge.fmGetProviderSchemaJson(providerId, subProvider)` on `Dispatchers.IO` and parses on `Dispatchers.Default`.
 * - Submits via `NativeBridge.fmConfigStep(...)` and handles multi-step interactive continuation
 *   (OAuth2 login URLs, 2FA TOTP prompts, OneDrive drive selection, etc.) until rclone finishes.
 */
@Composable
fun AddCloudAccountDialog(
    initialProviderId: String,
    initialSubProvider: String = "",
    initialTab: AddAccountTab = AddAccountTab.CONFIGURE,
    onOpenUrlInBrowser: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
    onAccountAdded: (providerType: String, accountName: String) -> Unit,
    onConfImported: (count: Int) -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val cleanedInitialId = remember(initialProviderId) {
        val trimmed = initialProviderId.trim()
        if (trimmed.isBlank() || trimmed.equals("local", ignoreCase = true)) {
            "drive"
        } else {
            trimmed
        }
    }
    val cleanedInitialSub = remember(initialProviderId, initialSubProvider) {
        initialSubProvider.trim().ifBlank {
            if (cleanedInitialId.contains(':')) cleanedInitialId.substringAfter(':') else ""
        }
    }

    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    var selectedProviderId by remember(cleanedInitialId) { mutableStateOf(cleanedInitialId) }
    var selectedSubProvider by remember(cleanedInitialSub) { mutableStateOf(cleanedInitialSub) }
    var schema by remember { mutableStateOf<FmProviderSchemaUi?>(null) }
    var isLoadingSchema by remember { mutableStateOf(false) }

    var accountName by remember(cleanedInitialId, cleanedInitialSub) {
        mutableStateOf(defaultAccountNameFor(cleanedInitialId, cleanedInitialSub))
    }
    var accountNameEditedByUser by remember { mutableStateOf(false) }

    val fieldValues = remember { mutableStateMapOf<String, String>() }
    val passwordVisible = remember { mutableStateMapOf<String, Boolean>() }
    var showAdvanced by remember { mutableStateOf(false) }
    var subProviderMenuExpanded by remember { mutableStateOf(false) }
    var showProviderPickerOverlay by remember { mutableStateOf(false) }

    // Interactive rclone config/create state-machine continuation
    var activeConfigStep by remember { mutableStateOf<FmConfigStepResultUi?>(null) }
    var stepAnswer by remember { mutableStateOf("") }
    var stepAnswerPasswordVisible by remember { mutableStateOf(false) }

    // OAuth loopback WebView helper (also rendered in-window)
    var showOAuthHelperOverlay by remember { mutableStateOf(false) }
    var oauthUrlInput by remember { mutableStateOf("") }

    // rclone.conf import/export state
    var confText by remember { mutableStateOf("") }
    var isBusy by remember { mutableStateOf(false) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var inlineSuccess by remember { mutableStateOf<String?>(null) }

    // Explicit IME-first Back handling: hiding the keyboard NEVER closes the login screen!
    BackHandler(enabled = true) {
        when {
            imeVisible -> {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
            showOAuthHelperOverlay -> {
                showOAuthHelperOverlay = false
            }
            showProviderPickerOverlay -> {
                showProviderPickerOverlay = false
            }
            else -> {
                onDismiss()
            }
        }
    }

    // Fetch exact provider schema from Rust on Dispatchers.IO & parse on Dispatchers.Default
    LaunchedEffect(selectedProviderId, selectedSubProvider) {
        if (selectedProviderId.isBlank()) return@LaunchedEffect
        isLoadingSchema = true
        inlineError = null
        inlineSuccess = null
        activeConfigStep = null
        stepAnswer = ""
        val provId = selectedProviderId
        val subProv = selectedSubProvider
        val parsed = withContext(Dispatchers.IO) {
            val raw = NativeBridge.fmGetProviderSchemaJson(provId, subProv)
            withContext(Dispatchers.Default) {
                parseFmProviderSchema(raw)
            }
        }
        schema = parsed
        isLoadingSchema = false

        fieldValues.clear()
        passwordVisible.clear()
        showAdvanced = false
        parsed?.fields?.forEach { field ->
            if (field.defaultValue.isNotEmpty()) {
                fieldValues[field.name] = field.defaultValue
            }
        }
        if (!accountNameEditedByUser && parsed != null) {
            accountName = defaultAccountNameFor(parsed.rcloneType, parsed.subProvider)
        }
    }

    val openConfFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            inlineError = null
            val text = withContext(Dispatchers.IO) {
                FileManagerStorageGlue.readTextFromUri(context, uri)
            }
            isBusy = false
            if (text.isNullOrBlank()) {
                inlineError = "Selected file is empty or unreadable."
            } else {
                confText = text
                inlineSuccess = "Loaded rclone.conf (${text.length} chars). Tap Import Remotes to save."
            }
        }
    }

    val saveConfFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            inlineError = null
            val exported = withContext(Dispatchers.IO) {
                val raw = confText.ifBlank { NativeBridge.fmExportRcloneConf() }
                if (raw.isBlank()) {
                    ""
                } else {
                    val saved = FileManagerStorageGlue.writeTextToUri(context, uri, raw)
                    if (saved) raw else "ERR_WRITE"
                }
            }
            isBusy = false
            when (exported) {
                "" -> inlineError = "No configured remotes to export yet."
                "ERR_WRITE" -> inlineError = "Failed to write rclone.conf to chosen destination."
                else -> {
                    confText = exported
                    inlineSuccess = "Exported rclone.conf successfully."
                    onMessage("Exported rclone.conf")
                }
            }
        }
    }

    fun buildParamsJson(): String {
        val paramsObj = JSONObject()
        fieldValues.forEach { (k, v) ->
            val trimmed = v.trim()
            if (trimmed.isNotEmpty()) {
                paramsObj.put(k, trimmed)
            }
        }
        val activeSchema = schema
        if (activeSchema != null && activeSchema.subProvider.isNotBlank()) {
            val subKey = if (activeSchema.rcloneType == "webdav") "vendor" else "provider"
            if (!paramsObj.has(subKey)) {
                paramsObj.put(subKey, activeSchema.subProvider)
            }
        }
        return paramsObj.toString()
    }

    fun submitConfigStep(stateToken: String, answer: String) {
        val currentSchema = schema ?: return
        val cleanName = accountName.trim()
        if (cleanName.isBlank()) {
            inlineError = "Account name is required."
            return
        }
        val effectiveProviderType = if (currentSchema.subProvider.isNotBlank()) {
            "${currentSchema.rcloneType}:${currentSchema.subProvider}"
        } else {
            currentSchema.rcloneType
        }

        keyboardController?.hide()
        focusManager.clearFocus()

        scope.launch {
            isBusy = true
            inlineError = null
            inlineSuccess = null
            val paramsJson = buildParamsJson()
            val res = withContext(Dispatchers.IO) {
                val raw = NativeBridge.fmConfigStep(
                    accountName = cleanName,
                    providerType = effectiveProviderType,
                    paramsJson = paramsJson,
                    state = stateToken,
                    result = answer
                )
                withContext(Dispatchers.Default) {
                    parseFmConfigStepResult(raw)
                }
            }
            isBusy = false

            when {
                res.ok && res.done -> {
                    activeConfigStep = null
                    stepAnswer = ""
                    val resolvedType = if (res.subProvider.isNotBlank() && res.rcloneType.isNotBlank()) {
                        "${res.rcloneType}:${res.subProvider}"
                    } else {
                        res.providerType.ifBlank { effectiveProviderType }
                    }
                    onAccountAdded(resolvedType, cleanName)
                }

                res.state.isNotBlank() -> {
                    activeConfigStep = res
                    stepAnswer = res.option?.defaultValue.orEmpty()
                    stepAnswerPasswordVisible = false
                    if (res.error.isNotBlank()) {
                        inlineError = res.error
                    } else {
                        inlineSuccess = "Additional verification required to finish connecting."
                    }
                }

                else -> {
                    inlineError = res.error.ifBlank { "Failed to configure remote account." }
                }
            }
        }
    }

    // In-window overlay root sharing MainActivity's adjustResize window
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            // Consume scrim touches WITHOUT dismissing so users never lose typed login credentials
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .testTag("fm_add_account_overlay")
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            shape = LoginOverlaySheetShape,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(top = 12.dp)
                .navigationBarsPadding()
                .imePadding()
                .testTag("fm_add_account_sheet")
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Sticky Header Bar (explicit Close / Cancel actions)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (activeTab == AddAccountTab.CONFIGURE) {
                            "Connect Cloud Account"
                        } else {
                            "rclone.conf Import / Export"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            onDismiss()
                        },
                        modifier = Modifier.testTag("fm_add_account_cancel")
                    ) {
                        Text("Cancel")
                    }
                    IconButton(
                        onClick = {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            onDismiss()
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("fm_add_account_close")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close"
                        )
                    }
                }

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                )

                // Scrollable Login / Setup Content (auto-resizes cleanly with IME)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Mode switcher: Configure Account vs rclone.conf
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = activeTab == AddAccountTab.CONFIGURE,
                            onClick = {
                                activeTab = AddAccountTab.CONFIGURE
                                inlineError = null
                                inlineSuccess = null
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.testTag("fm_tab_configure_account")
                        ) {
                            Text("Account Setup", maxLines = 1)
                        }
                        SegmentedButton(
                            selected = activeTab == AddAccountTab.RCLONE_CONF,
                            onClick = {
                                activeTab = AddAccountTab.RCLONE_CONF
                                inlineError = null
                                inlineSuccess = null
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.testTag("fm_tab_rclone_conf")
                        ) {
                            Text("rclone.conf", maxLines = 1)
                        }
                    }

                    if (activeTab == AddAccountTab.CONFIGURE) {
                        // Provider Picker Card (opens in-window searchable Rust catalog overlay)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    keyboardController?.hide()
                                    focusManager.clearFocus()
                                    showProviderPickerOverlay = true
                                }
                                .testTag("fm_add_account_provider_picker")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = providerDisplayIcon(schema?.providerId ?: selectedProviderId),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = schema?.displayName ?: selectedProviderId,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subtitle = schema?.description?.takeIf { it.isNotBlank() }
                                        ?: schema?.categoryLabel
                                        ?: "Tap to choose any rclone provider"
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.ExpandMore,
                                    contentDescription = "Choose cloud provider"
                                )
                            }
                        }

                        if (isLoadingSchema && schema == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                            }
                        } else {
                            val activeSchema = schema

                            // Account Name (supports unlimited accounts per provider)
                            OutlinedTextField(
                                value = accountName,
                                onValueChange = {
                                    accountName = it
                                    accountNameEditedByUser = true
                                },
                                label = { Text("Account Name (e.g., gdrive_work, mega_2, r2_media)") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fm_add_account_name_input")
                            )

                            // Optional Sub-Provider / Vendor dropdown when provider/vendor has Examples
                            val subProviders = activeSchema?.subProviders.orEmpty()
                            if (subProviders.isNotEmpty() && activeSchema != null) {
                                val subKey = if (activeSchema.rcloneType == "webdav") "vendor" else "provider"
                                val currentSubVal = selectedSubProvider.ifBlank {
                                    fieldValues[subKey].orEmpty()
                                }
                                val currentSubLabel = subProviders
                                    .firstOrNull { it.value.equals(currentSubVal, ignoreCase = true) }
                                    ?.let { "${it.label} (${it.value})" }
                                    ?: currentSubVal.ifBlank { "Select vendor / sub-provider" }

                                Box(modifier = Modifier.fillMaxWidth()) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(
                                                width = 1.dp,
                                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                                shape = RoundedCornerShape(12.dp)
                                            )
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { subProviderMenuExpanded = true }
                                            .testTag("fm_sub_provider_picker")
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = if (activeSchema.rcloneType == "webdav") {
                                                        "WebDAV Vendor"
                                                    } else {
                                                        "S3 / Sub-Provider"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                Text(
                                                    text = currentSubLabel,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Icon(
                                                imageVector = Icons.Rounded.ArrowDropDown,
                                                contentDescription = "Choose sub-provider"
                                            )
                                        }
                                    }

                                    DropdownMenu(
                                        expanded = subProviderMenuExpanded,
                                        onDismissRequest = { subProviderMenuExpanded = false },
                                        modifier = Modifier.heightIn(max = 320.dp)
                                    ) {
                                        subProviders.forEach { sp ->
                                            val chosen = sp.value.equals(currentSubVal, ignoreCase = true)
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Text(
                                                            text = sp.label,
                                                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        if (!sp.label.equals(sp.value, ignoreCase = true)) {
                                                            Text(
                                                                text = sp.value,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }
                                                    }
                                                },
                                                trailingIcon = if (chosen) {
                                                    {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Check,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                } else {
                                                    null
                                                },
                                                onClick = {
                                                    subProviderMenuExpanded = false
                                                    selectedProviderId = activeSchema.rcloneType
                                                    selectedSubProvider = sp.value
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // Active multi-step continuation prompt (OAuth2 URL / 2FA / OneDrive drive selection)
                            activeConfigStep?.let { step ->
                                InteractiveConfigStepCard(
                                    step = step,
                                    answer = stepAnswer,
                                    passwordVisible = stepAnswerPasswordVisible,
                                    isBusy = isBusy,
                                    onAnswerChange = { stepAnswer = it },
                                    onTogglePassword = { stepAnswerPasswordVisible = !stepAnswerPasswordVisible },
                                    onOpenUrl = { url ->
                                        oauthUrlInput = url
                                        if (onOpenUrlInBrowser != null) {
                                            onOpenUrlInBrowser(url)
                                        } else {
                                            showOAuthHelperOverlay = true
                                        }
                                    },
                                    onOpenLoopbackHelper = { url ->
                                        oauthUrlInput = url
                                        showOAuthHelperOverlay = true
                                    },
                                    onPasteClipboard = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                        if (clip.isNotBlank()) {
                                            stepAnswer = clip.trim()
                                            inlineSuccess = "Pasted response from clipboard."
                                        }
                                    },
                                    onContinue = { submitConfigStep(step.state, stepAnswer.trim()) },
                                    onResetStep = {
                                        activeConfigStep = null
                                        stepAnswer = ""
                                        inlineError = null
                                        inlineSuccess = null
                                    }
                                )
                            }

                            // OAuth2 Helper Card when provider uses OAuth2
                            val isOAuthProvider = activeSchema?.authKind == "oauth2" || activeSchema?.authType == "oauth"
                            if (isOAuthProvider && activeSchema != null) {
                                OAuthHelperCard(
                                    providerName = activeSchema.displayName,
                                    providerId = activeSchema.rcloneType,
                                    tokenValue = fieldValues["token"].orEmpty(),
                                    onTokenChanged = { fieldValues["token"] = it },
                                    onOpenLoopbackWebView = {
                                        keyboardController?.hide()
                                        focusManager.clearFocus()
                                        showOAuthHelperOverlay = true
                                    },
                                    onPasteClipboard = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                        if (clip.isNotBlank()) {
                                            fieldValues["token"] = clip.trim()
                                            inlineSuccess = "Pasted OAuth token from clipboard."
                                        }
                                    }
                                )
                            }

                            // Dynamically rendered primary & advanced fields from Rust schema
                            val hasTopSubProviderDropdown = subProviders.isNotEmpty()
                            val allFields = activeSchema?.fields.orEmpty()
                            val primaryFields = remember(allFields, isOAuthProvider, hasTopSubProviderDropdown) {
                                allFields.filter { f ->
                                    !f.isAdvanced &&
                                        !(isOAuthProvider && f.name == "token") &&
                                        !(hasTopSubProviderDropdown && (f.name == "provider" || f.name == "vendor"))
                                }
                            }
                            val advancedFields = remember(allFields, isOAuthProvider, hasTopSubProviderDropdown) {
                                allFields.filter { f ->
                                    f.isAdvanced &&
                                        !(isOAuthProvider && f.name == "token") &&
                                        !(hasTopSubProviderDropdown && (f.name == "provider" || f.name == "vendor"))
                                }
                            }

                            primaryFields.forEach { field ->
                                DynamicSchemaFieldInput(
                                    field = field,
                                    value = fieldValues[field.name].orEmpty(),
                                    passwordVisible = passwordVisible[field.name] == true,
                                    onValueChange = { fieldValues[field.name] = it },
                                    onTogglePassword = {
                                        passwordVisible[field.name] = !(passwordVisible[field.name] == true)
                                    }
                                )
                            }

                            if (advancedFields.isNotEmpty()) {
                                TextButton(
                                    onClick = { showAdvanced = !showAdvanced },
                                    modifier = Modifier.testTag("fm_toggle_advanced_fields")
                                ) {
                                    Icon(
                                        imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (showAdvanced) {
                                            "Hide Advanced Options (${advancedFields.size})"
                                        } else {
                                            "Advanced Options (${advancedFields.size})"
                                        }
                                    )
                                }

                                AnimatedVisibility(visible = showAdvanced) {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        advancedFields.forEach { field ->
                                            DynamicSchemaFieldInput(
                                                field = field,
                                                value = fieldValues[field.name].orEmpty(),
                                                passwordVisible = passwordVisible[field.name] == true,
                                                onValueChange = { fieldValues[field.name] = it },
                                                onTogglePassword = {
                                                    passwordVisible[field.name] = !(passwordVisible[field.name] == true)
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            InlineStatusBanners(error = inlineError, success = inlineSuccess)

                            if (activeConfigStep == null) {
                                Button(
                                    onClick = { submitConfigStep(stateToken = "", answer = "") },
                                    enabled = !isBusy && activeSchema != null,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("fm_save_account_button")
                                ) {
                                    if (isBusy) {
                                        CircularProgressIndicator(
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(18.dp),
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                    }
                                    Text("Save & Connect Account")
                                }
                            }
                        }
                    } else {
                        // rclone.conf Import / Export Mode
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = { openConfFileLauncher.launch(arrayOf("*/*")) },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("fm_import_conf_file_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FileOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pick .conf File", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        isBusy = true
                                        inlineError = null
                                        val exported = withContext(Dispatchers.IO) {
                                            NativeBridge.fmExportRcloneConf()
                                        }
                                        isBusy = false
                                        if (exported.isBlank()) {
                                            inlineError = "No rclone.conf entries stored yet."
                                        } else {
                                            confText = exported
                                            inlineSuccess = "Loaded current rclone.conf for export."
                                        }
                                    }
                                },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("fm_load_export_conf_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Load Current", maxLines = 1)
                            }
                        }

                        OutlinedTextField(
                            value = confText,
                            onValueChange = { confText = it },
                            label = { Text("Paste rclone.conf contents") },
                            placeholder = {
                                Text(
                                    "[gdrive_1]\ntype = drive\ntoken = {\"access_token\":\"...\"}\n\n[r2_media]\ntype = s3\nprovider = Cloudflare",
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            minLines = 6,
                            maxLines = 12,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("fm_rclone_conf_input")
                        )

                        InlineStatusBanners(error = inlineError, success = inlineSuccess)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val rawConf = confText.trim()
                                    if (rawConf.isBlank()) {
                                        inlineError = "Paste or load a valid rclone.conf first."
                                        return@Button
                                    }
                                    keyboardController?.hide()
                                    focusManager.clearFocus()
                                    scope.launch {
                                        isBusy = true
                                        inlineError = null
                                        inlineSuccess = null
                                        val parsed = withContext(Dispatchers.IO) {
                                            val raw = NativeBridge.fmImportRcloneConf(rawConf)
                                            withContext(Dispatchers.Default) {
                                                runCatching {
                                                    val obj = JSONObject(raw)
                                                    Triple(
                                                        obj.optBoolean("ok", false),
                                                        obj.optJSONArray("imported")?.length() ?: 0,
                                                        obj.optString("error", "")
                                                    )
                                                }.getOrDefault(Triple(false, 0, "Import failed."))
                                            }
                                        }
                                        isBusy = false
                                        if (parsed.first) {
                                            inlineSuccess = "Imported ${parsed.second} remote(s)."
                                            onConfImported(parsed.second)
                                        } else {
                                            inlineError = parsed.third.ifBlank { "Import failed." }
                                        }
                                    }
                                },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("fm_import_conf_submit")
                            ) {
                                Text("Import Remotes")
                            }

                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val exported = withContext(Dispatchers.IO) {
                                            confText.ifBlank { NativeBridge.fmExportRcloneConf() }
                                        }
                                        if (exported.isBlank()) {
                                            inlineError = "Nothing to copy."
                                        } else {
                                            confText = exported
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("rclone.conf", exported))
                                            inlineSuccess = "Copied rclone.conf to clipboard."
                                            onMessage("Copied rclone.conf")
                                        }
                                    }
                                },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("fm_copy_conf_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy rclone.conf",
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            OutlinedButton(
                                onClick = { saveConfFileLauncher.launch("rclone.conf") },
                                enabled = !isBusy,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("fm_save_conf_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Save,
                                    contentDescription = "Save rclone.conf file",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }

        // In-window searchable provider picker overlay (NO separate Dialog window)
        if (showProviderPickerOverlay) {
            SearchableProviderPickerOverlay(
                selectedProviderId = schema?.providerId ?: selectedProviderId,
                onSelect = { chosen ->
                    showProviderPickerOverlay = false
                    selectedProviderId = chosen.rcloneType
                    selectedSubProvider = chosen.subProvider
                    accountNameEditedByUser = false
                },
                onDismiss = { showProviderPickerOverlay = false }
            )
        }

        // In-window OAuth loopback WebView helper overlay (NO separate Dialog window)
        if (showOAuthHelperOverlay) {
            OAuthLoopbackWebViewOverlay(
                initialUrl = oauthUrlInput,
                onDismiss = { showOAuthHelperOverlay = false },
                onCapturedCallback = { captured ->
                    if (activeConfigStep != null) {
                        stepAnswer = captured
                        inlineSuccess = "Captured OAuth callback. Tap Continue Setup."
                    } else {
                        fieldValues["token"] = captured
                        inlineSuccess = "Captured OAuth callback into token field."
                    }
                    showOAuthHelperOverlay = false
                }
            )
        }
    }
}

private fun defaultAccountNameFor(providerId: String, subProvider: String): String {
    val rawBase = subProvider.ifBlank { providerId.substringBefore(':') }
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifBlank { "cloud" }
    return "${rawBase}_1"
}

@Composable
private fun InteractiveConfigStepCard(
    step: FmConfigStepResultUi,
    answer: String,
    passwordVisible: Boolean,
    isBusy: Boolean,
    onAnswerChange: (String) -> Unit,
    onTogglePassword: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenLoopbackHelper: (String) -> Unit,
    onPasteClipboard: () -> Unit,
    onContinue: () -> Unit,
    onResetStep: () -> Unit
) {
    val opt = step.option
    val promptText = opt?.help?.takeIf { it.isNotBlank() }
        ?: opt?.name?.takeIf { it.isNotBlank() }
        ?: "Complete step \"${step.state}\" to finish setup."
    val extractedUrl = remember(opt) {
        val hay = "${opt?.help.orEmpty()} ${opt?.defaultValue.orEmpty()}"
        OAUTH_URL_REGEX.find(hay)?.value.orEmpty()
    }

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.42f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f),
                shape = RoundedCornerShape(14.dp)
            )
            .testTag("fm_config_step_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Interactive Setup Step",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "State: ${step.state}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onResetStep) {
                    Text("Start Over")
                }
            }

            Text(
                text = promptText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            // If rclone gave an OAuth / login URL, surface 1-tap built-in browser & loopback actions
            if (extractedUrl.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { onOpenUrl(extractedUrl) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fm_step_open_browser")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInBrowser,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Open Login in Built-in Browser", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { onOpenLoopbackHelper(extractedUrl) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fm_step_loopback_helper")
                    ) {
                        Text("Loopback Helper", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onPasteClipboard,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("fm_step_paste_token")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Paste Token JSON", maxLines = 1)
                    }
                }
            }

            // If rclone returned selectable choices (e.g. OneDrive drives, Y/N confirmations)
            val examples = opt?.examples.orEmpty()
            if (examples.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    examples.forEach { ex ->
                        val selected = answer == ex.value
                        Surface(
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onAnswerChange(ex.value) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = { onAnswerChange(ex.value) }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = ex.help.ifBlank { ex.value },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (ex.help.isNotBlank() && ex.help != ex.value) {
                                        Text(
                                            text = ex.value,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Direct input for 2FA code, OAuth token JSON, or non-exclusive choice
            if (opt?.exclusive != true || examples.isEmpty()) {
                OutlinedTextField(
                    value = answer,
                    onValueChange = onAnswerChange,
                    label = { Text(opt?.name?.ifBlank { "Response" } ?: "Response / 2FA Code / Token") },
                    singleLine = !extractedUrl.isNotBlank(),
                    maxLines = if (extractedUrl.isNotBlank()) 4 else 1,
                    visualTransformation = if (opt?.isPassword == true && !passwordVisible) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    trailingIcon = if (opt?.isPassword == true) {
                        {
                            IconButton(onClick = onTogglePassword) {
                                Icon(
                                    imageVector = if (passwordVisible) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = "Toggle visibility"
                                )
                            }
                        }
                    } else {
                        null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fm_config_step_input")
                )
            }

            Button(
                onClick = onContinue,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("fm_config_step_continue")
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text("Continue Setup")
            }
        }
    }
}

@Composable
private fun OAuthHelperCard(
    providerName: String,
    providerId: String,
    tokenValue: String,
    onTokenChanged: (String) -> Unit,
    onOpenLoopbackWebView: () -> Unit,
    onPasteClipboard: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "OAuth2 Token ($providerName)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = "Paste JSON from `rclone authorize \"$providerId\"` or use the built-in OAuth browser loopback helper (127.0.0.1:53682).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedTextField(
                value = tokenValue,
                onValueChange = onTokenChanged,
                label = { Text("OAuth Token JSON") },
                placeholder = { Text("{\"access_token\":\"...\",\"refresh_token\":\"...\"}") },
                minLines = 2,
                maxLines = 4,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_oauth_token_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onPasteClipboard,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("fm_oauth_paste_token")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Paste Token JSON", maxLines = 1)
                }

                OutlinedButton(
                    onClick = onOpenLoopbackWebView,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("fm_oauth_webview_helper")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInBrowser,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("OAuth Browser", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DynamicSchemaFieldInput(
    field: FmSchemaFieldUi,
    value: String,
    passwordVisible: Boolean,
    onValueChange: (String) -> Unit,
    onTogglePassword: () -> Unit
) {
    val isBoolField = field.fieldType.equals("bool", ignoreCase = true) ||
        (field.examples.size == 2 &&
            field.examples.all {
                it.value.equals("true", ignoreCase = true) || it.value.equals("false", ignoreCase = true)
            }) ||
        field.defaultValue.equals("true", ignoreCase = true) ||
        field.defaultValue.equals("false", ignoreCase = true)

    if (isBoolField) {
        val checked = value.ifBlank { field.defaultValue }.equals("true", ignoreCase = true)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("fm_field_${field.name}")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onValueChange(if (checked) "false" else "true") }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = field.label.ifBlank { field.name },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    if (field.help.isNotBlank()) {
                        Text(
                            text = field.help,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Switch(
                    checked = checked,
                    onCheckedChange = { onValueChange(if (it) "true" else "false") }
                )
            }
        }
        return
    }

    var examplesExpanded by remember(field.name) { mutableStateOf(false) }
    val labelText = buildString {
        append(field.label.ifBlank { field.name })
        if (field.isRequired) append(" *")
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(labelText, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingText = if (field.help.isNotBlank()) {
                {
                    Text(
                        text = field.help,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                null
            },
            singleLine = true,
            visualTransformation = if (field.isPassword && !passwordVisible) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            keyboardOptions = if (field.isPassword) {
                KeyboardOptions(keyboardType = KeyboardType.Password)
            } else {
                KeyboardOptions.Default
            },
            trailingIcon = when {
                field.isPassword -> {
                    {
                        IconButton(onClick = onTogglePassword) {
                            Icon(
                                imageVector = if (passwordVisible) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = "Toggle password visibility"
                            )
                        }
                    }
                }

                field.examples.isNotEmpty() -> {
                    {
                        IconButton(onClick = { examplesExpanded = true }) {
                            Icon(
                                imageVector = Icons.Rounded.ArrowDropDown,
                                contentDescription = "Choose preset value for ${field.label}"
                            )
                        }
                    }
                }

                else -> null
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("fm_field_${field.name}")
        )

        if (field.examples.isNotEmpty()) {
            DropdownMenu(
                expanded = examplesExpanded,
                onDismissRequest = { examplesExpanded = false },
                modifier = Modifier.heightIn(max = 280.dp)
            ) {
                field.examples.forEach { ex ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = ex.value.ifBlank { ex.help },
                                    fontWeight = if (value == ex.value) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (ex.help.isNotBlank() && ex.help != ex.value) {
                                    Text(
                                        text = ex.help,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        onClick = {
                            examplesExpanded = false
                            onValueChange(ex.value)
                        }
                    )
                }
            }
        }
    }
}

/**
 * In-window searchable provider picker backed directly by Rust
 * `NativeBridge.fmGetProvidersCatalogJson(query, "")` (off-main-thread JSON parsing,
 * 150ms debounce, flattened LazyColumn rows, IME-safe BackHandler, NO separate Dialog window).
 */
@Composable
private fun SearchableProviderPickerOverlay(
    selectedProviderId: String,
    onSelect: (FmCatalogProviderUi) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var providers by remember { mutableStateOf<List<FmCatalogProviderUi>>(emptyList()) }

    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(150L)
        val q = query
        val parsed = withContext(Dispatchers.IO) {
            val raw = NativeBridge.fmGetProvidersCatalogJson(q, "")
            withContext(Dispatchers.Default) {
                parseFmCatalogProviders(raw).filterNot { it.id.equals("local", ignoreCase = true) }
            }
        }
        providers = parsed
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 20.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 4.dp,
            modifier = Modifier
                .fillMaxSize()
                .testTag("fm_dialog_provider_picker_overlay")
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Choose rclone Provider",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close provider picker")
                    }
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search Google Drive, R2, MEGA, S3, SFTP…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .testTag("fm_dialog_provider_search")
                )

                val colors = MaterialTheme.colorScheme
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    items(
                        items = providers,
                        key = { it.id },
                        contentType = { "picker_provider_row" }
                    ) { p ->
                        val active = p.id.equals(selectedProviderId, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(p) }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = providerDisplayIcon(p.id),
                                contentDescription = null,
                                tint = if (active) colors.primary else colors.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = p.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = p.description.ifBlank { p.rcloneType },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (p.accountCount > 0) {
                                Text(
                                    text = "${p.accountCount}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.onPrimaryContainer,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(colors.primaryContainer)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            if (active) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineStatusBanners(
    error: String?,
    success: String?
) {
    if (!error.isNullOrBlank()) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = error,
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(10.dp)
            )
        }
    }
    if (!success.isNullOrBlank()) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = success,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

/**
 * In-window interactive OAuth loopback WebView helper intercepting `http://127.0.0.1:53682` /
 * `localhost:53682` redirects for rclone OAuth2 authorization flows (NO separate Dialog window).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun OAuthLoopbackWebViewOverlay(
    initialUrl: String,
    onDismiss: () -> Unit,
    onCapturedCallback: (String) -> Unit
) {
    var urlInput by remember { mutableStateOf(initialUrl) }
    var activeUrl by remember { mutableStateOf(initialUrl.takeIf { it.startsWith("http") }.orEmpty()) }
    var statusText by remember {
        mutableStateOf("Paste an OAuth authorization URL (redirect_uri=http://127.0.0.1:53682/) and tap Open.")
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.65f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(10.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AddLink,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "OAuth Loopback Helper (127.0.0.1:53682)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close OAuth helper")
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        placeholder = { Text("https://accounts.google.com/o/oauth2/...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val trimmed = urlInput.trim()
                            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                                activeUrl = trimmed
                                statusText = "Listening for 127.0.0.1:53682 callback…"
                            } else {
                                statusText = "Enter a valid http:// or https:// OAuth URL."
                            }
                        }
                    ) {
                        Text("Open")
                    }
                }

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                if (activeUrl.isNotBlank()) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val uri = request?.url ?: return false
                                        val host = uri.host.orEmpty()
                                        if ((host == "127.0.0.1" || host == "localhost") &&
                                            uri.port == 53682
                                        ) {
                                            val tokenParam = uri.getQueryParameter("token")
                                                ?: uri.getQueryParameter("code")
                                                ?: uri.toString()
                                            onCapturedCallback(tokenParam)
                                            return true
                                        }
                                        return false
                                    }
                                }
                                loadUrl(activeUrl)
                            }
                        },
                        update = { wv ->
                            if (wv.url != activeUrl && activeUrl.startsWith("http")) {
                                wv.loadUrl(activeUrl)
                            }
                        }
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Enter an OAuth2 authorization URL above to sign in and capture the 127.0.0.1:53682 callback automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
