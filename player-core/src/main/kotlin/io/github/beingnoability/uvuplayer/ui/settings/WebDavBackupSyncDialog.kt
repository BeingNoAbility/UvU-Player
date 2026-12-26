package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.backup.webdav.DEFAULT_SYNC_REMOTE_DIRECTORY
import io.github.beingnoability.uvuplayer.backup.webdav.DEFAULT_SYNC_REMOTE_FILE_NAME
import io.github.beingnoability.uvuplayer.backup.webdav.RemoteSyncMetadata
import io.github.beingnoability.uvuplayer.backup.webdav.RemoteSyncPreview
import io.github.beingnoability.uvuplayer.backup.webdav.SyncConnectionTestResult
import io.github.beingnoability.uvuplayer.backup.webdav.SyncErrorKind
import io.github.beingnoability.uvuplayer.backup.webdav.SyncPullApplyOutcome
import io.github.beingnoability.uvuplayer.backup.webdav.SyncPullPreviewOutcome
import io.github.beingnoability.uvuplayer.backup.webdav.SyncPushOutcome
import io.github.beingnoability.uvuplayer.backup.webdav.SyncTargetValidationError
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavBackupSyncCoordinator
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfig
import io.github.beingnoability.uvuplayer.backup.webdav.detectReadOnlySourceOverlap
import io.github.beingnoability.uvuplayer.backup.webdav.validateAndNormalizeSyncTarget
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.findActivity
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SyncDraftState(
    val baseUrl: String = "",
    val remoteDirectory: String = DEFAULT_SYNC_REMOTE_DIRECTORY,
    val remoteFileName: String = DEFAULT_SYNC_REMOTE_FILE_NAME,
    val username: String = "",
    val password: String = "",
    val allowCleartext: Boolean = false,
    val allowInsecureTls: Boolean = false,
    val includeSecrets: Boolean = true,
    val rememberPassphrase: Boolean = false,
    val savedPassphrase: String = "",
    val actionPassphrase: String = "",
    val lastPushAtMs: Long = 0L,
    val lastPullAtMs: Long = 0L,
    val lastRemoteEtag: String = "",
    val isSavedConfig: Boolean = false,
    val credentialUnavailable: Boolean = false,
) {
    fun toConfig(): WebDavSyncConfig = WebDavSyncConfig(
        baseUrl = baseUrl,
        remoteDirectory = remoteDirectory,
        remoteFileName = remoteFileName,
        username = username,
        password = password,
        rememberBackupPassphrase = rememberPassphrase,
        savedBackupPassphrase = if (rememberPassphrase) savedPassphrase else "",
        allowInsecureTls = allowInsecureTls,
        includeSecrets = includeSecrets,
        lastPushAtMs = lastPushAtMs,
        lastPullAtMs = lastPullAtMs,
        lastRemoteEtag = lastRemoteEtag,
        allowCleartext = allowCleartext && baseUrl.trim().startsWith("http://", ignoreCase = true),
    )
}

internal fun hasUnsavedSyncConfigChanges(
    draft: SyncDraftState,
    savedConfig: WebDavSyncConfig,
): Boolean {
    val draftBaseUrl = draft.baseUrl.trim().trimEnd('/')
    val savedBaseUrl = savedConfig.baseUrl.trim().trimEnd('/')
    val draftDir = draft.remoteDirectory.trim()
    val savedDir = savedConfig.remoteDirectory.ifBlank { DEFAULT_SYNC_REMOTE_DIRECTORY }.trim()
    val draftFile = draft.remoteFileName.trim()
    val savedFile = savedConfig.remoteFileName.ifBlank { DEFAULT_SYNC_REMOTE_FILE_NAME }.trim()
    val draftUser = draft.username.trim()
    val savedUser = savedConfig.username.trim()
    val draftEffectiveTls = draft.allowInsecureTls && draftBaseUrl.startsWith("https://", ignoreCase = true)
    val savedEffectiveTls = savedConfig.allowInsecureTls && savedBaseUrl.startsWith("https://", ignoreCase = true)
    val draftSavedPass = if (draft.rememberPassphrase) draft.savedPassphrase else ""
    val savedPass = if (savedConfig.rememberBackupPassphrase) savedConfig.savedBackupPassphrase else ""

    return draftBaseUrl != savedBaseUrl ||
        draftDir != savedDir ||
        draftFile != savedFile ||
        draftUser != savedUser ||
        draft.password != savedConfig.password ||
        draft.rememberPassphrase != savedConfig.rememberBackupPassphrase ||
        draftSavedPass != savedPass ||
        draftEffectiveTls != savedEffectiveTls ||
        draft.includeSecrets != savedConfig.includeSecrets
}

