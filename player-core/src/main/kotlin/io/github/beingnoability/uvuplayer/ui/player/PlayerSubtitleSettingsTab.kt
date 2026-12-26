package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvURadioRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.abs

@Composable
internal fun SubtitleSettingsTab(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
    firstContentFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    var subAppearanceExpanded by remember { mutableStateOf(false) }
    val subtitles = state.tracks.subtitle

    LazyColumn(
        modifier = modifier.focusGroup(),
        contentPadding = PaddingValues(10.dp),
        verticalArrangement = Arrangement.spacedBy(spacing.xs),
    ) {
        if (subtitles.isNotEmpty()) {
            item(key = "sub-off") {
                UvURadioRow(
                    label = stringResource(R.string.player_sub_off),
                    selected = subtitles.none { it.selected },
                    onSelect = { callbacks.onSelectSubtitle(0) },
                    modifier = Modifier.focusRequester(firstContentFocusRequester),
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
            items(subtitles, key = { "sub-${it.id}" }) { track ->
                UvURadioRow(
                    label = trackLabel(context, track),
                    selected = track.selected,
                    onSelect = { callbacks.onSelectSubtitle(track.id) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
        } else {
            item(key = "sub-empty") {
                Text(stringResource(R.string.player_sub_empty), Modifier.padding(spacing.md), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (callbacks.onPickSiblingSubtitle != null || callbacks.onPickSubtitle != null) {
            item(key = "sub-pick-row") {
                SubtitlePickerRow(
                    hasSubtitles = subtitles.isNotEmpty(),
                    onPickSiblingSubtitle = callbacks.onPickSiblingSubtitle,
                    onPickSubtitle = callbacks.onPickSubtitle,
                    firstContentFocusRequester = firstContentFocusRequester,
                )
            }
        }
        if (callbacks.onPickSecondarySubtitle != null) {
            item(key = "sub-secondary-section") {
                SubtitleSecondarySection(state = state, callbacks = callbacks)
            }
        }
        item(key = "sub-delay") {
            SubtitleDelayControls(
                subDelaySec = state.subDelaySec,
                isTv = state.isTv,
                onAdjustSubDelay = callbacks.onAdjustSubDelay,
                onResetSubDelay = callbacks.onResetSubDelay,
            )
        }
        item(key = "sub-appearance-foldout") {
            SubtitleAppearanceFoldout(
                state = state,
                callbacks = callbacks,
                expanded = subAppearanceExpanded,
                onToggle = { subAppearanceExpanded = !subAppearanceExpanded },
            )
        }
    }
}

@Composable
private fun SubtitlePickerRow(
    hasSubtitles: Boolean,
    onPickSiblingSubtitle: (() -> Unit)?,
    onPickSubtitle: (() -> Unit)?,
    firstContentFocusRequester: FocusRequester,
) {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onPickSiblingSubtitle != null) {
            OutlinedButton(
                onClick = onPickSiblingSubtitle,
                modifier = Modifier
                    .weight(1f)
                    .then(if (!hasSubtitles) Modifier.focusRequester(firstContentFocusRequester) else Modifier)
                    .tvFocusHighlight(),
            ) {
                Text(
                    stringResource(
                        if (onPickSubtitle != null) R.string.player_sub_pick_folder_short else R.string.player_sub_pick_folder_full,
                    ),
                    maxLines = 1,
                )
            }
        }
        if (onPickSubtitle != null) {
            OutlinedButton(
                onClick = onPickSubtitle,
                modifier = Modifier
                    .weight(1f)
                    .then(if (!hasSubtitles && onPickSiblingSubtitle == null) Modifier.focusRequester(firstContentFocusRequester) else Modifier)
                    .tvFocusHighlight(),
            ) {
                Text(stringResource(R.string.player_sub_pick_local), maxLines = 1)
            }
        }
    }
}

@Composable
private fun SubtitleSecondarySection(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
) {
    val context = LocalContext.current
    val onPickSecondary = callbacks.onPickSecondarySubtitle ?: return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.player_sub_secondary_title), style = MaterialTheme.typography.labelLarge)
                Text(
                    text = state.secondarySubName ?: stringResource(R.string.player_sub_secondary_off),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.secondarySubName != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.small,
                modifier = Modifier.height(34.dp).tvFocusHighlight(shape = UvUShapes.small).clip(UvUShapes.small).clickable(onClick = onPickSecondary),
            ) {
                Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(
                            if (state.secondarySubName != null) R.string.player_sub_secondary_change else R.string.player_sub_secondary_pick,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (state.secondarySubName != null && callbacks.onClearSecondarySubtitle != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                    shape = UvUShapes.small,
                    modifier = Modifier.height(34.dp).tvFocusHighlight(shape = UvUShapes.small).clip(UvUShapes.small).clickable(onClick = callbacks.onClearSecondarySubtitle),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.player_sub_secondary_clear),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }
        if (state.secondarySubName != null) {
            UvUDeferredSliderRow(
                title = stringResource(R.string.player_sub_secondary_pos),
                valueLabel = { formatSubtitlePositionLabel(context, it.toInt()) },
                value = state.secondarySubPosition.coerceIn(0, 100).toFloat(),
                valueRange = 0f..100f,
                steps = 19,
                onCommitValue = { callbacks.onSecondarySubPositionChange(it.toInt()) },
                isTv = state.isTv,
            )
            if (state.activeEngineKind == PlaybackEngineKind.MEDIA3) {
                UvUDeferredSliderRow(
                    title = stringResource(R.string.player_sub_secondary_scale),
                    valueLabel = { "${(it * 100).toInt()}%" },
                    value = state.secondarySubScale.coerceIn(0.5f, 1.5f),
                    valueRange = 0.5f..1.5f,
                    steps = 9,
                    onCommitValue = callbacks.onSecondarySubScaleChange,
                    isTv = state.isTv,
                )
            } else {
                Text(
                    text = stringResource(R.string.player_sub_secondary_scale_mpv_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun SubtitleDelayControls(
    subDelaySec: Double,
    isTv: Boolean,
    onAdjustSubDelay: (Double) -> Unit,
    onResetSubDelay: () -> Unit,
) {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    Text(stringResource(R.string.player_sub_delay_title), style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(6.dp))
    val delayLabel = if (abs(subDelaySec) < 0.05) "0.0s" else java.lang.String.format(java.util.Locale.US, "%+.1fs", subDelaySec)
    val primaryDelayRow = if (isTv) {
        listOf("-5s" to { onAdjustSubDelay(-5.0) }, "-0.5s" to { onAdjustSubDelay(-0.5) }, delayLabel to onResetSubDelay, "+0.5s" to { onAdjustSubDelay(0.5) }, "+5s" to { onAdjustSubDelay(5.0) })
    } else {
        listOf("-0.5s" to { onAdjustSubDelay(-0.5) }, "-0.1s" to { onAdjustSubDelay(-0.1) }, delayLabel to onResetSubDelay, "+0.1s" to { onAdjustSubDelay(0.1) }, "+0.5s" to { onAdjustSubDelay(0.5) })
    }
    Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        primaryDelayRow.forEachIndexed { idx, (label, action) ->
            val isCenter = idx == 2
            Surface(
                color = if (isCenter && abs(subDelaySec) >= 0.05) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.small,
                modifier = Modifier.weight(1f).height(38.dp).tvFocusHighlight(shape = UvUShapes.small).clip(UvUShapes.small).clickable(onClick = action),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(text = label, style = MaterialTheme.typography.labelMedium, fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                }
            }
        }
    }
    if (!isTv) {
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("-5s" to { onAdjustSubDelay(-5.0) }, "-2s" to { onAdjustSubDelay(-2.0) }, "+2s" to { onAdjustSubDelay(2.0) }, "+5s" to { onAdjustSubDelay(5.0) }).forEach { (label, action) ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = UvUShapes.small,
                    modifier = Modifier.weight(1f).height(34.dp).clip(UvUShapes.small).clickable(onClick = action),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(text = label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleAppearanceFoldout(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    val posSummary = formatSubtitlePositionLabel(context, state.subPosition)
    val boxSummary = if (state.subBackgroundBox) stringResource(R.string.player_sub_box_badge) else ""
    UvUAdvancedFoldout(
        title = stringResource(R.string.player_sub_appearance_title),
        summary = "${"%.1fx".format(state.scale)} · $posSummary$boxSummary",
        expanded = expanded,
        onToggle = onToggle,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            UvUDeferredSliderRow(
                title = stringResource(R.string.player_sub_scale),
                valueLabel = { "%.1fx".format(it) },
                value = state.scale.coerceIn(0.5f, 2.5f),
                valueRange = 0.5f..2.5f,
                onCommitValue = callbacks.onScaleChange,
                isTv = state.isTv,
            )
            UvUDeferredSliderRow(
                title = stringResource(R.string.player_sub_vertical_pos),
                valueLabel = { formatSubtitlePositionLabel(context, it.toInt()) },
                value = state.subPosition.coerceIn(0, 100).toFloat(),
                valueRange = 0f..100f,
                steps = 19,
                onCommitValue = { callbacks.onSubPositionChange(it.toInt()) },
                isTv = state.isTv,
            )
            SubtitleColorSwatchRow(selectedHex = state.subColor, onSelectHex = callbacks.onSubColorChange)
            UvUSwitchRow(
                title = stringResource(R.string.player_sub_background_box),
                checked = state.subBackgroundBox,
                onCheckedChange = callbacks.onSubBackgroundBoxChange,
                horizontalPadding = 0.dp,
                verticalPadding = 4.dp,
            )
            UvUDeferredSliderRow(
                title = stringResource(R.string.player_sub_border),
                valueLabel = { "%.1f".format(it) },
                value = state.borderSize.coerceIn(0f, 5f),
                valueRange = 0f..5f,
                onCommitValue = callbacks.onBorderChange,
                isTv = state.isTv,
            )
            UvUSwitchRow(
                title = stringResource(R.string.player_sub_bold),
                checked = state.bold,
                onCheckedChange = callbacks.onBoldChange,
                horizontalPadding = 0.dp,
                verticalPadding = 4.dp,
            )
            if (state.showHdrBrightnessSlider) {
                UvUDeferredSliderRow(
                    title = stringResource(
                        if (state.hasExtensions) R.string.player_sub_hdr_brightness_ext else R.string.player_sub_hdr_brightness,
                    ),
                    valueLabel = { "%.0f%%".format(it * 100) },
                    value = state.hdrOverlayBrightness.coerceIn(0.4f, 1.0f),
                    valueRange = 0.4f..1.0f,
                    onCommitValue = callbacks.onHdrOverlayBrightnessChange,
                    isTv = state.isTv,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text(stringResource(R.string.player_sub_ass_override_title), style = MaterialTheme.typography.labelLarge)
            PlaybackOptionDescriptors.subtitleStyleOverrideOptions.forEach { option ->
                UvURadioRow(
                    label = stringResource(option.labelRes),
                    selected = state.subStyleOverride == option.value,
                    onSelect = { callbacks.onSubStyleOverrideChange(option.value) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 4.dp,
                    boldWhenSelected = true,
                )
            }
        }
    }
}
