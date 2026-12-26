package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.pow

internal interface SessionSettingHost {
    val latestSettings: PlayerSessionSettings
    val currentUiState: PlayerSessionUiState
    val activeLoadRequestId: Long
    fun applyRuntimeSetting(
        settingsTransform: (PlayerSessionSettings) -> PlayerSessionSettings,
        uiTransform: (PlayerSessionUiState) -> PlayerSessionUiState,
        afterStateUpdated: () -> Unit,
    )
    fun updateUiState(transform: (PlayerSessionUiState) -> PlayerSessionUiState)
    fun setTargetVolumeAndApply(percent: Int)
    fun showToast(message: String)
    fun onFolderAspectModeChanged(mode: VideoAspectMode) = Unit
    fun onFolderSubDelayChanged(delayMs: Int) = Unit
}

/**
 * 播放会话运行期音视频/字幕样式/缩放与外挂字幕导入持久化委派器；
 * 仅通过 [SessionSettingHost] 回调通知主 ViewModel 变更状态，保持 `_uiState` 单点写入所有权。
 */
internal class PlayerSessionSettingActions(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val engine: SwitchablePlaybackEngine,
    private val episodeLoader: EpisodeLoader,
    private val subtitleTrackCoordinator: SubtitleAndTrackCoordinator,
    private val host: SessionSettingHost,
) {
    private val zoomThrottle = VideoZoomThrottleState()
    private var manualSubJob: Job? = null
    private var siblingSubJob: Job? = null

    val hasNonZeroZoom: Boolean
        get() = zoomThrottle.currentZoom != 0f

    fun resetZoomThrottle() = zoomThrottle.reset()

    fun cancelSubtitleJobs() {
        manualSubJob?.cancel()
        manualSubJob = null
        siblingSubJob?.cancel()
        siblingSubJob = null
    }

    fun applyGlobalSettingsDiff(previous: PlayerSessionSettings, effective: PlayerSessionSettings) {
        subtitleTrackCoordinator.applySubtitleStyleUpdates(previous, effective, engine)
        if (previous.playback.audioVolumeBoostPercent != effective.playback.audioVolumeBoostPercent) {
            val clamped = effective.playback.audioVolumeBoostPercent.coerceIn(
                SettingBounds.VOLUME_BOOST_MIN_PERCENT,
                SettingBounds.VOLUME_BOOST_MAX_PERCENT,
            )
            host.setTargetVolumeAndApply(clamped)
        }
        if (previous.playback.nightAudioDrc != effective.playback.nightAudioDrc) {
            engine.setNightAudioDrc(effective.playback.nightAudioDrc)
        }
        if (previous.playback.stereoDownmixMode != effective.playback.stereoDownmixMode) {
            engine.setStereoDownmixMode(effective.playback.stereoDownmixMode)
        }
        if (!engine.needsInit() &&
            (previous.logging.enableLogs != effective.logging.enableLogs ||
                previous.logging.logLevel != effective.logging.logLevel ||
                previous.playback.cacheSize != effective.playback.cacheSize ||
                previous.playback.audioOutput != effective.playback.audioOutput ||
                previous.playback.audioPassthroughMode != effective.playback.audioPassthroughMode ||
                previous.playback.hwdec != effective.playback.hwdec)
        ) {
            engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(effective))
        }
    }

    suspend fun readActiveOrSiblingTextSubtitle(
        prepared: PreparedEpisodeInfo,
        maxBytes: Long,
        requestId: Long,
    ): ExtensionSubtitleText? = subtitleTrackCoordinator.readFirstSiblingTextSubtitle(
        prepared = prepared,
        preference = host.latestSettings.subtitle.languagePreference,
        maxBytes = maxBytes,
        episodeGeneration = requestId,
    )

    suspend fun attachGeneratedSubtitle(
        requestId: Long,
        displayName: String,
        format: String,
        content: String,
        asSecondary: Boolean,
    ): Boolean {
        val subFile = subtitleTrackCoordinator.writeGeneratedTextSubtitle(displayName, format, content)
        if (subFile == null || host.activeLoadRequestId != requestId) return false
        val extSource = ExternalSubtitleSource(displayName = displayName, localPath = subFile.absolutePath)
        if (asSecondary) {
            engine.setSecondarySubtitle(extSource)
            host.updateUiState { it.copy(secondarySubName = displayName) }
        } else {
            engine.addExternalSubtitle(extSource)
            host.updateUiState { it.copy(userPickedSubtitle = true) }
        }
        return true
    }

    fun launchAutoSubtitlesForEpisode(requestId: Long, prepared: PreparedEpisodeInfo) {
        siblingSubJob?.cancel()
        siblingSubJob = scope.launch {
            val mountedCallerSubs = subtitleTrackCoordinator.mountCallerExternalSubtitles(
                prepared = prepared,
                episodeGeneration = requestId,
                isRequestActive = { host.activeLoadRequestId == requestId },
                engine = engine,
                isUserPickedSubtitle = { host.currentUiState.userPickedSubtitle },
            )
            if (mountedCallerSubs && host.activeLoadRequestId == requestId) {
                host.updateUiState { it.copy(userPickedSubtitle = true) }
                return@launch
            }
            subtitleTrackCoordinator.autoLoadSiblingSubtitleIfNeeded(
                prepared = prepared,
                episodeGeneration = requestId,
                settings = host.latestSettings,
                isRequestActive = { host.activeLoadRequestId == requestId },
                engine = engine,
                isUserPickedSubtitle = { host.currentUiState.userPickedSubtitle },
            )
        }
    }

    fun applyPinchZoomFactor(zoomFactor: Float) {
        zoomThrottle.onZoomFactor(zoomFactor, SystemClock.uptimeMillis())?.let {
            engine.setVideoZoom(zoomFactor)
            host.updateUiState { state -> state.copy(activeVideoZoom = zoomFactor) }
        }
    }

    fun finishPinchZoom() {
        zoomThrottle.flushPending()?.let {
            val factor = 2.0.pow(zoomThrottle.currentZoom.toDouble()).toFloat()
            engine.setVideoZoom(factor)
        }
        host.updateUiState { state ->
            state.copy(activeVideoZoom = 2.0.pow(zoomThrottle.currentZoom.toDouble()).toFloat())
        }
    }

    fun resetPinchZoom() {
        zoomThrottle.reset()
        engine.setVideoZoom(1.0f)
        host.updateUiState { it.copy(activeVideoZoom = 1f) }
    }

    fun selectVideoAspectMode(mode: VideoAspectMode) {
        zoomThrottle.reset()
        host.updateUiState { it.copy(videoAspectMode = mode, activeVideoZoom = 1f) }
        engine.setVideoAspectMode(mode)
        host.onFolderAspectModeChanged(mode)
        val modeLabel = appContext.localizedStringOrFallback(mode.labelRes, mode.fallbackLabel())
        host.showToast(
            appContext.localizedStringOrFallback(R.string.player_toast_aspect_mode, "Aspect ratio: $modeLabel", modeLabel),
        )
    }

    fun adjustSubDelay(deltaSec: Double) {
        val next = stepSubDelaySec(host.currentUiState.subDelaySec, deltaSec)
        val delayMs = (next * 1000.0).toLong()
        host.updateUiState { it.copy(subDelaySec = next) }
        engine.setSubtitleDelayMs(delayMs)
        host.onFolderSubDelayChanged(delayMs.toInt())
    }

    fun resetSubDelay() {
        host.updateUiState { it.copy(subDelaySec = 0.0) }
        engine.setSubtitleDelayMs(0L)
        host.onFolderSubDelayChanged(0)
    }

    fun adjustAudioDelayMs(deltaMs: Long) {
        val next = (host.currentUiState.audioDelayMs + deltaMs).coerceIn(-5_000L, 5_000L)
        host.updateUiState { it.copy(audioDelayMs = next) }
        engine.setAudioDelayMs(next)
    }

    fun resetAudioDelayMs() {
        host.updateUiState { it.copy(audioDelayMs = 0L) }
        engine.setAudioDelayMs(0L)
    }

    fun updateAudioVolumeBoostPercent(percent: Int) {
        val clamped = percent.coerceIn(SettingBounds.VOLUME_BOOST_MIN_PERCENT, SettingBounds.VOLUME_BOOST_MAX_PERCENT)
        host.applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = clamped)) },
            { it.copy(audioVolumeBoostPercent = clamped) },
        ) {
            host.setTargetVolumeAndApply(clamped)
            persistSettings { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = clamped)) }
        }
    }

    fun updateNightAudioDrc(enabled: Boolean) {
        host.applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) },
            { it.copy(nightAudioDrc = enabled) },
        ) {
            engine.setNightAudioDrc(enabled)
            persistSettings { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) }
        }
    }

    fun updateStereoDownmixMode(mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) {
        host.applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(stereoDownmixMode = mode)) },
            { it.copy(stereoDownmixMode = mode) },
        ) {
            engine.setStereoDownmixMode(mode)
            persistSettings { it.copy(playback = it.playback.copy(stereoDownmixMode = mode)) }
        }
    }

    fun selectHwdec(mode: String) {
        host.applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(hwdec = mode)) },
            { it.copy(currentHwdec = mode) },
        ) {
            persistSettings { it.copy(playback = it.playback.copy(hwdec = mode)) }
            if (engine.activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(host.latestSettings))
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_hwdec_applied,
                        "Decoding mode applied (some changes take effect on next load)",
                    ),
                )
            } else {
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_hwdec_saved,
                        "Compatibility engine decoding mode saved",
                    ),
                )
            }
        }
    }

    fun selectAudioOutput(ao: String) {
        host.applyRuntimeSetting(
            { it.copy(playback = it.playback.copy(audioOutput = ao)) },
            { it.copy(currentAudioOutput = ao) },
        ) {
            persistSettings { it.copy(playback = it.playback.copy(audioOutput = ao)) }
            if (engine.activeEngineKind.value == PlaybackEngineKind.MPV && !engine.needsInit()) {
                engine.applyRuntimeConfig(episodeLoader.buildRuntimePlayerConfig(host.latestSettings))
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_ao_applied,
                        "Audio output backend applied (fully takes effect on next load)",
                    ),
                )
            } else {
                host.showToast(
                    appContext.localizedStringOrFallback(
                        R.string.player_toast_ao_saved,
                        "Compatibility engine audio output saved",
                    ),
                )
            }
        }
    }

    fun updateSubScale(value: Float) {
        val clamped = value.coerceIn(SettingBounds.SUBTITLE_SCALE_MIN, SettingBounds.SUBTITLE_SCALE_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(scale = clamped)) },
            { it.copy(subScale = clamped) },
            { it.copy(subtitle = it.subtitle.copy(scale = clamped)) },
        )
    }

    fun updateSubBorder(value: Float) {
        val clamped = value.coerceIn(SettingBounds.SUBTITLE_BORDER_MIN, SettingBounds.SUBTITLE_BORDER_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) },
            { it.copy(subBorder = clamped) },
            { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) },
        )
    }

    fun updateSubBold(value: Boolean) = updateSubtitleStyle(
        { it.copy(subtitle = it.subtitle.copy(bold = value)) },
        { it.copy(subBold = value) },
        { it.copy(subtitle = it.subtitle.copy(bold = value)) },
    )

    fun updateSubStyleOverride(mode: String) = updateSubtitleStyle(
        { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) },
        { it.copy(subStyleOverride = mode) },
        { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) },
    )

    fun updateSubColor(hexColor: String) = updateSubtitleStyle(
        { it.copy(subtitle = it.subtitle.copy(color = hexColor)) },
        { it.copy(subColor = hexColor) },
        { it.copy(subtitle = it.subtitle.copy(color = hexColor)) },
    )

    fun updateSubPosition(position: Int) {
        val clamped = position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(position = clamped)) },
            { it.copy(subPosition = clamped) },
            { it.copy(subtitle = it.subtitle.copy(position = clamped)) },
        )
    }

    fun updateSubBackgroundBox(enabled: Boolean) = updateSubtitleStyle(
        { it.copy(subtitle = it.subtitle.copy(backgroundBox = enabled)) },
        { it.copy(subBackgroundBox = enabled) },
        { it.copy(subtitle = it.subtitle.copy(backgroundBox = enabled)) },
    )

    fun updateSecondarySubPosition(position: Int) {
        val clamped = position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(secondaryPosition = clamped)) },
            { it.copy(secondarySubPosition = clamped) },
            { it.copy(subtitle = it.subtitle.copy(secondaryPosition = clamped)) },
        )
    }

    fun updateSecondarySubScale(scale: Float) {
        val clamped = scale.coerceIn(SettingBounds.SECONDARY_SUBTITLE_SCALE_MIN, SettingBounds.SECONDARY_SUBTITLE_SCALE_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(secondaryScale = clamped)) },
            { it.copy(secondarySubScale = clamped) },
            { it.copy(subtitle = it.subtitle.copy(secondaryScale = clamped)) },
        )
    }

    fun clearSecondarySubtitle() {
        engine.setSecondarySubtitle(null)
        host.updateUiState { it.copy(secondarySubName = null) }
        host.showToast(
            appContext.localizedStringOrFallback(R.string.player_toast_sec_sub_cleared, "Secondary subtitle off"),
        )
    }

    fun updateHdrOverlayBrightness(value: Float) {
        val clamped = value.coerceIn(SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN, SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX)
        updateSubtitleStyle(
            { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) },
            { it.copy(hdrOverlayBrightness = clamped) },
            { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) },
        )
    }

    fun importExternalSubtitle(uri: Uri) {
        val requestId = host.activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = scope.launch {
            subtitleTrackCoordinator.importExternalSubtitle(uri).fold(
                onSuccess = { subFile ->
                    if (host.activeLoadRequestId != requestId) return@fold
                    engine.addExternalSubtitle(ExternalSubtitleSource(subFile.name, subFile.absolutePath))
                    subtitleTrackCoordinator.recordActiveExternalTextSubtitle(requestId, subFile.name, subFile.absolutePath)
                    host.updateUiState { it.copy(userPickedSubtitle = true) }
                },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(R.string.player_err_unable_to_read, "Unable to read")
                    host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_sub_load_failed, "Failed to load subtitle: $detail", detail))
                },
            )
        }
    }

    fun importExtensionExternalFile(uri: Uri, onUriSelected: (String) -> Unit) {
        scope.launch {
            subtitleTrackCoordinator.importExtensionExternalFile(uri).fold(
                onSuccess = { onUriSelected(it.absolutePath) },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(R.string.player_err_unknown, "Unknown error")
                    host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_file_read_failed, "Failed to read file: $detail", detail))
                },
            )
        }
    }

    fun openSiblingSubtitlePicker(onOpened: () -> Unit = {}) {
        val prepared = host.currentUiState.prepared ?: return
        scope.launch {
            val subs = subtitleTrackCoordinator.listAllSiblingSubtitles(prepared)
            if (subs.isEmpty()) {
                host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_no_sibling_subs, "No subtitle files found in this folder"))
            } else {
                host.updateUiState { it.copy(siblingSubs = subs, showSiblingSubDialog = true, siblingSubDialogForSecondary = false) }
                onOpened()
            }
        }
    }

    fun openSecondarySiblingSubtitlePicker(
        onOpened: () -> Unit = {},
        onFallbackLocalPicker: (() -> Unit)? = null,
    ) {
        val prepared = host.currentUiState.prepared
        if (prepared == null) {
            onFallbackLocalPicker?.invoke()
            return
        }
        scope.launch {
            val subs = subtitleTrackCoordinator.listAllSiblingSubtitles(prepared).filter { candidate ->
                candidate.displayName.substringAfterLast('.', "").lowercase() in SECONDARY_TEXT_SUBTITLE_EXTENSIONS
            }
            if (subs.isEmpty()) {
                if (onFallbackLocalPicker != null) {
                    onOpened()
                    onFallbackLocalPicker()
                } else {
                    host.showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_no_sibling_sec_subs,
                            "No text subtitle files (.srt/.vtt/.ass/.ssa) found in this folder",
                        ),
                    )
                }
            } else {
                host.updateUiState { it.copy(siblingSubs = subs, showSiblingSubDialog = true, siblingSubDialogForSecondary = true) }
                onOpened()
            }
        }
    }

    fun selectSiblingSubtitle(picked: SiblingSubtitleLoader.Candidate) {
        val isSecondary = host.currentUiState.siblingSubDialogForSecondary
        host.updateUiState { it.copy(showSiblingSubDialog = false, siblingSubDialogForSecondary = false) }
        val requestId = host.activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = scope.launch {
            val source = subtitleTrackCoordinator.buildExternalSubtitleSource(picked) ?: run {
                if (host.activeLoadRequestId == requestId) {
                    host.showToast(
                        appContext.localizedStringOrFallback(
                            R.string.player_toast_sub_load_failed,
                            "Failed to load subtitle: ${picked.displayName}",
                            picked.displayName,
                        ),
                    )
                }
                return@launch
            }
            if (host.activeLoadRequestId != requestId) return@launch
            if (isSecondary) {
                engine.setSecondarySubtitle(source)
                host.updateUiState { it.copy(secondarySubName = picked.displayName) }
            } else {
                engine.addExternalSubtitle(source)
                subtitleTrackCoordinator.recordActiveExternalTextSubtitle(requestId, source.displayName, source.localPath)
                host.updateUiState { it.copy(userPickedSubtitle = true) }
            }
        }
    }

    fun importSecondaryExternalSubtitle(uri: Uri) {
        val requestId = host.activeLoadRequestId
        manualSubJob?.cancel()
        manualSubJob = scope.launch {
            subtitleTrackCoordinator.importSecondarySubtitle(uri).fold(
                onSuccess = { (subFile, displayName) ->
                    if (host.activeLoadRequestId != requestId) return@fold
                    engine.setSecondarySubtitle(ExternalSubtitleSource(displayName, subFile.absolutePath))
                    host.updateUiState { it.copy(secondarySubName = displayName) }
                },
                onFailure = { error ->
                    val detail = error.message ?: appContext.localizedStringOrFallback(R.string.player_err_unable_to_read, "Unable to read")
                    host.showToast(appContext.localizedStringOrFallback(R.string.player_toast_sec_sub_load_failed, "Failed to load secondary subtitle: $detail", detail))
                },
            )
        }
    }

    private fun updateSubtitleStyle(
        settingsTransform: (PlayerSessionSettings) -> PlayerSessionSettings,
        uiTransform: (PlayerSessionUiState) -> PlayerSessionUiState,
        persistTransform: (SettingsState) -> SettingsState,
    ) {
        host.applyRuntimeSetting(settingsTransform, uiTransform) {
            engine.applySubtitleStyle(host.latestSettings.toSubtitleStyleConfig())
            persistSettings(persistTransform)
        }
    }

    private fun persistSettings(transform: (SettingsState) -> SettingsState) {
        scope.launch {
            runSuspendCatching { SettingsRepositoryProvider.get(appContext).update(transform) }
        }
    }
}
