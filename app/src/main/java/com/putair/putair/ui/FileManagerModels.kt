package com.putair.putair.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Immutable
data class FmProviderFieldUi(
    val name: String,
    val label: String,
    val help: String,
    val required: Boolean,
    val isPassword: Boolean,
    val defaultValue: String,
    val advanced: Boolean
)

@Immutable
data class FmProviderUi(
    val id: String,
    val name: String,
    val description: String,
    val authType: String,
    val fields: List<FmProviderFieldUi>
)

@Immutable
data class FmAccountUi(
    val name: String,
    val providerType: String,
    val rootPath: String
)

@Immutable
data class FmFileEntryUi(
    val name: String,
    val path: String,
    val size: Long,
    val modTimeMs: Long,
    val isDir: Boolean,
    val mime: String,
    val readable: Boolean,
    val writable: Boolean,
    val id: String
)

@Immutable
data class FmQuotaUi(
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val trashedBytes: Long = 0L,
    val available: Boolean = false
)

@Immutable
data class FmPrefsUi(
    val viewLayout: String = "detailed_list",
    val sortField: String = "name",
    val sortAsc: Boolean = true,
    val foldersFirst: Boolean = true,
    val showHidden: Boolean = false,
    val lastProviderType: String = "local",
    val lastAccountName: String = "device",
    val updatedAtMs: Long = 0L
)

@Immutable
data class FmWindowUi(
    val windowId: String,
    val providerType: String,
    val accountName: String,
    val currentPath: String,
    val backStackSize: Int,
    val entries: List<FmFileEntryUi>,
    val quota: FmQuotaUi,
    val searchQuery: String,
    val isLoading: Boolean,
    val needsAccountSetup: Boolean,
    val errorMessage: String
)

@Immutable
data class FmTransferUi(
    val id: String,
    val jobId: Long,
    val operation: String,
    val srcProviderType: String,
    val srcAccount: String,
    val srcPath: String,
    val dstProviderType: String,
    val dstAccount: String,
    val dstPath: String,
    val displayName: String,
    val isDir: Boolean,
    val status: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val etaSeconds: Long,
    val errorMessage: String
)

@Immutable
data class FmCatalogProviderUi(
    val id: String,
    val rcloneType: String,
    val subProvider: String,
    val displayName: String,
    val description: String,
    val category: String,
    val categoryLabel: String,
    val authKind: String,
    val authType: String,
    val accountCount: Int,
    val rcloneReady: Boolean
)

@Immutable
data class FmSubProviderOptionUi(
    val value: String,
    val label: String
)

@Immutable
data class FmSchemaFieldExampleUi(
    val value: String,
    val help: String,
    val provider: String = ""
)

@Immutable
data class FmSchemaFieldUi(
    val name: String,
    val label: String,
    val help: String,
    val defaultValue: String,
    val isRequired: Boolean,
    val isPassword: Boolean,
    val isAdvanced: Boolean,
    val fieldType: String,
    val providerFilter: String,
    val examples: List<FmSchemaFieldExampleUi>
)

@Immutable
data class FmProviderSchemaUi(
    val providerId: String,
    val rcloneType: String,
    val subProvider: String,
    val displayName: String,
    val description: String,
    val category: String,
    val categoryLabel: String,
    val authKind: String,
    val authType: String,
    val rcloneReady: Boolean,
    val fromLiveSchema: Boolean,
    val subProviders: List<FmSubProviderOptionUi>,
    val fields: List<FmSchemaFieldUi>
)

@Immutable
data class FmConfigStepOptionUi(
    val name: String,
    val help: String,
    val defaultValue: String,
    val isRequired: Boolean,
    val isPassword: Boolean,
    val exclusive: Boolean,
    val examples: List<FmSchemaFieldExampleUi>
)

