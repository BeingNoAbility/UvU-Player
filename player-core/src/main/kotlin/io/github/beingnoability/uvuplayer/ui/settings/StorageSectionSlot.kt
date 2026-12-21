package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.DatabaseLocationStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.player.PlaybackTempFileSession
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val DB_LOCATION_OPTIONS = listOf(
    UvUPickerOption(
        value = DatabaseLocationStore.INTERNAL,
        label = "应用私有目录",
        subtitle = "推荐，隐私性高且无需外部存储权限",
    ),
    UvUPickerOption(
        value = DatabaseLocationStore.EXTERNAL,
        label = "外部可管理目录",
        subtitle = "保存在 Android/data 下便于手动备份",
    ),
)

/**
 * 存储占用与清理区（家电化精简命名：隐藏内部文件名与证书术语，使用合理宽度按钮）。
 */
@Composable
fun StorageSectionSlot(
    appLogger: AppLogger? = null,
    onTotalSizeChanged: ((Long) -> Unit)? = null,
    firstActionFocusRequester: FocusRequester? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logger = remember(context, appLogger) { appLogger ?: AndroidAppLogger.get(context) }
    var items by remember { mutableStateOf<List<CacheEntry>>(emptyList()) }
    var totalSize by remember { mutableLongStateOf(0L) }
    var showClearConfirm by remember { mutableStateOf(false) }

    suspend fun compute(): List<CacheEntry> = withContext(Dispatchers.IO) {
        listOf(
            CacheEntry(CacheBucket.TEMP_FILES, "播放临时缓存", sizeOfTempFiles(context)),
            CacheEntry(
                CacheBucket.PLAYBACK_THUMBNAILS,
                "继续观看缩略图",
                PlaybackThumbnailStoreProvider.get(context).totalBytes(),
            ),
            CacheEntry(
                CacheBucket.SUBTITLE_FONTS,
                "已导入字幕字体",
                SystemFonts.fontDir(context).listFiles()?.sumOf { it.length() } ?: 0L,
            ),
            CacheEntry(CacheBucket.DIAGNOSTIC_LOGS, "诊断日志文件", logger.logsSize()),
            CacheEntry(
                CacheBucket.CA_BUNDLE,
                "网络证书缓存",
                File(context.cacheDir, "system-ca-bundle.pem").takeIf { it.exists() }?.length() ?: 0L,
            ),
        )
    }

    LaunchedEffect(context, logger) {
        val list = compute()
        items = list
        totalSize = list.sumOf { it.size }
        onTotalSizeChanged?.invoke(totalSize)
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("缓存与本地存储", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    "总占用 ${FileFormatUtil.formatSize(totalSize)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = { showClearConfirm = true },
                modifier = Modifier
                    .then(
                        if (firstActionFocusRequester != null) {
                            Modifier.focusRequester(firstActionFocusRequester)
                        } else {
                            Modifier
                        },
                    )
                    .tvFocusHighlight(),
            ) {
                Text("一键清理")
            }
        }
        items.forEach { entry ->
            UvUSettingDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        FileFormatUtil.formatSize(entry.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    enabled = entry.size > 0,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { clearBucket(context, entry.bucket, logger) }
                            val list = compute()
                            items = list
                            totalSize = list.sumOf { it.size }
                            onTotalSizeChanged?.invoke(totalSize)
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("清理") }
            }
        }
        Text(
            "一键清理仅清除临时缓存、诊断日志与网络证书缓存，保留已导入字幕字体与继续观看缩略图。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("一键清理") },
            text = { Text("将清理播放临时缓存、诊断日志与网络证书缓存，已导入的字幕字体与继续观看缩略图将保留。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                clearTempFiles(context)
                                logger.clearLogs()
                                File(context.cacheDir, "system-ca-bundle.pem").takeIf { it.exists() }?.delete()
                            }
                            val list = compute()
                            items = list
                            totalSize = list.sumOf { it.size }
                            onTotalSizeChanged?.invoke(totalSize)
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("清理") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirm = false },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("取消") }
            },
        )
    }
}

/** 开发者与诊断折叠区内的数据库存储位置单行选择器。 */
@Composable
fun DatabaseLocationPickerRow(
    isTv: Boolean = rememberIsTvDevice(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dbLocation by remember { mutableStateOf(DatabaseLocationStore.INTERNAL) }
    var dbStatusMessage by remember { mutableStateOf<String?>(null) }
    var showPicker by remember { mutableStateOf(false) }

    LaunchedEffect(context) {
        dbLocation = withContext(Dispatchers.IO) { UvuDatabaseProvider.currentLocation(context) }
    }

    val currentLabel = DB_LOCATION_OPTIONS.firstOrNull { it.value == dbLocation }?.label ?: "应用私有目录"
    UvUPickerRow(
        title = "历史记录存储位置",
        subtitle = dbStatusMessage ?: "切换时自动迁移本地播放记录",
        valueLabel = currentLabel,
        onClick = { showPicker = true },
    )

    if (showPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "历史记录存储位置",
            options = DB_LOCATION_OPTIONS,
            selectedValue = dbLocation,
            onSelect = { target ->
                if (target != dbLocation) {
                    scope.launch {
                        val ok = UvuDatabaseProvider.switchLocation(context, target)
                        dbLocation = withContext(Dispatchers.IO) { UvuDatabaseProvider.currentLocation(context) }
                        dbStatusMessage = if (ok) {
                            "已切换为${DB_LOCATION_OPTIONS.firstOrNull { it.value == dbLocation }?.label ?: target}"
                        } else {
                            "迁移失败，已保留原存储位置"
                        }
                    }
                }
            },
            onDismiss = { showPicker = false },
            isTv = isTv,
        )
    }
}

internal enum class CacheBucket {
    TEMP_FILES,
    PLAYBACK_THUMBNAILS,
    SUBTITLE_FONTS,
    DIAGNOSTIC_LOGS,
    CA_BUNDLE,
}

private data class CacheEntry(val bucket: CacheBucket, val name: String, val size: Long)

private fun sizeOfTempFiles(context: Context): Long =
    PlaybackTempFileSession.totalCacheBytes(context.cacheDir)

private fun clearTempFiles(context: Context) {
    PlaybackTempFileSession.clearInactiveCache(context.cacheDir)
}

private suspend fun clearBucket(context: Context, bucket: CacheBucket, logger: AppLogger) {
    when (bucket) {
        CacheBucket.TEMP_FILES -> clearTempFiles(context)
        CacheBucket.PLAYBACK_THUMBNAILS -> PlaybackThumbnailStoreProvider.get(context).deleteAll()
        CacheBucket.SUBTITLE_FONTS -> SystemFonts.clearFonts(context)
        CacheBucket.DIAGNOSTIC_LOGS -> logger.clearLogs()
        CacheBucket.CA_BUNDLE -> File(context.cacheDir, "system-ca-bundle.pem").takeIf { it.exists() }?.delete()
    }
}
