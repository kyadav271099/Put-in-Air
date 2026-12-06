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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.putair.putair.NativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

@Immutable
private data class AccountSetupFormState(
    val activeTab: AddAccountTab,
    val selectedProviderId: String,
    val selectedSubProvider: String,
    val schema: FmProviderSchemaUi? = null,
    val isLoadingSchema: Boolean = false,
    val accountName: String = "",
    val accountNameEditedByUser: Boolean = false,
    val fieldValues: StableMap<String, String> = StableMap(),
    val passwordVisible: StableSet<String> = StableSet(),
    val showAdvanced: Boolean = false,
    val showProviderPicker: Boolean = false,
    val activeConfigStep: FmConfigStepResultUi? = null,
    val stepAnswer: String = "",
    val stepAnswerPasswordVisible: Boolean = false,
    val showOAuthHelper: Boolean = false,
    val oauthUrlInput: String = "",
    val confText: String = "",
    val isBusy: Boolean = false,
    val inlineError: String? = null,
    val inlineSuccess: String? = null
) {
    val isOAuthProvider: Boolean
        get() = schema?.authKind == "oauth2" || schema?.authType == "oauth"
}

@Stable
private class AccountSetupController(
    private val scope: CoroutineScope,
    initialProviderId: String,
    initialSubProvider: String,
    initialTab: AddAccountTab
) {
    private val _state = MutableStateFlow(
        AccountSetupFormState(
            activeTab = initialTab,
            selectedProviderId = initialProviderId,
            selectedSubProvider = initialSubProvider,
            accountName = defaultAccountNameFor(initialProviderId, initialSubProvider)
        )
    )
    val state: StateFlow<AccountSetupFormState> = _state.asStateFlow()

    fun setTab(tab: AddAccountTab) {
        _state.update { it.copy(activeTab = tab, inlineError = null, inlineSuccess = null) }
    }

    fun selectProvider(rcloneType: String, subProvider: String, resetAccountName: Boolean) {
        _state.update {
            it.copy(
                selectedProviderId = rcloneType,
                selectedSubProvider = subProvider,
                showProviderPicker = false,
                accountNameEditedByUser = if (resetAccountName) false else it.accountNameEditedByUser
            )
        }
    }

    fun setAccountName(name: String) {
        _state.update { it.copy(accountName = name, accountNameEditedByUser = true) }
    }

    fun setFieldValue(name: String, value: String) {
        _state.update { cur ->
            val next = HashMap(cur.fieldValues.entries)
            next[name] = value
            cur.copy(fieldValues = next.toStableMap())
        }
    }

    fun togglePasswordVisible(name: String) {
        _state.update { cur ->
            val next = if (name in cur.passwordVisible) {
                cur.passwordVisible.items - name
            } else {
                cur.passwordVisible.items + name
            }
            cur.copy(passwordVisible = next.toStableSet())
        }
    }

    fun toggleAdvanced() {
        _state.update { it.copy(showAdvanced = !it.showAdvanced) }
    }

    fun setShowProviderPicker(show: Boolean) {
        _state.update { it.copy(showProviderPicker = show) }
    }

    fun setStepAnswer(value: String) {
        _state.update { it.copy(stepAnswer = value) }
    }

    fun toggleStepPasswordVisible() {
        _state.update { it.copy(stepAnswerPasswordVisible = !it.stepAnswerPasswordVisible) }
    }

    fun resetConfigStep() {
        _state.update {
            it.copy(activeConfigStep = null, stepAnswer = "", inlineError = null, inlineSuccess = null)
        }
    }

    fun openOAuthHelper(url: String = "") {
        _state.update {
            it.copy(
                oauthUrlInput = if (url.isNotBlank()) url else it.oauthUrlInput,
                showOAuthHelper = true
            )
        }
    }

    fun closeOAuthHelper() {
        _state.update { it.copy(showOAuthHelper = false) }
    }

    fun onCapturedOAuthCallback(captured: String) {
        _state.update { cur ->
            if (cur.activeConfigStep != null) {
                cur.copy(
                    stepAnswer = captured,
                    showOAuthHelper = false,
                    inlineSuccess = "Captured OAuth callback. Tap Continue Setup."
                )
            } else {
                val next = HashMap(cur.fieldValues.entries)
                next["token"] = captured
                cur.copy(
                    fieldValues = next.toStableMap(),
                    showOAuthHelper = false,
                    inlineSuccess = "Captured OAuth callback into token field."
                )
            }
        }
    }

    fun setConfText(text: String) {
        _state.update { it.copy(confText = text) }
    }

    fun setInlineSuccess(msg: String) {
        _state.update { it.copy(inlineSuccess = msg, inlineError = null) }
    }

    fun loadSchema(providerId: String, subProvider: String) {
        if (providerId.isBlank()) return
        scope.launch {
            _state.update {
                it.copy(
                    isLoadingSchema = true,
                    inlineError = null,
                    inlineSuccess = null,
                    activeConfigStep = null,
                    stepAnswer = ""
                )
            }
            val parsed = withContext(Dispatchers.IO) {
                val raw = NativeBridge.fmGetProviderSchemaJson(providerId, subProvider)
                withContext(Dispatchers.Default) { parseFmProviderSchema(raw) }
            }
            val defaults = HashMap<String, String>()
            parsed?.fields?.items?.forEach { field ->
                if (field.defaultValue.isNotEmpty()) {
                    defaults[field.name] = field.defaultValue
                }
            }
            _state.update { cur ->
                val nextName = if (!cur.accountNameEditedByUser && parsed != null) {
                    defaultAccountNameFor(parsed.rcloneType, parsed.subProvider)
                } else {
                    cur.accountName
                }
                cur.copy(
                    schema = parsed,
                    isLoadingSchema = false,
                    fieldValues = defaults.toStableMap(),
                    passwordVisible = StableSet(),
                    showAdvanced = false,
                    accountName = nextName
                )
            }
        }
    }

    fun submitConfigStep(
        stateToken: String,
        answer: String,
        onAccountAdded: (providerType: String, accountName: String) -> Unit
    ) {
        val cur = _state.value
        val currentSchema = cur.schema ?: return
        val cleanName = cur.accountName.trim()
        if (cleanName.isBlank()) {
            _state.update { it.copy(inlineError = "Account name is required.") }
            return
        }
        val effectiveProviderType = if (currentSchema.subProvider.isNotBlank()) {
            "${currentSchema.rcloneType}:${currentSchema.subProvider}"
        } else {
            currentSchema.rcloneType
        }
        val paramsJson = buildParamsJson(cur.fieldValues.entries, currentSchema)

        scope.launch {
            _state.update { it.copy(isBusy = true, inlineError = null, inlineSuccess = null) }
            val res = withContext(Dispatchers.IO) {
                val raw = NativeBridge.fmConfigStep(
                    accountName = cleanName,
                    providerType = effectiveProviderType,
                    paramsJson = paramsJson,
                    state = stateToken,
                    result = answer
                )
                withContext(Dispatchers.Default) { parseFmConfigStepResult(raw) }
            }
            when {
                res.ok && res.done -> {
                    _state.update { it.copy(isBusy = false, activeConfigStep = null, stepAnswer = "") }
                    val resolvedType = if (res.subProvider.isNotBlank() && res.rcloneType.isNotBlank()) {
                        "${res.rcloneType}:${res.subProvider}"
                    } else {
                        res.providerType.ifBlank { effectiveProviderType }
                    }
                    onAccountAdded(resolvedType, cleanName)
                }

                res.state.isNotBlank() -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            activeConfigStep = res,
                            stepAnswer = res.option?.defaultValue.orEmpty(),
                            stepAnswerPasswordVisible = false,
                            inlineError = res.error.takeIf { e -> e.isNotBlank() },
                            inlineSuccess = if (res.error.isBlank()) {
                                "Additional verification required to finish connecting."
                            } else {
                                null
                            }
                        )
                    }
                }

                else -> {
                    _state.update {
                        it.copy(
                            isBusy = false,
                            inlineError = res.error.ifBlank { "Failed to configure remote account." }
                        )
                    }
                }
            }
        }
    }

    fun loadConfFromUri(context: Context, uri: Uri) {
        scope.launch {
            _state.update { it.copy(isBusy = true, inlineError = null) }
            val text = withContext(Dispatchers.IO) { FileManagerStorageGlue.readTextFromUri(context, uri) }
            _state.update {
                if (text.isNullOrBlank()) {
                    it.copy(isBusy = false, inlineError = "Selected file is empty or unreadable.")
                } else {
                    it.copy(
                        isBusy = false,
                        confText = text,
                        inlineSuccess = "Loaded rclone.conf (${text.length} chars). Tap Import Remotes to save."
                    )
                }
            }
        }
    }

    fun loadCurrentConfFromNative() {
        scope.launch {
            _state.update { it.copy(isBusy = true, inlineError = null) }
            val exported = withContext(Dispatchers.IO) { NativeBridge.fmExportRcloneConf() }
            _state.update {
                if (exported.isBlank()) {
                    it.copy(isBusy = false, inlineError = "No rclone.conf entries stored yet.")
                } else {
                    it.copy(
                        isBusy = false,
                        confText = exported,
                        inlineSuccess = "Loaded current rclone.conf for export."
                    )
                }
            }
        }
    }

    fun importConfText(onConfImported: (Int) -> Unit) {
        val rawConf = _state.value.confText.trim()
        if (rawConf.isBlank()) {
            _state.update { it.copy(inlineError = "Paste or load a valid rclone.conf first.") }
            return
        }
        scope.launch {
            _state.update { it.copy(isBusy = true, inlineError = null, inlineSuccess = null) }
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
            if (parsed.first) {
                _state.update { it.copy(isBusy = false, inlineSuccess = "Imported ${parsed.second} remote(s).") }
                onConfImported(parsed.second)
            } else {
                _state.update { it.copy(isBusy = false, inlineError = parsed.third.ifBlank { "Import failed." }) }
            }
        }
    }

    fun copyConfToClipboard(context: Context, onMessage: (String) -> Unit) {
        scope.launch {
            val currentText = _state.value.confText
            val exported = withContext(Dispatchers.IO) {
                currentText.ifBlank { NativeBridge.fmExportRcloneConf() }
            }
            if (exported.isBlank()) {
                _state.update { it.copy(inlineError = "Nothing to copy.") }
            } else {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("rclone.conf", exported))
                _state.update { it.copy(confText = exported, inlineSuccess = "Copied rclone.conf to clipboard.") }
                onMessage("Copied rclone.conf")
            }
        }
    }

    fun saveConfToUri(context: Context, uri: Uri, onMessage: (String) -> Unit) {
        scope.launch {
            _state.update { it.copy(isBusy = true, inlineError = null) }
            val currentText = _state.value.confText
            val exported = withContext(Dispatchers.IO) {
                val raw = currentText.ifBlank { NativeBridge.fmExportRcloneConf() }
                if (raw.isBlank()) {
                    ""
                } else if (FileManagerStorageGlue.writeTextToUri(context, uri, raw)) {
                    raw
                } else {
                    "ERR_WRITE"
                }
            }
            when (exported) {
                "" -> _state.update { it.copy(isBusy = false, inlineError = "No configured remotes to export yet.") }
                "ERR_WRITE" -> _state.update {
                    it.copy(isBusy = false, inlineError = "Failed to write rclone.conf to chosen destination.")
                }
                else -> {
                    _state.update {
                        it.copy(isBusy = false, confText = exported, inlineSuccess = "Exported rclone.conf successfully.")
                    }
                    onMessage("Exported rclone.conf")
                }
            }
        }
    }

    private fun buildParamsJson(values: Map<String, String>, schema: FmProviderSchemaUi): String {
        val paramsObj = JSONObject()
        values.forEach { (k, v) ->
            val trimmed = v.trim()
            if (trimmed.isNotEmpty()) paramsObj.put(k, trimmed)
        }
        if (schema.subProvider.isNotBlank()) {
            val subKey = if (schema.rcloneType == "webdav") "vendor" else "provider"
            if (!paramsObj.has(subKey)) paramsObj.put(subKey, schema.subProvider)
        }
        return paramsObj.toString()
    }
}