@Immutable
data class FmConfigStepResultUi(
    val ok: Boolean = false,
    val done: Boolean = false,
    val state: String = "",
    val error: String = "",
    val option: FmConfigStepOptionUi? = null,
    val accountName: String = "",
    val providerType: String = "",
    val rcloneType: String = "",
    val subProvider: String = ""
)

@Immutable
data class FmStateSnapshot(
    val rcloneAvailable: Boolean = false,
    val providerCount: Int = 0,
    val activeProviderId: String = "local",
    val activeProviderDisplayName: String = "",
    val activeRcloneType: String = "local",
    val activeSubProvider: String = "",
    val prefs: FmPrefsUi = FmPrefsUi(),
    val providers: List<FmProviderUi> = emptyList(),
    val allAccounts: List<FmAccountUi> = emptyList(),
    val accountsForActiveProvider: List<FmAccountUi> = emptyList(),
    val activeWindowId: String = "",
    val windows: List<FmWindowUi> = emptyList(),
    val entries: List<FmFileEntryUi> = emptyList(),
    val quota: FmQuotaUi = FmQuotaUi(),
    val activeTransfers: List<FmTransferUi> = emptyList(),
    val activeTransferCount: Int = 0
) {
    val activeWindow: FmWindowUi?
        get() = windows.firstOrNull { it.windowId == activeWindowId } ?: windows.firstOrNull()
}

@Immutable
data class FmClipboardSelection(
    val mode: String, // "copy" | "move"
    val srcRemote: String,
    val srcProviderType: String,
    val items: List<FmFileEntryUi>
)

@Immutable
data class FmStagedFile(
    val localPath: String,
    val displayName: String,
    val size: Long
)

/**
 * Pure deserialization of the Rust `putair_fm_get_state_json()` snapshot.
 * Performs ZERO sorting, ZERO filtering, and ZERO business logic in Kotlin.
 */
fun parseFmStateSnapshot(rawJson: String): FmStateSnapshot {
    if (rawJson.isBlank()) return FmStateSnapshot()
    return runCatching {
        val root = JSONObject(rawJson)
        val rcloneAvailable = root.optBoolean("rcloneAvailable", false)
        val activeProviderId = root.optString("activeProviderId", "")
        val activeProviderDisplayName = root.optString("activeProviderDisplayName", "")
        val activeRcloneType = root.optString("activeRcloneType", "")
        val activeSubProvider = root.optString("activeSubProvider", "")
        val prefsObj = root.optJSONObject("prefs")
        val prefs = if (prefsObj != null) {
            FmPrefsUi(
                viewLayout = prefsObj.optString("viewLayout", "detailed_list"),
                sortField = prefsObj.optString("sortField", "name"),
                sortAsc = prefsObj.optBoolean("sortAsc", true),
                foldersFirst = prefsObj.optBoolean("foldersFirst", true),
                showHidden = prefsObj.optBoolean("showHidden", false),
                lastProviderType = prefsObj.optString("lastProviderType", "local"),
                lastAccountName = prefsObj.optString("lastAccountName", "device"),
                updatedAtMs = prefsObj.optLong("updatedAtMs", 0L)
            )
        } else {
            FmPrefsUi()
        }

        val providers = parseProvidersArray(root.optJSONArray("providers"))
        val providerCount = root.optInt("providerCount", providers.size).coerceAtLeast(providers.size)
        val allAccounts = parseAccountsArray(
            root.optJSONArray("allAccounts") ?: root.optJSONArray("accounts")
        )
        val activeProviderAccounts = parseAccountsArray(
            root.optJSONArray("accountsForActiveProvider")
                ?: root.optJSONArray("activeProviderAccounts")
        )
        val activeWindowId = root.optString("activeWindowId", "")
        val windows = parseWindowsArray(root.optJSONArray("windows"))
        val topEntries = parseEntriesArray(root.optJSONArray("entries"))
        val topQuota = parseQuotaObject(root.optJSONObject("quota"))
        val activeTransfers = parseTransfersArray(root.optJSONArray("activeTransfers"))
        val activeTransferCount = root.optInt("activeTransferCount", activeTransfers.size)

        FmStateSnapshot(
            rcloneAvailable = rcloneAvailable,
            providerCount = providerCount,
            activeProviderId = activeProviderId.ifBlank { prefs.lastProviderType },
            activeProviderDisplayName = activeProviderDisplayName,
            activeRcloneType = activeRcloneType.ifBlank { activeProviderId.substringBefore(':').ifBlank { prefs.lastProviderType } },
            activeSubProvider = activeSubProvider,
            prefs = prefs,
            providers = providers,
            allAccounts = allAccounts,
            accountsForActiveProvider = activeProviderAccounts,
            activeWindowId = activeWindowId,
            windows = windows,
            entries = topEntries,
            quota = topQuota,
            activeTransfers = activeTransfers,
            activeTransferCount = activeTransferCount
        )
    }.getOrDefault(FmStateSnapshot())
}

