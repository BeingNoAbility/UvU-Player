package io.github.beingnoability.uvuplayer.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.domain.PlaybackPrefs
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.SubtitlePrefs
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdaptiveSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingGroupHeader
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.components.UvUTextEditDialog
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val LONG_PRESS_SPEED_CHOICES = listOf(1.5f, 2.0f, 2.5f, 3.0f, 4.0f)

private class PlaybackPickerDialogState {
    var showEndBehavior by mutableStateOf(false)
    var showAudioPreset by mutableStateOf(false)
    var showHwdec by mutableStateOf(false)
    var showAudioOut by mutableStateOf(false)
    var showAudioRegex by mutableStateOf(false)
}

@Composable
internal fun PlaybackAudioContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val playback = state.playback
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val dialogState = remember { PlaybackPickerDialogState() }

    val passthroughOptions = listOf(
        UvUSegmentedOption(AudioPassthroughMode.AUTO, stringResource(R.string.ui_settings_passthrough_auto_short)),
        UvUSegmentedOption(AudioPassthroughMode.FORCE, stringResource(R.string.ui_settings_passthrough_force_short)),
        UvUSegmentedOption(AudioPassthroughMode.OFF, stringResource(R.string.ui_settings_passthrough_off_short)),
    )

    UvUSettingGroupHeader(
        title = stringResource(
            if (isTv) R.string.ui_settings_group_playback_behavior_tv else R.string.ui_settings_group_playback_behavior,
        ),
        showTopDivider = false,
    )
    UvUPickerRow(
        title = stringResource(R.string.ui_settings_end_behavior),
        valueLabel = stringResource(playback.playbackEndBehavior.labelRes),
        onClick = { dialogState.showEndBehavior = true },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_auto_skip_intro_title),
        subtitle = stringResource(R.string.ui_settings_auto_skip_intro_subtitle),
        checked = playback.autoSkipIntro,
        onCheckedChange = { enabled ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(autoSkipIntro = enabled)) } }
        },
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_auto_skip_outro_title),
        subtitle = stringResource(R.string.ui_settings_auto_skip_outro_subtitle),
        checked = playback.autoSkipOutro,
        onCheckedChange = { enabled ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(autoSkipOutro = enabled)) } }
        },
    )

    if (!isTv) {
        UvUSettingDivider()
        UvUSwitchRow(
            title = stringResource(R.string.ui_settings_auto_landscape_title),
            subtitle = stringResource(R.string.ui_settings_auto_landscape_subtitle),
            checked = playback.autoLandscapeForWideVideo,
            onCheckedChange = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(autoLandscapeForWideVideo = v)) } }
            },
        )
        UvUSettingDivider()
        PlaybackLongPressSpeedRow(
            currentSpeed = playback.longPressSpeed,
            onSelectSpeed = { speed ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(longPressSpeed = speed)) } }
            },
        )
        UvUSettingDivider()
        PlaybackDoubleTapSeekRow(
            currentSeconds = playback.doubleTapSeekSeconds,
            onSelectSeconds = { seconds ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(doubleTapSeekSeconds = seconds)) } }
            },
        )
    }

    PlaybackEngineAndAudioRows(
        playback = playback,
        passthroughOptions = passthroughOptions,
        repository = repository,
        isTv = isTv,
        onOpenAudioPresetPicker = { dialogState.showAudioPreset = true },
    )

    PlaybackAdvancedDecodeFoldout(
        playback = playback,
        passthroughOptions = passthroughOptions,
        repository = repository,
        isTv = isTv,
        expanded = advancedExpanded,
        onToggle = { advancedExpanded = !advancedExpanded },
        dialogState = dialogState,
    )

    PlaybackAudioPickerDialogs(
        playback = playback,
        repository = repository,
        isTv = isTv,
        dialogState = dialogState,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaybackLongPressSpeedRow(
    currentSpeed: Float,
    onSelectSpeed: (Float) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = stringResource(R.string.ui_settings_long_press_speed), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LONG_PRESS_SPEED_CHOICES.forEach { speed ->
                val label = if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${"%.1f".format(speed)}x"
                FilterChip(
                    selected = abs(currentSpeed - speed) < 0.05f,
                    onClick = { onSelectSpeed(speed) },
                    label = { Text(label) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaybackDoubleTapSeekRow(
    currentSeconds: Int,
    onSelectSeconds: (Int) -> Unit,
) {
    val selectedSeconds = SettingBounds.sanitizeDoubleTapSeekSeconds(currentSeconds)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = stringResource(R.string.ui_settings_double_tap_seek), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SettingBounds.ALLOWED_DOUBLE_TAP_SEEK_SECONDS.forEach { seconds ->
                FilterChip(
                    selected = selectedSeconds == seconds,
                    onClick = { onSelectSeconds(seconds) },
                    label = { Text("${seconds}s") },
                )
            }
        }
    }
}

@Composable
private fun PlaybackEngineAndAudioRows(
    playback: PlaybackPrefs,
    passthroughOptions: List<UvUSegmentedOption<AudioPassthroughMode>>,
    repository: SettingsRepository,
    isTv: Boolean,
    onOpenAudioPresetPicker: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    UvUSettingGroupHeader(title = stringResource(R.string.ui_settings_group_engine_audio))
    UvUSegmentedRow(
        title = stringResource(R.string.ui_settings_engine),
        options = listOf(
            UvUSegmentedOption(EnginePreference.AUTO, stringResource(R.string.ui_settings_engine_auto_short)),
            UvUSegmentedOption(EnginePreference.MEDIA3, stringResource(R.string.ui_settings_engine_media3_short)),
            UvUSegmentedOption(EnginePreference.MPV, stringResource(R.string.ui_settings_engine_mpv_short)),
        ),
        selectedValue = playback.enginePreference,
        onSelect = { pref ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(enginePreference = pref)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUPickerRow(
        title = stringResource(R.string.ui_settings_preferred_audio_lang),
        valueLabel = stringResource(resolveAudioTrackPresetLabelRes(playback.defaultAudioTrackPattern)),
        onClick = onOpenAudioPresetPicker,
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.player_audio_volume_boost),
        valueLabel = "${playback.audioVolumeBoostPercent}%",
        value = playback.audioVolumeBoostPercent.toFloat().coerceIn(
            SettingBounds.VOLUME_BOOST_MIN_PERCENT.toFloat(),
            SettingBounds.VOLUME_BOOST_MAX_PERCENT.toFloat(),
        ),
        valueRange = SettingBounds.VOLUME_BOOST_MIN_PERCENT.toFloat()..SettingBounds.VOLUME_BOOST_MAX_PERCENT.toFloat(),
        steps = 9,
        onValueChange = { v ->
            val snapped = ((v.roundToInt() + 5) / 10 * 10)
                .coerceIn(SettingBounds.VOLUME_BOOST_MIN_PERCENT, SettingBounds.VOLUME_BOOST_MAX_PERCENT)
            scope.launch {
                repository.update { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = snapped)) }
            }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.player_audio_night_drc),
        subtitle = stringResource(R.string.player_audio_night_drc_subtitle),
        checked = playback.nightAudioDrc,
        onCheckedChange = { enabled ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) } }
        },
    )
    UvUSettingDivider()
    UvUSegmentedRow(
        title = stringResource(R.string.player_audio_stereo_downmix),
        subtitle = stringResource(R.string.player_audio_stereo_downmix_subtitle),
        options = StereoDownmixMode.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) },
        selectedValue = playback.stereoDownmixMode,
        onSelect = { mode ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(stereoDownmixMode = mode)) } }
        },
        isTv = isTv,
    )
    // TV 客厅高频直通与刷新率留主区；手机端 HDMI 直通下沉至高级区瘦身主卡片
    if (isTv) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_tv_refresh_rate),
            options = listOf(
                UvUSegmentedOption(TvRefreshRateMode.SEAMLESS_ONLY, stringResource(R.string.ui_settings_refresh_seamless_short)),
                UvUSegmentedOption(TvRefreshRateMode.ALWAYS, stringResource(R.string.ui_settings_refresh_always_short)),
                UvUSegmentedOption(TvRefreshRateMode.OFF, stringResource(R.string.ui_settings_refresh_off_short)),
            ),
            selectedValue = playback.tvRefreshRateMode,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(tvRefreshRateMode = mode)) } }
            },
            isTv = true,
        )
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_hdmi_passthrough),
            options = passthroughOptions,
            selectedValue = playback.audioPassthroughMode,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(audioPassthroughMode = mode)) } }
            },
            isTv = true,
        )
    }
}