private data class SyncStatusNotice(val text: String, val isError: Boolean)

private data class SyncSubDialogState(
    val showOverlapConfirm: Boolean = false,
    val conflictRemote: RemoteSyncMetadata? = null,
    val pendingPullPreview: RemoteSyncPreview? = null,
)

private class WebDavSyncUiController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val coordinator: WebDavBackupSyncCoordinator,
    private val readOnlyMediaBaseUrls: List<String>,
    private val showMessage: (String) -> Unit,
    private val onConfigChanged: () -> Unit,
) {
    var savedConfig by mutableStateOf(WebDavSyncConfig())
    var draft by mutableStateOf(SyncDraftState())
    var busy by mutableStateOf(false)
    var statusNotice by mutableStateOf<SyncStatusNotice?>(null)
    var subDialogs by mutableStateOf(SyncSubDialogState())

    val hasUnsavedChanges: Boolean
        get() = hasUnsavedSyncConfigChanges(draft, savedConfig)

    suspend fun loadInitial() {
        val loaded = coordinator.loadConfig()
        savedConfig = loaded
        draft = loaded.toDraftState()
    }

    fun onDraftChange(next: SyncDraftState) {
        draft = next
        statusNotice = null
    }

    fun testTarget() {
        if (busy) return
        val validation = validateDraft(draft)
        if (!validation.isValid) {
            statusNotice = SyncStatusNotice(formatValidationError(context, validation.errorCode), true)
            return
        }
        runExclusive {
            statusNotice = formatSyncTestResult(context, coordinator.testTarget(draft.toConfig(), draft.allowCleartext))
        }
    }

    fun requestSave() {
        if (busy) return
        val validation = validateDraft(draft)
        if (!validation.isValid) {
            statusNotice = SyncStatusNotice(formatValidationError(context, validation.errorCode), true)
            return
        }
        if (draft.rememberPassphrase) {
            val minLen = minBackupPassphraseLength(draft.includeSecrets)
            if (draft.savedPassphrase.length < minLen) {
                statusNotice = SyncStatusNotice(
                    context.syncStr(
                        R.string.ui_backup_err_pass_short,
                        "Passphrase must be at least $minLen characters",
                        minLen,
                    ),
                    true,
                )
                return
            }
        }
        val overlaps = detectReadOnlySourceOverlap(
            requireNotNull(validation.normalizedBaseUrl),
            requireNotNull(validation.normalizedDirectory),
            readOnlyMediaBaseUrls,
        )
        if (overlaps) subDialogs = subDialogs.copy(showOverlapConfirm = true) else saveDraftNow()
    }

    fun saveDraftNow() {
        val snapshot = draft
        runExclusive {
            try {
                val saved = coordinator.saveConfig(snapshot.toConfig(), snapshot.allowCleartext)
                savedConfig = saved
                draft = saved.toDraftState(snapshot.actionPassphrase)
                onConfigChanged()
                val msg = context.syncStr(R.string.sync_webdav_saved_msg, "WebDAV sync target saved")
                statusNotice = SyncStatusNotice(msg, false)
                showMessage(msg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val msg = context.syncStr(R.string.sync_webdav_err_generic, "Sync failed: ${error.message.orEmpty()}", error.message.orEmpty())
                statusNotice = SyncStatusNotice(msg, true)
            }
        }
    }

    fun clearConfig() {
        if (busy) return
        runExclusive {
            coordinator.clearConfig()
            savedConfig = WebDavSyncConfig()
            draft = SyncDraftState()
            onConfigChanged()
            val msg = context.syncStr(R.string.sync_webdav_cleared_msg, "WebDAV sync configuration cleared")
            statusNotice = SyncStatusNotice(msg, false)
            showMessage(msg)
        }
    }

    fun push(allowOverwrite: Boolean) {
        if (busy) return
        if (!draft.isSavedConfig || hasUnsavedChanges) {
            statusNotice = unsavedOrMissingNotice()
            return
        }
        val snapshot = draft
        runExclusive {
            when (val outcome = coordinator.pushSnapshot(snapshot.actionPassphrase, allowOverwrite)) {
                is SyncPushOutcome.Success -> {
                    savedConfig = savedConfig.copy(lastPushAtMs = outcome.pushedAtMs, lastRemoteEtag = outcome.remoteEtag)
                    draft = snapshot.copy(lastPushAtMs = outcome.pushedAtMs, lastRemoteEtag = outcome.remoteEtag)
                    onConfigChanged()
                    val size = FileFormatUtil.formatSize(outcome.bytesUploaded.toLong())
                    val msg = if (outcome.incognitoSkippedHistory) {
                        context.syncStr(R.string.sync_webdav_push_success_incognito, "Snapshot pushed ($size; incognito)", size)
                    } else {
                        context.syncStr(R.string.sync_webdav_push_success, "Snapshot pushed ($size)", size)
                    }
                    statusNotice = SyncStatusNotice(msg, false)
                    showMessage(msg)
                }
                is SyncPushOutcome.Conflict -> subDialogs = subDialogs.copy(conflictRemote = outcome.remote)
                is SyncPushOutcome.PassphraseTooShort -> statusNotice = SyncStatusNotice(
                    context.syncStr(R.string.ui_backup_err_pass_short, "Passphrase too short (${outcome.minLength})", outcome.minLength),
                    true,
                )
                SyncPushOutcome.NotConfigured ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.sync_webdav_err_not_configured, "Save sync config first"), true)
                SyncPushOutcome.CredentialsUnavailable ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.sync_webdav_cred_unavailable, "Credentials unavailable"), true)
                is SyncPushOutcome.Error ->
                    statusNotice = SyncStatusNotice(formatSyncError(context, outcome.kind, outcome.message), true)
            }
        }
    }

    fun pullPreview() {
        if (busy) return
        if (!draft.isSavedConfig || hasUnsavedChanges) {
            statusNotice = unsavedOrMissingNotice()
            return
        }
        val pass = draft.actionPassphrase
        runExclusive {
            when (val outcome = coordinator.previewRemoteSnapshot(pass)) {
                is SyncPullPreviewOutcome.Ready -> subDialogs = subDialogs.copy(pendingPullPreview = outcome.preview)
                SyncPullPreviewOutcome.NotConfigured ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.sync_webdav_err_not_configured, "Save sync config first"), true)
                SyncPullPreviewOutcome.CredentialsUnavailable ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.sync_webdav_cred_unavailable, "Credentials unavailable"), true)
                SyncPullPreviewOutcome.EmptyPassphrase ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.ui_backup_err_pass_empty, "Enter passphrase"), true)
                SyncPullPreviewOutcome.WrongPassphrase ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.ui_backup_err_wrong_pass, "Incorrect passphrase"), true)
                SyncPullPreviewOutcome.CorruptedArchive ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.ui_backup_err_corrupted, "Corrupted archive"), true)
                is SyncPullPreviewOutcome.Error ->
                    statusNotice = SyncStatusNotice(formatSyncError(context, outcome.kind, outcome.message), true)
            }
        }
    }

    fun confirmPullMerge(preview: RemoteSyncPreview, restoreSecrets: Boolean) {
        val pass = draft.actionPassphrase
        runExclusive {
            val outcome = coordinator.applyPulledArchive(preview, pass, restoreSecrets)
            subDialogs = subDialogs.copy(pendingPullPreview = null)
            when (outcome) {
                is SyncPullApplyOutcome.Success -> {
                    val loaded = coordinator.loadConfig()
                    savedConfig = loaded
                    draft = loaded.toDraftState(pass)
                    onConfigChanged()
                    val msg = formatPullSuccessMessage(context, outcome)
                    statusNotice = SyncStatusNotice(msg, false)
                    showMessage(msg)
                    if (outcome.summary.languageChanged) context.findActivity()?.recreate()
                }
                SyncPullApplyOutcome.WrongPassphrase ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.ui_backup_err_wrong_pass, "Incorrect passphrase"), true)
                SyncPullApplyOutcome.CorruptedArchive ->
                    statusNotice = SyncStatusNotice(context.syncStr(R.string.ui_backup_err_corrupted, "Corrupted archive"), true)
                SyncPullApplyOutcome.Cancelled -> Unit
                is SyncPullApplyOutcome.Error -> statusNotice = SyncStatusNotice(
                    context.syncStr(R.string.sync_webdav_err_generic, "Sync failed: ${outcome.message}", outcome.message),
                    true,
                )
            }
        }
    }

    private fun unsavedOrMissingNotice(): SyncStatusNotice = if (hasUnsavedChanges) {
        SyncStatusNotice(
            context.syncStr(
                R.string.sync_webdav_unsaved_changes_notice,
                "Save configuration changes before pushing or pulling",
            ),
            true,
        )
    } else {
        SyncStatusNotice(
            context.syncStr(R.string.sync_webdav_err_not_configured, "Save sync config first"),
            true,
        )
    }

    private fun runExclusive(block: suspend () -> Unit) {
        scope.launch {
            busy = true
            statusNotice = null
            try {
                block()
            } finally {
                busy = false
            }
        }
    }
}

