package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvURadioRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.math.abs

internal data class SubtitleColorPreset(
    val hex: String,
    @param:StringRes val labelRes: Int,
    val previewColor: Color,
)

internal val SUBTITLE_COLOR_PRESETS = listOf(
    SubtitleColorPreset("#FFFFFFFF", R.string.player_sub_color_white, Color(0xFFFFFFFF)),
    SubtitleColorPreset("#FFFFEB3B", R.string.player_sub_color_yellow, Color(0xFFFFEB3B)),
    SubtitleColorPreset("#FFD8DCE3", R.string.player_sub_color_light_gray, Color(0xFFD8DCE3)),
    SubtitleColorPreset("#FF80DEEA", R.string.player_sub_color_cyan, Color(0xFF80DEEA)),
)

internal fun formatSubtitlePositionLabel(context: Context, pos: Int): String = when (pos.coerceIn(0, 100)) {
    100 -> context.localizedStringOrFallback(R.string.player_sub_pos_bottom, "Bottom")
    0 -> context.localizedStringOrFallback(R.string.player_sub_pos_top, "Top")
    else -> "${pos.coerceIn(0, 100)}%"
}

internal fun formatSubtitlePositionLabel(pos: Int): String = when (pos.coerceIn(0, 100)) {
    100 -> "Bottom"
    0 -> "Top"
    else -> "${pos.coerceIn(0, 100)}%"
}

