package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.OrderedChapterSibling
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingFileNameResolver
import io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.MediaContainerProbe
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalAudioSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.domain.LoggingPrefs
import io.github.beingnoability.uvuplayer.domain.PlaybackPrefs
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SubtitlePrefs
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.github.beingnoability.uvuplayer.extension.StreamPrefixHashProvider
import io.github.beingnoability.uvuplayer.extension.sanitizeExtensionHttpHeaders
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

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
    val hdrOverlayBrightness: Float = 0.72f,
    val extensionOverlayAboveSubtitles: Boolean = true,
    val recordPlaybackHistory: Boolean = true,
    val videoAspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode =
        io.github.beingnoability.uvuplayer.core.player.VideoAspectMode.FIT,
    val activeVideoZoom: Float = 1f,
    val activeSideDrawerExtId: String? = null,
    val selectedPortraitCompanionExtId: String? = null,
    val autoNextCountdownSec: Int? = null,
    val autoNextTargetTitle: String? = null,
    val autoNextTargetIndex: Int? = null,
    val sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF,
    val sleepTimerRemainingSec: Int? = null,
    val episodeGeneration: Long = 0L,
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
            extensionOverlayAboveSubtitles = effS.extensionOverlayAboveSubtitles,
            recordPlaybackHistory = effective.recordPlaybackHistory,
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
        ): PlayerSessionUiState = PlayerSessionUiState(
            currentRequest = request,
            queue = request.queue,
            isPreparing = true,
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
            extensionOverlayAboveSubtitles = settings.subtitle.extensionOverlayAboveSubtitles,
            recordPlaybackHistory = settings.recordPlaybackHistory,
            sleepTimerMode = sleepTimerMode,
            sleepTimerRemainingSec = sleepTimerRemainingSec,
            episodeGeneration = requestId,
            toastMessage = preservedToast,
        )
    }
}

private const val SESSION_LOAD_WAIT_TIMEOUT_MS = 30_000L
private const val PRE_PLAY_PROBE_TIMEOUT_MS = 1_500L
private const val MAX_EXTENSION_SIBLING_FILES = 250
internal const val RESUME_METADATA_WAIT_TIMEOUT_MS = 15_000L
internal const val VIDEO_DIMENSIONS_GRACE_MS = 3_000L

/**
 * 响应式等待媒体元数据（durationMs 与可选视频宽高）就绪。
 */
internal suspend fun awaitMediaMetadataReady(
    stateFlow: StateFlow<PlayerState>,
    mediaInfoFlow: StateFlow<MediaInfo?>,
    totalTimeoutMs: Long,
    videoDimensionsGraceMs: Long = VIDEO_DIMENSIONS_GRACE_MS,
): Boolean {
    val firstOutcome = withTimeoutOrNull(totalTimeoutMs) {
        combine(stateFlow, mediaInfoFlow) { state, info -> state to info }
            .first { (state, info) ->
                state.status == PlaybackStatus.ERROR ||
                    (state.durationMs > 0L && info != null && info.width > 0) ||
                    state.durationMs > 0L
            }
    } ?: return false
    val (state, info) = firstOutcome
    if (state.status == PlaybackStatus.ERROR) return false
    if (info != null && info.width > 0) return true

    withTimeoutOrNull(videoDimensionsGraceMs) {
        combine(stateFlow, mediaInfoFlow) { s, mi -> s to mi }
            .first { (s, mi) ->
                s.status == PlaybackStatus.ERROR || (mi != null && mi.width > 0)
            }
    }
    return stateFlow.value.status != PlaybackStatus.ERROR
}

/**
 * 剧集准备、`<50ms` 容器轻探测、确定性双核路由、播前异常应用内透明回退、续播起播与插件会话挂载协作类。
 */