/**
 * 独立 WebDAV 加密云备份同步配置与手动推/拉弹窗（Phone + 10-Foot TV 适配）：
 * - 物理隔离于只读媒体源，绝不提供「从已添加媒体源选择」；
 * - 保存时仅基于纯 URL 字符串列表进行路径重叠二次提醒；
 * - 推送检测 ETag 冲突弹窗；拉取严格采用「先下载验签预览 -> 用户确认 -> 合并写入」两段式流程。
 */
@Composable
fun WebDavBackupSyncDialog(
    isTv: Boolean,
    readOnlyMediaBaseUrls: List<String>,
    onDismiss: () -> Unit,
    showMessage: (String) -> Unit,
    onConfigChanged: () -> Unit = {},
    onOpenTvQrBridge: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val coordinator = remember(context) { WebDavBackupSyncCoordinator.forContext(context) }
    val controller = remember(context, coordinator, readOnlyMediaBaseUrls) {
        WebDavSyncUiController(context, scope, coordinator, readOnlyMediaBaseUrls, showMessage, onConfigChanged)
    }

    LaunchedEffect(controller) { controller.loadInitial() }

    Dialog(
        onDismissRequest = { if (!controller.busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = UvUShapes.extraLarge,
            modifier = Modifier
                .widthIn(min = 320.dp, max = 620.dp)
                .padding(horizontal = 20.dp, vertical = 20.dp)
                .imePadding(),
        ) {
            WebDavSyncDialogBody(
                isTv = isTv,
                controller = controller,
                onOpenTvQrBridge = onOpenTvQrBridge,
                onClose = { if (!controller.busy) onDismiss() },
            )
        }
    }

    WebDavSyncSubDialogsHost(controller = controller)
}

@Composable
private fun WebDavSyncSubDialogsHost(controller: WebDavSyncUiController) {
    val state = controller.subDialogs
    if (state.showOverlapConfirm) {
        WebDavSyncOverlapDialog(
            onCancel = { controller.subDialogs = state.copy(showOverlapConfirm = false) },
            onConfirmSaveAnyway = {
                controller.subDialogs = state.copy(showOverlapConfirm = false)
                controller.saveDraftNow()
            },
        )
    }
    state.conflictRemote?.let { remote ->
        WebDavSyncConflictDialog(
            remote = remote,
            onDismiss = { controller.subDialogs = state.copy(conflictRemote = null) },
            onPullFirst = {
                controller.subDialogs = state.copy(conflictRemote = null)
                controller.pullPreview()
            },
            onOverwrite = {
                controller.subDialogs = state.copy(conflictRemote = null)
                controller.push(allowOverwrite = true)
            },
        )
    }
    state.pendingPullPreview?.let { preview ->
        WebDavSyncPullPreviewDialog(
            preview = preview,
            busy = controller.busy,
            onDismiss = { if (!controller.busy) controller.subDialogs = state.copy(pendingPullPreview = null) },
            onConfirmMerge = { restoreSecrets -> controller.confirmPullMerge(preview, restoreSecrets) },
        )
    }
}

@Composable
private fun WebDavSyncDialogBody(
    isTv: Boolean,
    controller: WebDavSyncUiController,
    onOpenTvQrBridge: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val draft = controller.draft
    val busy = controller.busy
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.sync_webdav_dialog_title), style = MaterialTheme.typography.headlineSmall)

        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
            shape = UvUShapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.sync_webdav_isolation_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }

        if (draft.credentialUnavailable) {
            Text(stringResource(R.string.sync_webdav_cred_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (isTv && onOpenTvQrBridge != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.sync_webdav_tv_qr_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                OutlinedButton(onClick = onOpenTvQrBridge, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.sync_webdav_tv_open_qr))
                }
            }
        }

        WebDavSyncConfigForm(controller = controller)

        controller.statusNotice?.let { notice ->
            Text(
                text = notice.text,
                style = MaterialTheme.typography.bodySmall,
                color = if (notice.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }

        HorizontalDivider()
        WebDavSyncManualActionsSection(controller = controller)

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onClose, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_close))
            }
        }
    }
}

