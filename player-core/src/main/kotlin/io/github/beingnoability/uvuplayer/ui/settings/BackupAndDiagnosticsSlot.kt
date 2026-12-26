package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.backup.CorruptedBackupArchiveException
import io.github.beingnoability.uvuplayer.backup.InvalidBackupPassphraseException
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfig
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfigRepositoryProvider
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeSyncEndpoints
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.findActivity
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.platform.DiagnosticsBundleBuilder
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_SAF_IMPORT_BYTES = 16 * 1024 * 1024

private enum class ActiveBackupOp {
    EXPORT,
    IMPORT,
    DIAGNOSTICS,
}

private sealed interface BackupImportOutcome {
    data object Completed : BackupImportOutcome
    data class WrongPassphrase(val errorRes: Int) : BackupImportOutcome
}

/**
 * 统一备份/恢复与脱敏诊断入口（挂载于「存储、诊断与关于」）：
 * - 手机端：SAF 一键口令加密导出/导入 `.uvubak` + `FileProvider` 一键分享脱敏诊断 `.zip`；
 * - Android TV：三合一临时局域网扫码桥（推送 NAS 配置 / 备份恢复 / 日志下载，0 遥控器输密码）。
 */
@Composable
fun BackupAndDiagnosticsSlot(
    isTv: Boolean,
    buildInfo: AppBuildInfo = AppBuildInfo(),
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supportsSaf = remember(context) { hasOpenDocumentHandler(context) }

    var showTvBridge by remember { mutableStateOf(false) }
    var showWebDavSync by remember { mutableStateOf(false) }
    var syncConfigRefreshNonce by remember { mutableIntStateOf(0) }
    var syncConfigSummary by remember { mutableStateOf(WebDavSyncConfig()) }
    var readOnlyMediaBaseUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var showExportDialog by remember { mutableStateOf(false) }

    LaunchedEffect(context, syncConfigRefreshNonce) {
        syncConfigSummary = runSuspendCatching {
            WebDavSyncConfigRepositoryProvider.get(context).load()
        }.getOrDefault(WebDavSyncConfig())
    }

    LaunchedEffect(context, showWebDavSync) {
        if (showWebDavSync) {
            readOnlyMediaBaseUrls = runSuspendCatching {
                WebDavConnectionRepositoryProvider.get(context).loadAll().map { it.baseUrl }
            }.getOrDefault(emptyList())
        }
    }
    var pendingExportPassphrase by remember { mutableStateOf("") }
    var pendingExportIncludeSecrets by remember { mutableStateOf(true) }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var importErrorRes by remember { mutableStateOf<Int?>(null) }
    var activeOp by remember { mutableStateOf<ActiveBackupOp?>(null) }

    val createBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        val pass = pendingExportPassphrase
        val incSec = pendingExportIncludeSecrets
        pendingExportPassphrase = ""
        if (uri == null || pass.length < minBackupPassphraseLength(incSec)) return@rememberLauncherForActivityResult
        scope.launch {
            activeOp = ActiveBackupOp.EXPORT
            try {
                executeBackupExport(context, uri, pass, incSec, showMessage)
            } finally {
                activeOp = null
            }
        }
    }

    val openBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            activeOp = ActiveBackupOp.IMPORT
            try {
                readSafBackupOrShowError(context, uri, showMessage)?.let { bytes ->
                    importErrorRes = null
                    pendingImportBytes = bytes
                }
            } finally {
                activeOp = null
            }
        }
    }

    fun showNoSafMessage() {
        showMessage(
            context.localizedStringOrFallback(R.string.ui_backup_err_no_saf, "No system file picker available"),
        )
    }

    val launchSafOpen: () -> Unit = {
        if (!supportsSaf) showNoSafMessage() else runCatching { openBackupLauncher.launch(arrayOf("*/*")) }.onFailure { showNoSafMessage() }
    }
    val launchDiagnostics: () -> Unit = {
        scope.launch {
            activeOp = ActiveBackupOp.DIAGNOSTICS
            try {
                shareDiagnosticsBundle(context, buildInfo, showMessage)
            } finally {
                activeOp = null
            }
        }
    }

    BackupAndSyncRows(
        isTv = isTv,
        activeOp = activeOp,
        syncConfigSummary = syncConfigSummary,
        onTvBridgeClick = { showTvBridge = true },
        onWebDavSyncClick = { if (activeOp == null) showWebDavSync = true },
        onExportClick = {
            if (activeOp == null) {
                if (!supportsSaf) showNoSafMessage() else showExportDialog = true
            }
        },
        onImportClick = { if (activeOp == null) launchSafOpen() },
        onDiagnosticsClick = { if (activeOp == null) launchDiagnostics() },
    )

    BackupAndBridgeDialogsHost(
        isTv = isTv,
        showExportDialog = showExportDialog,
        pendingImportBytes = pendingImportBytes,
        importErrorRes = importErrorRes,
        showTvBridge = showTvBridge,
        showWebDavSync = showWebDavSync,
        readOnlyMediaBaseUrls = readOnlyMediaBaseUrls,
        activeOp = activeOp,
        buildInfo = buildInfo,
        callbacks = BackupDialogCallbacks(
            onDismissExport = { showExportDialog = false },
            onConfirmExport = { passphrase, includeSecrets ->
                showExportDialog = false
                pendingExportPassphrase = passphrase
                pendingExportIncludeSecrets = includeSecrets
                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                runCatching { createBackupLauncher.launch("uvu-backup-$stamp.uvubak") }.onFailure {
                    pendingExportPassphrase = ""
                    showNoSafMessage()
                }
            },
            onClearImportError = { importErrorRes = null },
            onDismissImport = {
                importErrorRes = null
                pendingImportBytes = null
            },
            onConfirmImport = { bytes, passphrase, restoreSecrets ->
                if (activeOp != null) return@BackupDialogCallbacks
                importErrorRes = null
                scope.launch {
                    activeOp = ActiveBackupOp.IMPORT
                    try {
                        when (val outcome = executeBackupImport(context, bytes, passphrase, restoreSecrets, showMessage)) {
                            BackupImportOutcome.Completed -> pendingImportBytes = null
                            is BackupImportOutcome.WrongPassphrase -> importErrorRes = outcome.errorRes
                        }
                    } finally {
                        activeOp = null
                    }
                }
            },
            onDismissTvBridge = { showTvBridge = false },
            onOpenTvBridgeFromSync = { showWebDavSync = false; showTvBridge = true },
            onDismissWebDavSync = { showWebDavSync = false },
            onSyncConfigChanged = { syncConfigRefreshNonce++ },
            showMessage = showMessage,
        ),
    )
}

