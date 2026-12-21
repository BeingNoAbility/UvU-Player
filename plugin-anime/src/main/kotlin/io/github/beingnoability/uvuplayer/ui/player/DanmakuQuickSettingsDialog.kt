package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.roundToInt

/**
 * 精简版播放器内弹幕快捷设置：
 * - 移除渲染内核切换与两段技术白皮书（保留在系统设置 → 弹幕与评论 → 高级选项）；
 * - 横屏全屏与 Android TV 统一呈现为右侧半透明暗色抽屉（配 `pointerInput` 防焦点逃逸遮罩）；
 * - 手机竖屏保留居中暗色隔离弹窗。
 */
@Composable
internal fun DanmakuQuickSettingsDialog(
    config: DanmakuConfig,
    showMatchToast: Boolean,
    apiReady: Boolean,
    recognizeAnime: Boolean,
    loadedCount: Int,
    attributionLabel: String?,
    onConfigChange: (DanmakuConfig) -> Unit,
    onShowMatchToastChange: (Boolean) -> Unit,
    onOpenManualMatch: () -> Unit,
    onImportLocalXml: () -> Unit,
    onChangeBangumiSubject: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val firstFocusRequester = remember { FocusRequester() }
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    val panelContent: @Composable (Modifier) -> Unit = { contentModifier ->
        Column(modifier = contentModifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("弹幕与匹配", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        if (loadedCount > 0) "已载入 $loadedCount 条弹幕" else "当前未载入弹幕",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text("完成")
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            LazyColumn(
                modifier = Modifier.weight(1f).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = "switch-enabled") {
                    UvUSwitchRow(
                        title = "显示弹幕",
                        checked = config.enabled,
                        onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 4.dp,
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
                            Text("手动匹配")
                        }
                        OutlinedButton(
                            onClick = onImportLocalXml,
                            modifier = Modifier.weight(1f).tvFocusHighlight(),
                        ) {
                            Text("导入 XML")
                        }
                    }
                }
                if (recognizeAnime) {
                    item(key = "bangumi-subject") {
                        OutlinedButton(
                            onClick = onChangeBangumiSubject,
                            modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                        ) {
                            Text(attributionLabel?.let { "切换 Bangumi 条目（$it）" } ?: "手动绑定 Bangumi 条目")
                        }
                    }
                }
                item(key = "div-1") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }

                item(key = "slider-opacity") {
                    UvUDeferredSliderRow(
                        title = "不透明度",
                        valueLabel = { "%.0f%%".format(it * 100) },
                        value = config.opacity,
                        valueRange = 0.2f..1f,
                        onCommitValue = { onConfigChange(config.copy(opacity = it)) },
                    )
                }
                item(key = "slider-fontsize") {
                    UvUDeferredSliderRow(
                        title = "字号",
                        valueLabel = { if (it <= 0f) "默认" else "%.0f".format(it) },
                        value = config.fontSize.coerceIn(0f, 48f),
                        valueRange = 0f..48f,
                        onCommitValue = { onConfigChange(config.copy(fontSize = it)) },
                    )
                }
                item(key = "slider-speed") {
                    UvUDeferredSliderRow(
                        title = "滚动速度",
                        valueLabel = { "%.1fx".format(it) },
                        value = config.speedMultiplier,
                        valueRange = 0.5f..2f,
                        onCommitValue = { onConfigChange(config.copy(speedMultiplier = it)) },
                    )
                }
                item(key = "slider-area") {
                    UvUDeferredSliderRow(
                        title = "显示区域",
                        valueLabel = { "%.0f%%".format(it * 100) },
                        value = config.displayArea,
                        valueRange = 0.3f..1f,
                        onCommitValue = { onConfigChange(config.copy(displayArea = it)) },
                    )
                }
                item(key = "slider-max") {
                    UvUDeferredSliderRow(
                        title = "同屏上限",
                        valueLabel = { val v = it.roundToInt(); if (v <= 0) "自动" else v.toString() },
                        value = config.maxOnScreen.toFloat().coerceIn(0f, 300f),
                        valueRange = 0f..300f,
                        onCommitValue = { onConfigChange(config.copy(maxOnScreen = it.roundToInt())) },
                    )
                }
                item(key = "slider-stroke") {
                    UvUDeferredSliderRow(
                        title = "描边粗细",
                        valueLabel = { if (it <= 0f) "无描边" else "%.1fpx".format(it) },
                        value = config.strokeWidth.coerceIn(0f, 6f),
                        valueRange = 0f..6f,
                        onCommitValue = { onConfigChange(config.copy(strokeWidth = it)) },
                    )
                }
                item(key = "slider-offset") {
                    val off = config.timeOffsetSec
                    UvUDeferredSliderRow(
                        title = "时间偏移",
                        valueLabel = {
                            when {
                                it > 0.05f -> "推迟 %.1f秒".format(it)
                                it < -0.05f -> "提前 %.1f秒".format(-it)
                                else -> "同步"
                            }
                        },
                        value = off.toFloat().coerceIn(-5f, 5f),
                        valueRange = -5f..5f,
                        onCommitValue = { onConfigChange(config.copy(timeOffsetSec = it.toDouble())) },
                    )
                }

                item(key = "div-2") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
                item(key = "switch-hide-scroll") {
                    UvUSwitchRow(
                        title = "屏蔽滚动弹幕",
                        checked = config.hideScroll,
                        onCheckedChange = { onConfigChange(config.copy(hideScroll = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 4.dp,
                    )
                }
                item(key = "switch-hide-top") {
                    UvUSwitchRow(
                        title = "屏蔽顶部弹幕",
                        checked = config.hideTop,
                        onCheckedChange = { onConfigChange(config.copy(hideTop = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 4.dp,
                    )
                }
                item(key = "switch-hide-bottom") {
                    UvUSwitchRow(
                        title = "屏蔽底部弹幕",
                        checked = config.hideBottom,
                        onCheckedChange = { onConfigChange(config.copy(hideBottom = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 4.dp,
                    )
                }
                item(key = "switch-match-toast") {
                    UvUSwitchRow(
                        title = "匹配方式气泡提醒",
                        checked = showMatchToast,
                        onCheckedChange = onShowMatchToastChange,
                        horizontalPadding = 0.dp,
                        verticalPadding = 4.dp,
                    )
                }
                item(key = "bottom-pad") { Spacer(Modifier.padding(bottom = 8.dp)) }
            }
        }
    }

    if (useRightDrawer) {
        val overlay = UvUDesignTokens.overlay
        Box(modifier = Modifier.fillMaxSize()) {
            // 非聚焦全屏点击遮罩：使用 pointerInput 杜绝 TV 焦点逃逸
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(overlay.scrim.copy(alpha = 0.45f))
                    .pointerInput(Unit) {
                        detectTapGestures { latestOnDismiss() }
                    },
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .then(modifier)
                    .fillMaxHeight()
                    .width(if (isTv) 420.dp else 340.dp)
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
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                )
            }
        }
    } else {
        val windowHeightDp = rememberWindowContainerHeightDp()
        val dialogMaxHeight = (windowHeightDp * 0.84f).coerceIn(260.dp, 540.dp)
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
        ) {
            Surface(
                modifier = Modifier
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .heightIn(max = dialogMaxHeight),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
            ) {
                panelContent(Modifier.fillMaxWidth().padding(18.dp))
            }
        }
    }
}