/**
 * Pure deserialization of Rust `putair_fm_get_providers_catalog_json(searchQuery, category)`.
 * Preserves Rust's exact pre-sorted order with zero Kotlin filtering or sorting.
 */
fun parseFmCatalogProviders(rawJson: String): List<FmCatalogProviderUi> {
    if (rawJson.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(rawJson)
        val out = ArrayList<FmCatalogProviderUi>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            if (id.isBlank()) continue
            val category = obj.optString("category", "")
            val authKind = obj.optString("authKind", "credentials")
            val rcloneType = obj.optString("rcloneType", "").ifBlank { id.substringBefore(':') }
            val authType = obj.optString("authType", "").ifBlank {
                when (authKind) {
                    "local" -> "local"
                    "oauth2" -> "oauth"
                    "s3" -> "s3"
                    "protocol" -> "webdav"
                    else -> "credentials"
                }
            }
            val categoryLabel = obj.optString("categoryLabel", "").ifBlank {
                when (category) {
                    "cloud_drives" -> "Cloud Drives"
                    "object_storage" -> "Object Storage & S3"
                    "protocols" -> "Protocols & Self-Hosted"
                    "file_hosts" -> "File Hosts & Media"
                    "virtual" -> "Virtual & Encrypted"
                    else -> ""
                }
            }
            out.add(
                FmCatalogProviderUi(
                    id = id,
                    rcloneType = rcloneType,
                    subProvider = obj.optString("subProvider", ""),
                    displayName = obj.optString("displayName", obj.optString("name", id)),
                    description = obj.optString("description", ""),
                    category = category,
                    categoryLabel = categoryLabel,
                    authKind = authKind,
                    authType = authType,
                    accountCount = obj.optInt("accountCount", 0).coerceAtLeast(0),
                    rcloneReady = obj.optBoolean("rcloneReady", true)
                )
            )
        }
        out
    }.getOrDefault(emptyList())
}

/**
 * Pure deserialization of Rust `putair_fm_get_provider_schema_json(providerId, subProvider)`.
 */