/**
 * Keyboard-safe, decomposed in-window overlay for connecting any rclone cloud storage provider
 * or importing/exporting `rclone.conf`.
 *
 * Uses a single `@Immutable AccountSetupFormState` + `@Stable AccountSetupController` and tiny
 * skippable sub-composables so JIT compilation stays tiny and minimizing the keyboard NEVER
 * destroys the login screen or typed credentials.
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
        if (trimmed.isBlank() || trimmed.equals("local", ignoreCase = true)) "drive" else trimmed
    }
    val cleanedInitialSub = remember(cleanedInitialId, initialSubProvider) {
        initialSubProvider.trim().ifBlank {
            if (cleanedInitialId.contains(':')) cleanedInitialId.substringAfter(':') else ""
        }
    }

    val controller = remember(cleanedInitialId, cleanedInitialSub, initialTab) {
        AccountSetupController(scope, cleanedInitialId, cleanedInitialSub, initialTab)
    }
    val form by controller.state.collectAsStateWithLifecycle()

    // Explicit IME-first Back handling: hiding the keyboard NEVER closes the login screen
    BackHandler(enabled = true) {
        when {
            imeVisible -> {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
            form.showOAuthHelper -> controller.closeOAuthHelper()
            form.showProviderPicker -> controller.setShowProviderPicker(false)
            else -> onDismiss()
        }
    }

    LaunchedEffect(form.selectedProviderId, form.selectedSubProvider) {
        controller.loadSchema(form.selectedProviderId, form.selectedSubProvider)
    }

    val openConfFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) controller.loadConfFromUri(context, uri)
    }

    val saveConfFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null) controller.saveConfToUri(context, uri, onMessage)
    }

    val hideImeAndDismiss = remember(keyboardController, focusManager, onDismiss) {
        {
            keyboardController?.hide()
            focusManager.clearFocus()
            onDismiss()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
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
                AccountSetupHeader(
                    activeTab = form.activeTab,
                    onSelectTab = controller::setTab,
                    onDismiss = hideImeAndDismiss
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (form.activeTab == AddAccountTab.CONFIGURE) {
                        AccountConfigureSection(
                            form = form,
                            controller = controller,
                            onOpenUrlInBrowser = onOpenUrlInBrowser,
                            onAccountAdded = onAccountAdded
                        )
                    } else {
                        RcloneConfImportSection(
                            confText = form.confText,
                            isBusy = form.isBusy,
                            error = form.inlineError,
                            success = form.inlineSuccess,
                            onConfTextChange = controller::setConfText,
                            onPickFile = { openConfFileLauncher.launch(arrayOf("*/*")) },
                            onLoadCurrent = controller::loadCurrentConfFromNative,
                            onImport = {
                                keyboardController?.hide()
                                focusManager.clearFocus()
                                controller.importConfText(onConfImported)
                            },
                            onCopy = { controller.copyConfToClipboard(context, onMessage) },
                            onSave = { saveConfFileLauncher.launch("rclone.conf") }
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }

        if (form.showProviderPicker) {
            SearchableProviderPickerOverlay(
                selectedProviderId = form.schema?.providerId ?: form.selectedProviderId,
                onSelect = { chosen ->
                    controller.selectProvider(chosen.rcloneType, chosen.subProvider, resetAccountName = true)
                },
                onDismiss = { controller.setShowProviderPicker(false) }
            )
        }

        if (form.showOAuthHelper) {
            OAuthLoopbackWebViewOverlay(
                initialUrl = form.oauthUrlInput,
                onDismiss = controller::closeOAuthHelper,
                onCapturedCallback = controller::onCapturedOAuthCallback
            )
        }
    }
}