@Composable
private fun PlaybackAdvancedDecodeFoldout(
    playback: PlaybackPrefs,
    passthroughOptions: List<UvUSegmentedOption<AudioPassthroughMode>>,
    repository: SettingsRepository,
    isTv: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    dialogState: PlaybackPickerDialogState,
) {
    val scope = rememberCoroutineScope()
    val localContext = LocalContext.current
    val isConstrainedMemory = remember(localContext) { AndroidPlatformInfo(localContext).isConstrainedMemoryDevice }
    val hwdecLabel = PlaybackOptionDescriptors.hwdecOptions
        .firstOrNull { it.value == playback.hwdec }
        ?.let { stringResource(it.labelRes) }
        ?: playback.hwdec
    val audioOutLabel = PlaybackOptionDescriptors.audioOutputOptions
        .firstOrNull { it.value == playback.audioOutput }
        ?.let { stringResource(it.labelRes) }
        ?: playback.audioOutput
    val clampedCacheSize = playback.cacheSize.coerceIn(
        SettingBounds.CACHE_SIZE_MIN_MIB,
        SettingBounds.CACHE_SIZE_MAX_MIB,
    )
    val cacheSizeLabel = if (isConstrainedMemory && clampedCacheSize > SettingBounds.CONSTRAINED_MEMORY_CACHE_MAX_MIB) {
        stringResource(R.string.ui_settings_cache_size_constrained_label, clampedCacheSize)
    } else {
        "$clampedCacheSize MiB"
    }

    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_settings_advanced_decode_title),
        summary = stringResource(
            if (isTv) R.string.ui_settings_advanced_decode_summary_tv else R.string.ui_settings_advanced_decode_summary_phone,
        ),
        expanded = expanded,
        onToggle = onToggle,
    ) {
        if (!isTv) {
            UvUSegmentedRow(
                title = stringResource(R.string.ui_settings_hdmi_passthrough),
                options = passthroughOptions,
                selectedValue = playback.audioPassthroughMode,
                onSelect = { mode ->
                    scope.launch { repository.update { it.copy(playback = it.playback.copy(audioPassthroughMode = mode)) } }
                },
                isTv = false,
            )
            UvUSettingDivider()
        }
        UvUPickerRow(
            title = stringResource(R.string.ui_settings_hwdec),
            valueLabel = hwdecLabel,
            onClick = { dialogState.showHwdec = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = stringResource(R.string.ui_settings_audio_output),
            valueLabel = audioOutLabel,
            onClick = { dialogState.showAudioOut = true },
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = stringResource(R.string.ui_settings_cache_size),
            valueLabel = cacheSizeLabel,
            value = clampedCacheSize.toFloat(),
            valueRange = SettingBounds.CACHE_SIZE_MIN_MIB.toFloat()..SettingBounds.CACHE_SIZE_MAX_MIB.toFloat(),
            steps = 14,
            onValueChange = { v ->
                val next = v.roundToInt().coerceIn(SettingBounds.CACHE_SIZE_MIN_MIB, SettingBounds.CACHE_SIZE_MAX_MIB)
                scope.launch { repository.update { it.copy(playback = it.playback.copy(cacheSize = next)) } }
            },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.ui_settings_audio_regex_title),
            subtitle = playback.defaultAudioTrackPattern.ifBlank {
                stringResource(R.string.ui_settings_audio_preset_default)
            },
            trailingText = stringResource(R.string.ui_action_edit),
            onClick = { dialogState.showAudioRegex = true },
        )
    }
}