fun parseFmProviderSchema(rawJson: String): FmProviderSchemaUi? {
    if (rawJson.isBlank()) return null
    return runCatching {
        val obj = JSONObject(rawJson)
        val providerId = obj.optString("providerId", "")
        val rcloneType = obj.optString("rcloneType", providerId.substringBefore(':'))
        if (providerId.isBlank() && rcloneType.isBlank()) return@runCatching null

        val subArr = obj.optJSONArray("subProviders")
        val subProviders = ArrayList<FmSubProviderOptionUi>(subArr?.length() ?: 0)
        if (subArr != null) {
            for (i in 0 until subArr.length()) {
                val item = subArr.optJSONObject(i) ?: continue
                val value = item.optString("value", "")
                if (value.isNotBlank()) {
                    subProviders.add(
                        FmSubProviderOptionUi(
                            value = value,
                            label = item.optString("label", value).ifBlank { value }
                        )
                    )
                }
            }
        }

        val fieldsArr = obj.optJSONArray("fields")
        val fields = ArrayList<FmSchemaFieldUi>(fieldsArr?.length() ?: 0)
        if (fieldsArr != null) {
            for (i in 0 until fieldsArr.length()) {
                val f = fieldsArr.optJSONObject(i) ?: continue
                val fName = f.optString("name", "")
                if (fName.isBlank()) continue
                val exArr = f.optJSONArray("examples")
                val examples = ArrayList<FmSchemaFieldExampleUi>(exArr?.length() ?: 0)
                if (exArr != null) {
                    for (j in 0 until exArr.length()) {
                        val ex = exArr.optJSONObject(j) ?: continue
                        val exVal = ex.optString("value", "")
                        if (exVal.isNotEmpty() || ex.optString("help", "").isNotEmpty()) {
                            examples.add(
                                FmSchemaFieldExampleUi(
                                    value = exVal,
                                    help = ex.optString("help", ""),
                                    provider = ex.optString("provider", "")
                                )
                            )
                        }
                    }
                }
                fields.add(
                    FmSchemaFieldUi(
                        name = fName,
                        label = f.optString("label", fName).ifBlank { fName },
                        help = f.optString("help", ""),
                        defaultValue = f.optString("defaultValue", ""),
                        isRequired = f.optBoolean("isRequired", f.optBoolean("required", false)),
                        isPassword = f.optBoolean("isPassword", false),
                        isAdvanced = f.optBoolean("isAdvanced", f.optBoolean("advanced", false)),
                        fieldType = f.optString("fieldType", "string"),
                        providerFilter = f.optString("providerFilter", ""),
                        examples = examples
                    )
                )
            }
        }

        FmProviderSchemaUi(
            providerId = providerId.ifBlank { rcloneType },
            rcloneType = rcloneType,
            subProvider = obj.optString("subProvider", ""),
            displayName = obj.optString("displayName", rcloneType),
            description = obj.optString("description", ""),
            category = obj.optString("category", ""),
            categoryLabel = obj.optString("categoryLabel", ""),
            authKind = obj.optString("authKind", "credentials"),
            authType = obj.optString("authType", "credentials"),
            rcloneReady = obj.optBoolean("rcloneReady", true),
            fromLiveSchema = obj.optBoolean("fromLiveSchema", false),
            subProviders = subProviders,
            fields = fields
        )
    }.getOrNull()
}

/**
 * Pure deserialization of Rust `putair_fm_config_step(...)`.
 */
fun parseFmConfigStepResult(rawJson: String): FmConfigStepResultUi {
    if (rawJson.isBlank()) {
        return FmConfigStepResultUi(ok = false, done = false, error = "Empty response from native engine")
    }
    return runCatching {
        val obj = JSONObject(rawJson)
        val optObj = obj.optJSONObject("option")
        val option = if (optObj != null) {
            val exArr = optObj.optJSONArray("examples")
            val examples = ArrayList<FmSchemaFieldExampleUi>(exArr?.length() ?: 0)
            if (exArr != null) {
                for (i in 0 until exArr.length()) {
                    val ex = exArr.optJSONObject(i) ?: continue
                    examples.add(
                        FmSchemaFieldExampleUi(
                            value = ex.optString("value", ""),
                            help = ex.optString("help", "")
                        )
                    )
                }
            }
            FmConfigStepOptionUi(
                name = optObj.optString("name", ""),
                help = optObj.optString("help", ""),
                defaultValue = optObj.optString("defaultValue", ""),
                isRequired = optObj.optBoolean("isRequired", false),
                isPassword = optObj.optBoolean("isPassword", false),
                exclusive = optObj.optBoolean("exclusive", false),
                examples = examples
            )
        } else {
            null
        }
        FmConfigStepResultUi(
            ok = obj.optBoolean("ok", false),
            done = obj.optBoolean("done", false),
            state = obj.optString("state", ""),
            error = obj.optString("error", ""),
            option = option,
            accountName = obj.optString("accountName", ""),
            providerType = obj.optString("providerType", ""),
            rcloneType = obj.optString("rcloneType", ""),
            subProvider = obj.optString("subProvider", "")
        )
    }.getOrElse {
        FmConfigStepResultUi(ok = false, done = false, error = "Invalid response from native engine")
    }
}

