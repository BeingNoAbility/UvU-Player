package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.SkipSegment
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.LoggingPrefs
import io.github.beingnoability.uvuplayer.domain.PlaybackPrefs
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.domain.SubtitlePrefs
import io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class PlayerLaunchRequest(
    val rawUrl: String,
    val title: String,
    val contentUri: String? = null,
    val mediaKey: String? = null,
    val sourceKind: MediaSourceKind = MediaSourceKind.EXTERNAL,
    val providerId: String = sourceKind.name,
    val fileSizeBytes: Long? = null,
    val metadataBag: PlaybackMetadataBag? = null,
    val queue: PlaybackQueue? = null,
    val initialPositionMs: Long = 0L,
    val launchSessionToken: String? = null,
    val explicitStartPositionMs: Long? = null,
    val persistHistoryOverride: Boolean? = null,
) {
    override fun toString(): String =
        "PlayerLaunchRequest(rawUrl=<redacted>, title=$title, providerId=$providerId, mediaKey=$mediaKey, queueSize=${queue?.items?.size ?: 0})"

    companion object {
        fun fromQueueItem(
            item: PlayableMedia,
            updatedQueue: PlaybackQueue,
            launchSessionToken: String? = null,
            persistHistoryOverride: Boolean? = null,
        ): PlayerLaunchRequest =
            PlayerLaunchRequest(
                rawUrl = item.url,
                title = item.title,
                contentUri = item.contentUri,
                mediaKey = item.mediaKey,
                sourceKind = item.sourceKind,
                providerId = item.providerId,
                fileSizeBytes = item.fileSizeBytes,
                metadataBag = item.metadataBag,
                queue = updatedQueue,
                initialPositionMs = 0L,
                launchSessionToken = launchSessionToken,
                explicitStartPositionMs = null,
                persistHistoryOverride = persistHistoryOverride,
            )
    }
}

data class PlayerSessionSettings(
    val playback: PlaybackPrefs = PlaybackPrefs(),
    val subtitle: SubtitlePrefs = SubtitlePrefs(),
    val logging: LoggingPrefs = LoggingPrefs(),
    val recordPlaybackHistory: Boolean = true,
) {
    fun toSubtitleStyleConfig(): SubtitleStyleConfig = subtitle.toSubtitleStyleConfig()

    /** 将全局设置更新合并到当前会话设置中，保留会话内临时覆盖项直到对应全局项真正变更。 */
    fun mergeGlobalUpdate(
        previousGlobal: PlayerSessionSettings?,
        incoming: PlayerSessionSettings,
    ): PlayerSessionSettings {
        if (previousGlobal == null) return incoming
        val prevP = previousGlobal.playback
        val incP = incoming.playback
        val curP = playback
        val prevS = previousGlobal.subtitle
        val incS = incoming.subtitle
        val curS = subtitle
        return incoming.copy(
            playback = incP.copy(
                hwdec = if (incP.hwdec != prevP.hwdec) incP.hwdec else curP.hwdec,
                audioOutput = if (incP.audioOutput != prevP.audioOutput) incP.audioOutput else curP.audioOutput,
                audioVolumeBoostPercent = if (incP.audioVolumeBoostPercent != prevP.audioVolumeBoostPercent) {
                    incP.audioVolumeBoostPercent
                } else {
                    curP.audioVolumeBoostPercent
                },
                nightAudioDrc = if (incP.nightAudioDrc != prevP.nightAudioDrc) incP.nightAudioDrc else curP.nightAudioDrc,
                stereoDownmixMode = if (incP.stereoDownmixMode != prevP.stereoDownmixMode) {
                    incP.stereoDownmixMode
                } else {
                    curP.stereoDownmixMode
                },
                autoSkipIntro = if (incP.autoSkipIntro != prevP.autoSkipIntro) incP.autoSkipIntro else curP.autoSkipIntro,
                autoSkipOutro = if (incP.autoSkipOutro != prevP.autoSkipOutro) incP.autoSkipOutro else curP.autoSkipOutro,
            ),
            subtitle = incS.copy(
                scale = if (incS.scale != prevS.scale) incS.scale else curS.scale,
                color = if (incS.color != prevS.color) incS.color else curS.color,
                borderSize = if (incS.borderSize != prevS.borderSize) incS.borderSize else curS.borderSize,
                bold = if (incS.bold != prevS.bold) incS.bold else curS.bold,
                styleOverride = if (incS.styleOverride != prevS.styleOverride) incS.styleOverride else curS.styleOverride,
                position = if (incS.position != prevS.position) incS.position else curS.position,
                backgroundBox = if (incS.backgroundBox != prevS.backgroundBox) incS.backgroundBox else curS.backgroundBox,
                secondaryPosition = if (incS.secondaryPosition != prevS.secondaryPosition) {
                    incS.secondaryPosition
                } else {
                    curS.secondaryPosition
                },
                secondaryScale = if (incS.secondaryScale != prevS.secondaryScale) {
                    incS.secondaryScale
                } else {
                    curS.secondaryScale
                },
                hdrOverlayBrightness = if (incS.hdrOverlayBrightness != prevS.hdrOverlayBrightness) {
                    incS.hdrOverlayBrightness
                } else {
                    curS.hdrOverlayBrightness
                },
                extensionOverlayAboveSubtitles = if (incS.extensionOverlayAboveSubtitles != prevS.extensionOverlayAboveSubtitles) {
                    incS.extensionOverlayAboveSubtitles
                } else {
                    curS.extensionOverlayAboveSubtitles
                },
            ),
        )
    }
}

