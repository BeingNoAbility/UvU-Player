package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.plugin.DanmakuMatchStatus
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.abs

private data class AreaPreset(val label: String, val value: Float)

private val DANMAKU_AREA_PRESETS = listOf(
    AreaPreset("1/4", 0.25f),
    AreaPreset("半屏", 0.50f),
    AreaPreset("防挡字幕", 0.75f),
    AreaPreset("全屏", 1.0f),
)

/**
 * 紧凑版播放器内弹幕快捷设置：
 * - 手机竖屏采用零压暗透明暗幕 `ModalBottomSheet`（高度封顶 <= 56% 且不遮挡顶部 16:9 画面，实时预览弹幕变化）；
 * - 横屏与 Android TV 采用右侧半透明暗色抽屉（TV 抽屉垂直焦点行严控 <= 10 个焦停）；
 * - 低频项（合并重复、粗体、屏蔽词、描边、同屏上限、匹配气泡提醒）统一收口至「设置 → 弹幕与评论」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DanmakuQuickSettingsDialog(
    config: DanmakuConfig,
    matchStatus: DanmakuMatchStatus,
    officialShiftSec: Int,
    apiReady: Boolean,
    recognizeAnime: Boolean,
    loadedCount: Int,
    attributionLabel: String?,
    onConfigChange: (DanmakuConfig) -> Unit,
    onOpenManualMatch: () -> Unit,
    onImportLocalXml: () -> Unit,
    onChangeBangumiSubject: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val context = LocalContext.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val showImportXml = remember(context, isTv) { !isTv || hasOpenDocumentHandler(context) }
    val firstFocusRequester = remember { FocusRequester() }
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    val statusText = remember(matchStatus, loadedCount) {
        formatMatchStatusSubtitle(matchStatus, loadedCount)
    }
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
                        "弹幕设置",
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
                    Text("完成")
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 6.dp))

            LazyColumn(
                modifier = Modifier.weight(1f, fill = useRightDrawer).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "switch-enabled") {
                    UvUSwitchRow(
                        title = "显示弹幕",
                        checked = config.enabled,
                        onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 2.dp,
                        modifier = Modifier.focusRequester(firstFocusRequester),
                    )
                }
                item(key = "match-actions") {
                    Row(
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenManualMatch,
                            enabled = apiReady && recognizeAnime,
                            modifier = Modifier.weight(1f).tvFocusHighlight(),
                        ) {
                            Text("手动匹配", maxLines = 1, softWrap = false)
                        }
                        if (showImportXml) {
                            OutlinedButton(
                                onClick = onImportLocalXml,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text("导入 XML", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
                if (recognizeAnime) {
                    item(key = "bangumi-subject") {
                        OutlinedButton(
                            onClick = onChangeBangumiSubject,
                            modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                        ) {
                            Text(
                                text = attributionLabel?.let { "切换 Bangumi（$it）" } ?: "手动绑定 Bangumi 条目",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                item(key = "div-1") { HorizontalDivider(Modifier.padding(vertical = 2.dp)) }

                item(key = "slider-opacity") {
                    UvUDeferredSliderRow(
                        title = "不透明度",
                        valueLabel = { "%.0f%%".format(it * 100) },
                        value = config.opacity,
                        valueRange = 0.2f..1f,
                        onCommitValue = { onConfigChange(config.copy(opacity = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-fontsize") {
                    UvUDeferredSliderRow(
                        title = "字号",
                        valueLabel = { if (it <= 0f) "自动" else "%.0f".format(it) },
                        value = config.fontSize.coerceIn(0f, 48f),
                        valueRange = 0f..48f,
                        onCommitValue = { onConfigChange(config.copy(fontSize = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-speed") {
                    UvUDeferredSliderRow(
                        title = "滚动速度",
                        valueLabel = { "%.1fx".format(it) },
                        value = config.speedMultiplier,
                        valueRange = 0.5f..2f,
                        onCommitValue = { onConfigChange(config.copy(speedMultiplier = it)) },
                        isTv = isTv,
                    )
                }

                // 4 档显示区域快捷筹码（替换连续区域滑块）
                item(key = "chips-area") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("显示区域", style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val selectedPreset = DANMAKU_AREA_PRESETS.minByOrNull { abs(it.value - config.displayArea) }
                            DANMAKU_AREA_PRESETS.forEach { preset ->
                                val selected = preset == selectedPreset
                                CompactChoiceChipButton(
                                    label = preset.label,
                                    selected = selected,
                                    onClick = { onConfigChange(config.copy(displayArea = preset.value)) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                // 5 键单行时间偏移步进条（替换 -60..+60 连续滑块）
                item(key = "stepper-offset") {
                    val off = config.timeOffsetSec.coerceIn(-60.0, 60.0)
                    val offsetText = when {
                        abs(off) < 0.05 -> "同步"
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
                            Text("本集时间偏移", style = MaterialTheme.typography.bodyMedium)
                            if (officialShiftSec != 0) {
                                val sign = if (officialShiftSec > 0) "+" else ""
                                Text(
                                    text = "官方偏移 ${sign}${officialShiftSec}s",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.clickable {
                                        onConfigChange(config.copy(timeOffsetSec = officialShiftSec.toDouble()))
                                    },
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

                // 单行 4-chip 屏蔽类型组（省 180dp 纵向高度）
                item(key = "chips-filter") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("屏蔽弹幕类型（高亮表示已屏蔽）", style = MaterialTheme.typography.bodyMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth().focusGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CompactFilterToggleChip(
                                label = "滚动",
                                blocked = config.hideScroll,
                                onClick = { onConfigChange(config.copy(hideScroll = !config.hideScroll)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = "顶部",
                                blocked = config.hideTop,
                                onClick = { onConfigChange(config.copy(hideTop = !config.hideTop)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = "底部",
                                blocked = config.hideBottom,
                                onClick = { onConfigChange(config.copy(hideBottom = !config.hideBottom)) },
                                modifier = Modifier.weight(1f),
                            )
                            CompactFilterToggleChip(
                                label = "彩色",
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

internal fun formatMatchStatusSubtitle(status: DanmakuMatchStatus, loadedCount: Int): String = when (status) {
    is DanmakuMatchStatus.Matched -> {
        val methodLabel = when (status.method) {
            DanmakuMatchMethod.HASH -> "哈希"
            DanmakuMatchMethod.MANUAL -> "手动"
            DanmakuMatchMethod.BILI_XML -> "本地 XML"
            DanmakuMatchMethod.BANGUMI_DATABASE -> "Bangumi 联动"
            DanmakuMatchMethod.DANDANPLAY_DATABASE -> "目录/缓存"
            DanmakuMatchMethod.FILENAME_SEARCH -> "片名搜索"
            DanmakuMatchMethod.TMDB_DATABASE, DanmakuMatchMethod.TMDB_PATH, DanmakuMatchMethod.TMDB_QUICK -> "TMDB"
            DanmakuMatchMethod.NONE -> "已匹配"
        }
        val epPart = status.episodeTitle.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        "《${status.animeTitle}》$epPart · $methodLabel · ${status.count} 条"
    }
    is DanmakuMatchStatus.NoMatch -> "未自动匹配到弹幕 · 可点下方手动匹配"
    is DanmakuMatchStatus.NetworkError -> "弹幕网络异常 · 请检查网络或插件代理"
    is DanmakuMatchStatus.RateLimited -> {
        val wait = status.retryAfterSec?.let { "请 ${it}s 后重试" } ?: "请稍后重试"
        "弹幕接口限流 · $wait"
    }
    is DanmakuMatchStatus.AuthError -> "弹弹play 凭证或网关鉴权失败"
    DanmakuMatchStatus.Matching -> "正在匹配弹幕…"
    DanmakuMatchStatus.Idle -> if (loadedCount > 0) "已载入 $loadedCount 条弹幕" else "当前未载入弹幕"
}