@Composable
private fun PlaybackAudioPickerDialogs(
    playback: PlaybackPrefs,
    repository: SettingsRepository,
    isTv: Boolean,
    dialogState: PlaybackPickerDialogState,
) {
    val scope = rememberCoroutineScope()
    if (dialogState.showEndBehavior) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_end_behavior),
            options = PlaybackEndBehavior.entries.map {
                UvUPickerOption(
                    value = it,
                    label = stringResource(it.labelRes),
                    subtitle = stringResource(it.descriptionRes),
                )
            },
            selectedValue = playback.playbackEndBehavior,
            onSelect = { behavior ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(playbackEndBehavior = behavior)) } }
            },
            onDismiss = { dialogState.showEndBehavior = false },
            isTv = isTv,
        )
    }
    if (dialogState.showAudioPreset) {
        val currentPresetId = AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == playback.defaultAudioTrackPattern }?.id ?: ""
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_preferred_audio_lang),
            options = AUDIO_TRACK_PRESETS.map { UvUPickerOption(it.id, stringResource(it.labelRes)) },
            selectedValue = currentPresetId,
            onSelect = { id ->
                AUDIO_TRACK_PRESETS.firstOrNull { it.id == id }?.let { preset ->
                    scope.launch {
                        repository.update { it.copy(playback = it.playback.copy(defaultAudioTrackPattern = preset.pattern)) }
                    }
                }
            },
            onDismiss = { dialogState.showAudioPreset = false },
            isTv = isTv,
        )
    }
    if (dialogState.showHwdec) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_hwdec),
            options = PlaybackOptionDescriptors.hwdecOptions.map {
                UvUPickerOption(it.value, stringResource(it.labelRes))
            },
            selectedValue = playback.hwdec,
            onSelect = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(hwdec = v)) } }
            },
            onDismiss = { dialogState.showHwdec = false },
            isTv = isTv,
        )
    }
    if (dialogState.showAudioOut) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_audio_output),
            options = PlaybackOptionDescriptors.audioOutputOptions.map {
                UvUPickerOption(it.value, stringResource(it.labelRes))
            },
            selectedValue = playback.audioOutput,
            onSelect = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(audioOutput = v)) } }
            },
            onDismiss = { dialogState.showAudioOut = false },
            isTv = isTv,
        )
    }
    if (dialogState.showAudioRegex) {
        UvUTextEditDialog(
            title = stringResource(R.string.ui_settings_audio_regex_title),
            initialValue = playback.defaultAudioTrackPattern,
            label = stringResource(R.string.ui_settings_regex_label),
            defaultValue = DEFAULT_AUDIO_TRACK_PATTERN,
            helperText = stringResource(R.string.ui_settings_audio_regex_helper),
            onSave = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(defaultAudioTrackPattern = v)) } }
            },
            onDismiss = { dialogState.showAudioRegex = false },
        )
    }
}

