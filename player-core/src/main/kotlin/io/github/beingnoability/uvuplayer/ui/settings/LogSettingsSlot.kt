package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchDocumentTree
import kotlinx.coroutines.launch

private data class LogLevelDescriptor(
    val value: String,
    @param:StringRes val subtitleRes: Int,
)

private val MPV_LOG_LEVEL_DESCRIPTORS = listOf(
    LogLevelDescriptor("error", R.string.ui_log_level_error),
    LogLevelDescriptor("warn", R.string.ui_log_level_warn),
    LogLevelDescriptor("info", R.string.ui_log_level_info),
    LogLevelDescriptor("v", R.string.ui_log_level_verbose),
    LogLevelDescriptor("debug", R.string.ui_log_level_debug),
    LogLevelDescriptor("trace", R.string.ui_log_level_trace),
)

private val APP_LOG_LEVEL_DESCRIPTORS = listOf(
    LogLevelDescriptor("error", R.string.ui_log_level_error),
    LogLevelDescriptor("warn", R.string.ui_log_level_warn),
    LogLevelDescriptor("info", R.string.ui_log_level_info),
    LogLevelDescriptor("debug", R.string.ui_log_level_debug),
    LogLevelDescriptor("trace", R.string.ui_log_level_trace),
)

@Composable
fun LogSettingsSlot(
    repository: SettingsRepository,
    isTv: Boolean = rememberIsTvDevice(),
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var dirErrorMessage by remember { mutableStateOf<String?>(null) }
    var showMpvLevelPicker by remember { mutableStateOf(false) }
    var showAppLevelPicker by remember { mutableStateOf(false) }
    val supportsSafTree = remember(context) { hasOpenDocumentTreeHandler(context) }

    val pickDirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            val granted = runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }.isSuccess
            if (granted) {
                dirErrorMessage = null
                scope.launch {
                    repository.update { it.copy(logging = it.logging.copy(logDirUri = uri.toString())) }
                }
            } else {
                dirErrorMessage = context.localizedStringOrFallback(
                    R.string.ui_log_dir_permission_failed,
                    "Folder permission failed; logs cannot be written there. Please choose again",
                )
                AndroidAppLogger.get(context).appEvent(
                    "settings",
                    "Failed to persist log directory URI permission: $uri",
                    LogLevel.WARN,
                )
            }
        }
    }

    val logging = state.logging
    UvUSwitchRow(
        title = stringResource(R.string.ui_log_enable_title),
        subtitle = stringResource(R.string.ui_log_enable_subtitle),
        checked = logging.enableLogs,
        onCheckedChange = { v -> scope.launch { repository.update { it.copy(logging = it.logging.copy(enableLogs = v)) } } },
    )

    if (logging.enableLogs) {
        UvUSettingDivider()
        UvUPickerRow(
            title = stringResource(R.string.ui_log_mpv_level_title),
            valueLabel = logging.logLevel,
            onClick = { showMpvLevelPicker = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = stringResource(R.string.ui_log_app_level_title),
            valueLabel = logging.appLogLevel,
            onClick = { showAppLevelPicker = true },
        )
        UvUSettingDivider()
        if (supportsSafTree) {
            val dirDisplay = logging.logDirUri?.let {
                runCatching { it.toUri().lastPathSegment ?: it }.getOrDefault(it)
            } ?: stringResource(R.string.ui_log_dir_unset)
            UvUActionRow(
                title = stringResource(R.string.ui_log_dir_title),
                subtitle = dirDisplay,
                trailingText = stringResource(R.string.ui_action_select),
                onClick = {
                    safeLaunchDocumentTree(
                        launcher = pickDirLauncher,
                        onUnavailable = {
                            dirErrorMessage = context.localizedStringOrFallback(
                                R.string.ui_log_no_saf_picker_error,
                                "No system folder picker on this device; use adb logcat to inspect diagnostic logs",
                            )
                        },
                    )
                },
            )
        } else {
            Text(
                text = stringResource(R.string.ui_log_no_saf_picker_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        dirErrorMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }

    if (showMpvLevelPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_log_mpv_level_title),
            options = MPV_LOG_LEVEL_DESCRIPTORS.map {
                UvUPickerOption(it.value, it.value, stringResource(it.subtitleRes))
            },
            selectedValue = logging.logLevel,
            onSelect = { level -> scope.launch { repository.update { it.copy(logging = it.logging.copy(logLevel = level)) } } },
            onDismiss = { showMpvLevelPicker = false },
            isTv = isTv,
        )
    }

    if (showAppLevelPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_log_app_level_title),
            options = APP_LOG_LEVEL_DESCRIPTORS.map {
                UvUPickerOption(it.value, it.value, stringResource(it.subtitleRes))
            },
            selectedValue = logging.appLogLevel,
            onSelect = { level -> scope.launch { repository.update { it.copy(logging = it.logging.copy(appLogLevel = level)) } } },
            onDismiss = { showAppLevelPicker = false },
            isTv = isTv,
        )
    }
}