private data class BackupDialogCallbacks(
    val onDismissExport: () -> Unit,
    val onConfirmExport: (passphrase: String, includeSecrets: Boolean) -> Unit,
    val onClearImportError: () -> Unit,
    val onDismissImport: () -> Unit,
    val onConfirmImport: (bytes: ByteArray, passphrase: String, restoreSecrets: Boolean) -> Unit,
    val onDismissTvBridge: () -> Unit,
    val onOpenTvBridgeFromSync: () -> Unit,
    val onDismissWebDavSync: () -> Unit,
    val onSyncConfigChanged: () -> Unit,
    val showMessage: (String) -> Unit,
)

@Composable
private fun BackupAndBridgeDialogsHost(
    isTv: Boolean,
    showExportDialog: Boolean,
    pendingImportBytes: ByteArray?,
    importErrorRes: Int?,
    showTvBridge: Boolean,
    showWebDavSync: Boolean,
    readOnlyMediaBaseUrls: List<String>,
    activeOp: ActiveBackupOp?,
    buildInfo: AppBuildInfo,
    callbacks: BackupDialogCallbacks,
) {
    val context = LocalContext.current
    if (showExportDialog) {
        BackupExportPassphraseDialog(
            onDismiss = callbacks.onDismissExport,
            onConfirm = callbacks.onConfirmExport,
        )
    }

    pendingImportBytes?.let { bytes ->
        val importBusy = activeOp == ActiveBackupOp.IMPORT
        BackupImportPassphraseDialog(
            busy = importBusy,
            externalErrorRes = importErrorRes,
            onClearExternalError = callbacks.onClearImportError,
            onDismiss = { if (!importBusy) callbacks.onDismissImport() },
            onConfirm = { passphrase, restoreSecrets -> callbacks.onConfirmImport(bytes, passphrase, restoreSecrets) },
        )
    }

    if (showWebDavSync) {
        WebDavBackupSyncDialog(
            isTv = isTv,
            readOnlyMediaBaseUrls = readOnlyMediaBaseUrls,
            onDismiss = callbacks.onDismissWebDavSync,
            showMessage = callbacks.showMessage,
            onConfigChanged = callbacks.onSyncConfigChanged,
            onOpenTvQrBridge = if (isTv) callbacks.onOpenTvBridgeFromSync else null,
        )
    }

    if (showTvBridge) {
        TvLanQrBridgeDialog(
            buildInfo = buildInfo,
            onDismiss = callbacks.onDismissTvBridge,
            onCompleted = { action, langChanged ->
                if (action == TvLanQrBridgeSyncEndpoints.ACTION_SYNC_SAVED) {
                    callbacks.onSyncConfigChanged()
                }
                val msg = when (action) {
                    "backup_imported" ->
                        context.localizedStringOrFallback(R.string.ui_tv_bridge_backup_msg, "Backup restored from phone")
                    TvLanQrBridgeSyncEndpoints.ACTION_SYNC_SAVED ->
                        context.localizedStringOrFallback(
                            R.string.sync_webdav_tv_bridge_saved_msg,
                            "WebDAV cloud sync configuration received from phone",
                        )
                    else ->
                        context.localizedStringOrFallback(R.string.ui_tv_bridge_pushed_msg, "Configuration received from phone")
                }
                callbacks.showMessage(msg)
                if (langChanged) {
                    context.findActivity()?.recreate()
                }
            },
        )
    }
}