@Composable
internal fun SubtitlesContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    hasExtensions: Boolean = false,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val subtitle = state.subtitle
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showSubRegexDialog by remember { mutableStateOf(false) }

    UvUSettingGroupHeader(
        title = stringResource(R.string.ui_settings_group_sub_loading),
        showTopDivider = false,
    )
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_auto_sibling_sub_title),
        subtitle = stringResource(R.string.ui_settings_auto_sibling_sub_subtitle),
        checked = subtitle.autoLoadSiblingSubtitle,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(autoLoadSiblingSubtitle = v)) } }
        },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    )
    if (subtitle.autoLoadSiblingSubtitle) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_sub_lang_pref),
            options = listOf(
                UvUSegmentedOption("sc", stringResource(R.string.ui_settings_sub_lang_sc)),
                UvUSegmentedOption("tc", stringResource(R.string.ui_settings_sub_lang_tc)),
                UvUSegmentedOption("none", stringResource(R.string.ui_settings_sub_lang_none)),
            ),
            selectedValue = subtitle.languagePreference,
            onSelect = { pref ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(languagePreference = pref)) } }
            },
            isTv = isTv,
        )
    }

    SubtitleStyleControls(subtitle = subtitle, repository = repository, isTv = isTv)

    SubtitlesAdvancedFoldout(
        subtitle = subtitle,
        repository = repository,
        isTv = isTv,
        hasExtensions = hasExtensions,
        expanded = advancedExpanded,
        onToggle = { advancedExpanded = !advancedExpanded },
        onOpenRegexDialog = { showSubRegexDialog = true },
    )

    if (showSubRegexDialog) {
        UvUTextEditDialog(
            title = stringResource(R.string.ui_settings_sub_regex_title),
            initialValue = subtitle.defaultTrackPattern,
            label = stringResource(R.string.ui_settings_regex_label),
            defaultValue = DEFAULT_SUBTITLE_TRACK_PATTERN,
            helperText = stringResource(R.string.ui_settings_sub_regex_helper),
            onSave = { v ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(defaultTrackPattern = v)) } }
            },
            onDismiss = { showSubRegexDialog = false },
        )
    }
}