@Composable
private fun AccountSetupHeader(
    activeTab: AddAccountTab,
    onSelectTab: (AddAccountTab) -> Unit,
    onDismiss: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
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
                onClick = onDismiss,
                modifier = Modifier.testTag("fm_add_account_cancel")
            ) {
                Text("Cancel")
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("fm_add_account_close")
            ) {
                Icon(imageVector = Icons.Rounded.Close, contentDescription = "Close")
            }
        }

        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            SegmentedButton(
                selected = activeTab == AddAccountTab.CONFIGURE,
                onClick = { onSelectTab(AddAccountTab.CONFIGURE) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                modifier = Modifier.testTag("fm_tab_configure_account")
            ) {
                Text("Account Setup", maxLines = 1)
            }
            SegmentedButton(
                selected = activeTab == AddAccountTab.RCLONE_CONF,
                onClick = { onSelectTab(AddAccountTab.RCLONE_CONF) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                modifier = Modifier.testTag("fm_tab_rclone_conf")
            ) {
                Text("rclone.conf", maxLines = 1)
            }
        }

        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        )
    }
}

@Composable
private fun AccountConfigureSection(
    form: AccountSetupFormState,
    controller: AccountSetupController,
    onOpenUrlInBrowser: ((String) -> Unit)?,
    onAccountAdded: (String, String) -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    ProviderPickerBanner(
        providerId = form.schema?.providerId ?: form.selectedProviderId,
        displayName = form.schema?.displayName ?: form.selectedProviderId,
        subtitle = form.schema?.description?.takeIf { it.isNotBlank() }
            ?: form.schema?.categoryLabel
            ?: "Tap to choose any rclone provider",
        onClick = {
            keyboardController?.hide()
            focusManager.clearFocus()
            controller.setShowProviderPicker(true)
        }
    )

    if (form.isLoadingSchema && form.schema == null) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
        }
        return
    }

    val activeSchema = form.schema

    OutlinedTextField(
        value = form.accountName,
        onValueChange = controller::setAccountName,
        label = { Text("Account Name (e.g., gdrive_work, mega_2, r2_media)") },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("fm_add_account_name_input")
    )

    if (activeSchema != null && activeSchema.subProviders.isNotEmpty) {
        val subKey = if (activeSchema.rcloneType == "webdav") "vendor" else "provider"
        val currentSubVal = form.selectedSubProvider.ifBlank { form.fieldValues[subKey].orEmpty() }
        SubProviderSelector(
            isWebDav = activeSchema.rcloneType == "webdav",
            subProviders = activeSchema.subProviders,
            currentSubValue = currentSubVal,
            onSelectSubProvider = { value ->
                controller.selectProvider(activeSchema.rcloneType, value, resetAccountName = false)
            }
        )
    }

    form.activeConfigStep?.let { step ->
        OAuthStepCard(
            step = step,
            answer = form.stepAnswer,
            passwordVisible = form.stepAnswerPasswordVisible,
            isBusy = form.isBusy,
            onAnswerChange = controller::setStepAnswer,
            onTogglePassword = controller::toggleStepPasswordVisible,
            onOpenUrl = { url ->
                if (onOpenUrlInBrowser != null) {
                    onOpenUrlInBrowser(url)
                } else {
                    controller.openOAuthHelper(url)
                }
            },
            onOpenLoopbackHelper = { url -> controller.openOAuthHelper(url) },
            onPasteClipboard = {
                val clip = readClipboardText(context)
                if (clip.isNotBlank()) {
                    controller.setStepAnswer(clip)
                    controller.setInlineSuccess("Pasted response from clipboard.")
                }
            },
            onContinue = {
                keyboardController?.hide()
                focusManager.clearFocus()
                controller.submitConfigStep(step.state, form.stepAnswer.trim(), onAccountAdded)
            },
            onResetStep = controller::resetConfigStep
        )
    }

    if (form.isOAuthProvider && activeSchema != null) {
        OAuthTokenHelperCard(
            providerName = activeSchema.displayName,
            providerId = activeSchema.rcloneType,
            tokenValue = form.fieldValues["token"].orEmpty(),
            onTokenChanged = { controller.setFieldValue("token", it) },
            onOpenLoopbackWebView = {
                keyboardController?.hide()
                focusManager.clearFocus()
                controller.openOAuthHelper()
            },
            onPasteClipboard = {
                val clip = readClipboardText(context)
                if (clip.isNotBlank()) {
                    controller.setFieldValue("token", clip)
                    controller.setInlineSuccess("Pasted OAuth token from clipboard.")
                }
            }
        )
    }

    val hasTopSubDropdown = activeSchema?.subProviders?.isNotEmpty == true
    val isOAuth = form.isOAuthProvider
    val primaryFields = remember(activeSchema, isOAuth, hasTopSubDropdown) {
        activeSchema?.fields?.items.orEmpty().filter { f ->
            !f.isAdvanced &&
                !(isOAuth && f.name == "token") &&
                !(hasTopSubDropdown && (f.name == "provider" || f.name == "vendor"))
        }.toStableList()
    }
    val advancedFields = remember(activeSchema, isOAuth, hasTopSubDropdown) {
        activeSchema?.fields?.items.orEmpty().filter { f ->
            f.isAdvanced &&
                !(isOAuth && f.name == "token") &&
                !(hasTopSubDropdown && (f.name == "provider" || f.name == "vendor"))
        }.toStableList()
    }

    primaryFields.items.forEach { field ->
        DynamicOptionField(
            field = field,
            value = form.fieldValues[field.name].orEmpty(),
            passwordVisible = field.name in form.passwordVisible,
            onValueChange = { controller.setFieldValue(field.name, it) },
            onTogglePassword = { controller.togglePasswordVisible(field.name) }
        )
    }

    if (advancedFields.isNotEmpty) {
        TextButton(
            onClick = controller::toggleAdvanced,
            modifier = Modifier.testTag("fm_toggle_advanced_fields")
        ) {
            Icon(
                imageVector = if (form.showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = if (form.showAdvanced) {
                    "Hide Advanced Options (${advancedFields.size})"
                } else {
                    "Advanced Options (${advancedFields.size})"
                }
            )
        }

        AnimatedVisibility(visible = form.showAdvanced) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                advancedFields.items.forEach { field ->
                    DynamicOptionField(
                        field = field,
                        value = form.fieldValues[field.name].orEmpty(),
                        passwordVisible = field.name in form.passwordVisible,
                        onValueChange = { controller.setFieldValue(field.name, it) },
                        onTogglePassword = { controller.togglePasswordVisible(field.name) }
                    )
                }
            }
        }
    }

    InlineStatusBanners(error = form.inlineError, success = form.inlineSuccess)

    if (form.activeConfigStep == null) {
        Button(
            onClick = {
                keyboardController?.hide()
                focusManager.clearFocus()
                controller.submitConfigStep(stateToken = "", answer = "", onAccountAdded = onAccountAdded)
            },
            enabled = !form.isBusy && activeSchema != null,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("fm_save_account_button")
        ) {
            if (form.isBusy) {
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

@Composable
private fun ProviderPickerBanner(
    providerId: String,
    displayName: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("fm_add_account_provider_picker"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = providerDisplayIcon(providerId),
                contentDescription = null,
                tint = colors.onPrimaryContainer,
                modifier = Modifier.size(19.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(imageVector = Icons.Rounded.ExpandMore, contentDescription = "Choose cloud provider")
    }
}

@Composable
private fun SubProviderSelector(
    isWebDav: Boolean,
    subProviders: StableList<FmSubProviderOptionUi>,
    currentSubValue: String,
    onSelectSubProvider: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val currentSubLabel = remember(subProviders, currentSubValue) {
        subProviders.items
            .firstOrNull { it.value.equals(currentSubValue, ignoreCase = true) }
            ?.let { "${it.label} (${it.value})" }
            ?: currentSubValue.ifBlank { "Select vendor / sub-provider" }
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceContainerLow)
                .border(1.dp, colors.outline.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                .clickable { expanded = true }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("fm_sub_provider_picker"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isWebDav) "WebDAV Vendor" else "S3 / Sub-Provider",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary
                )
                Text(
                    text = currentSubLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(imageVector = Icons.Rounded.ArrowDropDown, contentDescription = "Choose sub-provider")
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 320.dp)
        ) {
            subProviders.items.forEach { sp ->
                val chosen = sp.value.equals(currentSubValue, ignoreCase = true)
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
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }
                    },
                    trailingIcon = if (chosen) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        expanded = false
                        onSelectSubProvider(sp.value)
                    }
                )
            }
        }
    }
}