@Composable
private fun BackupAndSyncRows(
    isTv: Boolean,
    activeOp: ActiveBackupOp?,
    syncConfigSummary: WebDavSyncConfig,
    onTvBridgeClick: () -> Unit,
    onWebDavSyncClick: () -> Unit,
    onExportClick: () -> Unit,
    onImportClick: () -> Unit,
    onDiagnosticsClick: () -> Unit,
) {
    val syncSubtitle = if (syncConfigSummary.isConfigured) {
        val dirPrefix = syncConfigSummary.remoteDirectory.trimEnd('/').let { if (it == "/") "" else it }
        stringResource(
            R.string.sync_webdav_entry_subtitle_configured,
            syncConfigSummary.baseUrl,
            dirPrefix,
            syncConfigSummary.remoteFileName,
        )
    } else {
        stringResource(R.string.sync_webdav_entry_subtitle_unconfigured)
    }
    val syncBadge = if (syncConfigSummary.isConfigured) {
        stringResource(R.string.sync_webdav_entry_configured_badge)
    } else {
        ""
    }
    if (isTv) {
        UvUActionRow(
            title = stringResource(R.string.ui_tv_bridge_entry_title),
            subtitle = stringResource(R.string.ui_tv_bridge_entry_subtitle),
            onClick = onTvBridgeClick,
        )
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.sync_webdav_entry_title),
            subtitle = syncSubtitle,
            trailingText = syncBadge,
            onClick = onWebDavSyncClick,
        )
    } else {
        PhoneBackupAndDiagnosticsRows(
            activeOp = activeOp,
            syncSubtitle = syncSubtitle,
            syncBadge = syncBadge,
            onWebDavSyncClick = onWebDavSyncClick,
            onExportClick = onExportClick,
            onImportClick = onImportClick,
            onDiagnosticsClick = onDiagnosticsClick,
        )
    }
}