@Composable
private fun SubtitleStyleControls(
    subtitle: SubtitlePrefs,
    repository: SettingsRepository,
    isTv: Boolean,
) {
    val scope = rememberCoroutineScope()
    UvUSettingGroupHeader(title = stringResource(R.string.ui_settings_group_sub_style))
    SubtitlePreviewStrip(
        scale = subtitle.scale,
        colorHex = subtitle.color,
        borderSize = subtitle.borderSize,
        bold = subtitle.bold,
        backgroundBox = subtitle.backgroundBox,
    )
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_size),
        valueLabel = "%.0f%%".format(subtitle.scale * 100),
        value = subtitle.scale,
        valueRange = SettingBounds.SUBTITLE_SCALE_MIN..SettingBounds.SUBTITLE_SCALE_MAX,
        onValueChange = { v ->
            val clamped = v.coerceIn(SettingBounds.SUBTITLE_SCALE_MIN, SettingBounds.SUBTITLE_SCALE_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(scale = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    val clampedPos = subtitle.position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_position),
        valueLabel = when (clampedPos) {
            100 -> stringResource(R.string.ui_settings_subtitle_pos_bottom)
            0 -> stringResource(R.string.ui_settings_subtitle_pos_top)
            else -> "$clampedPos%"
        },
        value = clampedPos.toFloat(),
        valueRange = SettingBounds.SUBTITLE_POSITION_MIN.toFloat()..SettingBounds.SUBTITLE_POSITION_MAX.toFloat(),
        steps = 19,
        onValueChange = { v ->
            val clamped = v.roundToInt().coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(position = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    io.github.beingnoability.uvuplayer.ui.player.SubtitleColorSwatchRow(
        selectedHex = subtitle.color,
        onSelectHex = { hex ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(color = hex)) } }
        },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_subtitle_bg_title),
        subtitle = stringResource(R.string.ui_settings_subtitle_bg_subtitle),
        checked = subtitle.backgroundBox,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(backgroundBox = v)) } }
        },
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_border),
        valueLabel = "%.1f".format(subtitle.borderSize),
        value = subtitle.borderSize,
        valueRange = SettingBounds.SUBTITLE_BORDER_MIN..SettingBounds.SUBTITLE_BORDER_MAX,
        onValueChange = { v ->
            val clamped = v.coerceIn(SettingBounds.SUBTITLE_BORDER_MIN, SettingBounds.SUBTITLE_BORDER_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_subtitle_bold),
        checked = subtitle.bold,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(bold = v)) } }
        },
    )
    UvUSettingDivider()
    SubtitleFontsSlot(repository = repository, isTv = isTv)
}