private fun parseProvidersArray(arr: JSONArray?): List<FmProviderUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<FmProviderUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val fieldsArr = obj.optJSONArray("fields")
        val fields = ArrayList<FmProviderFieldUi>(fieldsArr?.length() ?: 0)
        if (fieldsArr != null) {
            for (j in 0 until fieldsArr.length()) {
                val f = fieldsArr.optJSONObject(j) ?: continue
                fields.add(
                    FmProviderFieldUi(
                        name = f.optString("name", ""),
                        label = f.optString("label", f.optString("name", "")),
                        help = f.optString("help", ""),
                        required = f.optBoolean("required", false),
                        isPassword = f.optBoolean("isPassword", false),
                        defaultValue = f.optString("defaultValue", ""),
                        advanced = f.optBoolean("advanced", false)
                    )
                )
            }
        }
        out.add(
            FmProviderUi(
                id = obj.optString("id", ""),
                name = obj.optString("name", obj.optString("id", "")),
                description = obj.optString("description", ""),
                authType = obj.optString("authType", "credentials"),
                fields = fields
            )
        )
    }
    return out
}

private fun parseAccountsArray(arr: JSONArray?): List<FmAccountUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<FmAccountUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            FmAccountUi(
                name = obj.optString("name", ""),
                providerType = obj.optString("providerType", ""),
                rootPath = obj.optString("rootPath", "")
            )
        )
    }
    return out
}

private fun parseEntriesArray(arr: JSONArray?): List<FmFileEntryUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<FmFileEntryUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            FmFileEntryUi(
                name = obj.optString("name", ""),
                path = obj.optString("path", ""),
                size = obj.optLong("size", 0L),
                modTimeMs = obj.optLong("modTimeMs", 0L),
                isDir = obj.optBoolean("isDir", false),
                mime = obj.optString("mime", ""),
                readable = obj.optBoolean("readable", true),
                writable = obj.optBoolean("writable", true),
                id = obj.optString("id", "")
            )
        )
    }
    return out
}

private fun parseQuotaObject(obj: JSONObject?): FmQuotaUi {
    if (obj == null) return FmQuotaUi()
    return FmQuotaUi(
        totalBytes = obj.optLong("totalBytes", 0L),
        usedBytes = obj.optLong("usedBytes", 0L),
        freeBytes = obj.optLong("freeBytes", 0L),
        trashedBytes = obj.optLong("trashedBytes", 0L),
        available = obj.optBoolean("available", false)
    )
}

private fun parseWindowsArray(arr: JSONArray?): List<FmWindowUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<FmWindowUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val backStack = obj.optJSONArray("backStack")
        out.add(
            FmWindowUi(
                windowId = obj.optString("windowId", ""),
                providerType = obj.optString("providerType", "local"),
                accountName = obj.optString("accountName", "device"),
                currentPath = obj.optString("currentPath", ""),
                backStackSize = backStack?.length() ?: 0,
                entries = parseEntriesArray(obj.optJSONArray("entries")),
                quota = parseQuotaObject(obj.optJSONObject("quota")),
                searchQuery = obj.optString("searchQuery", ""),
                isLoading = obj.optBoolean("isLoading", false),
                needsAccountSetup = obj.optBoolean("needsAccountSetup", false),
                errorMessage = obj.optString("errorMessage", "")
            )
        )
    }
    return out
}