@Composable
private fun OAuthStepCard(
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
    val colors = MaterialTheme.colorScheme
    val opt = step.option
    val promptText = opt?.help?.takeIf { it.isNotBlank() }
        ?: opt?.name?.takeIf { it.isNotBlank() }
        ?: "Complete step \"${step.state}\" to finish setup."
    val extractedUrl = remember(opt) {
        val hay = "${opt?.help.orEmpty()} ${opt?.defaultValue.orEmpty()}"
        OAUTH_URL_REGEX.find(hay)?.value.orEmpty()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.secondaryContainer.copy(alpha = 0.42f))
            .border(1.dp, colors.secondary.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(12.dp)
            .testTag("fm_config_step_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Security,
                contentDescription = null,
                tint = colors.secondary,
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
                    color = colors.onSurfaceVariant
                )
            }
            TextButton(onClick = onResetStep) { Text("Start Over") }
        }

        Text(text = promptText, style = MaterialTheme.typography.bodySmall, color = colors.onSurface)

        if (extractedUrl.isNotBlank()) {
            FilledTonalButton(
                onClick = { onOpenUrl(extractedUrl) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fm_step_open_browser")
            ) {
                Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Open Login in Built-in Browser", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onOpenLoopbackHelper(extractedUrl) },
                    modifier = Modifier.weight(1f).testTag("fm_step_loopback_helper")
                ) {
                    Text("Loopback Helper", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onPasteClipboard,
                    modifier = Modifier.weight(1f).testTag("fm_step_paste_token")
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Paste Token JSON", maxLines = 1)
                }
            }
        }

        val examples = opt?.examples ?: StableList()
        if (examples.isNotEmpty) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                examples.items.forEach { ex ->
                    val selected = answer == ex.value
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) colors.primaryContainer.copy(alpha = 0.55f) else colors.surface
                            )
                            .clickable { onAnswerChange(ex.value) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RadioButton(selected = selected, onClick = { onAnswerChange(ex.value) })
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
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        if (opt?.exclusive != true || examples.isEmpty) {
            OutlinedTextField(
                value = answer,
                onValueChange = onAnswerChange,
                label = { Text(opt?.name?.ifBlank { "Response" } ?: "Response / 2FA Code / Token") },
                singleLine = extractedUrl.isBlank(),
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
                                imageVector = if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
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
                    color = colors.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text("Continue Setup")
        }
    }
}

