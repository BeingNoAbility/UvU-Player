package io.github.beingnoability.uvuplayer.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.backup.CorruptedBackupArchiveException
import io.github.beingnoability.uvuplayer.backup.InvalidBackupPassphraseException
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.bridge.PureKotlinQrGenerator
import io.github.beingnoability.uvuplayer.bridge.QrCodeMatrix
import io.github.beingnoability.uvuplayer.bridge.TvBridgeCallbacks
import io.github.beingnoability.uvuplayer.bridge.TvBridgeStatus
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeServer
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.platform.findActivity
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.DiagnosticsBundleBuilder
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavClient
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.webdav.createHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    var showExportDialog by remember { mutableStateOf(false) }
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
                val bytes = UvuBackupManager.forContext(context).exportArchive(pass, incSec)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: error("Output stream unavailable")
                }
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.p5_backup_export_success,
                        "Encrypted backup exported",
                    ),
                )
            } catch (t: Throwable) {
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.p5_backup_err_io,
                        "Backup failed: ${t.message.orEmpty()}",
                        t.message.orEmpty(),
                    ),
                )
            } finally {
                activeOp = null
            }
        }
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            activeOp = ActiveBackupOp.IMPORT
            try {
                val bytes = withContext(Dispatchers.IO) {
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
                importErrorRes = null
                pendingImportBytes = bytes
            } catch (t: Throwable) {
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.p5_backup_err_io,
                        "Backup read failed: ${t.message.orEmpty()}",
                        t.message.orEmpty(),
                    ),
                )
            } finally {
                activeOp = null
            }
        }
    }

    if (isTv) {
        UvUActionRow(
            title = stringResource(R.string.p5_tv_bridge_entry_title),
            subtitle = stringResource(R.string.p5_tv_bridge_entry_subtitle),
            onClick = { showTvBridge = true },
        )
    } else {
        // 保持三行独立点击波纹，不共用 enabled = !busy 导致兄弟行同时闪灰；仅在正在执行的那一行展示状态胶囊并拦截重入。
        UvUActionRow(
            title = stringResource(R.string.p5_backup_export_title),
            subtitle = stringResource(R.string.p5_backup_export_subtitle),
            trailingText = if (activeOp == ActiveBackupOp.EXPORT) stringResource(R.string.p5_backup_working) else "",
            onClick = {
                if (activeOp != null) return@UvUActionRow
                if (!supportsSaf) {
                    showMessage(
                        context.localizedStringOrFallback(
                            R.string.p5_backup_err_no_saf,
                            "No system file picker available",
                        ),
                    )
                } else {
                    showExportDialog = true
                }
            },
        )
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.p5_backup_import_title),
            subtitle = stringResource(R.string.p5_backup_import_subtitle),
            trailingText = if (activeOp == ActiveBackupOp.IMPORT) stringResource(R.string.p5_backup_working) else "",
            onClick = {
                if (activeOp != null) return@UvUActionRow
                if (!supportsSaf) {
                    showMessage(
                        context.localizedStringOrFallback(
                            R.string.p5_backup_err_no_saf,
                            "No system file picker available",
                        ),
                    )
                } else {
                    runCatching { openBackupLauncher.launch(arrayOf("*/*")) }
                        .onFailure {
                            showMessage(
                                context.localizedStringOrFallback(
                                    R.string.p5_backup_err_no_saf,
                                    "No system file picker available",
                                ),
                            )
                        }
                }
            },
        )
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.p5_diag_share_title),
            subtitle = stringResource(R.string.p5_diag_share_subtitle),
            trailingText = if (activeOp == ActiveBackupOp.DIAGNOSTICS) stringResource(R.string.p5_diag_packaging) else "",
            onClick = {
                if (activeOp != null) return@UvUActionRow
                scope.launch {
                    activeOp = ActiveBackupOp.DIAGNOSTICS
                    try {
                        val chooserTitle = context.localizedStringOrFallback(
                            R.string.p5_diag_share_chooser,
                            "Share UvU-Player diagnostics",
                        )
                        val intent = DiagnosticsBundleBuilder.createShareIntent(
                            context = context,
                            chooserTitle = chooserTitle,
                            versionName = buildInfo.versionName,
                            flavor = buildInfo.flavor,
                        )
                        context.startActivity(intent)
                    } catch (t: Throwable) {
                        showMessage(
                            context.localizedStringOrFallback(
                                R.string.p5_diag_share_failed,
                                "Failed to package diagnostics: ${t.message.orEmpty()}",
                                t.message.orEmpty(),
                            ),
                        )
                    } finally {
                        activeOp = null
                    }
                }
            },
        )
    }

    if (showExportDialog) {
        BackupExportPassphraseDialog(
            onDismiss = { showExportDialog = false },
            onConfirm = { passphrase, includeSecrets ->
                showExportDialog = false
                pendingExportPassphrase = passphrase
                pendingExportIncludeSecrets = includeSecrets
                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                runCatching { createBackupLauncher.launch("uvu-backup-$stamp.uvubak") }
                    .onFailure {
                        pendingExportPassphrase = ""
                        showMessage(
                            context.localizedStringOrFallback(
                                R.string.p5_backup_err_no_saf,
                                "No system file picker available",
                            ),
                        )
                    }
            },
        )
    }

    pendingImportBytes?.let { bytes ->
        val importBusy = activeOp == ActiveBackupOp.IMPORT
        BackupImportPassphraseDialog(
            busy = importBusy,
            externalErrorRes = importErrorRes,
            onClearExternalError = { importErrorRes = null },
            onDismiss = {
                if (!importBusy) {
                    importErrorRes = null
                    pendingImportBytes = null
                }
            },
            onConfirm = { passphrase, restoreSecrets ->
                if (activeOp != null) return@BackupImportPassphraseDialog
                importErrorRes = null
                scope.launch {
                    activeOp = ActiveBackupOp.IMPORT
                    try {
                        val summary = UvuBackupManager.forContext(context)
                            .importArchive(bytes, passphrase, restoreSecrets)
                        pendingImportBytes = null
                        val message = if (summary.missingCredentialsCount > 0) {
                            context.localizedStringOrFallback(
                                R.string.p5_backup_import_missing_creds,
                                "Backup restored (${summary.missingCredentialsCount} server(s) need passwords re-entered)",
                                summary.webDavCount,
                                summary.smbCount,
                                summary.missingCredentialsCount,
                            )
                        } else {
                            context.localizedStringOrFallback(
                                R.string.p5_backup_import_success,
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
                    } catch (_: InvalidBackupPassphraseException) {
                        // Keep pendingImportBytes open so the user can retype the passphrase without re-picking the file
                        importErrorRes = R.string.p5_backup_err_wrong_pass
                    } catch (_: CorruptedBackupArchiveException) {
                        pendingImportBytes = null
                        showMessage(
                            context.localizedStringOrFallback(
                                R.string.p5_backup_err_corrupted,
                                "Invalid or unsupported backup archive",
                            ),
                        )
                    } catch (t: Throwable) {
                        pendingImportBytes = null
                        showMessage(
                            context.localizedStringOrFallback(
                                R.string.p5_backup_err_io,
                                "Backup failed: ${t.message.orEmpty()}",
                                t.message.orEmpty(),
                            ),
                        )
                    } finally {
                        activeOp = null
                    }
                }
            },
        )
    }

    if (showTvBridge) {
        TvLanQrBridgeDialog(
            buildInfo = buildInfo,
            onDismiss = { showTvBridge = false },
            onCompleted = { action, langChanged ->
                val msg = if (action == "backup_imported") {
                    context.localizedStringOrFallback(R.string.p5_tv_bridge_backup_msg, "Backup restored from phone")
                } else {
                    context.localizedStringOrFallback(R.string.p5_tv_bridge_pushed_msg, "Configuration received from phone")
                }
                showMessage(msg)
                if (langChanged) {
                    context.findActivity()?.recreate()
                }
            },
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
        title = { Text(stringResource(R.string.p5_backup_export_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TvFriendlyOutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it; errorRes = null },
                    label = { Text(stringResource(R.string.p5_backup_passphrase_label, minLen)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it; errorRes = null },
                    label = { Text(stringResource(R.string.p5_backup_passphrase_confirm_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { includeSecrets = !includeSecrets; errorRes = null },
                ) {
                    Checkbox(
                        checked = includeSecrets,
                        onCheckedChange = { includeSecrets = it; errorRes = null },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.p5_backup_include_secrets),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.p5_backup_include_secrets_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                errorRes?.let { res ->
                    val errText = if (res == R.string.p5_backup_err_pass_short) {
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
                        pass.length < minLen -> errorRes = R.string.p5_backup_err_pass_short
                        pass != confirm -> errorRes = R.string.p5_backup_err_pass_mismatch
                        else -> onConfirm(pass, includeSecrets)
                    }
                },
            ) { Text(stringResource(R.string.p5_backup_action_export)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_action_cancel)) }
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
        title = { Text(stringResource(R.string.p5_backup_import_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.p5_backup_merge_hint),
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
                    label = { Text(stringResource(R.string.p5_backup_passphrase_import_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) { restoreSecrets = !restoreSecrets },
                ) {
                    Checkbox(
                        checked = restoreSecrets,
                        enabled = !busy,
                        onCheckedChange = { restoreSecrets = it },
                    )
                    Text(
                        text = stringResource(R.string.p5_backup_restore_secrets),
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
                        localErrorRes = R.string.p5_backup_err_pass_empty
                    } else {
                        onConfirm(pass, restoreSecrets)
                    }
                },
            ) { Text(stringResource(R.string.p5_backup_action_import)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.ui_action_cancel)) }
        },
    )
}

/**
 * TV 端三合一临时局域网扫码桥弹窗：
 * - 10-Foot 双列布局（左高清白底 QR Canvas + URL，右超大 6 位 PIN + 剩余倒计时 + 多网卡一键切换）；
 * - 零遥控器输密码；绑定 `Lifecycle.Event.ON_STOP` 离屏立即释放端口。
 */
@Composable
fun TvLanQrBridgeDialog(
    buildInfo: AppBuildInfo = AppBuildInfo(),
    onDismiss: () -> Unit,
    onCompleted: (action: String, languageChanged: Boolean) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val server = remember(appContext) {
        val lang = when (AppLocaleStore.get(appContext)) {
            AppLanguage.ZH_CN -> "zh"
            AppLanguage.EN -> "en"
            AppLanguage.SYSTEM -> {
                val sys = Locale.getDefault().language
                if (sys.startsWith("zh", ignoreCase = true)) "zh" else "en"
            }
        }
        val callbacks = object : TvBridgeCallbacks {
            override suspend fun testWebDav(connection: WebDavConnection): ConnectionTestResult =
                withContext(Dispatchers.IO) {
                    val client = WebDavClient(
                        httpClient = createHttpClient(connection.baseUrl, connection.allowInsecureTls),
                        baseUrl = connection.baseUrl,
                        username = connection.username,
                        password = connection.password,
                        customHeaders = connection.customHeaders,
                    )
                    client.pingDetailed()
                }

            override suspend fun saveWebDav(connection: WebDavConnection) {
                WebDavConnectionRepositoryProvider.get(appContext).add(connection, allowCleartext = true)
            }

            override suspend fun testSmb(connection: SmbConnection): ConnectionTestResult =
                SmbSource(connection).testConnectionDetailed()

            override suspend fun saveSmb(connection: SmbConnection) {
                SmbConnectionRepositoryProvider.get(appContext).add(connection)
            }

            override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean): ByteArray =
                UvuBackupManager.forContext(appContext).exportArchive(passphrase, includeSecrets)

            override suspend fun importBackup(
                archiveBytes: ByteArray,
                passphrase: String,
                restoreSecrets: Boolean,
            ): String {
                val s = UvuBackupManager.forContext(appContext)
                    .importArchive(archiveBytes, passphrase, restoreSecrets)
                val missingPart = if (s.missingCredentialsCount > 0) {
                    " (${s.missingCredentialsCount} need password re-entered)"
                } else {
                    ""
                }
                val base = "WebDAV:${s.webDavCount}, SMB:${s.smbCount}, Pins:${s.pinnedFolderCount}, History:${s.historyCount}$missingPart"
                return if (s.languageChanged) "$base|LANG_CHANGED" else base
            }

            override suspend fun exportDiagnosticsZip(): ByteArray =
                DiagnosticsBundleBuilder.buildZipBytes(
                    context = appContext,
                    versionName = buildInfo.versionName,
                    flavor = buildInfo.flavor,
                )

            override fun onBridgeActionCompleted(action: String, languageChanged: Boolean) {
                scope.launch(Dispatchers.Main.immediate) {
                    onCompleted(action, languageChanged)
                }
            }
        }
        TvLanQrBridgeServer(callbacks = callbacks, defaultLang = lang)
    }

    DisposableEffect(server, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                server.close()
                onDismiss()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            server.close()
        }
    }

    val state by server.state.collectAsStateWithLifecycle()
    var remainingSec by remember(state.expiresAtMs) {
        mutableLongStateOf(((state.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(state.status, state.expiresAtMs) {
        while (state.status == TvBridgeStatus.RUNNING) {
            remainingSec = ((state.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            if (remainingSec <= 0L) break
            delay(1_000L)
        }
    }

    val closeFocusRequester = remember { FocusRequester() }
    val qrMatrix = remember(state.qrUrl) {
        state.qrUrl?.let { url -> runCatching { PureKotlinQrGenerator.encode(url) }.getOrNull() }
    }
    LaunchedEffect(state.status) {
        withFrameNanos { }
        withFrameNanos { }
        runCatching { closeFocusRequester.requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            server.close()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = UvUShapes.extraLarge,
            modifier = Modifier
                .widthIn(min = 480.dp, max = 720.dp)
                .padding(horizontal = 24.dp),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.p5_tv_bridge_dialog_title),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    if (state.status == TvBridgeStatus.RUNNING) {
                        val mm = remainingSec / 60L
                        val ss = remainingSec % 60L
                        Text(
                            text = stringResource(R.string.p5_tv_bridge_ttl_remaining, "%02d:%02d".format(mm, ss)),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                when (state.status) {
                    TvBridgeStatus.COMPLETED -> Text(
                        text = stringResource(R.string.p5_tv_bridge_status_completed),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    TvBridgeStatus.LOCKED -> Text(
                        text = stringResource(R.string.p5_tv_bridge_status_locked),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TvBridgeStatus.EXPIRED -> Text(
                        text = stringResource(R.string.p5_tv_bridge_status_expired),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> {
                        if (qrMatrix == null || state.qrUrl == null) {
                            Text(
                                text = stringResource(R.string.p5_tv_bridge_no_lan),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    QrCodeCanvas(
                                        matrix = qrMatrix,
                                        modifier = Modifier.size(210.dp),
                                    )
                                    Text(
                                        text = "http://${state.activeInterface?.ipv4Address}:${state.port}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.p5_tv_bridge_pin_label),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val formattedPin = if (state.pin.length == 6) {
                                        "${state.pin.substring(0, 3)} ${state.pin.substring(3)}"
                                    } else {
                                        state.pin
                                    }
                                    Surface(
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                                        shape = UvUShapes.medium,
                                    ) {
                                        Text(
                                            text = formattedPin,
                                            style = MaterialTheme.typography.displaySmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                                        )
                                    }
                                    if (state.remainingPinAttempts < TvLanQrBridgeServer.MAX_PIN_ATTEMPTS) {
                                        Text(
                                            text = stringResource(
                                                R.string.p5_tv_bridge_attempts_left,
                                                state.remainingPinAttempts,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                    if (state.interfaces.size > 1) {
                                        Text(
                                            text = stringResource(R.string.p5_tv_bridge_nic_label),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(
                                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            state.interfaces.forEachIndexed { idx, nic ->
                                                FilterChip(
                                                    selected = idx == state.selectedInterfaceIndex,
                                                    onClick = { server.selectInterface(idx) },
                                                    label = { Text("${nic.interfaceName} · ${nic.ipv4Address}") },
                                                    modifier = Modifier.tvFocusHighlight(shape = RoundedCornerShape(8.dp)),
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = stringResource(R.string.p5_tv_bridge_security_note),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = {
                            server.close()
                            onDismiss()
                        },
                        modifier = Modifier
                            .focusRequester(closeFocusRequester)
                            .tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_action_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun QrCodeCanvas(
    matrix: QrCodeMatrix,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(UvUShapes.medium)
            .background(Color.White)
            .padding(12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val cellSize = size.minDimension / matrix.size.toFloat()
            val offsetX = (size.width - cellSize * matrix.size) / 2f
            val offsetY = (size.height - cellSize * matrix.size) / 2f
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix[x, y]) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(offsetX + x * cellSize, offsetY + y * cellSize),
                            size = Size(cellSize + 0.5f, cellSize + 0.5f),
                        )
                    }
                }
            }
        }
    }
}
