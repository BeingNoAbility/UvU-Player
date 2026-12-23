package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.DatabaseLocationStore
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import io.github.beingnoability.uvuplayer.ui.browser.FolderCoverRepositoryProvider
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

private data class DbLocationDescriptor(
    val value: String,
    @param:StringRes val labelRes: Int,
    @param:StringRes val subtitleRes: Int,
)

private val DB_LOCATION_DESCRIPTORS = listOf(
    DbLocationDescriptor(
        value = DatabaseLocationStore.INTERNAL,
        labelRes = R.string.ui_storage_db_internal_label,
        subtitleRes = R.string.ui_storage_db_internal_subtitle,
    ),
    DbLocationDescriptor(
        value = DatabaseLocationStore.EXTERNAL,
        labelRes = R.string.ui_storage_db_external_label,
        subtitleRes = R.string.ui_storage_db_external_subtitle,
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
                        title = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_temp_title,
                            "Playback temp cache",
                        ),
                        subtitle = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_temp_subtitle,
                            "Temporary buffers, subtitles, and frame captures",
                        ),
                        sizeBytes = sizeOfTempFiles(context),
                        includeInClearAll = true,
                        requiresConfirm = false,
                        clearAction = { withContext(Dispatchers.IO) { clearTempFiles(context) } },
                    ),
                )
                add(
                    StorageBucketUiEntry(
                        id = "diagnostic_logs",
                        title = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_logs_title,
                            "Diagnostic log files",
                        ),
                        subtitle = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_logs_subtitle,
                            "Local troubleshooting logs",
                        ),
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
                        id = "folder_covers",
                        title = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_folder_covers_title,
                            "Folder cover cache",
                        ),
                        subtitle = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_folder_covers_subtitle,
                            "Cached folder thumbnails for grid view",
                        ),
                        sizeBytes = FolderCoverRepositoryProvider.get(context).diskCacheBytes(),
                        includeInClearAll = true,
                        requiresConfirm = false,
                        clearAction = {
                            withContext(Dispatchers.IO) {
                                FolderCoverRepositoryProvider.get(context).clearAllCaches()
                            }
                        },
                    ),
                )
                add(
                    StorageBucketUiEntry(
                        id = "playback_thumbnails",
                        title = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_thumbs_title,
                            "Continue Watching thumbnails",
                        ),
                        subtitle = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_thumbs_subtitle,
                            "History cover frames (recaptured on next playback)",
                        ),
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
                        title = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_fonts_title,
                            "Imported subtitle fonts",
                        ),
                        subtitle = context.localizedStringOrFallback(
                            R.string.ui_storage_bucket_fonts_subtitle,
                            "Manually imported custom fonts (must re-import if cleared)",
                        ),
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

    val defaultTempTitle = stringResource(R.string.ui_storage_bucket_temp_title)
    val defaultLogsTitle = stringResource(R.string.ui_storage_bucket_logs_title)
    val clearAllTitles = remember(entries, defaultTempTitle, defaultLogsTitle) {
        entries.filter { it.includeInClearAll }.map { it.title }.ifEmpty {
            listOf(defaultTempTitle, defaultLogsTitle)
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
                Text(stringResource(R.string.ui_storage_header_title), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(
                    stringResource(
                        R.string.ui_storage_header_summary,
                        formatStorageBytes(clearableSize),
                        formatStorageBytes(totalSize),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // TV 端即使 0 B 也保持 enabled = true 防右栏焦点锁死，点击给出轻量提示
            FilledTonalButton(
                enabled = isTv || clearableSize > 0L,
                onClick = {
                    if (clearableSize <= 0L) {
                        showMessage?.invoke(
                            context.localizedStringOrFallback(
                                R.string.ui_storage_nothing_to_clear,
                                "No cache available to quick clear",
                            ),
                        )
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
                Text(stringResource(R.string.ui_storage_clear_all))
            }
        }

        UvUAdvancedFoldout(
            title = stringResource(R.string.ui_storage_manage_by_item),
            summary = if (entries.isEmpty()) {
                stringResource(R.string.ui_loading)
            } else {
                stringResource(R.string.ui_storage_manage_summary, entries.size)
            },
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
                        trailingText = if (entry.sizeBytes > 0L) {
                            FileFormatUtil.formatSize(entry.sizeBytes)
                        } else {
                            stringResource(R.string.ui_storage_empty_badge)
                        },
                        enabled = isTv || entry.sizeBytes > 0L,
                        onClick = {
                            if (entry.sizeBytes <= 0L) {
                                showMessage?.invoke(
                                    context.localizedStringOrFallback(
                                        R.string.ui_storage_already_empty,
                                        "${entry.title} is already empty",
                                        entry.title,
                                    ),
                                )
                            } else if (entry.requiresConfirm) {
                                pendingConfirmEntry = entry
                            } else {
                                scope.launch {
                                    entry.clearAction()
                                    recompute()
                                    showMessage?.invoke(
                                        context.localizedStringOrFallback(
                                            R.string.ui_storage_cleared_item,
                                            "Cleared ${entry.title}",
                                            entry.title,
                                        ),
                                    )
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
        val joinedTitles = clearAllTitles.joinToString(stringResource(R.string.ui_list_separator))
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
            title = { Text(stringResource(R.string.ui_storage_clear_all)) },
            text = {
                Text(stringResource(R.string.ui_storage_clear_all_body, joinedTitles))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearAllConfirm = false
                        scope.launch {
                            entries.filter { it.includeInClearAll }.forEach { bucket ->
                                runSuspendCatching { bucket.clearAction() }
                            }
                            recompute()
                            showMessage?.invoke(
                                context.localizedStringOrFallback(
                                    R.string.ui_storage_clear_all_done,
                                    "Quick clear completed",
                                ),
                            )
                            if (isTv && firstActionFocusRequester != null) {
                                withFrameNanos { }
                                runCatching { firstActionFocusRequester.requestFocus() }
                            }
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_clear_cache)) }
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
                ) { Text(stringResource(R.string.ui_action_cancel)) }
            },
        )
    }

    pendingConfirmEntry?.let { target ->
        AlertDialog(
            onDismissRequest = {
                pendingConfirmEntry = null
                pendingRefocusBucketId = target.id
            },
            title = { Text(stringResource(R.string.ui_storage_clear_item_title, target.title)) },
            text = {
                Text(
                    stringResource(
                        R.string.ui_storage_clear_item_body,
                        target.title,
                        FileFormatUtil.formatSize(target.sizeBytes),
                        target.subtitle,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirmEntry = null
                        scope.launch {
                            runSuspendCatching { target.clearAction() }
                            recompute()
                            showMessage?.invoke(
                                context.localizedStringOrFallback(
                                    R.string.ui_storage_cleared_item,
                                    "Cleared ${target.title}",
                                    target.title,
                                ),
                            )
                            pendingRefocusBucketId = target.id
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_storage_confirm_clear), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingConfirmEntry = null
                        pendingRefocusBucketId = target.id
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_action_cancel)) }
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

    val dbOptions = DB_LOCATION_DESCRIPTORS.map {
        UvUPickerOption(
            value = it.value,
            label = stringResource(it.labelRes),
            subtitle = stringResource(it.subtitleRes),
        )
    }
    val currentLabel = dbOptions.firstOrNull { it.value == dbLocation }?.label
        ?: stringResource(R.string.ui_storage_db_internal_label)
    UvUPickerRow(
        title = stringResource(R.string.ui_storage_db_title),
        subtitle = dbStatusMessage ?: stringResource(R.string.ui_storage_db_subtitle),
        valueLabel = currentLabel,
        onClick = { showPicker = true },
    )

    if (showPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_storage_db_title),
            options = dbOptions,
            selectedValue = dbLocation,
            onSelect = { target ->
                if (target != dbLocation) {
                    scope.launch {
                        val ok = UvuDatabaseProvider.switchLocation(context, target)
                        dbLocation = withContext(Dispatchers.IO) { UvuDatabaseProvider.currentLocation(context) }
                        val resolvedTargetLabel = DB_LOCATION_DESCRIPTORS
                            .firstOrNull { it.value == dbLocation }
                            ?.let { context.localizedStringOrFallback(it.labelRes, dbLocation) }
                            ?: target
                        dbStatusMessage = if (ok) {
                            context.localizedStringOrFallback(
                                R.string.ui_storage_db_switched,
                                "Switched to $resolvedTargetLabel",
                                resolvedTargetLabel,
                            )
                        } else {
                            context.localizedStringOrFallback(
                                R.string.ui_storage_db_switch_failed,
                                "Migration failed; kept previous storage location",
                            )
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
}