class PickLocalFileRequest(
    val mimeTypes: Array<String>,
    val onUriSelected: (String) -> Unit,
)

data class PreparedEpisodeInfo(
    val playUrl: String,
    val recordUrl: String,
    val recordKey: String,
    val recordTitle: String,
    val playTitle: String,
    val headers: Map<String, String>,
    val httpRedirectPolicy: HttpRedirectPolicy,
    val contentUri: String?,
    val mediaKey: String?,
    val sourceKind: MediaSourceKind,
    val providerId: String,
    val extensionSourceKind: ExtensionSourceKind = ExtensionSourceKind.EXTERNAL_INTENT,
    val stableRemoteKey: String? = null,
    val fileSizeBytes: Long?,
    val metadataBag: PlaybackMetadataBag?,
    val initialPositionMs: Long,
    val logicalPath: String = "",
    val preparedTarget: PreparedPlaybackTarget? = null,
    val byteSessionFactory: PlaybackByteSessionFactory? = null,
    val allowInsecureTls: Boolean = false,
    val launchSessionToken: String? = null,
    val externalAttachments: List<ExternalMediaAttachment> = emptyList(),
    val persistHistoryOverride: Boolean? = null,
) {
    override fun toString(): String =
        "PreparedEpisodeInfo(recordKey=$recordKey, providerId=$providerId, playTitle=$playTitle, headers=<redacted>)"
}

/** 单次会话双向切核覆盖（不改动全局 `EnginePreference`）。`ForceMpv(profile = null)` 表示在切核前按需快速探测 DV5。 */
sealed interface SessionEngineOverride {
    data object ForceMedia3 : SessionEngineOverride
    data class ForceMpv(val profile: MpvLaunchProfile? = null) : SessionEngineOverride
}