@Composable
private fun PhoneBackupAndDiagnosticsRows(
    activeOp: ActiveBackupOp?,
    syncSubtitle: String,
    syncBadge: String,
    onWebDavSyncClick: () -> Unit,
    onExportClick: () -> Unit,
    onImportClick: () -> Unit,
    onDiagnosticsClick: () -> Unit,
) {
    // 保持各行独立点击波纹，不共用 enabled = !busy 导致兄弟行同时闪灰；仅在正在执行的那一行展示状态胶囊并拦截重入。
    UvUActionRow(
        title = stringResource(R.string.sync_webdav_entry_title),
        subtitle = syncSubtitle,
        trailingText = syncBadge,
        onClick = onWebDavSyncClick,
    )
    UvUSettingDivider()
    UvUActionRow(
        title = stringResource(R.string.ui_backup_export_title),
        subtitle = stringResource(R.string.ui_backup_export_subtitle),
        trailingText = if (activeOp == ActiveBackupOp.EXPORT) stringResource(R.string.ui_backup_working) else "",
        onClick = onExportClick,
    )
    UvUSettingDivider()
    UvUActionRow(
        title = stringResource(R.string.ui_backup_import_title),
        subtitle = stringResource(R.string.ui_backup_import_subtitle),
        trailingText = if (activeOp == ActiveBackupOp.IMPORT) stringResource(R.string.ui_backup_working) else "",
        onClick = onImportClick,
    )
    UvUSettingDivider()
    UvUActionRow(
        title = stringResource(R.string.ui_diag_share_title),
        subtitle = stringResource(R.string.ui_diag_share_subtitle),
        trailingText = if (activeOp == ActiveBackupOp.DIAGNOSTICS) stringResource(R.string.ui_diag_packaging) else "",
        onClick = onDiagnosticsClick,
    )
}

private suspend fun readSafBackupOrShowError(
    context: Context,
    uri: Uri,
    showMessage: (String) -> Unit,
): ByteArray? = try {
    readSafBackupBytes(context, uri)
} catch (c: CancellationException) {
    throw c
} catch (t: Throwable) {
    showMessage(
        context.localizedStringOrFallback(
            R.string.ui_backup_err_io,
            "Backup read failed: ${t.message.orEmpty()}",
            t.message.orEmpty(),
        ),
    )
    null
}

private suspend fun readSafBackupBytes(context: Context, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_SAF_IMPORT_BYTES) error("File exceeds 16 MiB limit")
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } ?: error("Input stream unavailable")
}

private suspend fun executeBackupExport(
    context: Context,
    uri: Uri,
    passphrase: String,
    includeSecrets: Boolean,
    showMessage: (String) -> Unit,
) {
    try {
        val bytes = UvuBackupManager.forContext(context).exportArchive(passphrase, includeSecrets)
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("Output stream unavailable")
        }
        showMessage(
            context.localizedStringOrFallback(
                R.string.ui_backup_export_success,
                "Encrypted backup exported",
            ),
        )
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        showMessage(
            context.localizedStringOrFallback(
                R.string.ui_backup_err_io,
                "Backup failed: ${t.message.orEmpty()}",
                t.message.orEmpty(),
            ),
        )
    }
}

private suspend fun executeBackupImport(
    context: Context,
    bytes: ByteArray,
    passphrase: String,
    restoreSecrets: Boolean,
    showMessage: (String) -> Unit,
): BackupImportOutcome = try {
    val summary = UvuBackupManager.forContext(context).importArchive(bytes, passphrase, restoreSecrets)
    val message = if (summary.missingCredentialsCount > 0) {
        context.localizedStringOrFallback(
            R.string.ui_backup_import_missing_creds,
            "Backup restored (${summary.missingCredentialsCount} server(s) need passwords re-entered)",
            summary.webDavCount,
            summary.smbCount,
            summary.missingCredentialsCount,
        )
    } else {
        context.localizedStringOrFallback(
            R.string.ui_backup_import_success,
            "Backup restored",
            summary.webDavCount,
            summary.smbCount,
            summary.pinnedFolderCount,
            summary.historyCount,
            summary.extensionCount,
        )
    }
    showMessage(message)
    if (summary.languageChanged) {
        context.findActivity()?.recreate()
    }
    BackupImportOutcome.Completed
} catch (_: InvalidBackupPassphraseException) {
    // Keep pendingImportBytes open so the user can retype the passphrase without re-picking the file
    BackupImportOutcome.WrongPassphrase(R.string.ui_backup_err_wrong_pass)
} catch (_: CorruptedBackupArchiveException) {
    showMessage(
        context.localizedStringOrFallback(
            R.string.ui_backup_err_corrupted,
            "Invalid or unsupported backup archive",
        ),
    )
    BackupImportOutcome.Completed
} catch (c: CancellationException) {
    throw c
} catch (t: Throwable) {
    showMessage(
        context.localizedStringOrFallback(
            R.string.ui_backup_err_io,
            "Backup failed: ${t.message.orEmpty()}",
            t.message.orEmpty(),
        ),
    )
    BackupImportOutcome.Completed
}

