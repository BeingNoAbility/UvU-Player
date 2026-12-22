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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.DatabaseLocationStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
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

internal data class StorageBucketUiEntry(
    val id: String,
    val title: String,
    val subtitle: String,
    val sizeBytes: Long,
    val includeInClearAll: Boolean,
    val requiresConfirm: Boolean,
    val clearAction: suspend () -> Unit,
)

/**
 * 统一存储占用与清理区：
 * - 通过 `PlayerExtensionHost.allStorageCacheBuckets()` 动态收纳插件缓存桶（`pure` 版零弹幕/匹配文案）；
 * - 顶栏「一键清理」覆盖全部 `includeInClearAll = true` 桶，保护「已导入字幕字体」与「继续观看缩略图」；
 * - 细节分项折叠默认收起（`UvUAdvancedFoldout`）；TV 端 0 B 仍保持可聚焦（防双栏右栏锁死）。
 */
@Composable
fun StorageSectionSlot(
    appLogger: AppLogger? = null,
    isTv: Boolean = rememberIsTvDevice(),
    showMessage: ((String) -> Unit)? = null,
    onTotalSizeChanged: ((Long) -> Unit)? = null,
    firstActionFocusRequester: FocusRequester? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logger = remember(context, appLogger) { appLogger ?: AndroidAppLogger.get(context) }

    var entries by remember { mutableStateOf<List<StorageBucketUiEntry>>(emptyList()) }
    var totalSize by remember { mutableLongStateOf(0L) }
    var clearableSize by remember { mutableLongStateOf(0L) }
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    var showClearAllConfirm by remember { mutableStateOf(false) }
    var pendingConfirmEntry by remember { mutableStateOf<StorageBucketUiEntry?>(null) }
    var pendingRefocusBucketId by remember { mutableStateOf<String?>(null) }

    val bucketFocusRequesters = remember(entries.map { it.id }) {
        entries.associate { it.id to FocusRequester() }
    }

    suspend fun recompute(): List<StorageBucketUiEntry> {
        val built = withContext(Dispatchers.IO) {
            val extBuckets = PlayerExtensionHost.allStorageCacheBuckets(context)
            buildList {
                add(
                    StorageBucketUiEntry(
                        id = "temp_files",
                        title = "播放临时缓存",
                        subtitle = "临时缓冲、字幕与截帧文件",
                        sizeBytes = sizeOfTempFiles(context),
                        includeInClearAll = true,
                        requiresConfirm = false,
                        clearAction = { withContext(Dispatchers.IO) { clearTempFiles(context) } },
                    ),
                )
                add(
                    StorageBucketUiEntry(
                        id = "diagnostic_logs",
                        title = "诊断日志文件",
                        subtitle = "本地排障日志",
                        sizeBytes = logger.logsSize(),
                        includeInClearAll = true,
                        requiresConfirm = false,
                        clearAction = { withContext(Dispatchers.IO) { logger.clearLogs() } },
                    ),
                )
                extBuckets.forEach { extBucket ->
                    val size = runSuspendCatching { extBucket.computeSizeBytes() }.getOrDefault(0L).coerceAtLeast(0L)
                    add(
                        StorageBucketUiEntry(
                            id = "ext:${extBucket.id}",
                            title = extBucket.title,
                            subtitle = extBucket.subtitle,
                            sizeBytes = size,
                            includeInClearAll = extBucket.includeInClearAll,
                            requiresConfirm = extBucket.requiresConfirm || !extBucket.includeInClearAll,
                            clearAction = extBucket.clear,
                        ),
                    )
                }
                add(
                    StorageBucketUiEntry(
                        id = "playback_thumbnails",
                        title = "继续观看缩略图",
                        subtitle = "历史记录封面图（清理后下次播放重新截取）",
                        sizeBytes = PlaybackThumbnailStoreProvider.get(context).totalBytes(),
                        includeInClearAll = false,
                        requiresConfirm = true,
                        clearAction = {
                            withContext(Dispatchers.IO) {
                                PlaybackThumbnailStoreProvider.get(context).deleteAll()
                            }
                        },
                    ),
                )
                add(
                    StorageBucketUiEntry(
                        id = "subtitle_fonts",
                        title = "已导入字幕字体",
                        subtitle = "手动导入的自定义字体（清理后需重新导入）",
                        sizeBytes = SystemFonts.fontDir(context).listFiles()?.sumOf { it.length() } ?: 0L,
                        includeInClearAll = false,
                        requiresConfirm = true,
                        clearAction = { withContext(Dispatchers.IO) { SystemFonts.clearFonts(context) } },
                    ),
                )
            }
        }
        entries = built
        totalSize = built.sumOf { it.sizeBytes }
        clearableSize = built.filter { it.includeInClearAll }.sumOf { it.sizeBytes }
        onTotalSizeChanged?.invoke(totalSize)
        return built
    }

    LaunchedEffect(context, logger) {
        recompute()
    }

    LaunchedEffect(isTv, pendingRefocusBucketId, detailsExpanded) {
        val targetId = pendingRefocusBucketId ?: return@LaunchedEffect
        if (!isTv || !detailsExpanded) {
            pendingRefocusBucketId = null
            return@LaunchedEffect
        }
        withFrameNanos { }
        runCatching { bucketFocusRequesters[targetId]?.requestFocus() }
        pendingRefocusBucketId = null
    }

    val clearAllTitles = remember(entries) {
        entries.filter { it.includeInClearAll }.map { it.title }.ifEmpty {
            listOf("播放临时缓存", "诊断日志文件")
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text("缓存与本地存储", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    "可一键清理 ${formatStorageBytes(clearableSize)} · 总占用 ${formatStorageBytes(totalSize)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // TV 端即使 0 B 也保持 enabled = true 防右栏焦点锁死，点击给出轻量提示
            FilledTonalButton(
                enabled = isTv || clearableSize > 0L,
                onClick = {
                    if (clearableSize <= 0L) {
                        showMessage?.invoke("当前没有可一键清理的缓存")
                    } else {
                        showClearAllConfirm = true
                    }
                },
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

        UvUAdvancedFoldout(
            title = "按项管理缓存",
            summary = if (entries.isEmpty()) "加载中..." else "共 ${entries.size} 项 · 含字体与缩略图手动管理",
            expanded = detailsExpanded,
            onToggle = { detailsExpanded = !detailsExpanded },
        ) {
            entries.forEachIndexed { idx, entry ->
                key(entry.id) {
                    if (idx > 0) UvUSettingDivider()
                    val rowFocusModifier = if (isTv) {
                        bucketFocusRequesters[entry.id]?.let { Modifier.focusRequester(it) } ?: Modifier
                    } else {
                        Modifier
                    }
                    UvUActionRow(
                        title = entry.title,
                        subtitle = entry.subtitle,
                        trailingText = if (entry.sizeBytes > 0L) FileFormatUtil.formatSize(entry.sizeBytes) else "已清空",
                        enabled = isTv || entry.sizeBytes > 0L,
                        onClick = {
                            if (entry.sizeBytes <= 0L) {
                                showMessage?.invoke("${entry.title}已清空")
                            } else if (entry.requiresConfirm) {
                                pendingConfirmEntry = entry
                            } else {
                                scope.launch {
                                    entry.clearAction()
                                    recompute()
                                    showMessage?.invoke("已清理${entry.title}")
                                }
                            }
                        },
                        modifier = rowFocusModifier,
                    )
                }
            }
        }
    }

    if (showClearAllConfirm) {
        val joinedTitles = clearAllTitles.joinToString("、")
        AlertDialog(
            onDismissRequest = {
                showClearAllConfirm = false
                if (isTv && firstActionFocusRequester != null) {
                    scope.launch {
                        withFrameNanos { }
                        runCatching { firstActionFocusRequester.requestFocus() }
                    }
                }
            },
            title = { Text("一键清理") },
            text = {
                Text("将清理$joinedTitles，已导入字幕字体与继续观看缩略图将保留。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearAllConfirm = false
                        scope.launch {
                            entries.filter { it.includeInClearAll }.forEach { bucket ->
                                runSuspendCatching { bucket.clearAction() }
                            }
                            withContext(Dispatchers.IO) { clearLegacyOrphanFiles(context) }
                            recompute()
                            showMessage?.invoke("已完成一键清理")
                            if (isTv && firstActionFocusRequester != null) {
                                withFrameNanos { }
                                runCatching { firstActionFocusRequester.requestFocus() }
                            }
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("清理") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showClearAllConfirm = false
                        if (isTv && firstActionFocusRequester != null) {
                            scope.launch {
                                withFrameNanos { }
                                runCatching { firstActionFocusRequester.requestFocus() }
                            }
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("取消") }
            },
        )
    }

    pendingConfirmEntry?.let { target ->
        AlertDialog(
            onDismissRequest = {
                pendingConfirmEntry = null
                pendingRefocusBucketId = target.id
            },
            title = { Text("清理${target.title}") },
            text = { Text("确定要清理「${target.title}」（${FileFormatUtil.formatSize(target.sizeBytes)}）吗？${target.subtitle}。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirmEntry = null
                        scope.launch {
                            runSuspendCatching { target.clearAction() }
                            recompute()
                            showMessage?.invoke("已清理${target.title}")
                            pendingRefocusBucketId = target.id
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("确认清理", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingConfirmEntry = null
                        pendingRefocusBucketId = target.id
                    },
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

private fun formatStorageBytes(bytes: Long): String =
    if (bytes <= 0L) "0 B" else FileFormatUtil.formatSize(bytes)

private fun dirBytes(dir: File): Long {
    if (!dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun sizeOfTempFiles(context: Context): Long {
    // 纳入 video-screenshots；明确排除 cacheDir/fontconfig 避免误删字体索引
    val sessionBytes = PlaybackTempFileSession.totalCacheBytes(context.cacheDir)
    val screenshotBytes = dirBytes(File(context.cacheDir, "video-screenshots"))
    return sessionBytes + screenshotBytes
}

private fun clearTempFiles(context: Context) {
    PlaybackTempFileSession.clearInactiveCache(context.cacheDir)
    File(context.cacheDir, "video-screenshots").takeIf { it.exists() }?.let {
        runCatching { it.deleteRecursively() }
    }
    clearLegacyOrphanFiles(context)
}

/** 静默清理早期版本残留的死缓存文件/目录（不包含活跃的 fontconfig 索引）。 */
private fun clearLegacyOrphanFiles(context: Context) {
    File(context.cacheDir, "system-ca-bundle.pem").takeIf { it.exists() }?.let {
        runCatching { it.delete() }
    }
    File(context.cacheDir, "mkv_fonts").takeIf { it.exists() }?.let {
        runCatching { it.deleteRecursively() }
    }
}