data class PlayerSessionUiState(
    val currentRequest: PlayerLaunchRequest? = null,
    val prepared: PreparedEpisodeInfo? = null,
    val queue: PlaybackQueue? = null,
    val hasPreviousEpisode: Boolean = false,
    val hasNextEpisode: Boolean = false,
    val doubleTapSeekSeconds: Int = SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS,
    val credentialError: String? = null,
    val isPreparing: Boolean = false,
    val resumeReady: Boolean = false,
    val controllers: Map<String, ExtensionSessionController> = emptyMap(),
    val toastMessage: String? = null,
    val userPickedSubtitle: Boolean = false,
    val userPickedAudio: Boolean = false,
    val siblingSubs: List<SiblingSubtitleLoader.Candidate> = emptyList(),
    val showSiblingSubDialog: Boolean = false,
    val siblingSubDialogForSecondary: Boolean = false,
    val showEpisodeSheet: Boolean = false,
    val currentHwdec: String = "mediacodec",
    val currentAudioOutput: String = "audiotrack",
    val tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    val subScale: Float = 1.0f,
    val subColor: String = "#FFFFFFFF",
    val subBorder: Float = 2.0f,
    val subBold: Boolean = false,
    val subStyleOverride: String = "no",
    val subPosition: Int = 100,
    val subBackgroundBox: Boolean = false,
    val secondarySubName: String? = null,
    val secondarySubPosition: Int = 0,
    val secondarySubScale: Float = 0.85f,
    val subDelaySec: Double = 0.0,
    val audioDelayMs: Long = 0L,
    val audioVolumeBoostPercent: Int = 100,
    val nightAudioDrc: Boolean = false,
    val stereoDownmixMode: StereoDownmixMode = StereoDownmixMode.OFF,
    val hdrOverlayBrightness: Float = 0.72f,
    val extensionOverlayAboveSubtitles: Boolean = true,
    val recordPlaybackHistory: Boolean = true,
    val videoAspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val activeVideoZoom: Float = 1f,
    val activeSideDrawerExtId: String? = null,
    val selectedPortraitCompanionExtId: String? = null,
    val preservedPortraitCollapsedByExtId: Map<String, Boolean> = emptyMap(),
    val autoNextCountdownSec: Int? = null,
    val autoNextTargetTitle: String? = null,
    val autoNextTargetIndex: Int? = null,
    val sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF,
    val sleepTimerRemainingSec: Int? = null,
    val activeSkipSegment: SkipSegment? = null,
    val abLoopState: AbLoopState = AbLoopState.Off,
    val folderPrefs: FolderPlaybackPrefs? = null,
    val canPersistFolderPrefs: Boolean = false,
    val autoSkipIntro: Boolean = false,
    val autoSkipOutro: Boolean = false,
    val episodeGeneration: Long = 0L,
    val launchSessionGeneration: Long = 0L,
) {
    fun syncFromSettings(previous: PlayerSessionSettings, effective: PlayerSessionSettings): PlayerSessionUiState {
        val initialized = currentRequest != null
        val prevP = previous.playback
        val effP = effective.playback
        val prevS = previous.subtitle
        val effS = effective.subtitle
        return copy(
            currentHwdec = if (!initialized || prevP.hwdec != effP.hwdec) effP.hwdec else currentHwdec,
            currentAudioOutput = if (!initialized || prevP.audioOutput != effP.audioOutput) effP.audioOutput else currentAudioOutput,
            tvRefreshRateMode = effP.tvRefreshRateMode,
            subScale = if (!initialized || prevS.scale != effS.scale) effS.scale else subScale,
            subColor = if (!initialized || prevS.color != effS.color) effS.color else subColor,
            subBorder = if (!initialized || prevS.borderSize != effS.borderSize) effS.borderSize else subBorder,
            subBold = if (!initialized || prevS.bold != effS.bold) effS.bold else subBold,
            subStyleOverride = if (!initialized || prevS.styleOverride != effS.styleOverride) {
                effS.styleOverride
            } else {
                subStyleOverride
            },
            subPosition = if (!initialized || prevS.position != effS.position) effS.position else subPosition,
            subBackgroundBox = if (!initialized || prevS.backgroundBox != effS.backgroundBox) {
                effS.backgroundBox
            } else {
                subBackgroundBox
            },
            secondarySubPosition = if (!initialized || prevS.secondaryPosition != effS.secondaryPosition) {
                effS.secondaryPosition
            } else {
                secondarySubPosition
            },
            secondarySubScale = if (!initialized || prevS.secondaryScale != effS.secondaryScale) {
                effS.secondaryScale
            } else {
                secondarySubScale
            },
            hdrOverlayBrightness = effS.hdrOverlayBrightness,
            audioVolumeBoostPercent = if (!initialized || prevP.audioVolumeBoostPercent != effP.audioVolumeBoostPercent) {
                effP.audioVolumeBoostPercent
            } else {
                audioVolumeBoostPercent
            },
            nightAudioDrc = if (!initialized || prevP.nightAudioDrc != effP.nightAudioDrc) {
                effP.nightAudioDrc
            } else {
                nightAudioDrc
            },
            stereoDownmixMode = if (!initialized || prevP.stereoDownmixMode != effP.stereoDownmixMode) {
                effP.stereoDownmixMode
            } else {
                stereoDownmixMode
            },
            extensionOverlayAboveSubtitles = effS.extensionOverlayAboveSubtitles,
            recordPlaybackHistory = effective.recordPlaybackHistory,
            autoSkipIntro = if (!initialized || prevP.autoSkipIntro != effP.autoSkipIntro) {
                effP.autoSkipIntro
            } else {
                autoSkipIntro
            },
            autoSkipOutro = if (!initialized || prevP.autoSkipOutro != effP.autoSkipOutro) {
                effP.autoSkipOutro
            } else {
                autoSkipOutro
            },
            doubleTapSeekSeconds = SettingBounds.sanitizeDoubleTapSeekSeconds(effP.doubleTapSeekSeconds),
        )
    }

    companion object {
        fun forNewEpisode(
            request: PlayerLaunchRequest,
            requestId: Long,
            settings: PlayerSessionSettings,
            preservedToast: String?,
            sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF,
            sleepTimerRemainingSec: Int? = null,
            launchSessionGeneration: Long = 0L,
            preservedPortraitCollapsedByExtId: Map<String, Boolean> = emptyMap(),
        ): PlayerSessionUiState = PlayerSessionUiState(
            currentRequest = request,
            queue = request.queue,
            doubleTapSeekSeconds = SettingBounds.sanitizeDoubleTapSeekSeconds(settings.playback.doubleTapSeekSeconds),
            isPreparing = true,
            preservedPortraitCollapsedByExtId = preservedPortraitCollapsedByExtId,
            currentHwdec = settings.playback.hwdec,
            currentAudioOutput = settings.playback.audioOutput,
            tvRefreshRateMode = settings.playback.tvRefreshRateMode,
            subScale = settings.subtitle.scale,
            subColor = settings.subtitle.color,
            subBorder = settings.subtitle.borderSize,
            subBold = settings.subtitle.bold,
            subStyleOverride = settings.subtitle.styleOverride,
            subPosition = settings.subtitle.position,
            subBackgroundBox = settings.subtitle.backgroundBox,
            secondarySubName = null,
            secondarySubPosition = settings.subtitle.secondaryPosition,
            secondarySubScale = settings.subtitle.secondaryScale,
            hdrOverlayBrightness = settings.subtitle.hdrOverlayBrightness,
            audioVolumeBoostPercent = settings.playback.audioVolumeBoostPercent,
            nightAudioDrc = settings.playback.nightAudioDrc,
            stereoDownmixMode = settings.playback.stereoDownmixMode,
            extensionOverlayAboveSubtitles = settings.subtitle.extensionOverlayAboveSubtitles,
            recordPlaybackHistory = settings.recordPlaybackHistory,
            autoSkipIntro = settings.playback.autoSkipIntro,
            autoSkipOutro = settings.playback.autoSkipOutro,
            sleepTimerMode = sleepTimerMode,
            sleepTimerRemainingSec = sleepTimerRemainingSec,
            episodeGeneration = requestId,
            launchSessionGeneration = launchSessionGeneration,
            toastMessage = preservedToast,
        )
    }
}