@Composable
private fun WebDavSyncConfigForm(controller: WebDavSyncUiController) {
    val draft = controller.draft
    val busy = controller.busy
    val trimmedUrl = draft.baseUrl.trim()
    val isHttp = trimmedUrl.startsWith("http://", ignoreCase = true)
    val isHttps = trimmedUrl.startsWith("https://", ignoreCase = true)

    Text(stringResource(R.string.sync_webdav_section_config), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    SyncTextField(draft.baseUrl, stringResource(R.string.sync_webdav_url_label), !busy, keyboardType = KeyboardType.Uri) { controller.onDraftChange(draft.copy(baseUrl = it)) }
    if (isHttp) {
        Text(stringResource(R.string.sync_webdav_http_warn), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        SyncCheckboxRow(draft.allowCleartext, !busy, stringResource(R.string.sync_webdav_allow_cleartext)) {
            controller.onDraftChange(draft.copy(allowCleartext = it))
        }
    }
    SyncTextField(draft.remoteDirectory, stringResource(R.string.sync_webdav_dir_label), !busy, keyboardType = KeyboardType.Ascii) { controller.onDraftChange(draft.copy(remoteDirectory = it)) }
    SyncTextField(draft.remoteFileName, stringResource(R.string.sync_webdav_file_label), !busy, keyboardType = KeyboardType.Ascii) { controller.onDraftChange(draft.copy(remoteFileName = it)) }
    SyncTextField(draft.username, stringResource(R.string.sync_webdav_user_label), !busy, keyboardType = KeyboardType.Ascii) { controller.onDraftChange(draft.copy(username = it)) }
    SyncTextField(draft.password, stringResource(R.string.sync_webdav_pass_label), !busy, secret = true) { controller.onDraftChange(draft.copy(password = it)) }
    if (isHttps) {
        SyncCheckboxRow(draft.allowInsecureTls, !busy, stringResource(R.string.sync_webdav_allow_tls)) {
            controller.onDraftChange(draft.copy(allowInsecureTls = it))
        }
    }
    SyncCheckboxRow(draft.includeSecrets, !busy, stringResource(R.string.sync_webdav_include_secrets)) {
        controller.onDraftChange(draft.copy(includeSecrets = it))
    }
    SyncCheckboxRow(draft.rememberPassphrase, !busy, stringResource(R.string.sync_webdav_remember_passphrase)) { checked ->
        controller.onDraftChange(
            draft.copy(
                rememberPassphrase = checked,
                savedPassphrase = if (checked) draft.savedPassphrase.ifEmpty { draft.actionPassphrase } else "",
            ),
        )
    }
    if (draft.rememberPassphrase) {
        SyncTextField(draft.savedPassphrase, stringResource(R.string.sync_webdav_saved_passphrase_label), !busy, secret = true) { v ->
            controller.onDraftChange(draft.copy(savedPassphrase = v, actionPassphrase = v))
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = controller::testTarget, enabled = !busy, modifier = Modifier.weight(1f).tvFocusHighlight()) {
            Text(stringResource(R.string.sync_webdav_action_test))
        }
        Button(onClick = controller::requestSave, enabled = !busy, modifier = Modifier.weight(1f).tvFocusHighlight()) {
            Text(stringResource(R.string.sync_webdav_action_save))
        }
        if (draft.isSavedConfig) {
            TextButton(onClick = controller::clearConfig, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.sync_webdav_action_clear))
            }
        }
    }
}