internal class EpisodeLoader(
    private val appContext: Context,
    private val engine: SwitchablePlaybackEngine,
    private val platformInfo: PlatformInfo,
    private val progressCoordinator: PlaybackProgressCoordinator,
    private val hashProvider: StreamPrefixHashProvider = StreamPrefixHashProvider(context = appContext),
) {
    @Volatile private var pendingRuntimeFallbackProfile: MpvLaunchProfile? = null

    fun notifyRuntimeFallbackNeeded(profile: MpvLaunchProfile) {
        pendingRuntimeFallbackProfile = profile
        engine.forceError(
            appContext.localizedStringOrFallback(
                R.string.player_err_switching_compat_engine,
                "Automatically switching to Compatibility Engine",
            ),
        )
    }

    suspend fun prepareEpisode(
        request: PlayerLaunchRequest,
    ): Result<Pair<PreparedPlaybackTarget, PreparedEpisodeInfo>> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            val provider = MediaSourceRegistry.find(request.providerId)
                ?: error(
                    appContext.localizedStringOrFallback(
                        R.string.player_err_source_plugin_missing,
                        "Source plugin not installed (${request.providerId})",
                        request.providerId,
                    ),
                )
            val target = provider.preparePlayback(
                appContext,
                PlaybackPrepareRequest(
                    url = request.rawUrl,
                    providerId = request.providerId,
                    contentUri = request.contentUri,
                    mediaKey = request.mediaKey,
                    fileSizeBytes = request.fileSizeBytes,
                    title = request.title,
                    metadataBag = request.metadataBag,
                    launchSessionToken = request.launchSessionToken,
                ),
            )
            val mediaIdentityUrl = target.recordUrl.ifBlank { target.url }
            val recordKey = provider.resolveRecordKey(target)
            val recordTitle = resolvePlaybackRecordTitle(playTitle = request.title, playUrl = mediaIdentityUrl)
            val sessionAttachments = if (target.externalAttachments.isNotEmpty()) {
                target.externalAttachments
            } else {
                val sess = ExternalLaunchSessionRegistry.get(request.launchSessionToken)
                if (sess != null && sess.matchesMainItem(target.url, target.contentUri)) {
                    sess.externalAttachments
                } else {
                    emptyList()
                }
            }
            val episodeInfo = PreparedEpisodeInfo(
                playUrl = target.url,
                recordUrl = target.recordUrl,
                recordKey = recordKey,
                recordTitle = recordTitle,
                playTitle = request.title,
                headers = target.headers,
                httpRedirectPolicy = target.httpRedirectPolicy,
                contentUri = target.contentUri,
                mediaKey = target.mediaKey,
                sourceKind = target.sourceKind,
                providerId = target.providerId,
                extensionSourceKind = provider.resolveExtensionSourceKind(target),
                stableRemoteKey = provider.stableRemoteKey(target, recordKey),
                fileSizeBytes = target.fileSizeBytes,
                metadataBag = target.metadataBag ?: request.metadataBag,
                initialPositionMs = request.initialPositionMs,
                logicalPath = provider.resolveLogicalPath(target),
                preparedTarget = target,
                byteSessionFactory = target.byteSessionFactory,
                allowInsecureTls = target.allowInsecureTls,
                launchSessionToken = request.launchSessionToken,
                externalAttachments = sessionAttachments,
                persistHistoryOverride = request.persistHistoryOverride ?: target.persistHistoryOverride,
            )
            target to episodeInfo
        }
    }

    suspend fun loadIntoEngine(
        prepared: PreparedEpisodeInfo,
        settings: PlayerSessionSettings,
        queue: PlaybackQueue?,
        hadNonZeroZoom: Boolean,
        logger: AppLogger?,
        engineOverride: SessionEngineOverride? = null,
    ): Result<Pair<PlaybackEngineKind, PlaybackMediaSource>> {
        pendingRuntimeFallbackProfile = null
        val playerConfig = buildRuntimePlayerConfig(settings)
        val baseSource = buildMediaSource(prepared, queue, MpvLaunchProfile.COMPAT_SW)

        return runSuspendCatching {
            if (!engine.needsInit()) {
                engine.beginSourceSwitch()
            }

            when (engineOverride) {
                is SessionEngineOverride.ForceMpv -> {
                    val probeForOverride = if (engineOverride.profile == null && !platformInfo.hdrCapabilities.canDecodeDv5Hardware) {
                        withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) { probeMediaContainer(prepared) }
                        } ?: ContainerProbeResult()
                    } else {
                        ContainerProbeResult()
                    }
                    val resolvedProfile = engineOverride.profile ?: if (
                        probeForOverride.dolbyVisionProfile == 5 && !platformInfo.hdrCapabilities.canDecodeDv5Hardware
                    ) {
                        MpvLaunchProfile.DV5_TONEMAP
                    } else {
                        MpvLaunchProfile.COMPAT_SW
                    }
                    val orderedSiblings = if (isMkvMediaCandidate(prepared)) {
                        withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) {
                                listProviderOrderedChapterSiblings(prepared)
                            }
                        }.orEmpty()
                    } else {
                        emptyList()
                    }
                    val reuseProbe = probeForOverride.takeIf { it.containerKind != ProbedContainerKind.UNKNOWN }
                    val mediaSource = withOrderedChapterSiblings(baseSource, orderedSiblings).copy(
                        mpvProfile = resolvedProfile,
                        probeResult = reuseProbe,
                    )
                    engine.ensureEngine(PlaybackEngineKind.MPV, playerConfig, resolvedProfile)
                    if (hadNonZeroZoom) {
                        engine.setVideoZoom(1.0f)
                    }
                    engine.load(mediaSource)
                    return@runSuspendCatching PlaybackEngineKind.MPV to mediaSource
                }
                SessionEngineOverride.ForceMedia3 -> {
                    val mediaSource = baseSource.copy(mpvProfile = MpvLaunchProfile.COMPAT_SW)
                    engine.ensureEngine(PlaybackEngineKind.MEDIA3, playerConfig, MpvLaunchProfile.COMPAT_SW)
                    if (hadNonZeroZoom) {
                        engine.setVideoZoom(1.0f)
                    }
                    engine.load(mediaSource)
                    return@runSuspendCatching PlaybackEngineKind.MEDIA3 to mediaSource
                }
                null -> Unit
            }

            // 1. 仅在 AUTO 模式且非 HLS/DASH 自适应流时执行 <50ms 容器轻探测决定主核或兼容核
            val enginePref = settings.playback.enginePreference
            val displayName = prepared.playTitle.ifBlank { prepared.recordTitle }
            val isAdaptiveStream = PlaybackEngineRouter.isAdaptiveStreamingMedia(prepared.playUrl, displayName)
            val probe = if (enginePref == EnginePreference.AUTO && !isAdaptiveStream) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { probeMediaContainer(prepared) }
                } ?: ContainerProbeResult()
            } else {
                ContainerProbeResult()
            }

            val decision = PlaybackEngineRouter.decide(
                preference = enginePref,
                probe = probe,
                hdrCaps = platformInfo.hdrCapabilities,
                displayName = displayName,
                urlOrPath = prepared.playUrl,
            )
            logger?.appEvent("Router", "Routed '${prepared.playTitle}' -> ${decision.engineKind} (${decision.mpvProfile}): ${decision.reason}", LogLevel.INFO)
            PlaybackDiagLog.route(
                engine = decision.engineKind,
                mpvProfile = decision.mpvProfile,
                container = resolveDiagContainerLabel(probe.containerKind, prepared.playTitle),
                hdr = probe.dolbyVisionProfile?.let { "dv$it" } ?: "probe",
                reasonCode = if (enginePref == EnginePreference.AUTO) "auto" else enginePref.name.lowercase(),
            )

            // 远端有序章节 / 片段链接 MKV：通过数据源无关 SPI 钩子扫描同目录真实 .mkv/.mka 兄弟片段
            val shouldScanSiblings = decision.engineKind == PlaybackEngineKind.MPV &&
                (probe.hasOrderedChapters || probe.hasSegmentLinking ||
                    (enginePref == EnginePreference.MPV && isMkvMediaCandidate(prepared)))
            val orderedSiblings = if (shouldScanSiblings) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        listProviderOrderedChapterSiblings(prepared)
                    }
                }.orEmpty()
            } else {
                emptyList()
            }
            val reuseProbe = probe.takeIf { it.containerKind != ProbedContainerKind.UNKNOWN }
            val mediaSource = withOrderedChapterSiblings(baseSource, orderedSiblings).copy(
                mpvProfile = decision.mpvProfile,
                probeResult = reuseProbe,
            )
            engine.ensureEngine(decision.engineKind, playerConfig, decision.mpvProfile)
            if (hadNonZeroZoom) {
                engine.setVideoZoom(1.0f)
            }
            engine.load(mediaSource)
            decision.engineKind to mediaSource
        }
    }

    suspend fun completeResumeSeekAndStart(
        prepared: PreparedEpisodeInfo,
        settings: PlayerSessionSettings,
        loadedKind: PlaybackEngineKind,
        mediaSource: PlaybackMediaSource,
        isRequestActive: () -> Boolean,
        logger: AppLogger?,
        onShowToast: (String) -> Unit,
        onSeekEvent: (Long) -> Unit,
        onResumeApplied: (Long?) -> Unit,
        engineOverride: SessionEngineOverride? = null,
        explicitResumeMs: Long? = null,
    ): Boolean {
        var readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
            engine.awaitCurrentLoadTerminal()
        }
        if (!isRequestActive()) return false

        // 播前失败或首帧前运行期防漏网触发：AUTO 模式下透明应用内切换至瘦身 MPV 兼容核（ForceMedia3 单次覆盖时抑制弹回）
        val runtimeFallbackProfile = pendingRuntimeFallbackProfile
        pendingRuntimeFallbackProfile = null
        val shouldFallbackToMpv = engineOverride !is SessionEngineOverride.ForceMedia3 &&
            loadedKind == PlaybackEngineKind.MEDIA3 &&
            settings.playback.enginePreference == EnginePreference.AUTO &&
            (runtimeFallbackProfile != null ||
                (readyState == PlaybackStatus.ERROR && isFallbackEligibleError(engine.state.value.error)))

        if (shouldFallbackToMpv) {
            val fallbackProfile = runtimeFallbackProfile ?: MpvLaunchProfile.COMPAT_SW
            logger?.appEvent("Router", "Auto in-app fallback Media3 -> MPV ($fallbackProfile): ${engine.state.value.error}", LogLevel.WARN)
            PlaybackDiagLog.fallback(
                from = PlaybackEngineKind.MEDIA3,
                to = PlaybackEngineKind.MPV,
                stage = if (runtimeFallbackProfile != null) "tracks" else "preparing",
                profile = fallbackProfile,
            )
            onShowToast(
                appContext.localizedStringOrFallback(
                    R.string.player_toast_auto_fallback_mpv,
                    "Switched automatically to Compatibility Engine",
                ),
            )
            val playerConfig = buildRuntimePlayerConfig(settings)
            val fallbackSiblings = if (isMkvMediaCandidate(prepared)) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { listProviderOrderedChapterSiblings(prepared) }
                }.orEmpty()
            } else {
                emptyList()
            }
            val fallbackSource = withOrderedChapterSiblings(mediaSource, fallbackSiblings)
                .copy(mpvProfile = fallbackProfile)
            engine.ensureEngine(PlaybackEngineKind.MPV, playerConfig, fallbackProfile)
            engine.load(fallbackSource)

            readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
                engine.awaitCurrentLoadTerminal()
            }
            if (!isRequestActive()) return false
        }

        if (readyState == null) {
            engine.forceError(
                appContext.localizedStringOrFallback(
                    R.string.player_err_load_timeout,
                    "Load timed out",
                ),
            )
            return false
        }
        if (readyState == PlaybackStatus.ERROR) return false

        val resumePosition = progressCoordinator.readResumePositionMs(prepared, explicitResumeMs)
        var startPositionMs: Long? = null
        if (resumePosition != null) {
            awaitMediaMetadataReady(
                stateFlow = engine.state,
                mediaInfoFlow = engine.mediaInfo,
                totalTimeoutMs = RESUME_METADATA_WAIT_TIMEOUT_MS,
            )
            if (!isRequestActive()) return false
            if (engine.state.value.status != PlaybackStatus.ERROR) {
                startPositionMs = resumePosition
            }
        }
        if (!isRequestActive() || engine.state.value.status == PlaybackStatus.ERROR) return false

        val started = engine.startPlaybackAt(startPositionMs, autoUnpause = false)
        if (!isRequestActive()) return false
        if (!started) {
            if (engine.state.value.status != PlaybackStatus.ERROR) {
                engine.forceError(
                    appContext.localizedStringOrFallback(
                        R.string.player_err_engine_unavailable,
                        "Playback engine unavailable",
                    ),
                )
            }
            return false
        }
        if (startPositionMs != null) {
            onSeekEvent(startPositionMs)
        }
        onResumeApplied(startPositionMs)
        return true
    }

    private fun isFallbackEligibleError(errorMsg: String?): Boolean = isSwitchEngineEligibleError(errorMsg)

    private suspend fun probeMediaContainer(prepared: PreparedEpisodeInfo): ContainerProbeResult {
        val displayName = prepared.playTitle.ifBlank { prepared.recordTitle }
        val opened = openProbeByteSource(prepared) ?: return ContainerProbeResult()
        val (source, abortCleanup, closeCleanup) = opened
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { source.abort() }
                runCatching { abortCleanup() }
            }
        }
        return try {
            MediaContainerProbe.probe(source, displayName)
        } catch (_: Throwable) {
            ContainerProbeResult()
        } finally {
            cancelHandle?.dispose()
            runCatching { source.close() }
            runCatching { closeCleanup() }
        }
    }

    private suspend fun openProbeByteSource(prepared: PreparedEpisodeInfo): Triple<MediaByteSource, () -> Unit, () -> Unit>? {
        val target = prepared.preparedTarget
        val provider = MediaSourceRegistry.find(prepared.providerId)
        if (target != null && provider != null) {
            val providerSource = runSuspendCatching { provider.openByteSource(appContext, target) }.getOrNull()
            if (providerSource != null) {
                val wrapped = if (prepared.byteSessionFactory != null) {
                    PrefetchingMediaByteSource(providerSource, 128 * 1024)
                } else {
                    providerSource
                }
                return Triple(wrapped, { runCatching { providerSource.abort() } }, {})
            }
        }
        if (prepared.playUrl.startsWith("http://", ignoreCase = true) ||
            prepared.playUrl.startsWith("https://", ignoreCase = true)
        ) {
            val client = PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = prepared.playUrl,
                redirectPolicy = prepared.httpRedirectPolicy,
                allowInsecureTls = prepared.allowInsecureTls,
                headers = prepared.headers,
            )
            val src = HttpRangeByteSource(
                url = prepared.playUrl,
                headers = prepared.headers,
                client = client,
                knownLength = prepared.fileSizeBytes ?: -1L,
            )
            return Triple(src, {}, {})
        }
        val contentUri = prepared.contentUri?.takeIf { it.startsWith("content://", ignoreCase = true) }
        if (contentUri != null) {
            val pfd = runCatching { appContext.contentResolver.openFileDescriptor(Uri.parse(contentUri), "r") }.getOrNull()
                ?: return null
            val len = prepared.fileSizeBytes?.takeIf { it > 0L } ?: pfd.statSize
            return Triple(SafParcelFdByteSource(pfd, len), {}, {})
        }
        val path = when {
            prepared.playUrl.startsWith("file://", ignoreCase = true) -> Uri.parse(prepared.playUrl).path
            prepared.playUrl.startsWith("/") -> prepared.playUrl
            else -> null
        }
        val file = path?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
        return Triple(LocalFileByteSource(file), {}, {})
    }

    private fun isMkvMediaCandidate(prepared: PreparedEpisodeInfo): Boolean {
        val candidateName = prepared.recordTitle.ifBlank { prepared.playTitle }
        return candidateName.endsWith(".mkv", ignoreCase = true) ||
            prepared.logicalPath.endsWith(".mkv", ignoreCase = true) ||
            prepared.playUrl.substringBefore('?').endsWith(".mkv", ignoreCase = true)
    }

    private suspend fun listProviderOrderedChapterSiblings(prepared: PreparedEpisodeInfo): List<OrderedChapterSibling> {
        val target = prepared.preparedTarget ?: return emptyList()
        val provider = MediaSourceRegistry.find(prepared.providerId) ?: return emptyList()
        return runSuspendCatching { provider.listOrderedChapterSiblings(appContext, target) }.getOrDefault(emptyList())
    }

    private fun withOrderedChapterSiblings(
        base: PlaybackMediaSource,
        siblings: List<OrderedChapterSibling>,
    ): PlaybackMediaSource {
        if (siblings.isEmpty()) return base
        val siblingOpenersByName = siblings.associateBy({ it.fileName }, { it.openByteSource })
        val fallbackOpener = base.siblingByteSourceOpener
        val combinedOpener: (String) -> MediaByteSource? = { name ->
            siblingOpenersByName[name]?.invoke() ?: fallbackOpener?.invoke(name)
        }
        return base.copy(
            siblingNamesInDir = (base.siblingNamesInDir + siblings.map { it.fileName }).distinct(),
            siblingByteSourceOpener = combinedOpener,
        )
    }

    private fun buildMediaSource(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue?,
        profile: MpvLaunchProfile,
    ): PlaybackMediaSource {
        val siblingNames = queue?.items?.mapNotNull(::extractRealMediaFileName).orEmpty().distinct()
        val sessionFactory = prepared.byteSessionFactory
        val siblingOpener: ((String) -> MediaByteSource?)? = sessionFactory?.let { factory ->
            { sibName ->
                val s = factory.openSession()
                val inner = try {
                    s.openSiblingByteSource(sibName)
                } catch (t: Throwable) {
                    runCatching { s.close() }
                    throw t
                }
                if (inner == null) {
                    runCatching { s.close() }
                    null
                } else {
                    object : MediaByteSource by inner {
                        override fun abort() {
                            runCatching { inner.abort() }
                            runCatching { s.abortSession() }
                        }

                        override fun close() {
                            runCatching { inner.close() }
                            runCatching { s.close() }
                        }
                    }
                }
            }
        }

        val externalSession = ExternalLaunchSessionRegistry.get(prepared.launchSessionToken)
        val externalAudioTracks = if (externalSession != null && externalSession.matchesMainItem(prepared.playUrl, prepared.contentUri)) {
            externalSession.externalAudioTracks.map { ext ->
                ExternalAudioSource(
                    displayName = ext.displayName,
                    uriOrPath = ext.uriOrPath,
                    contentUri = ext.contentUri,
                    headers = if (ext.isRemoteHttp) externalSession.headersForUrl(ext.uriOrPath) else emptyMap(),
                    language = ext.language,
                )
            }
        } else {
            emptyList()
        }

        return PlaybackMediaSource(
            url = prepared.playUrl,
            displayName = prepared.playTitle.ifBlank { prepared.recordTitle },
            sourceKind = prepared.sourceKind,
            headers = prepared.headers,
            redirectPolicy = prepared.httpRedirectPolicy,
            contentUri = prepared.contentUri,
            fileSizeBytes = prepared.fileSizeBytes,
            byteSessionFactory = sessionFactory,
            siblingNamesInDir = siblingNames,
            siblingByteSourceOpener = siblingOpener,
            mpvProfile = profile,
            allowInsecureTls = prepared.allowInsecureTls,
            externalAudioTracks = externalAudioTracks,
        )
    }

    suspend fun attachExtensions(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue? = null,
        persistHistory: Boolean = true,
        siblingFileNamesFlow: StateFlow<List<String>>,
        overlayBrightnessFlow: StateFlow<Float>,
        mediaInfoFlow: StateFlow<ExtensionMediaInfo?>,
        isRequestActive: () -> Boolean,
        playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
        seekEvents: SharedFlow<Long>,
        isTvDevice: Boolean,
        logger: AppLogger?,
        onSeekTo: (Long) -> Unit,
        onShowToast: (String) -> Unit,
        onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
        onReadActiveOrSiblingTextSubtitle: suspend (maxBytes: Long) -> ExtensionSubtitleText? = { null },
        onAttachGeneratedSubtitle: suspend (
            displayName: String,
            format: String,
            content: String,
            asSecondary: Boolean,
        ) -> Boolean = { _, _, _, _ -> false },
    ): Map<String, ExtensionSessionController>? {
        PlayerExtensionHost.ensureInitialized {
            SettingsRepositoryProvider.extensionHostServices(appContext)
        }
        if (!PlayerExtensionHost.initialized.value) {
            PlayerExtensionHost.initialized.first { it }
        }
        if (!isRequestActive()) return null

        val extensions = PlayerExtensionHost.extensions.value
        val mediaContext = buildMediaPlaybackContext(prepared, queue, persistHistory)
        val sessionSignalBus = DefaultSessionSignalBus()
        val fingerprintCache = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<MediaFingerprintResult?>>()
        val session = object : ExtensionPlayerSession {
            override val context: Context = appContext
            override val media: MediaPlaybackContext = mediaContext
            override val signalBus: SessionSignalBus = sessionSignalBus
            override suspend fun getOrComputeFingerprint(
                cacheKey: String,
                compute: suspend (MediaWindowStreamer) -> MediaFingerprintResult?,
            ): MediaFingerprintResult? {
                val key = cacheKey.trim()
                if (key.isEmpty()) return compute(mediaContext.streamMediaWindow)
                while (true) {
                    val existing = fingerprintCache[key]
                    if (existing != null) {
                        val awaited = try {
                            existing.await()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        }
                        if (awaited != null) return awaited
                        // Leader failed or returned null; evicted by leader, retry once if still absent
                        if (fingerprintCache[key] === existing) {
                            fingerprintCache.remove(key, existing)
                        }
                        return null
                    }
                    val created = kotlinx.coroutines.CompletableDeferred<MediaFingerprintResult?>()
                    if (fingerprintCache.putIfAbsent(key, created) != null) continue
                    try {
                        val computed = compute(mediaContext.streamMediaWindow)
                        if (computed == null) {
                            fingerprintCache.remove(key, created)
                        }
                        created.complete(computed)
                        return computed
                    } catch (err: Throwable) {
                        fingerprintCache.remove(key, created)
                        created.completeExceptionally(err)
                        throw err
                    }
                }
            }
            override val positionMs: StateFlow<Long> = engine.position
            override val playbackState: StateFlow<PlaybackStatusSnapshot> = playbackSnapshotFlow
            override val mediaInfo: StateFlow<ExtensionMediaInfo?> = mediaInfoFlow
            override val seekEvents = seekEvents
            override val siblingFileNamesFlow: StateFlow<List<String>> = siblingFileNamesFlow
            override val overlayBrightness: StateFlow<Float> = overlayBrightnessFlow
            override val isTvDevice: Boolean = isTvDevice
            override fun seekTo(targetPositionMs: Long) = onSeekTo(targetPositionMs)
            override fun showToast(message: String) = onShowToast(message)
            override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {
                onPickLocalFile(mimeTypes, onUriSelected)
            }
            override suspend fun readActiveOrSiblingTextSubtitle(maxBytes: Long): ExtensionSubtitleText? =
                onReadActiveOrSiblingTextSubtitle(maxBytes)
            override suspend fun attachGeneratedSubtitle(
                displayName: String,
                format: String,
                content: String,
                asSecondary: Boolean,
            ): Boolean = onAttachGeneratedSubtitle(displayName, format, content, asSecondary)
        }
        val created = LinkedHashMap<String, ExtensionSessionController>(extensions.size)
        extensions.forEach { ext ->
            runCatching { ext.createSession(session) }
                .onSuccess { ctrl -> created[ext.id] = ctrl }
                .onFailure { err ->
                    logger?.appEvent("extension", "Failed to initialize extension session id=${ext.id}: ${err.message}", LogLevel.WARN)
                }
        }
        if (!isRequestActive()) {
            created.values.forEach { runCatching { it.release() } }
            return null
        }
        return created
    }

    private fun buildMediaPlaybackContext(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue?,
        persistHistory: Boolean = true,
    ): MediaPlaybackContext {
        val mediaIdentityUrl = prepared.recordUrl.ifBlank { prepared.playUrl }
        val currentPlayable = PlayableMedia(
            url = mediaIdentityUrl,
            headers = prepared.headers,
            title = prepared.recordTitle,
            sourceKind = prepared.sourceKind,
            providerId = prepared.providerId,
            contentUri = prepared.contentUri,
            mediaKey = prepared.recordKey,
            fileSizeBytes = prepared.fileSizeBytes,
            metadataBag = prepared.metadataBag,
        )
        // 对 EXTERNAL 签名直链（如 Alist/OpenList/Jellyfin），插件可见的 urlOrPath 保持脱敏 mediaIdentityUrl，
        // 内部流式 16 MiB 前缀哈希使用保留完整查询签名的 prepared.playUrl 发起 Range 请求。
        val streamPlayable = if (prepared.providerId == io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider.PROVIDER_ID &&
            prepared.playUrl.isNotBlank() &&
            prepared.playUrl != mediaIdentityUrl
        ) {
            currentPlayable.copy(url = prepared.playUrl)
        } else {
            currentPlayable
        }
        val resolvedMetadataBag = prepared.metadataBag?.copy(
            sourceProviderId = prepared.metadataBag.sourceProviderId ?: prepared.providerId,
        ) ?: PlaybackMetadataBag(sourceProviderId = prepared.providerId)
        val siblingFileNames = extractExtensionSiblingNames(queue)
        return MediaPlaybackContext(
            mediaKey = prepared.recordKey,
            fileName = prepared.recordTitle,
            urlOrPath = mediaIdentityUrl,
            stableRemoteKey = prepared.stableRemoteKey,
            sourceKind = prepared.extensionSourceKind,
            fileSizeBytes = prepared.fileSizeBytes,
            contentUri = prepared.contentUri,
            httpHeaders = sanitizeExtensionHttpHeaders(prepared.headers),
            sourceProviderId = prepared.providerId,
            metadataBag = resolvedMetadataBag,
            logicalPath = prepared.logicalPath,
            siblingFileNames = siblingFileNames,
            persistHistory = persistHistory,
            streamMediaWindow = MediaWindowStreamer { offset, maxBytes, onChunk ->
                hashProvider.streamMediaWindow(streamPlayable, offset, maxBytes, onChunk)
            },
            loadSiblingSidecar = { suffixes, maxBytes ->
                val provider = MediaSourceRegistry.find(prepared.providerId)
                val fileNameHint = SiblingFileNameResolver.resolveSiblingFileName(
                    playUrl = prepared.playUrl.ifBlank { prepared.recordUrl },
                    contentUri = prepared.contentUri,
                    fallbackTitle = prepared.playTitle.ifBlank { prepared.recordTitle },
                    contentResolver = appContext.contentResolver,
                )
                val siblingCtx = SiblingMediaContext(
                    mediaKey = prepared.mediaKey ?: prepared.recordKey,
                    contentUri = prepared.contentUri,
                    playUrl = prepared.playUrl,
                    recordUrl = prepared.recordUrl,
                    videoTitle = prepared.playTitle.ifBlank { prepared.recordTitle },
                    fileNameHint = fileNameHint,
                    headers = prepared.headers,
                    allowInsecureTls = prepared.allowInsecureTls,
                    launchSessionToken = prepared.launchSessionToken,
                    fileSizeBytes = prepared.fileSizeBytes,
                )
                provider?.loadSiblingSidecar(appContext, siblingCtx, suffixes, maxBytes)
            },
            externalAttachments = prepared.externalAttachments,
        )
    }

    suspend fun executeEpisodePipeline(
        scope: CoroutineScope,
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings,
        hadNonZeroZoom: Boolean,
        siblingFileNamesFlow: StateFlow<List<String>>,
        overlayBrightnessFlow: StateFlow<Float>,
        mediaInfoFlow: StateFlow<ExtensionMediaInfo?>,
        isRequestActive: () -> Boolean,
        playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
        seekEvents: SharedFlow<Long>,
        isTvDevice: Boolean,
        logger: AppLogger?,
        skipExtensionAttach: Boolean = false,
        onPrepared: (PreparedEpisodeInfo) -> Unit,
        onError: (String) -> Unit,
        onAttachJobStarted: (Job) -> Unit,
        onControllersAttached: (Map<String, ExtensionSessionController>) -> Unit,
        onSeekEvent: (Long) -> Unit,
        onResumeApplied: (Long?) -> Unit,
        onSeekTo: (Long) -> Unit,
        onShowToast: (String) -> Unit,
        onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
        onReadActiveOrSiblingTextSubtitle: suspend (PreparedEpisodeInfo, Long) -> ExtensionSubtitleText? = { _, _ -> null },
        onAttachGeneratedSubtitle: suspend (
            displayName: String,
            format: String,
            content: String,
            asSecondary: Boolean,
        ) -> Boolean = { _, _, _, _ -> false },
        engineOverride: SessionEngineOverride? = null,
        explicitResumeMs: Long? = null,
    ): Pair<ActiveEpisodeSnapshot, PreparedEpisodeInfo>? {
        val (_, prepared) = prepareEpisode(request).getOrElse { err ->
            if (isRequestActive()) {
                onError(
                    err.message ?: appContext.localizedStringOrFallback(
                        R.string.player_err_load_credentials,
                        "Failed to load playback credentials",
                    ),
                )
            }
            return null
        }
        if (!isRequestActive()) return null

        val episodeSnapshot = ActiveEpisodeSnapshot.from(prepared)
        onPrepared(prepared)

        val (loadedKind, mediaSource) = loadIntoEngine(
            prepared = prepared,
            settings = settings,
            queue = request.queue,
            hadNonZeroZoom = hadNonZeroZoom,
            logger = logger,
            engineOverride = engineOverride,
        ).getOrElse { err ->
            onError(
                err.message ?: appContext.localizedStringOrFallback(
                    R.string.player_err_load_source,
                    "Failed to load media source",
                ),
            )
            return null
        }
        if (!isRequestActive()) return null
        progressCoordinator.activateEpisode(episodeSnapshot)

        if (!skipExtensionAttach) {
            val effectivePersistHistory = settings.recordPlaybackHistory && prepared.persistHistoryOverride != false
            val attachJob = scope.launch {
                val created = attachExtensions(
                    prepared = prepared,
                    queue = request.queue,
                    persistHistory = effectivePersistHistory,
                    siblingFileNamesFlow = siblingFileNamesFlow,
                    overlayBrightnessFlow = overlayBrightnessFlow,
                    mediaInfoFlow = mediaInfoFlow,
                    isRequestActive = isRequestActive,
                    playbackSnapshotFlow = playbackSnapshotFlow,
                    seekEvents = seekEvents,
                    isTvDevice = isTvDevice,
                    logger = logger,
                    onSeekTo = onSeekTo,
                    onShowToast = onShowToast,
                    onPickLocalFile = onPickLocalFile,
                    onReadActiveOrSiblingTextSubtitle = { maxBytes -> onReadActiveOrSiblingTextSubtitle(prepared, maxBytes) },
                    onAttachGeneratedSubtitle = onAttachGeneratedSubtitle,
                )
                if (created != null && isRequestActive()) onControllersAttached(created)
            }
            onAttachJobStarted(attachJob)
        }

        val started = completeResumeSeekAndStart(
            prepared = prepared,
            settings = settings,
            loadedKind = loadedKind,
            mediaSource = mediaSource,
            isRequestActive = isRequestActive,
            logger = logger,
            onShowToast = onShowToast,
            onSeekEvent = onSeekEvent,
            onResumeApplied = onResumeApplied,
            engineOverride = engineOverride,
            explicitResumeMs = explicitResumeMs,
        )
        return if (started && isRequestActive()) episodeSnapshot to prepared else null
    }

    internal fun buildRuntimePlayerConfig(settings: PlayerSessionSettings): PlayerConfig = PlayerConfig(
        hwdec = settings.playback.hwdec,
        audioOutput = settings.playback.audioOutput,
        audioPassthroughMode = settings.playback.audioPassthroughMode,
        cacheSize = if (platformInfo.isConstrainedMemoryDevice) {
            settings.playback.cacheSize.coerceAtMost(SettingBounds.CONSTRAINED_MEMORY_CACHE_MAX_MIB)
        } else {
            settings.playback.cacheSize
        },
        enableLogs = settings.logging.enableLogs,
        logLevel = settings.logging.logLevel,
        subtitleFont = settings.subtitle.font,
        subtitleFontDir = settings.subtitle.fontDir,
        subtitleScale = settings.subtitle.scale,
        subtitleColor = settings.subtitle.color,
        subtitleBorderSize = settings.subtitle.borderSize,
        subtitleBold = settings.subtitle.bold,
        subtitleStyleOverride = settings.subtitle.styleOverride,
        subtitlePosition = settings.subtitle.position,
        subtitleBackgroundBox = settings.subtitle.backgroundBox,
        secondarySubtitlePosition = settings.subtitle.secondaryPosition,
        secondarySubtitleScale = settings.subtitle.secondaryScale,
    )

    internal companion object {
        internal fun extractExtensionSiblingNames(queue: PlaybackQueue?): List<String> = queue?.items
            ?.asSequence()
            ?.map { item ->
                item.title.ifBlank { item.url.substringBefore('?').substringAfterLast('/') }
            }
            ?.filter { it.isNotBlank() }
            ?.take(MAX_EXTENSION_SIBLING_FILES)
            ?.toList()
            .orEmpty()

        private val ALLOWED_DIAG_CONTAINER_EXTS = setOf(
            "mkv", "mka", "mp4", "m4v", "mov", "ts", "m2ts", "mts",
            "webm", "avi", "flv", "wmv", "asf", "rmvb", "rm", "mpg", "mpeg", "vob",
        )

        /** 严守隐私红线：UvUDiag `container=` 仅允许探测枚举或固定容器白名单扩展名，绝不将无扩展名片名中的 `.` 后文本写入 logcat。 */
        internal fun resolveDiagContainerLabel(kind: ProbedContainerKind, playTitle: String): String {
            if (kind != ProbedContainerKind.UNKNOWN) {
                return kind.name.lowercase()
            }
            val dotIdx = playTitle.lastIndexOf('.')
            if (dotIdx in 1 until playTitle.lastIndex) {
                val ext = playTitle.substring(dotIdx + 1).trim().lowercase()
                if (ext in ALLOWED_DIAG_CONTAINER_EXTS) return ext
            }
            return "unknown"
        }

        /** 为远端有序章节 MKV 从队列项提取真实文件名（优先解析 `mediaKey` 与 URL 末段，避免用清洗标题拼路径）。 */
        internal fun extractRealMediaFileName(item: PlayableMedia): String? {
            val fromMediaKey = item.mediaKey?.let { key ->
                val rawPath = key.substringAfter(':', "").substringAfter(':', "")
                rawPath.takeIf { it.isNotBlank() }
                    ?.replace('\\', '/')
                    ?.substringAfterLast('/')
                    ?.takeIf { '.' in it }
            }
            if (fromMediaKey != null) return fromMediaKey

            val fromUrl = item.url
                .substringBefore('?')
                .substringBefore('#')
                .replace('\\', '/')
                .substringAfterLast('/')
                .let { raw -> runCatching { decodeUrlComponentPreservingPlus(raw) }.getOrDefault(raw) }
                .takeIf { it.isNotBlank() && '.' in it }
            if (fromUrl != null) return fromUrl

            return item.title.takeIf { it.isNotBlank() && '.' in it }
        }
    }
}

/** 判断播放错误是否适合单次切换播放内核重播（凭据/鉴权/404/网络/TLS/文件缺失等与解码无关错误返回 false）。 */
internal fun isSwitchEngineEligibleError(errorMsg: String?): Boolean {
    val lower = errorMsg.orEmpty().lowercase()
    if (lower.isBlank()) return false
    val nonEligibleTokens = listOf(
        "超时", "timeout", "timed out",
        "401", "403", "404", "410",
        "拒绝访问", "凭据", "密码", "认证", "unauthorized", "forbidden", "access denied",
        "denied access", "credential", "password", "authentication",
        "连接失败", "无法连接", "网络", "network", "unknownhost", "unreachable", "connection refused",
        "connection failed", "cannot connect",
        "tls", "ssl", "证书", "certificate", "handshake", "pkix", "trust anchor",
        "enoent", "文件不存在", "找不到文件", "no such file", "file not found", "does not exist",
        "来源插件未安装", "source plugin not installed",
    )
    return nonEligibleTokens.none { it in lower }
}