internal data class ResumeSeekContext(
    val prepared: PreparedEpisodeInfo,
    val settings: PlayerSessionSettings,
    val loadedKind: PlaybackEngineKind,
    val mediaSource: PlaybackMediaSource,
    val isRequestActive: () -> Boolean,
    val logger: AppLogger?,
    val onShowToast: (String) -> Unit,
    val onSeekEvent: (Long) -> Unit,
    val onResumeApplied: (Long?) -> Unit,
    val engineOverride: SessionEngineOverride? = null,
    val explicitResumeMs: Long? = null,
)

internal data class ExtensionAttachHooks(
    val siblingFileNamesFlow: StateFlow<List<String>>,
    val overlayBrightnessFlow: StateFlow<Float>,
    val mediaInfoFlow: StateFlow<ExtensionMediaInfo?>,
    val isRequestActive: () -> Boolean,
    val playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
    val seekEvents: SharedFlow<Long>,
    val isTvDevice: Boolean,
    val logger: AppLogger?,
    val onSeekTo: (Long) -> Unit,
    val onShowToast: (String) -> Unit,
    val onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
    val onReadActiveOrSiblingTextSubtitle: suspend (maxBytes: Long) -> ExtensionSubtitleText? = { null },
    val onAttachGeneratedSubtitle: suspend (
        displayName: String,
        format: String,
        content: String,
        asSecondary: Boolean,
    ) -> Boolean = { _, _, _, _ -> false },
)

internal data class EpisodePipelineFlows(
    val siblingFileNamesFlow: StateFlow<List<String>>,
    val overlayBrightnessFlow: StateFlow<Float>,
    val mediaInfoFlow: StateFlow<ExtensionMediaInfo?>,
    val playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
    val seekEvents: SharedFlow<Long>,
)

internal data class EpisodePipelineOptions(
    val hadNonZeroZoom: Boolean,
    val isTvDevice: Boolean,
    val logger: AppLogger?,
    val skipExtensionAttach: Boolean = false,
    val engineOverride: SessionEngineOverride? = null,
    val explicitResumeMs: Long? = null,
)

internal data class EpisodePipelineCallbacks(
    val onPrepared: (PreparedEpisodeInfo) -> Unit,
    val onError: (String) -> Unit,
    val onAttachJobStarted: (Job) -> Unit,
    val onControllersAttached: (Map<String, ExtensionSessionController>) -> Unit,
    val onSeekEvent: (Long) -> Unit,
    val onResumeApplied: (Long?) -> Unit,
    val onSeekTo: (Long) -> Unit,
    val onShowToast: (String) -> Unit,
    val onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
    val onReadActiveOrSiblingTextSubtitle: suspend (PreparedEpisodeInfo, Long) -> ExtensionSubtitleText? = { _, _ -> null },
    val onAttachGeneratedSubtitle: suspend (
        displayName: String,
        format: String,
        content: String,
        asSecondary: Boolean,
    ) -> Boolean = { _, _, _, _ -> false },
)
