package io.github.beingnoability.uvuplayer.ext.danmaku.android.ui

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuUiMatchStatus
import io.github.beingnoability.uvuplayer.ext.danmaku.android.R
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.abs

private data class AreaPreset(@param:StringRes val labelRes: Int, val value: Float)

private val DANMAKU_AREA_PRESETS = listOf(
    AreaPreset(R.string.dm_area_quarter, 0.25f),
    AreaPreset(R.string.dm_area_half, 0.50f),
    AreaPreset(R.string.dm_area_anti_sub, 0.75f),
    AreaPreset(R.string.dm_area_full, 1.0f),
)

internal data class DanmakuQuickSettingsState(
    val config: DanmakuConfig,
    val matchStatus: DanmakuUiMatchStatus,
    val officialShiftSec: Int,
    val activeSourceId: String?,
    val switchableSources: List<DanmakuSource>,
    val canManualMatch: Boolean,
    val canImportLocal: Boolean,
    val loadedCount: Int,
    val isTv: Boolean,
    val isChinese: Boolean,
    val suggestedSeries: List<DanmakuSeriesCandidate> = emptyList(),
    val suggestedItems: List<DanmakuItemCandidate> = emptyList(),
)

internal data class DanmakuQuickSettingsCallbacks(
    val onConfigChange: (DanmakuConfig) -> Unit,
    val onSelectSource: (String) -> Unit,
    val onOpenManualMatch: () -> Unit,
    val onClearMatch: () -> Unit,
    val onResetAutoMatch: () -> Unit,
    val onImportLocalFile: () -> Unit,
    val onDismiss: () -> Unit,
    val onSelectSuggestedSeries: (DanmakuSeriesCandidate) -> Unit = {},
    val onSelectSuggestedItem: (DanmakuItemCandidate) -> Unit = {},
)