@Composable
internal fun SubtitleColorSwatchRow(
    selectedHex: String,
    onSelectHex: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.player_sub_color_title), style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SUBTITLE_COLOR_PRESETS.forEach { preset ->
                val selected = selectedHex.equals(preset.hex, ignoreCase = true)
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = UvUShapes.small,
                    border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .tvFocusHighlight(shape = UvUShapes.small)
                        .clip(UvUShapes.small)
                        .clickable { onSelectHex(preset.hex) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                    ) {
                        Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(preset.previewColor))
                        Text(
                            text = stringResource(preset.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Immutable
internal data class PlayerSettingsSheetState(
    val tracks: TrackList,
    val currentSpeed: Float,
    val hwdec: String,
    val audioOutput: String,
    val scale: Float,
    val borderSize: Float,
    val bold: Boolean,
    val subColor: String = "#FFFFFFFF",
    val subPosition: Int = 100,
    val subBackgroundBox: Boolean = false,
    val subStyleOverride: String = "no",
    val secondarySubName: String? = null,
    val secondarySubPosition: Int = 0,
    val secondarySubScale: Float = 0.85f,
    val subDelaySec: Double = 0.0,
    val audioDelayMs: Long = 0L,
    val audioVolumeBoostPercent: Int = 100,
    val nightAudioDrc: Boolean = false,
    val stereoDownmixMode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode =
        io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF,
    val audioPassthroughActive: Boolean = false,
    val showHdrBrightnessSlider: Boolean = false,
    val hdrOverlayBrightness: Float = 0.72f,
    val hasExtensions: Boolean = false,
    val videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    val isTv: Boolean = false,
    val initialPane: PlayerSettingsPane = PlayerSettingsPane.SUBTITLE,
)

@Immutable
internal data class PlayerSettingsSheetCallbacks(
    val onPickSubtitle: (() -> Unit)?,
    val onPickSiblingSubtitle: (() -> Unit)? = null,
    val onPickSecondarySubtitle: (() -> Unit)? = null,
    val onClearSecondarySubtitle: (() -> Unit)? = null,
    val onSelectSubtitle: (Int) -> Unit,
    val onSelectAudio: (Int) -> Unit,
    val onSelectVideoTrack: (Int) -> Unit = {},
    val onSelectSpeed: (Float) -> Unit,
    val onSelectHwdec: (String) -> Unit,
    val onSelectAudioOutput: (String) -> Unit,
    val onDismiss: () -> Unit,
    val onScaleChange: (Float) -> Unit,
    val onBorderChange: (Float) -> Unit,
    val onBoldChange: (Boolean) -> Unit,
    val onSubColorChange: (String) -> Unit = {},
    val onSubPositionChange: (Int) -> Unit = {},
    val onSubBackgroundBoxChange: (Boolean) -> Unit = {},
    val onSubStyleOverrideChange: (String) -> Unit = {},
    val onSecondarySubPositionChange: (Int) -> Unit = {},
    val onSecondarySubScaleChange: (Float) -> Unit = {},
    val onAdjustSubDelay: (Double) -> Unit = {},
    val onResetSubDelay: () -> Unit = {},
    val onAdjustAudioDelayMs: (Long) -> Unit = {},
    val onResetAudioDelayMs: () -> Unit = {},
    val onAudioVolumeBoostChange: (Int) -> Unit = {},
    val onNightAudioDrcChange: (Boolean) -> Unit = {},
    val onStereoDownmixModeChange: (io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) -> Unit = {},
    val onHdrOverlayBrightnessChange: (Float) -> Unit = {},
    val onSelectVideoAspectMode: (VideoAspectMode) -> Unit = {},
    val onSwitchSessionEngine: ((PlaybackEngineKind) -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSettingsSheet(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
    modifier: Modifier = Modifier,
) {
    val spacing = UvUDesignTokens.spacing
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = state.isTv || isLandscape
    var pane by remember(state.initialPane) { mutableStateOf(state.initialPane) }
    val initialPaneFocusRequester = remember { FocusRequester() }
    val firstContentFocusRequester = remember { FocusRequester() }

    LaunchedEffect(state.isTv, state.initialPane) {
        if (state.isTv) {
            withFrameNanos { }
            withFrameNanos { }
            if (runCatching { firstContentFocusRequester.requestFocus() }.isFailure) {
                runCatching { initialPaneFocusRequester.requestFocus() }
            }
        }
    }

    val paneEntries = remember {
        listOf(
            PlayerSettingsPane.SUBTITLE to R.string.player_settings_tab_subtitle,
            PlayerSettingsPane.AUDIO to R.string.player_settings_tab_audio,
            PlayerSettingsPane.SPEED to R.string.player_settings_tab_speed,
            PlayerSettingsPane.VIDEO to R.string.player_settings_tab_video,
        )
    }

    val paneBody: @Composable (Modifier) -> Unit = { listModifier ->
        when (pane) {
            PlayerSettingsPane.SUBTITLE -> SubtitleSettingsTab(state, callbacks, firstContentFocusRequester, listModifier)
            PlayerSettingsPane.AUDIO -> AudioSettingsTab(state, callbacks, firstContentFocusRequester, listModifier)
            PlayerSettingsPane.SPEED -> PlaybackSettingsTab(state.currentSpeed, callbacks.onSelectSpeed, firstContentFocusRequester, listModifier)
            PlayerSettingsPane.VIDEO -> DecodeSettingsTab(state, callbacks, firstContentFocusRequester, listModifier)
        }
    }

    if (useRightDrawer) {
        PlayerRightDrawerHost(
            isTv = state.isTv,
            onClose = callbacks.onDismiss,
            drawerPanelModifier = modifier,
            phoneWidthDp = 340.dp,
            tvWidthDp = 420.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.player_settings_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    IconButton(onClick = callbacks.onDismiss, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.player_cd_close))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    paneEntries.forEach { (tabPane, labelRes) ->
                        val selected = pane == tabPane
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = UvUShapes.small,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .then(if (tabPane == state.initialPane) Modifier.focusRequester(initialPaneFocusRequester) else Modifier)
                                .tvFocusHighlight(shape = UvUShapes.small)
                                .clip(UvUShapes.small)
                                .clickable { pane = tabPane },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Surface(modifier = Modifier.fillMaxWidth().weight(1f), color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                    paneBody(Modifier.fillMaxSize())
                }
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val sheetHeight = (rememberWindowContainerHeightDp() * 0.78f).coerceIn(260.dp, 480.dp)
        ModalBottomSheet(
            onDismissRequest = callbacks.onDismiss,
            sheetState = sheetState,
            dragHandle = { BottomSheetDefaults.DragHandle() },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(Modifier.fillMaxWidth().height(sheetHeight).padding(horizontal = spacing.lg, vertical = spacing.sm)) {
                Text(stringResource(R.string.player_settings_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(spacing.md))
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(spacing.md)) {
                    Column(Modifier.width(104.dp).fillMaxHeight().focusGroup(), verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
                        paneEntries.forEach { (tabPane, labelRes) ->
                            SettingsPaneButton(
                                text = stringResource(labelRes),
                                selected = pane == tabPane,
                                modifier = if (tabPane == state.initialPane) Modifier.focusRequester(initialPaneFocusRequester) else Modifier,
                            ) { pane = tabPane }
                        }
                    }
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        paneBody(Modifier.fillMaxSize())
                    }
                }
                Spacer(Modifier.height(spacing.sm))
            }
        }
    }
}

@Composable
private fun AudioSettingsTab(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
    firstContentFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val audioTracks = state.tracks.audio

    LazyColumn(modifier = modifier.focusGroup(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
        if (audioTracks.isEmpty()) {
            item(key = "aud-empty") {
                Text(stringResource(R.string.player_audio_empty), Modifier.padding(spacing.md), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        itemsIndexed(audioTracks, key = { _, it -> "aud-${it.id}" }) { idx, track ->
            UvURadioRow(
                label = trackLabel(context, track),
                selected = track.selected,
                onSelect = { callbacks.onSelectAudio(track.id) },
                modifier = if (idx == 0) Modifier.focusRequester(firstContentFocusRequester) else Modifier,
                horizontalPadding = 0.dp,
                verticalPadding = 6.dp,
                boldWhenSelected = true,
            )
        }
        item(key = "aud-delay") {
            AudioDelayControls(
                audioDelayMs = state.audioDelayMs,
                focusFirstButton = audioTracks.isEmpty(),
                firstContentFocusRequester = firstContentFocusRequester,
                onAdjustAudioDelayMs = callbacks.onAdjustAudioDelayMs,
                onResetAudioDelayMs = callbacks.onResetAudioDelayMs,
            )
        }
        if (state.audioPassthroughActive) {
            item(key = "aud-passthrough-hint") {
                Text(
                    text = stringResource(if (state.audioDelayMs != 0L) R.string.player_audio_passthrough_hint_delay else R.string.player_audio_passthrough_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        item(key = "aud-volume-boost") {
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            UvUDeferredSliderRow(
                title = stringResource(R.string.player_audio_volume_boost),
                valueLabel = { "${it.toInt()}%" },
                value = state.audioVolumeBoostPercent.coerceIn(100, 200).toFloat(),
                valueRange = 100f..200f,
                steps = 9,
                onCommitValue = { callbacks.onAudioVolumeBoostChange(it.toInt()) },
                isTv = state.isTv,
            )
        }
        item(key = "aud-night-drc") {
            UvUSwitchRow(
                title = stringResource(R.string.player_audio_night_drc),
                subtitle = stringResource(R.string.player_audio_night_drc_subtitle),
                checked = state.nightAudioDrc,
                onCheckedChange = callbacks.onNightAudioDrcChange,
                horizontalPadding = 0.dp,
                verticalPadding = 6.dp,
            )
        }
        item(key = "aud-stereo-downmix") {
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            Text(stringResource(R.string.player_audio_stereo_downmix), style = MaterialTheme.typography.labelLarge)
            Text(
                text = stringResource(R.string.player_audio_stereo_downmix_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
            )
            io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.entries.forEach { mode ->
                UvURadioRow(
                    label = stringResource(mode.labelRes),
                    selected = state.stereoDownmixMode == mode,
                    onSelect = { callbacks.onStereoDownmixModeChange(mode) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
        }
        if (state.activeEngineKind == PlaybackEngineKind.MPV) {
            item(key = "ao-header") {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Text(stringResource(R.string.player_audio_output_mpv_title), style = MaterialTheme.typography.labelLarge)
            }
            items(PlaybackOptionDescriptors.audioOutputOptions, key = { "ao-${it.value}" }) { option ->
                UvURadioRow(
                    label = stringResource(option.labelRes),
                    selected = state.audioOutput == option.value,
                    onSelect = { callbacks.onSelectAudioOutput(option.value) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
        }
    }
}

@Composable
private fun AudioDelayControls(
    audioDelayMs: Long,
    focusFirstButton: Boolean,
    firstContentFocusRequester: FocusRequester,
    onAdjustAudioDelayMs: (Long) -> Unit,
    onResetAudioDelayMs: () -> Unit,
) {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    Text(stringResource(R.string.player_audio_delay_title), style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(6.dp))
    val delayLabel = if (audioDelayMs == 0L) "0ms" else java.lang.String.format(java.util.Locale.US, "%+dms", audioDelayMs)
    val steps = listOf(
        "-100ms" to { onAdjustAudioDelayMs(-100L) },
        "-20ms" to { onAdjustAudioDelayMs(-20L) },
        delayLabel to onResetAudioDelayMs,
        "+20ms" to { onAdjustAudioDelayMs(20L) },
        "+100ms" to { onAdjustAudioDelayMs(100L) },
    )
    Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEachIndexed { idx, (label, action) ->
            val isCenter = idx == 2
            Surface(
                color = if (isCenter && audioDelayMs != 0L) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.small,
                modifier = Modifier
                    .weight(1f)
                    .height(38.dp)
                    .then(if (focusFirstButton && idx == 0) Modifier.focusRequester(firstContentFocusRequester) else Modifier)
                    .tvFocusHighlight(shape = UvUShapes.small)
                    .clip(UvUShapes.small)
                    .clickable(onClick = action),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackSettingsTab(
    currentSpeed: Float,
    onSelectSpeed: (Float) -> Unit,
    firstContentFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val spacing = UvUDesignTokens.spacing
    LazyColumn(modifier = modifier.focusGroup(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
        item(key = "speed-grid") {
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.player_speed_title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SettingBounds.DEFAULT_SPEED_PRESETS.chunked(4).forEachIndexed { rowIdx, rowPresets ->
                    Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowPresets.forEachIndexed { colIdx, speed ->
                            val selected = abs(currentSpeed - speed) < 0.001f
                            Surface(
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = UvUShapes.small,
                                border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .then(if (rowIdx == 0 && colIdx == 0) Modifier.focusRequester(firstContentFocusRequester) else Modifier)
                                    .tvFocusHighlight(shape = UvUShapes.small)
                                    .clip(UvUShapes.small)
                                    .clickable { onSelectSpeed(speed) },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = formatSpeed(speed),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                        repeat(4 - rowPresets.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DecodeSettingsTab(
    state: PlayerSettingsSheetState,
    callbacks: PlayerSettingsSheetCallbacks,
    firstContentFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val videoTracks = state.tracks.video
    LazyColumn(modifier = modifier.focusGroup(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
        item(key = "aspect-header") {
            Text(stringResource(R.string.player_video_aspect_title), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoAspectMode.entries.forEachIndexed { idx, mode ->
                    val selected = state.videoAspectMode == mode
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = UvUShapes.small,
                        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .then(if (idx == 0) Modifier.focusRequester(firstContentFocusRequester) else Modifier)
                            .tvFocusHighlight(shape = UvUShapes.small)
                            .clip(UvUShapes.small)
                            .clickable { callbacks.onSelectVideoAspectMode(mode) },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(mode.labelRes),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        if (videoTracks.size > 1) {
            item(key = "video-track-header") {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(stringResource(R.string.player_video_track_title), style = MaterialTheme.typography.labelLarge)
            }
            items(videoTracks, key = { "vid-${it.id}" }) { track ->
                UvURadioRow(
                    label = trackLabel(context, track),
                    selected = track.selected,
                    onSelect = { callbacks.onSelectVideoTrack(track.id) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
        }
        callbacks.onSwitchSessionEngine?.let { switchEngine ->
            item(key = "session-engine-switch") {
                val targetEngine = if (state.activeEngineKind == PlaybackEngineKind.MEDIA3) PlaybackEngineKind.MPV else PlaybackEngineKind.MEDIA3
                val targetLabel = stringResource(if (targetEngine == PlaybackEngineKind.MPV) R.string.player_video_switch_mpv else R.string.player_video_switch_media3)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(text = stringResource(R.string.player_video_current_engine, state.activeEngineKind.displayName), style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        callbacks.onDismiss()
                        switchEngine(targetEngine)
                    },
                    modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                ) {
                    Icon(Icons.Rounded.SwapHoriz, null, Modifier.padding(end = spacing.xs).size(18.dp))
                    Text(targetLabel)
                }
                Text(
                    text = stringResource(R.string.player_video_switch_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (state.activeEngineKind == PlaybackEngineKind.MPV) {
            item(key = "hwdec-header") {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(stringResource(R.string.player_video_hwdec_mpv_title), style = MaterialTheme.typography.labelLarge)
            }
            items(PlaybackOptionDescriptors.hwdecOptions, key = { "hw-${it.value}" }) { option ->
                UvURadioRow(
                    label = stringResource(option.labelRes),
                    selected = state.hwdec == option.value,
                    onSelect = { callbacks.onSelectHwdec(option.value) },
                    horizontalPadding = 0.dp,
                    verticalPadding = 6.dp,
                    boldWhenSelected = true,
                )
            }
        }
    }
}

@Composable
private fun SettingsPaneButton(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    Surface(
        modifier = modifier.fillMaxWidth().tvFocusHighlight().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(horizontal = spacing.md, vertical = spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            if (selected) Icon(Icons.Filled.Check, null, Modifier.size(18.dp))
        }
    }
}