private fun parseTransfersArray(arr: JSONArray?): List<FmTransferUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<FmTransferUi>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        out.add(
            FmTransferUi(
                id = obj.optString("id", ""),
                jobId = obj.optLong("jobId", 0L),
                operation = obj.optString("operation", "copy"),
                srcProviderType = obj.optString("srcProviderType", ""),
                srcAccount = obj.optString("srcAccount", ""),
                srcPath = obj.optString("srcPath", ""),
                dstProviderType = obj.optString("dstProviderType", ""),
                dstAccount = obj.optString("dstAccount", ""),
                dstPath = obj.optString("dstPath", ""),
                displayName = obj.optString("displayName", ""),
                isDir = obj.optBoolean("isDir", false),
                status = obj.optString("status", "ACTIVE"),
                bytesTransferred = obj.optLong("bytesTransferred", 0L),
                totalBytes = obj.optLong("totalBytes", 0L),
                speedBps = obj.optLong("speedBps", 0L),
                etaSeconds = obj.optLong("etaSeconds", 0L),
                errorMessage = obj.optString("errorMessage", "")
            )
        )
    }
    return out
}

fun buildEntriesTransferJson(items: List<FmFileEntryUi>): String {
    val arr = JSONArray()
    items.forEach { item ->
        arr.put(
            JSONObject()
                .put("path", item.path)
                .put("name", item.name)
                .put("isDir", item.isDir)
                .put("size", item.size)
        )
    }
    return arr.toString()
}

fun buildStagedFilesTransferJson(files: List<FmStagedFile>): String {
    val arr = JSONArray()
    files.forEach { f ->
        arr.put(
            JSONObject()
                .put("path", f.localPath)
                .put("name", f.displayName)
                .put("isDir", false)
                .put("size", f.size)
        )
    }
    return arr.toString()
}

fun formatFmBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIdx = 0
    while (value >= 1024.0 && unitIdx < units.lastIndex) {
        value /= 1024.0
        unitIdx++
    }
    return if (unitIdx == 0) {
        "$bytes B"
    } else if (value >= 100.0) {
        String.format(Locale.US, "%.0f %s", value, units[unitIdx])
    } else {
        String.format(Locale.US, "%.1f %s", value, units[unitIdx])
    }
}

fun formatFmSpeed(speedBps: Long): String {
    if (speedBps <= 0L) return "0 B/s"
    return "${formatFmBytes(speedBps)}/s"
}

fun formatFmEta(etaSeconds: Long): String {
    if (etaSeconds <= 0L) return ""
    val h = etaSeconds / 3600L
    val m = (etaSeconds % 3600L) / 60L
    val s = etaSeconds % 60L
    return when {
        h > 0L -> "${h}h ${m}m"
        m > 0L -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

fun formatFmDate(modTimeMs: Long): String {
    if (modTimeMs <= 0L) return "—"
    return runCatching {
        SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(modTimeMs))
    }.getOrDefault("—")
}

fun providerDisplayIcon(providerType: String): ImageVector {
    val base = providerType.substringBefore(':').lowercase(Locale.US)
    return when (base) {
        "local" -> Icons.Rounded.PhoneAndroid
        "s3", "b2", "storj", "googlecloudstorage", "gcs", "azureblob", "azurefiles",
        "oracleobjectstorage", "swift", "qingstor", "netstorage", "ulozto", "doi" -> Icons.Rounded.Storage
        "sftp", "ftp", "smb", "webdav", "http", "hdfs", "nfs", "sia", "tardigrade" -> Icons.Rounded.Dns
        "protondrive", "mega", "crypt", "filen", "internxt", "hasher", "archive" -> Icons.Rounded.Security
        else -> Icons.Rounded.Cloud
    }
}

fun fileEntryDisplayIcon(entry: FmFileEntryUi): ImageVector {
    if (entry.isDir) return Icons.Rounded.Folder
    val mime = entry.mime.lowercase(Locale.US)
    val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.US)
    return when {
        mime.startsWith("image/") || ext in setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "svg") ->
            Icons.Rounded.Image
        mime.startsWith("video/") || ext in setOf("mp4", "mkv", "mov", "webm", "avi", "m4v") ->
            Icons.Rounded.VideoFile
        mime.startsWith("audio/") || ext in setOf("mp3", "flac", "wav", "ogg", "m4a", "opus") ->
            Icons.Rounded.AudioFile
        mime == "application/pdf" || ext == "pdf" ->
            Icons.Rounded.PictureAsPdf
        ext in setOf("zip", "tar", "gz", "7z", "rar", "xz", "zst", "apk") ->
            Icons.Rounded.Archive
        ext in setOf("kt", "rs", "cpp", "hpp", "c", "h", "json", "xml", "yaml", "yml", "toml", "sh", "py", "js", "ts", "html", "css", "md") ->
            Icons.Rounded.Code
        mime.startsWith("text/") || ext in setOf("txt", "doc", "docx", "csv", "log", "conf") ->
            Icons.Rounded.Description
        else -> Icons.Rounded.InsertDriveFile
    }
}

