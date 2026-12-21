package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

private val MPV_LOG_LEVEL_OPTIONS = listOf(
    UvUPickerOption("error", "error", "仅错误"),
    UvUPickerOption("warn", "warn", "警告及以上"),
    UvUPickerOption("info", "info", "常规（推荐）"),
    UvUPickerOption("v", "v", "详细"),
    UvUPickerOption("debug", "debug", "调试"),
    UvUPickerOption("trace", "trace", "最详细"),
)

private val APP_LOG_LEVEL_OPTIONS = listOf(
    UvUPickerOption("error", "error", "仅错误"),
    UvUPickerOption("warn", "warn", "警告及以上"),
    UvUPickerOption("info", "info", "常规（推荐）"),
    UvUPickerOption("debug", "debug", "调试"),
    UvUPickerOption("trace", "trace", "最详细"),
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
                    repository.update { it.copy(logDirUri = uri.toString()) }
                }
            } else {
                dirErrorMessage = "目录授权失败，日志将无法写入该目录，请重新选择"
                AndroidAppLogger.get(context).appEvent(
                    "settings",
                    "日志目录持久化权限授权失败: $uri",
                    LogLevel.WARN,
                )
            }
        }
    }

    UvUSwitchRow(
        title = "启用诊断日志",
        subtitle = "默认关闭；排查播放问题时可按需开启",
        checked = state.enableLogs,
        onCheckedChange = { v -> scope.launch { repository.update { it.copy(enableLogs = v) } } },
    )

    if (state.enableLogs) {
        UvUSettingDivider()
        UvUPickerRow(
            title = "内核日志级别 (mpv)",
            valueLabel = state.logLevel,
            onClick = { showMpvLevelPicker = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = "应用日志级别",
            valueLabel = state.appLogLevel,
            onClick = { showAppLevelPicker = true },
        )
        UvUSettingDivider()
        if (supportsSafTree) {
            val dirDisplay = state.logDirUri?.let {
                runCatching { Uri.parse(it).lastPathSegment ?: it }.getOrDefault(it)
            } ?: "未选择"
            UvUActionRow(
                title = "日志输出目录",
                subtitle = dirDisplay,
                trailingText = "选择",
                onClick = {
                    safeLaunchDocumentTree(
                        launcher = pickDirLauncher,
                        onUnavailable = {
                            dirErrorMessage = "当前设备无系统目录选择器，建议通过 adb logcat 查看诊断日志"
                        },
                    )
                },
            )
        } else {
            Text(
                text = "当前设备无系统目录选择器，日志保存在应用内部缓存目录，也可通过 adb logcat 查看。",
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
            title = "内核日志级别 (mpv)",
            options = MPV_LOG_LEVEL_OPTIONS,
            selectedValue = state.logLevel,
            onSelect = { level -> scope.launch { repository.update { it.copy(logLevel = level) } } },
            onDismiss = { showMpvLevelPicker = false },
            isTv = isTv,
        )
    }

    if (showAppLevelPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "应用日志级别",
            options = APP_LOG_LEVEL_OPTIONS,
            selectedValue = state.appLogLevel,
            onSelect = { level -> scope.launch { repository.update { it.copy(appLogLevel = level) } } },
            onDismiss = { showAppLevelPicker = false },
            isTv = isTv,
        )
    }
}
