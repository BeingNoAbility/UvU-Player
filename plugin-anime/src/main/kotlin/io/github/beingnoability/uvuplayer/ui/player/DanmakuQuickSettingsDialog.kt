package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.plugin.DanmakuMatchStatus
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.abs

private data class AreaPreset(
    @param:StringRes val labelRes: Int,
    val value: Float,
)

private val DANMAKU_AREA_PRESETS = listOf(
    AreaPreset(R.string.anime_area_quarter, 0.25f),
    AreaPreset(R.string.anime_area_half, 0.50f),
    AreaPreset(R.string.anime_area_anti_sub, 0.75f),
    AreaPreset(R.string.anime_area_full, 1.0f),
)

/**
 * 纯净版播放器内弹幕快捷设置（仅管理弹幕域，与评论条目切换完全解耦）：
 * - 手机竖屏采用零压暗透明暗幕 `ModalBottomSheet`（高度封顶 <= 56% 且不遮挡顶部 16:9 画面，实时预览弹幕变化）；
 * - 横屏与 Android TV 采用右侧半透明暗色抽屉（TV 抽屉垂直焦点行严控 <= 8 个焦停）；
 * - 支持一键「手动匹配」、「设为无弹幕 / 恢复自动匹配」与本地 XML 导入。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DanmakuQuickSettingsDialog(
    config: DanmakuConfig,
    matchStatus: DanmakuMatchStatus,
    officialShiftSec: Int,
    backendReady: Boolean,
    danmakuFeatureEnabled: Boolean,
    usingBuiltInGateway: Boolean,
    canImportLocalXml: Boolean,
    loadedCount: Int,
    onConfigChange: (DanmakuConfig) -> Unit,
    onOpenManualMatch: () -> Unit,
    onClearMatch: () -> Unit,
    onResetAutoMatch: () -> Unit,
    onImportLocalXml: () -> Unit,
    onOpenSourceSetup: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val showImportXml = !isTv || canImportLocalXml
    val isManuallyCleared = matchStatus is DanmakuMatchStatus.ClearedByUser
    val firstFocusRequester = remember { FocusRequester() }
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    val statusText = formatMatchStatusSubtitle(matchStatus, loadedCount)
    val statusIsError = matchStatus is DanmakuMatchStatus.NetworkError ||
        matchStatus is DanmakuMatchStatus.RateLimited ||
        matchStatus is DanmakuMatchStatus.AuthError

    val panelContent: @Composable (Modifier) -> Unit = { contentModifier ->
        Column(modifier = contentModifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.anime_action_danmaku_settings),
                        style = if (isTv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.anime_done))
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))

            LazyColumn(
                modifier = Modifier.weight(1f, fill = useRightDrawer).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "switch-enabled") {
                    UvUSwitchRow(
                        title = stringResource(R.string.anime_quick_show_danmaku),
                        checked = config.enabled,
                        onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 2.dp,
                        modifier = Modifier.focusRequester(firstFocusRequester),
                    )
                }
                if (statusIsError) {
                    item(key = "gateway-degraded-banner") {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = if (usingBuiltInGateway) {
                                        stringResource(R.string.anime_quick_gateway_degraded_builtin)
                                    } else {
                                        stringResource(R.string.anime_quick_gateway_degraded_custom)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                OutlinedButton(
                                    onClick = onOpenSourceSetup,
                                    modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                                ) {
                                    Text(
                                        stringResource(R.string.anime_quick_configure_dandan),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "match-actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenManualMatch,
                            enabled = backendReady && danmakuFeatureEnabled,
                            modifier = Modifier.weight(1f).tvFocusHighlight(),
                        ) {
                            Text(
                                stringResource(R.string.anime_quick_manual_match),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isManuallyCleared) {
                            FilledTonalButton(
                                onClick = onResetAutoMatch,
                                enabled = danmakuFeatureEnabled,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text(
                                    stringResource(R.string.anime_quick_reset_auto_match),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onClearMatch,
                                enabled = danmakuFeatureEnabled,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text(
                                    stringResource(R.string.anime_quick_clear_danmaku),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (showImportXml) {
                    item(key = "import-xml") {
                        OutlinedButton(
                            onClick = onImportLocalXml,
                            enabled = danmakuFeatureEnabled,
                            modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                        ) {
                            Text(
                                stringResource(R.string.anime_quick_import_xml_full),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                item(key = "div-1") { HorizontalDivider(Modifier.padding(vertical = 2.dp)) }

                item(key = "slider-opacity") {
                    UvUDeferredSliderRow(
                        title = stringResource(R.string.anime_quick_opacity),
                        valueLabel = { "%.0f%%".format(it * 100) },
                        value = config.opacity,
                        valueRange = 0.2f..1f,
                        onCommitValue = { onConfigChange(config.copy(opacity = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-fontsize") {
                    val autoLabel = stringResource(R.string.anime_auto)
                    UvUDeferredSliderRow(
                        title = stringResource(R.string.anime_quick_font_size),
                        valueLabel = { if (it <= 0f) autoLabel else "%.0f".format(it) },
                        value = config.fontSize.coerceIn(0f, 48f),
                        valueRange = 0f..48f,
                        onCommitValue = { onConfigChange(config.copy(fontSize = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-speed") {
                    UvUDeferredSliderRow(
                        title = stringResource(R.string.anime_quick_scroll_speed),
                        valueLabel = { "%.1fx".format(it) },
                        value = config.speedMultiplier,
                        valueRange = 0.5f..2f,
                        onCommitValue = { onConfigChange(config.copy(speedMultiplier = it)) },
                        isTv = isTv,
                    )
                }

                // 4 档显示区域快捷筹码
                item(key = "chips-area") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.anime_quick_display_area), style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val selectedPreset = DANMAKU_AREA_PRESETS.minByOrNull { abs(it.value - config.displayArea) }
                            DANMAKU_AREA_PRESETS.forEach { preset ->
                                val selected = preset == selectedPreset
                                CompactChoiceChipButton(
                                    label = stringResource(preset.labelRes),
                                    selected = selected,
                                    onClick = { onConfigChange(config.copy(displayArea = preset.value)) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                // 5 键单行时间偏移步进条
                item(key = "stepper-offset") {
                    val off = config.timeOffsetSec.coerceIn(-60.0, 60.0)
                    val syncLabel = stringResource(R.string.anime_quick_offset_sync)
                    val offsetText = when {
                        abs(off) < 0.05 -> syncLabel
                        off > 0 -> "+%.1fs".format(off)
                        else -> "%.1fs".format(off)
                    }
                    fun nudge(delta: Double) {
                        val next = (off + delta).coerceIn(-60.0, 60.0)
                        onConfigChange(config.copy(timeOffsetSec = next))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.anime_quick_time_offset), style = MaterialTheme.typography.bodyMedium)
                            if (officialShiftSec != 0) {
                                val sign = if (officialShiftSec > 0) "+" else ""
                                Text(
                                    text = stringResource(R.string.anime_quick_official_shift, "${sign}${officialShiftSec}s"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .tvFocusHighlight(shape = RoundedCornerShape(6.dp))
                                        .clickable {
                                            onConfigChange(config.copy(timeOffsetSec = officialShiftSec.toDouble()))
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CompactStepperButton("-2s", onClick = { nudge(-2.0) }, modifier = Modifier.weight(1f))
                            CompactStepperButton("-0.5", onClick = { nudge(-0.5) }, modifier = Modifier.weight(1f))
                            CompactChoiceChipButton(
                                label = offsetText,
                                selected = abs(off) >= 0.05,
                                onClick = { onConfigChange(config.copy(timeOffsetSec = 0.0)) },
                                compactText = true,
                                modifier = Modifier.weight(1.25f),
                            )
                            CompactStepperButton("+0.5", onClick = { nudge(0.5) }, modifier = Modifier.weight(1f))
                            CompactStepperButton("+2s", onClick = { nudge(2.0) }, modifier = Modifier.weight(1f))
                        }
                    }
                }

                // 单行 4-chip 屏蔽类型组
                item(key = "chips-filter") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.anime_quick_filter_types), style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CompactFilterToggleChip(
                                label = stringResource(R.string.anime_filter_scroll),
                                blocked = config.hideScroll,
                                onClick = { onConfigChange(config.copy(hideScroll = !config.hideScroll)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = stringResource(R.string.anime_filter_top),
                                blocked = config.hideTop,
                                onClick = { onConfigChange(config.copy(hideTop = !config.hideTop)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = stringResource(R.string.anime_filter_bottom),
                                blocked = config.hideBottom,
                                onClick = { onConfigChange(config.copy(hideBottom = !config.hideBottom)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = stringResource(R.string.anime_filter_colored),
                                blocked = config.hideColored,
                                onClick = { onConfigChange(config.copy(hideColored = !config.hideColored)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                item(key = "bottom-pad") { Spacer(Modifier.padding(bottom = 6.dp)) }
            }
        }
    }

    if (useRightDrawer) {
        val overlay = UvUDesignTokens.overlay
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(overlay.scrim.copy(alpha = 0.42f))
                    .pointerInput(Unit) {
                        detectTapGestures { latestOnDismiss() }
                    },
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .then(modifier)
                    .fillMaxHeight()
                    .width(if (isTv) 420.dp else 348.dp)
                    .pointerInput(Unit) {
                        detectTapGestures { /* 拦截抽屉内部空白点击 */ }
                    }
                    .focusProperties { left = FocusRequester.Cancel }
                    .focusGroup(),
                color = overlay.panelSurface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                panelContent(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(
                            WindowInsets.statusBars
                                .union(WindowInsets.navigationBars)
                                .union(WindowInsets.displayCutout),
                        )
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                )
            }
        }
    } else {
        // 手机竖屏：透明暗幕 ModalBottomSheet，高度严格控制在顶部 16:9 视频画面下方，支持实时无遮挡预览
        val windowHeightDp = rememberWindowContainerHeightDp()
        val windowWidthDp = rememberWindowContainerWidthDp()
        val maxSheetHeight = minOf(
            windowHeightDp * 0.56f,
            (windowHeightDp - windowWidthDp * 9f / 16f - 56.dp).coerceAtLeast(260.dp),
        )
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            scrimColor = Color.Transparent,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 6.dp,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            dragHandle = null,
            contentWindowInsets = { WindowInsets(0) },
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            panelContent(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun CompactChoiceChipButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compactText: Boolean = false,
) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
        colors = if (selected) {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        } else {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = modifier.tvFocusHighlight(),
    ) {
        Text(
            text = label,
            style = if (compactText) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CompactStepperButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
        modifier = modifier.tvFocusHighlight(),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun CompactFilterToggleChip(
    label: String,
    blocked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
        colors = if (blocked) {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        } else {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = modifier.tvFocusHighlight(),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            textDecoration = if (blocked) TextDecoration.LineThrough else TextDecoration.None,
            fontWeight = if (blocked) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
internal fun formatMatchStatusSubtitle(status: DanmakuMatchStatus, loadedCount: Int): String = when (status) {
    is DanmakuMatchStatus.Matched -> {
        val methodLabel = when (status.method) {
            DanmakuMatchMethod.HASH -> stringResource(R.string.anime_status_method_hash)
            DanmakuMatchMethod.MANUAL -> stringResource(R.string.anime_status_method_manual)
            DanmakuMatchMethod.BILI_XML -> stringResource(R.string.anime_status_method_local_xml)
            DanmakuMatchMethod.BANGUMI_DATABASE -> stringResource(R.string.anime_status_method_bangumi_link)
            DanmakuMatchMethod.DANDANPLAY_DATABASE -> stringResource(R.string.anime_status_method_folder_cache)
            DanmakuMatchMethod.FILENAME_SEARCH -> stringResource(R.string.anime_status_method_filename_search)
            DanmakuMatchMethod.TMDB_DATABASE,
            DanmakuMatchMethod.TMDB_PATH,
            DanmakuMatchMethod.TMDB_QUICK,
            -> stringResource(R.string.anime_brand_tmdb)
            DanmakuMatchMethod.NONE -> stringResource(R.string.anime_status_method_matched)
        }
        val epTitle = status.episodeTitle.takeIf { it.isNotBlank() }
        if (epTitle != null) {
            stringResource(
                R.string.anime_match_status_matched_with_ep,
                status.seriesTitle,
                epTitle,
                methodLabel,
                status.count,
            )
        } else {
            stringResource(
                R.string.anime_match_status_matched,
                status.seriesTitle,
                methodLabel,
                status.count,
            )
        }
    }
    DanmakuMatchStatus.ClearedByUser -> stringResource(R.string.anime_match_status_cleared_by_user)
    is DanmakuMatchStatus.NoMatch -> stringResource(R.string.anime_match_status_no_match)
    is DanmakuMatchStatus.NetworkError -> stringResource(R.string.anime_match_status_network_error)
    is DanmakuMatchStatus.RateLimited -> {
        status.retryAfterSec?.let { sec ->
            stringResource(R.string.anime_match_status_rate_limited_retry, sec)
        } ?: stringResource(R.string.anime_match_status_rate_limited)
    }
    is DanmakuMatchStatus.AuthError -> stringResource(R.string.anime_match_status_auth_error)
    DanmakuMatchStatus.Matching -> stringResource(R.string.anime_match_status_matching)
    DanmakuMatchStatus.Idle -> if (loadedCount > 0) {
        stringResource(R.string.anime_match_status_loaded_count, loadedCount)
    } else {
        stringResource(R.string.anime_match_status_idle)
    }
}