private suspend fun shareDiagnosticsBundle(
    context: Context,
    buildInfo: AppBuildInfo,
    showMessage: (String) -> Unit,
) {
    try {
        val chooserTitle = context.localizedStringOrFallback(
            R.string.ui_diag_share_chooser,
            "Share UvU-Player diagnostics",
        )
        val intent = DiagnosticsBundleBuilder.createShareIntent(
            context = context,
            chooserTitle = chooserTitle,
            versionName = buildInfo.versionName,
            flavor = buildInfo.flavor,
        )
        context.startActivity(intent)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        showMessage(
            context.localizedStringOrFallback(
                R.string.ui_diag_share_failed,
                "Failed to package diagnostics: ${t.message.orEmpty()}",
                t.message.orEmpty(),
            ),
        )
    }
}

@Composable
private fun BackupExportPassphraseDialog(
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String, includeSecrets: Boolean) -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var includeSecrets by remember { mutableStateOf(true) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    val minLen = minBackupPassphraseLength(includeSecrets)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_backup_export_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFriendlyOutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it; errorRes = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ui_backup_passphrase_label, minLen)) },
                    config = TvTextFieldConfig(visualTransformation = PasswordVisualTransformation()),
                )
                TvFriendlyOutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it; errorRes = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ui_backup_passphrase_confirm_label)) },
                    config = TvTextFieldConfig(visualTransformation = PasswordVisualTransformation()),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .tvFocusHighlight()
                        .clickable { includeSecrets = !includeSecrets; errorRes = null },
                ) {
                    Checkbox(
                        checked = includeSecrets,
                        onCheckedChange = { includeSecrets = it; errorRes = null },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.ui_backup_include_secrets),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.ui_backup_include_secrets_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                errorRes?.let { res ->
                    val errText = if (res == R.string.ui_backup_err_pass_short) {
                        stringResource(res, minLen)
                    } else {
                        stringResource(res)
                    }
                    Text(
                        text = errText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        pass.length < minLen -> errorRes = R.string.ui_backup_err_pass_short
                        pass != confirm -> errorRes = R.string.ui_backup_err_pass_mismatch
                        else -> onConfirm(pass, includeSecrets)
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.ui_backup_action_export)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}

@Composable
private fun BackupImportPassphraseDialog(
    busy: Boolean,
    externalErrorRes: Int?,
    onClearExternalError: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String, restoreSecrets: Boolean) -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    var restoreSecrets by remember { mutableStateOf(true) }
    var localErrorRes by remember { mutableStateOf<Int?>(null) }
    val activeErrorRes = localErrorRes ?: externalErrorRes

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.ui_backup_import_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.ui_backup_merge_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TvFriendlyOutlinedTextField(
                    value = pass,
                    onValueChange = {
                        pass = it
                        localErrorRes = null
                        if (externalErrorRes != null) onClearExternalError()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ui_backup_passphrase_import_label)) },
                    config = TvTextFieldConfig(
                        enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                    ),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .tvFocusHighlight()
                        .clickable(enabled = !busy) { restoreSecrets = !restoreSecrets },
                ) {
                    Checkbox(
                        checked = restoreSecrets,
                        enabled = !busy,
                        onCheckedChange = { restoreSecrets = it },
                    )
                    Text(
                        text = stringResource(R.string.ui_backup_restore_secrets),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
                activeErrorRes?.let { res ->
                    Text(
                        text = stringResource(res),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (pass.isEmpty()) {
                        localErrorRes = R.string.ui_backup_err_pass_empty
                    } else {
                        onConfirm(pass, restoreSecrets)
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.ui_backup_action_import)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}