/**
 * 能力自适应弹幕快捷设置抽屉（严格守住 TV <= 8 焦停，完全零平台硬编码）。
 * 当启用 >=2 个远端弹幕源时展示紧凑一行切源 Chip，仅 1 个源时 0 额外控件。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DanmakuQuickSettingsDialog(
    state: DanmakuQuickSettingsState,
    callbacks: DanmakuQuickSettingsCallbacks,
    modifier: Modifier = Modifier,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = state.isTv || isLandscape
    val firstFocusRequester = remember { FocusRequester() }
    val latestOnDismiss by rememberUpdatedState(callbacks.onDismiss)

    LaunchedEffect(state.isTv) {
        if (state.isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    if (useRightDrawer) {
        QuickSettingsRightDrawerShell(
            isTv = state.isTv,
            onDismiss = { latestOnDismiss() },
            modifier = modifier,
        ) { contentMod ->
            QuickSettingsPanelContent(state, callbacks, useRightDrawer = true, firstFocusRequester, contentMod)
        }
    } else {
        QuickSettingsBottomSheetShell(onDismiss = callbacks.onDismiss) { contentMod ->
            QuickSettingsPanelContent(state, callbacks, useRightDrawer = false, firstFocusRequester, contentMod)
        }
    }
}

@Composable
private fun QuickSettingsRightDrawerShell(
    isTv: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(overlay.scrim.copy(alpha = 0.42f))
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        )
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .then(modifier)
                .fillMaxHeight()
                .width(if (isTv) 420.dp else 348.dp)
                .pointerInput(Unit) { detectTapGestures { } }
                .focusProperties { left = FocusRequester.Cancel }
                .focusGroup(),
            color = overlay.panelSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            content(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars).union(WindowInsets.displayCutout))
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickSettingsBottomSheetShell(
    onDismiss: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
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
        content(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun QuickSettingsPanelContent(
    state: DanmakuQuickSettingsState,
    callbacks: DanmakuQuickSettingsCallbacks,
    useRightDrawer: Boolean,
    firstFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val config = state.config
    val isManuallyCleared = state.matchStatus is DanmakuUiMatchStatus.ClearedByUser
    val statusText = formatMatchStatusSubtitle(state.matchStatus, state.loadedCount)
    val statusIsError = state.matchStatus is DanmakuUiMatchStatus.NetworkError ||
        state.matchStatus is DanmakuUiMatchStatus.RateLimited ||
        state.matchStatus is DanmakuUiMatchStatus.AuthError
    val maxChips = if (state.isTv) 2 else 3
    val visibleSeries = state.suggestedSeries.take(maxChips)
    val visibleItems = if (visibleSeries.isEmpty()) state.suggestedItems.take(maxChips) else emptyList()

    Column(modifier = modifier) {
        QuickSettingsHeader(statusText, statusIsError, state.isTv, callbacks.onDismiss)
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        LazyColumn(
            modifier = Modifier.weight(1f, fill = useRightDrawer).focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "switch-enabled") {
                UvUSwitchRow(
                    title = stringResource(R.string.dm_quick_show),
                    checked = config.enabled,
                    onCheckedChange = { callbacks.onConfigChange(config.copy(enabled = it)) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 2.dp,
                    modifier = Modifier.focusRequester(firstFocusRequester),
                )
            }
            if (state.switchableSources.size >= 2) {
                item(key = "source-switcher") {
                    QuickSettingsSourceSwitcher(state.switchableSources, state.activeSourceId, state.isChinese, callbacks.onSelectSource)
                }
            }
            if (visibleSeries.isNotEmpty() || visibleItems.isNotEmpty()) {
                item(key = "suggested-candidates") {
                    QuickSettingsSuggestedRow(visibleSeries, visibleItems, callbacks.onSelectSuggestedSeries, callbacks.onSelectSuggestedItem)
                }
            }
            item(key = "match-actions") {
                QuickSettingsMatchActions(state.canManualMatch, isManuallyCleared, callbacks)
            }
            if (state.canImportLocal) {
                item(key = "import-local") {
                    OutlinedButton(onClick = callbacks.onImportLocalFile, modifier = Modifier.fillMaxWidth().tvFocusHighlight()) {
                        Text(stringResource(R.string.dm_quick_import_local), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            item(key = "div-1") { HorizontalDivider(Modifier.padding(vertical = 2.dp)) }
            item(key = "slider-opacity") {
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_quick_opacity),
                    valueLabel = { "%.0f%%".format(it * 100) },
                    value = config.opacity,
                    valueRange = DanmakuBounds.OPACITY_MIN..DanmakuBounds.OPACITY_MAX,
                    onCommitValue = { callbacks.onConfigChange(config.copy(opacity = it)) },
                    isTv = state.isTv,
                )
            }
            item(key = "slider-fontsize") {
                val autoLabel = stringResource(R.string.dm_auto)
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_quick_font_size),
                    valueLabel = { if (it <= 0f) autoLabel else "%.0f".format(it) },
                    value = config.fontSize.coerceIn(DanmakuBounds.FONT_SIZE_MIN, DanmakuBounds.FONT_SIZE_MAX),
                    valueRange = DanmakuBounds.FONT_SIZE_MIN..DanmakuBounds.FONT_SIZE_MAX,
                    onCommitValue = { callbacks.onConfigChange(config.copy(fontSize = it)) },
                    isTv = state.isTv,
                )
            }
            item(key = "slider-speed") {
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_quick_scroll_speed),
                    valueLabel = { "%.1fx".format(it) },
                    value = config.speedMultiplier,
                    valueRange = DanmakuBounds.SPEED_MIN..DanmakuBounds.SPEED_MAX,
                    onCommitValue = { callbacks.onConfigChange(config.copy(speedMultiplier = it)) },
                    isTv = state.isTv,
                )
            }
            item(key = "chips-area") { QuickSettingsAreaChips(config, callbacks.onConfigChange) }
            item(key = "stepper-offset") { QuickSettingsOffsetStepper(config, state.officialShiftSec, callbacks.onConfigChange) }
            item(key = "chips-filter") { QuickSettingsFilterChips(config, callbacks.onConfigChange) }
            item(key = "bottom-pad") { Spacer(Modifier.padding(bottom = 6.dp)) }
        }
    }
}

@Composable
private fun QuickSettingsHeader(
    statusText: String,
    statusIsError: Boolean,
    isTv: Boolean,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.dm_action_settings),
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
            Text(stringResource(R.string.dm_done))
        }
    }
}

@Composable
private fun QuickSettingsSourceSwitcher(
    switchableSources: List<DanmakuSource>,
    activeSourceId: String?,
    isChinese: Boolean,
    onSelectSource: (String) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(switchableSources, key = { it.sourceId }) { src ->
            FilterChip(
                selected = src.sourceId == activeSourceId,
                onClick = { onSelectSource(src.sourceId) },
                label = { Text(src.displayName.resolve(isChinese), maxLines = 1) },
                modifier = Modifier.tvFocusHighlight(),
            )
        }
    }
}

@Composable
private fun QuickSettingsSuggestedRow(
    visibleSeries: List<DanmakuSeriesCandidate>,
    visibleItems: List<DanmakuItemCandidate>,
    onSelectSeries: (DanmakuSeriesCandidate) -> Unit,
    onSelectItem: (DanmakuItemCandidate) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.dm_quick_suggested_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(visibleSeries, key = { "s_${it.seriesId}" }) { cand ->
                FilledTonalButton(
                    onClick = { onSelectSeries(cand) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(cand.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            items(visibleItems, key = { "i_${it.itemId}" }) { item ->
                FilledTonalButton(
                    onClick = { onSelectItem(item) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun QuickSettingsMatchActions(
    canManualMatch: Boolean,
    isManuallyCleared: Boolean,
    callbacks: DanmakuQuickSettingsCallbacks,
) {
    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (canManualMatch) {
            OutlinedButton(onClick = callbacks.onOpenManualMatch, modifier = Modifier.weight(1f).tvFocusHighlight()) {
                Text(stringResource(R.string.dm_quick_manual_match), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (isManuallyCleared) {
            FilledTonalButton(onClick = callbacks.onResetAutoMatch, modifier = Modifier.weight(1f).tvFocusHighlight()) {
                Text(stringResource(R.string.dm_quick_reset_auto), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            OutlinedButton(onClick = callbacks.onClearMatch, modifier = Modifier.weight(1f).tvFocusHighlight()) {
                Text(stringResource(R.string.dm_quick_clear), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun QuickSettingsAreaChips(
    config: DanmakuConfig,
    onConfigChange: (DanmakuConfig) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.dm_quick_display_area), style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val selectedPreset = DANMAKU_AREA_PRESETS.minByOrNull { abs(it.value - config.displayArea) }
            DANMAKU_AREA_PRESETS.forEach { preset ->
                CompactChoiceChipButton(
                    label = stringResource(preset.labelRes),
                    selected = preset == selectedPreset,
                    onClick = { onConfigChange(config.copy(displayArea = preset.value)) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun QuickSettingsOffsetStepper(
    config: DanmakuConfig,
    officialShiftSec: Int,
    onConfigChange: (DanmakuConfig) -> Unit,
) {
    val off = config.timeOffsetSec.coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX)
    val syncLabel = stringResource(R.string.dm_quick_offset_sync)
    val offsetText = when {
        abs(off) < 0.05 -> syncLabel
        off > 0 -> "+%.1fs".format(off)
        else -> "%.1fs".format(off)
    }
    fun nudge(delta: Double) = onConfigChange(
        config.copy(timeOffsetSec = (off + delta).coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX)),
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.dm_quick_time_offset), style = MaterialTheme.typography.bodyMedium)
            if (officialShiftSec != 0) {
                val sign = if (officialShiftSec > 0) "+" else ""
                Text(
                    text = stringResource(R.string.dm_quick_official_shift, "$sign${officialShiftSec}s"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .tvFocusHighlight(shape = RoundedCornerShape(6.dp))
                        .clickable { onConfigChange(config.copy(timeOffsetSec = officialShiftSec.toDouble())) }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            CompactStepperButton("-2s", { nudge(-2.0) }, Modifier.weight(1f))
            CompactStepperButton("-0.5", { nudge(-0.5) }, Modifier.weight(1f))
            CompactChoiceChipButton(offsetText, abs(off) >= 0.05, { onConfigChange(config.copy(timeOffsetSec = 0.0)) }, Modifier.weight(1.25f), compactText = true)
            CompactStepperButton("+0.5", { nudge(0.5) }, Modifier.weight(1f))
            CompactStepperButton("+2s", { nudge(2.0) }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun QuickSettingsFilterChips(
    config: DanmakuConfig,
    onConfigChange: (DanmakuConfig) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.dm_quick_filter_types), style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactFilterToggleChip(stringResource(R.string.dm_filter_scroll), config.hideScroll, { onConfigChange(config.copy(hideScroll = !config.hideScroll)) }, Modifier.weight(1f))
            CompactFilterToggleChip(stringResource(R.string.dm_filter_top), config.hideTop, { onConfigChange(config.copy(hideTop = !config.hideTop)) }, Modifier.weight(1f))
            CompactFilterToggleChip(stringResource(R.string.dm_filter_bottom), config.hideBottom, { onConfigChange(config.copy(hideBottom = !config.hideBottom)) }, Modifier.weight(1f))
            CompactFilterToggleChip(stringResource(R.string.dm_filter_colored), config.hideColored, { onConfigChange(config.copy(hideColored = !config.hideColored)) }, Modifier.weight(1f))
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
private fun CompactStepperButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
        modifier = modifier.tvFocusHighlight(),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun CompactFilterToggleChip(label: String, blocked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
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
internal fun formatMatchStatusSubtitle(status: DanmakuUiMatchStatus, loadedCount: Int): String = when (status) {
    is DanmakuUiMatchStatus.Matched -> {
        val originLabel = when (status.originKind) {
            MatchOriginKind.EXTERNAL_ATTACHED -> stringResource(R.string.dm_origin_external_attached)
            MatchOriginKind.LOCAL_SIDECAR, MatchOriginKind.LOCAL_IMPORT -> stringResource(R.string.dm_origin_local)
            MatchOriginKind.MANUAL -> stringResource(R.string.dm_origin_manual)
            MatchOriginKind.FOLDER_CACHE -> stringResource(R.string.dm_origin_folder)
            MatchOriginKind.EXTERNAL_ID -> stringResource(R.string.dm_origin_external_id)
            MatchOriginKind.FINGERPRINT -> stringResource(R.string.dm_origin_fingerprint)
            MatchOriginKind.METADATA_SEARCH -> stringResource(R.string.dm_origin_search)
            MatchOriginKind.HINT_RESCUE -> stringResource(R.string.dm_origin_hint)
            MatchOriginKind.NONE -> stringResource(R.string.dm_origin_matched)
        }
        val epTitle = status.itemTitle.takeIf { it.isNotBlank() }
        if (epTitle != null) {
            stringResource(R.string.dm_status_matched_with_ep, status.sourceDisplayName, status.seriesTitle, epTitle, originLabel, status.count)
        } else {
            stringResource(R.string.dm_status_matched, status.sourceDisplayName, status.seriesTitle, originLabel, status.count)
        }
    }
    DanmakuUiMatchStatus.ClearedByUser -> stringResource(R.string.dm_status_cleared)
    is DanmakuUiMatchStatus.LowConfidence -> stringResource(R.string.dm_status_low_confidence)
    DanmakuUiMatchStatus.NoMatch -> stringResource(R.string.dm_status_no_match)
    is DanmakuUiMatchStatus.NetworkError -> stringResource(R.string.dm_status_network_error)
    is DanmakuUiMatchStatus.RateLimited -> status.retryAfterSec?.let {
        stringResource(R.string.dm_status_rate_limited_retry, it)
    } ?: stringResource(R.string.dm_status_rate_limited)
    is DanmakuUiMatchStatus.AuthError -> stringResource(R.string.dm_status_auth_error)
    DanmakuUiMatchStatus.Matching -> stringResource(R.string.dm_status_matching)
    DanmakuUiMatchStatus.Idle -> if (loadedCount > 0) {
        pluralStringResource(R.plurals.dm_status_loaded_count, loadedCount, loadedCount)
    } else {
        stringResource(R.string.dm_status_idle)
    }
}