@Composable
private fun WebDavSyncManualActionsSection(controller: WebDavSyncUiController) {
    val draft = controller.draft
    val busy = controller.busy
    val hasUnsavedChanges = controller.hasUnsavedChanges
    val canRunSync = !busy && draft.isSavedConfig && !hasUnsavedChanges
    val neverText = stringResource(R.string.sync_webdav_never)
    Text(stringResource(R.string.sync_webdav_section_actions), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text(stringResource(R.string.sync_webdav_manual_only_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(
        text = stringResource(
            R.string.sync_webdav_last_sync_status,
            formatSyncTimestamp(draft.lastPushAtMs, neverText),
            formatSyncTimestamp(draft.lastPullAtMs, neverText),
        ),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (hasUnsavedChanges) {
        Text(
            text = stringResource(R.string.sync_webdav_unsaved_changes_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    SyncTextField(draft.actionPassphrase, stringResource(R.string.sync_webdav_passphrase_input_label), !busy, secret = true) {
        controller.onDraftChange(draft.copy(actionPassphrase = it))
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { controller.push(allowOverwrite = false) }, enabled = canRunSync, modifier = Modifier.weight(1f).tvFocusHighlight()) {
            Text(stringResource(if (busy) R.string.sync_webdav_working else R.string.sync_webdav_action_push))
        }
        OutlinedButton(onClick = controller::pullPreview, enabled = canRunSync, modifier = Modifier.weight(1f).tvFocusHighlight()) {
            Text(stringResource(if (busy) R.string.sync_webdav_working else R.string.sync_webdav_action_pull))
        }
    }
}

@Composable
private fun SyncTextField(
    value: String,
    label: String,
    enabled: Boolean,
    secret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    val effectiveType = if (secret) KeyboardType.Password else keyboardType
    TvFriendlyOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        config = TvTextFieldConfig(
            enabled = enabled,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = effectiveType,
                autoCorrectEnabled = false,
            ),
        ),
    )
}

@Composable
private fun SyncCheckboxRow(
    checked: Boolean,
    enabled: Boolean,
    label: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusHighlight()
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
    ) {
        Checkbox(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
        Text(text = label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun WebDavSyncOverlapDialog(onCancel: () -> Unit, onConfirmSaveAnyway: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.sync_webdav_overlap_title)) },
        text = { Text(stringResource(R.string.sync_webdav_overlap_body)) },
        confirmButton = {
            TextButton(onClick = onConfirmSaveAnyway, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.sync_webdav_overlap_save_anyway))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}

@Composable
private fun WebDavSyncConflictDialog(
    remote: RemoteSyncMetadata,
    onDismiss: () -> Unit,
    onPullFirst: () -> Unit,
    onOverwrite: () -> Unit,
) {
    val unknown = stringResource(R.string.sync_webdav_unknown)
    val sizeText = remote.contentLength?.takeIf { it >= 0L }?.let(FileFormatUtil::formatSize) ?: unknown
    val modText = remote.lastModifiedMs?.takeIf { it > 0L }?.let { formatSyncTimestamp(it, unknown) } ?: unknown
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sync_webdav_conflict_title)) },
        text = { Text(stringResource(R.string.sync_webdav_conflict_body, sizeText, modText)) },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onOverwrite, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.sync_webdav_conflict_overwrite), color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = onPullFirst, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.sync_webdav_conflict_pull_first))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}

