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

/**
 * 能力自适应弹幕快捷设置抽屉（严格守住 TV <= 8 焦停，完全零平台硬编码）。
 * 当启用 >=2 个远端弹幕源时展示紧凑一行切源 Chip，仅 1 个源时 0 额外控件。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DanmakuQuickSettingsDialog(
    config: DanmakuConfig,
    matchStatus: DanmakuUiMatchStatus,
    officialShiftSec: Int,
    activeSourceId: String?,
    switchableSources: List<DanmakuSource>,
    canManualMatch: Boolean,
    canImportLocal: Boolean,
    loadedCount: Int,
    isTv: Boolean,
    isChinese: Boolean,
    suggestedSeries: List<DanmakuSeriesCandidate> = emptyList(),
    suggestedItems: List<DanmakuItemCandidate> = emptyList(),
    onSelectSuggestedSeries: (DanmakuSeriesCandidate) -> Unit = {},
    onSelectSuggestedItem: (DanmakuItemCandidate) -> Unit = {},
    onConfigChange: (DanmakuConfig) -> Unit,
    onSelectSource: (String) -> Unit,
    onOpenManualMatch: () -> Unit,
    onClearMatch: () -> Unit,
    onResetAutoMatch: () -> Unit,
    onImportLocalFile: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val isManuallyCleared = matchStatus is DanmakuUiMatchStatus.ClearedByUser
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
    val statusIsError = matchStatus is DanmakuUiMatchStatus.NetworkError ||
        matchStatus is DanmakuUiMatchStatus.RateLimited ||
        matchStatus is DanmakuUiMatchStatus.AuthError

    val panelContent: @Composable (Modifier) -> Unit = { contentModifier ->
        Column(modifier = contentModifier) {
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
            HorizontalDivider(Modifier.padding(vertical = 6.dp))

            LazyColumn(
                modifier = Modifier.weight(1f, fill = useRightDrawer).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "switch-enabled") {
                    UvUSwitchRow(
                        title = stringResource(R.string.dm_quick_show),
                        checked = config.enabled,
                        onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
                        horizontalPadding = 0.dp,
                        verticalPadding = 2.dp,
                        modifier = Modifier.focusRequester(firstFocusRequester),
                    )
                }
                if (switchableSources.size >= 2) {
                    item(key = "source-switcher") {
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
                }
                val maxChips = if (isTv) 2 else 3
                val visibleSeries = suggestedSeries.take(maxChips)
                val visibleItems = if (visibleSeries.isEmpty()) suggestedItems.take(maxChips) else emptyList()
                if (visibleSeries.isNotEmpty() || visibleItems.isNotEmpty()) {
                    item(key = "suggested-candidates") {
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
                                        onClick = { onSelectSuggestedSeries(cand) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.tvFocusHighlight(),
                                    ) {
                                        Text(cand.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                items(visibleItems, key = { "i_${it.itemId}" }) { item ->
                                    FilledTonalButton(
                                        onClick = { onSelectSuggestedItem(item) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.tvFocusHighlight(),
                                    ) {
                                        Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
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
                        if (canManualMatch) {
                            OutlinedButton(
                                onClick = onOpenManualMatch,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.dm_quick_manual_match), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (isManuallyCleared) {
                            FilledTonalButton(
                                onClick = onResetAutoMatch,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.dm_quick_reset_auto), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            OutlinedButton(
                                onClick = onClearMatch,
                                modifier = Modifier.weight(1f).tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.dm_quick_clear), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (canImportLocal) {
                    item(key = "import-local") {
                        OutlinedButton(
                            onClick = onImportLocalFile,
                            modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                        ) {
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
                        onCommitValue = { onConfigChange(config.copy(opacity = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-fontsize") {
                    val autoLabel = stringResource(R.string.dm_auto)
                    UvUDeferredSliderRow(
                        title = stringResource(R.string.dm_quick_font_size),
                        valueLabel = { if (it <= 0f) autoLabel else "%.0f".format(it) },
                        value = config.fontSize.coerceIn(DanmakuBounds.FONT_SIZE_MIN, DanmakuBounds.FONT_SIZE_MAX),
                        valueRange = DanmakuBounds.FONT_SIZE_MIN..DanmakuBounds.FONT_SIZE_MAX,
                        onCommitValue = { onConfigChange(config.copy(fontSize = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "slider-speed") {
                    UvUDeferredSliderRow(
                        title = stringResource(R.string.dm_quick_scroll_speed),
                        valueLabel = { "%.1fx".format(it) },
                        value = config.speedMultiplier,
                        valueRange = DanmakuBounds.SPEED_MIN..DanmakuBounds.SPEED_MAX,
                        onCommitValue = { onConfigChange(config.copy(speedMultiplier = it)) },
                        isTv = isTv,
                    )
                }
                item(key = "chips-area") {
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
                item(key = "stepper-offset") {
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
                item(key = "chips-filter") {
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
                    .pointerInput(Unit) { detectTapGestures { latestOnDismiss() } },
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
                panelContent(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars).union(WindowInsets.displayCutout))
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                )
            }
        }
    } else {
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
        stringResource(R.string.dm_status_loaded_count, loadedCount)
    } else {
        stringResource(R.string.dm_status_idle)
    }
}