@Composable
private fun SubtitlesAdvancedFoldout(
    subtitle: SubtitlePrefs,
    repository: SettingsRepository,
    isTv: Boolean,
    hasExtensions: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenRegexDialog: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val assStyleOptions = PlaybackOptionDescriptors.subtitleStyleOverrideOptions.map {
        UvUSegmentedOption(it.value, stringResource(it.labelRes))
    }
    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_settings_sub_advanced_title),
        summary = stringResource(
            if (hasExtensions) R.string.ui_settings_sub_advanced_summary_ext else R.string.ui_settings_sub_advanced_summary,
        ),
        expanded = expanded,
        onToggle = onToggle,
    ) {
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_ass_style_override),
            options = assStyleOptions,
            selectedValue = subtitle.styleOverride,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) } }
            },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = stringResource(
                if (hasExtensions) R.string.ui_settings_hdr_brightness_with_ext else R.string.ui_settings_hdr_brightness,
            ),
            valueLabel = "%.0f%%".format(subtitle.hdrOverlayBrightness * 100),
            value = subtitle.hdrOverlayBrightness,
            valueRange = SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN..SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX,
            onValueChange = { v ->
                val clamped = v.coerceIn(SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN, SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX)
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) } }
            },
            isTv = isTv,
        )
        if (hasExtensions) {
            Text(
                text = stringResource(R.string.ui_settings_hdr_brightness_mpv_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            )
            UvUSettingDivider()
            UvUSwitchRow(
                title = stringResource(R.string.ui_settings_ext_above_sub_title),
                subtitle = stringResource(R.string.ui_settings_ext_above_sub_subtitle),
                checked = subtitle.extensionOverlayAboveSubtitles,
                onCheckedChange = { v ->
                    scope.launch {
                        repository.update { it.copy(subtitle = it.subtitle.copy(extensionOverlayAboveSubtitles = v)) }
                    }
                },
            )
        }
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.ui_settings_sub_regex_title),
            subtitle = subtitle.defaultTrackPattern.ifBlank { stringResource(R.string.ui_settings_unset) },
            trailingText = stringResource(R.string.ui_action_edit),
            onClick = onOpenRegexDialog,
        )
    }
}

@Composable
private fun SubtitlePreviewStrip(
    scale: Float,
    colorHex: String,
    borderSize: Float,
    bold: Boolean,
    backgroundBox: Boolean,
) {
    val textColor = remember(colorHex) {
        io.github.beingnoability.uvuplayer.ui.player.SUBTITLE_COLOR_PRESETS
            .firstOrNull { it.hex.equals(colorHex, ignoreCase = true) }
            ?.previewColor
            ?: Color.White
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(UvUShapes.medium)
            .background(Color(0xFF14161D))
            .padding(horizontal = 14.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        val previewFontSp = (14f * scale.coerceIn(0.6f, 1.8f)).sp
        Box(
            modifier = if (backgroundBox) {
                Modifier
                    .clip(UvUShapes.small)
                    .background(Color(0x99000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            } else {
                Modifier
            },
        ) {
            Text(
                text = stringResource(R.string.ui_settings_subtitle_preview_sample),
                color = textColor,
                fontSize = previewFontSp,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = if (!backgroundBox && borderSize > 0.1f) {
                        Shadow(
                            color = Color.Black,
                            offset = Offset(0f, 1f),
                            blurRadius = (borderSize * 2.5f).coerceIn(1f, 12f),
                        )
                    } else {
                        null
                    },
                ),
            )
        }
    }
}