@Composable
private fun OAuthTokenHelperCard(
    providerName: String,
    providerId: String,
    tokenValue: String,
    onTokenChanged: (String) -> Unit,
    onOpenLoopbackWebView: () -> Unit,
    onPasteClipboard: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.primaryContainer.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Key,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = "OAuth2 Token ($providerName)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
        }

        Text(
            text = "Paste JSON from `rclone authorize \"$providerId\"` or use the built-in OAuth browser loopback helper (127.0.0.1:53682).",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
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

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = onPasteClipboard,
                modifier = Modifier.weight(1f).testTag("fm_oauth_paste_token")
            ) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Paste Token JSON", maxLines = 1)
            }
            OutlinedButton(
                onClick = onOpenLoopbackWebView,
                modifier = Modifier.weight(1f).testTag("fm_oauth_webview_helper")
            ) {
                Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("OAuth Browser", maxLines = 1)
            }
        }
    }
}

@Composable
private fun DynamicOptionField(
    field: FmSchemaFieldUi,
    value: String,
    passwordVisible: Boolean,
    onValueChange: (String) -> Unit,
    onTogglePassword: () -> Unit
) {
    val isBoolField = field.fieldType.equals("bool", ignoreCase = true) ||
        (field.examples.size == 2 &&
            field.examples.items.all {
                it.value.equals("true", ignoreCase = true) || it.value.equals("false", ignoreCase = true)
            }) ||
        field.defaultValue.equals("true", ignoreCase = true) ||
        field.defaultValue.equals("false", ignoreCase = true)

    if (isBoolField) {
        val checked = value.ifBlank { field.defaultValue }.equals("true", ignoreCase = true)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clickable { onValueChange(if (checked) "false" else "true") }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("fm_field_${field.name}"),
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
        return
    }

    var examplesExpanded by remember(field.name) { mutableStateOf(false) }
    val labelText = remember(field.label, field.name, field.isRequired) {
        val base = field.label.ifBlank { field.name }
        if (field.isRequired) "$base *" else base
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(labelText, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingText = if (field.help.isNotBlank()) {
                { Text(text = field.help, maxLines = 2, overflow = TextOverflow.Ellipsis) }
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
                                imageVector = if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "Toggle password visibility"
                            )
                        }
                    }
                }
                field.examples.isNotEmpty -> {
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

        if (field.examples.isNotEmpty) {
            DropdownMenu(
                expanded = examplesExpanded,
                onDismissRequest = { examplesExpanded = false },
                modifier = Modifier.heightIn(max = 280.dp)
            ) {
                field.examples.items.forEach { ex ->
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

@Composable
private fun RcloneConfImportSection(
    confText: String,
    isBusy: Boolean,
    error: String?,
    success: String?,
    onConfTextChange: (String) -> Unit,
    onPickFile: () -> Unit,
    onLoadCurrent: () -> Unit,
    onImport: () -> Unit,
    onCopy: () -> Unit,
    onSave: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            onClick = onPickFile,
            enabled = !isBusy,
            modifier = Modifier.weight(1f).testTag("fm_import_conf_file_button")
        ) {
            Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Pick .conf File", maxLines = 1)
        }
        OutlinedButton(
            onClick = onLoadCurrent,
            enabled = !isBusy,
            modifier = Modifier.weight(1f).testTag("fm_load_export_conf_button")
        ) {
            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Load Current", maxLines = 1)
        }
    }

    OutlinedTextField(
        value = confText,
        onValueChange = onConfTextChange,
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
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("fm_rclone_conf_input")
    )

    InlineStatusBanners(error = error, success = success)

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onImport,
            enabled = !isBusy,
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .testTag("fm_import_conf_submit")
        ) {
            Text("Import Remotes")
        }
        OutlinedButton(
            onClick = onCopy,
            enabled = !isBusy,
            modifier = Modifier.height(48.dp).testTag("fm_copy_conf_button")
        ) {
            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy rclone.conf", modifier = Modifier.size(18.dp))
        }
        OutlinedButton(
            onClick = onSave,
            enabled = !isBusy,
            modifier = Modifier.height(48.dp).testTag("fm_save_conf_button")
        ) {
            Icon(Icons.Rounded.Save, contentDescription = "Save rclone.conf file", modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun SearchableProviderPickerOverlay(
    selectedProviderId: String,
    onSelect: (FmCatalogProviderUi) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var providers by remember { mutableStateOf<StableList<FmCatalogProviderUi>>(StableList()) }

    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(120L)
        val q = query
        val parsed = withContext(Dispatchers.IO) {
            val raw = NativeBridge.fmGetProvidersCatalogJson(q, "")
            withContext(Dispatchers.Default) {
                parseFmCatalogProviders(raw).items.filterNot { it.isLocal }.toStableList()
            }
        }
        providers = parsed
    }

    val colors = MaterialTheme.colorScheme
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surface)
                .padding(14.dp)
                .testTag("fm_dialog_provider_picker_overlay")
        ) {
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

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                items(
                    items = providers.items,
                    key = { it.key },
                    contentType = { "picker_provider_row" }
                ) { p ->
                    val active = p.id.equals(selectedProviderId, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clickable { onSelect(p) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(
                                    if (active) colors.primaryContainer else colors.surfaceContainerHigh
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = p.monogram,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = p.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = p.subtitle,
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

@Composable
private fun InlineStatusBanners(
    error: String?,
    success: String?
) {
    if (!error.isNullOrBlank()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(10.dp)
        ) {
            Text(
                text = error,
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
    if (!success.isNullOrBlank()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.tertiaryContainer)
                .padding(10.dp),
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
                                        if ((host == "127.0.0.1" || host == "localhost") && uri.port == 53682) {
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

private fun readClipboardText(context: Context): String {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    return cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
}

private fun defaultAccountNameFor(providerId: String, subProvider: String): String {
    val rawBase = subProvider.ifBlank { providerId.substringBefore(':') }
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifBlank { "cloud" }
    return "${rawBase}_1"
}