@Composable
private fun WebDavSyncPullPreviewDialog(
    preview: RemoteSyncPreview,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirmMerge: (restoreSecrets: Boolean) -> Unit,
) {
    var restoreSecrets by remember(preview) { mutableStateOf(preview.includeSecrets) }
    val exportedText = formatSyncTimestamp(preview.exportedAtMs, stringResource(R.string.sync_webdav_unknown))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sync_webdav_pull_preview_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(
                        R.string.sync_webdav_pull_preview_counts,
                        exportedText,
                        preview.webDavCount,
                        preview.smbCount,
                        preview.pinnedFolderCount,
                        preview.historyCount,
                        preview.folderPlaybackPrefsCount,
                        preview.extensionCount,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(stringResource(R.string.sync_webdav_pull_preview_merge_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (preview.incognitoActive) {
                    Text(stringResource(R.string.sync_webdav_pull_incognito_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                if (preview.includeSecrets) {
                    Spacer(Modifier.height(2.dp))
                    SyncCheckboxRow(restoreSecrets, !busy, stringResource(R.string.ui_backup_restore_secrets)) { restoreSecrets = it }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { onConfirmMerge(restoreSecrets && preview.includeSecrets) }, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.sync_webdav_pull_confirm_action))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}

private fun Context.syncStr(resId: Int, fallback: String, vararg args: Any): String =
    localizedStringOrFallback(resId, fallback, *args)

private fun validateDraft(draft: SyncDraftState) =
    validateAndNormalizeSyncTarget(draft.baseUrl, draft.remoteDirectory, draft.remoteFileName, draft.allowCleartext)

internal fun WebDavSyncConfig.toDraftState(existingActionPassphrase: String = ""): SyncDraftState = SyncDraftState(
    baseUrl = baseUrl,
    remoteDirectory = remoteDirectory.ifBlank { DEFAULT_SYNC_REMOTE_DIRECTORY },
    remoteFileName = remoteFileName.ifBlank { DEFAULT_SYNC_REMOTE_FILE_NAME },
    username = username,
    password = password,
    allowCleartext = baseUrl.startsWith("http://", ignoreCase = true),
    allowInsecureTls = allowInsecureTls,
    includeSecrets = includeSecrets,
    rememberPassphrase = rememberBackupPassphrase,
    savedPassphrase = savedBackupPassphrase,
    actionPassphrase = if (rememberBackupPassphrase && savedBackupPassphrase.isNotEmpty()) savedBackupPassphrase else existingActionPassphrase,
    lastPushAtMs = lastPushAtMs,
    lastPullAtMs = lastPullAtMs,
    lastRemoteEtag = lastRemoteEtag,
    isSavedConfig = isConfigured,
    credentialUnavailable = credentialUnavailable,
)

private fun formatSyncTimestamp(epochMs: Long, fallback: String): String =
    if (epochMs <= 0L) fallback else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))

private fun formatValidationError(context: Context, errorCode: SyncTargetValidationError?): String = when (errorCode) {
    SyncTargetValidationError.EMPTY_URL -> context.syncStr(R.string.sync_webdav_val_empty_url, "Enter a WebDAV server URL")
    SyncTargetValidationError.INVALID_SCHEME -> context.syncStr(R.string.sync_webdav_val_invalid_scheme, "URL must start with https:// or http://")
    SyncTargetValidationError.CLEARTEXT_CONFIRMATION_REQUIRED -> context.syncStr(R.string.sync_webdav_val_cleartext_required, "Confirm http:// before saving")
    SyncTargetValidationError.MISSING_HOST -> context.syncStr(R.string.sync_webdav_val_missing_host, "Missing valid host or IP")
    SyncTargetValidationError.USERINFO_FORBIDDEN -> context.syncStr(R.string.sync_webdav_val_userinfo, "URL cannot contain user:password@")
    SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN -> context.syncStr(R.string.sync_webdav_val_query_fragment, "Cannot contain ? or #")
    SyncTargetValidationError.CONTROL_CHAR_FORBIDDEN -> context.syncStr(R.string.sync_webdav_val_control_char, "Contains invalid control characters")
    SyncTargetValidationError.INVALID_URL, null -> context.syncStr(R.string.sync_webdav_val_invalid_url, "Invalid server URL format")
    SyncTargetValidationError.INVALID_DIRECTORY -> context.syncStr(R.string.sync_webdav_val_invalid_dir, "Invalid remote directory")
    SyncTargetValidationError.DIRECTORY_DEPTH_EXCEEDED -> context.syncStr(R.string.sync_webdav_val_dir_depth, "Directory depth exceeds 4")
    SyncTargetValidationError.INVALID_FILE_NAME -> context.syncStr(R.string.sync_webdav_val_invalid_file, "Invalid .uvubak filename")
}

private fun formatSyncTestResult(context: Context, result: SyncConnectionTestResult): SyncStatusNotice = when (result) {
    is SyncConnectionTestResult.Reachable -> SyncStatusNotice(
        text = if (result.directoryExists) {
            context.syncStr(R.string.sync_webdav_test_ok_exists, "Reachable — target directory exists")
        } else {
            context.syncStr(R.string.sync_webdav_test_ok_will_create, "Reachable — directory will be created on first push")
        },
        isError = false,
    )
    is SyncConnectionTestResult.AuthFailed -> SyncStatusNotice(context.syncStr(R.string.sync_webdav_test_auth_failed, "Auth failed"), true)
    is SyncConnectionTestResult.TlsUntrusted -> SyncStatusNotice(context.syncStr(R.string.sync_webdav_test_tls_untrusted, "TLS untrusted"), true)
    is SyncConnectionTestResult.Timeout -> SyncStatusNotice(context.syncStr(R.string.sync_webdav_test_timeout, "Timed out"), true)
    is SyncConnectionTestResult.RedirectRejected -> SyncStatusNotice(
        context.syncStr(R.string.sync_webdav_test_redirect, "Redirect HTTP ${result.statusCode}", result.statusCode),
        true,
    )
    is SyncConnectionTestResult.NetworkError -> SyncStatusNotice(
        context.syncStr(R.string.sync_webdav_test_network_error, "Connection failed: ${result.detail}", result.detail),
        true,
    )
}

private fun formatSyncError(context: Context, kind: SyncErrorKind, detail: String): String = when (kind) {
    SyncErrorKind.AUTH_FAILED -> context.syncStr(R.string.sync_webdav_test_auth_failed, "Auth failed")
    SyncErrorKind.TLS_UNTRUSTED -> context.syncStr(R.string.sync_webdav_test_tls_untrusted, "TLS untrusted")
    SyncErrorKind.TIMEOUT -> context.syncStr(R.string.sync_webdav_test_timeout, "Timed out")
    SyncErrorKind.NOT_FOUND -> context.syncStr(R.string.sync_webdav_err_not_found, "No remote snapshot found")
    SyncErrorKind.SIZE_LIMIT_EXCEEDED -> context.syncStr(R.string.sync_webdav_err_size_limit, "Snapshot exceeds 8 MiB limit")
    SyncErrorKind.REDIRECT_REJECTED -> context.syncStr(R.string.sync_webdav_err_redirect_blocked, "Upload blocked on redirect")
    SyncErrorKind.REDIRECT_DOWNGRADE -> context.syncStr(R.string.sync_webdav_err_downgrade_blocked, "HTTPS to HTTP downgrade rejected")
    SyncErrorKind.INVALID_PAYLOAD,
    SyncErrorKind.HTTP_ERROR,
    SyncErrorKind.NETWORK_ERROR -> context.syncStr(R.string.sync_webdav_err_generic, "Sync failed: $detail", detail)
}

private fun formatPullSuccessMessage(context: Context, outcome: SyncPullApplyOutcome.Success): String {
    val s = outcome.summary
    return if (outcome.incognitoSkippedHistory) {
        context.syncStr(R.string.sync_webdav_pull_success_incognito, "Merged (incognito)", s.webDavCount, s.smbCount, s.pinnedFolderCount, s.extensionCount)
    } else {
        context.syncStr(R.string.sync_webdav_pull_success, "Merged", s.webDavCount, s.smbCount, s.pinnedFolderCount, s.historyCount, s.folderPlaybackPrefsCount, s.extensionCount)
    }
}