/**
 * Minimal Android OS Storage / SAF framework glue.
 * All file listing, sorting, and rclone execution stay in Rust/C++20.
 */
object FileManagerStorageGlue {

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun buildAllFilesAccessIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun defaultDownloadDirPath(context: Context): String {
        val publicDir = File("/storage/emulated/0/Download/PutInAir")
        if (hasAllFilesAccess()) {
            runCatching { publicDir.mkdirs() }
            if (publicDir.exists() && publicDir.canWrite()) {
                return publicDir.absolutePath
            }
        }
        val appExternal = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (appExternal != null) {
            val dir = File(appExternal, "PutInAir").apply { mkdirs() }
            return dir.absolutePath
        }
        return File(context.filesDir, "downloads").apply { mkdirs() }.absolutePath
    }

    /**
     * Resolves a SAF OpenDocumentTree URI on primary external storage into a POSIX path
     * for Rust/rclone downloads when possible; falls back to [defaultDownloadDirPath].
     */
    fun resolveDocumentTreePath(context: Context, treeUri: Uri): String {
        val resolved = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val split = docId.split(":")
            if (split.size >= 2 && split[0].equals("primary", ignoreCase = true)) {
                val rel = split[1].trim('/')
                val target = if (rel.isEmpty()) {
                    "/storage/emulated/0"
                } else {
                    "/storage/emulated/0/$rel"
                }
                val f = File(target)
                if (f.exists() && f.canWrite()) target else null
            } else {
                null
            }
        }.getOrNull()
        return resolved ?: defaultDownloadDirPath(context)
    }

    /**
     * Copies SAF-selected URIs to an isolated app-cache staging directory on Dispatchers.IO
     * so Rust/rclone can stream them reliably to any cloud remote.
     */
    fun stageSafUrisForUpload(context: Context, uris: List<Uri>): List<FmStagedFile> {
        if (uris.isEmpty()) return emptyList()
        val stagingRoot = File(context.cacheDir, "fm_upload_staging").apply { mkdirs() }
        val batchDir = File(stagingRoot, "batch_${System.currentTimeMillis()}").apply { mkdirs() }
        val resolver = context.contentResolver
        val out = ArrayList<FmStagedFile>(uris.size)

        uris.forEachIndexed { idx, uri ->
            val displayName = queryDisplayName(context, uri) ?: "upload_${idx + 1}.bin"
            val safeName = displayName.replace(Regex("[/\\\\:*?\"<>|]"), "_").ifBlank {
                "upload_${idx + 1}.bin"
            }
            val dest = File(batchDir, safeName)
            val copiedBytes = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                } ?: -1L
            }.getOrDefault(-1L)

            if (copiedBytes >= 0L && dest.exists()) {
                out.add(
                    FmStagedFile(
                        localPath = dest.absolutePath,
                        displayName = safeName,
                        size = dest.length()
                    )
                )
            }
        }
        return out
    }

    fun readTextFromUri(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    fun writeTextToUri(context: Context, uri: Uri, content: String): Boolean {
        return runCatching {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(content)
            } != null
        }.getOrDefault(false)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
