package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.net.Uri
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.MediaContainerProbe
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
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
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.MediaPrefixHashResult
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.StreamPrefixHashProvider
import io.github.beingnoability.uvuplayer.extension.sanitizeExtensionHttpHeaders
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.smb.AndroidSmbClient
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackLocator
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession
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
) {
    override fun toString(): String =
        "PlayerLaunchRequest(rawUrl=<redacted>, title=$title, providerId=$providerId, mediaKey=$mediaKey, queueSize=${queue?.items?.size ?: 0})"

    companion object {
        fun fromQueueItem(item: PlayableMedia, updatedQueue: PlaybackQueue): PlayerLaunchRequest =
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
            )
    }
}

data class PlayerSessionSettings(
    val enginePreference: EnginePreference = EnginePreference.AUTO,
    val audioPassthroughMode: AudioPassthroughMode = AudioPassthroughMode.AUTO,
    val tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    val hwdec: String = "auto-copy",
    val audioOutput: String = "audiotrack",
    val cacheSize: Int = 64,
    val cacheSecs: Int = 20,
    val logLevel: String = "info",
    val enableLogs: Boolean = false,
    val subtitleFont: String = "",
    val subtitleFontDir: String? = null,
    val subtitleScale: Float = 1.0f,
    val subtitleColor: String = "#FFFFFFFF",
    val subtitleBorderSize: Float = 2.0f,
    val subtitleBold: Boolean = false,
    val subtitleStyleOverride: String = "no",
    val hdrOverlayBrightness: Float = 0.72f,
    val danmakuAboveSubtitles: Boolean = true,
    val defaultSubtitleTrackPattern: String = DEFAULT_SUBTITLE_TRACK_PATTERN,
    val defaultAudioTrackPattern: String = DEFAULT_AUDIO_TRACK_PATTERN,
    val autoLoadSiblingSubtitle: Boolean = true,
    val subtitleLanguagePreference: String = "sc",
    val playbackEndBehavior: PlaybackEndBehavior = PlaybackEndBehavior.AUTO_NEXT,
) {
    fun toSubtitleStyleConfig(): SubtitleStyleConfig = SubtitleStyleConfig(
        font = subtitleFont,
        fontDir = subtitleFontDir,
        scale = subtitleScale,
        color = subtitleColor,
        borderSize = subtitleBorderSize,
        bold = subtitleBold,
        styleOverride = subtitleStyleOverride,
        hdrBrightness = hdrOverlayBrightness,
    )

    /** 将全局设置更新合并到当前会话设置中，保留会话内临时覆盖项直到对应全局项真正变更。 */
    fun mergeGlobalUpdate(
        previousGlobal: PlayerSessionSettings?,
        incoming: PlayerSessionSettings,
    ): PlayerSessionSettings = if (previousGlobal == null) {
        incoming
    } else {
        incoming.copy(
            hwdec = if (incoming.hwdec != previousGlobal.hwdec) incoming.hwdec else hwdec,
            audioOutput = if (incoming.audioOutput != previousGlobal.audioOutput) incoming.audioOutput else audioOutput,
            subtitleScale = if (incoming.subtitleScale != previousGlobal.subtitleScale) incoming.subtitleScale else subtitleScale,
            subtitleBorderSize = if (incoming.subtitleBorderSize != previousGlobal.subtitleBorderSize) incoming.subtitleBorderSize else subtitleBorderSize,
            subtitleBold = if (incoming.subtitleBold != previousGlobal.subtitleBold) incoming.subtitleBold else subtitleBold,
            subtitleStyleOverride = if (incoming.subtitleStyleOverride != previousGlobal.subtitleStyleOverride) incoming.subtitleStyleOverride else subtitleStyleOverride,
            hdrOverlayBrightness = if (incoming.hdrOverlayBrightness != previousGlobal.hdrOverlayBrightness) incoming.hdrOverlayBrightness else hdrOverlayBrightness,
            danmakuAboveSubtitles = if (incoming.danmakuAboveSubtitles != previousGlobal.danmakuAboveSubtitles) incoming.danmakuAboveSubtitles else danmakuAboveSubtitles,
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
    val smbConnection: SmbConnection? = null,
    val smbRelativePath: String? = null,
    val allowInsecureTls: Boolean = false,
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
    val showEpisodeSheet: Boolean = false,
    val currentHwdec: String = "auto-copy",
    val currentAudioOutput: String = "audiotrack",
    val tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    val subScale: Float = 1.0f,
    val subBorder: Float = 2.0f,
    val subBold: Boolean = false,
    val subStyleOverride: String = "no",
    val subDelaySec: Double = 0.0,
    val audioDelayMs: Long = 0L,
    val hdrOverlayBrightness: Float = 0.72f,
    val danmakuAboveSubtitles: Boolean = true,
    val videoAspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode =
        io.github.beingnoability.uvuplayer.core.player.VideoAspectMode.FIT,
    val activeVideoZoom: Float = 1f,
    val activeSideDrawerExtId: String? = null,
    val selectedPortraitCompanionExtId: String? = null,
    val autoNextCountdownSec: Int? = null,
    val autoNextTargetTitle: String? = null,
    val autoNextTargetIndex: Int? = null,
    val episodeGeneration: Long = 0L,
) {
    fun syncFromSettings(previous: PlayerSessionSettings, effective: PlayerSessionSettings): PlayerSessionUiState {
        val initialized = currentRequest != null
        return copy(
            currentHwdec = if (!initialized || previous.hwdec != effective.hwdec) effective.hwdec else currentHwdec,
            currentAudioOutput = if (!initialized || previous.audioOutput != effective.audioOutput) effective.audioOutput else currentAudioOutput,
            tvRefreshRateMode = effective.tvRefreshRateMode,
            subScale = if (!initialized || previous.subtitleScale != effective.subtitleScale) effective.subtitleScale else subScale,
            subBorder = if (!initialized || previous.subtitleBorderSize != effective.subtitleBorderSize) effective.subtitleBorderSize else subBorder,
            subBold = if (!initialized || previous.subtitleBold != effective.subtitleBold) effective.subtitleBold else subBold,
            subStyleOverride = if (!initialized || previous.subtitleStyleOverride != effective.subtitleStyleOverride) {
                effective.subtitleStyleOverride
            } else {
                subStyleOverride
            },
            hdrOverlayBrightness = effective.hdrOverlayBrightness,
            danmakuAboveSubtitles = effective.danmakuAboveSubtitles,
        )
    }

    companion object {
        fun forNewEpisode(
            request: PlayerLaunchRequest,
            requestId: Long,
            settings: PlayerSessionSettings,
            preservedToast: String?,
        ): PlayerSessionUiState = PlayerSessionUiState(
            currentRequest = request,
            queue = request.queue,
            isPreparing = true,
            currentHwdec = settings.hwdec,
            currentAudioOutput = settings.audioOutput,
            tvRefreshRateMode = settings.tvRefreshRateMode,
            subScale = settings.subtitleScale,
            subBorder = settings.subtitleBorderSize,
            subBold = settings.subtitleBold,
            subStyleOverride = settings.subtitleStyleOverride,
            hdrOverlayBrightness = settings.hdrOverlayBrightness,
            danmakuAboveSubtitles = settings.danmakuAboveSubtitles,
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
        engine.forceError("正在自动切换兼容内核播放")
    }

    suspend fun prepareEpisode(
        request: PlayerLaunchRequest,
    ): Result<Pair<PreparedPlaybackTarget, PreparedEpisodeInfo>> = withContext(Dispatchers.IO) {
        runSuspendCatching {
            val provider = MediaSourceRegistry.find(request.providerId)
                ?: error("来源插件未安装（${request.providerId}）")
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
                ),
            )
            val mediaIdentityUrl = target.recordUrl.ifBlank { target.url }
            val recordKey = provider.resolveRecordKey(target)
            val recordTitle = resolvePlaybackRecordTitle(playTitle = request.title, playUrl = mediaIdentityUrl)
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
                smbConnection = target.smbConnection,
                smbRelativePath = target.smbRelativePath,
                allowInsecureTls = target.allowInsecureTls,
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
        val playerConfig = buildPlayerConfig(settings, prepared)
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
                    val extraSmbSiblings = if (prepared.smbConnection != null &&
                        prepared.smbRelativePath != null &&
                        prepared.smbRelativePath.endsWith(".mkv", ignoreCase = true)
                    ) {
                        withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) {
                                listSmbOrderedChapterSiblings(prepared.smbConnection, prepared.smbRelativePath)
                            }
                        }.orEmpty()
                    } else {
                        emptyList()
                    }
                    val reuseProbe = probeForOverride.takeIf { it.containerKind != ProbedContainerKind.UNKNOWN }
                    val mediaSource = baseSource.copy(
                        mpvProfile = resolvedProfile,
                        siblingNamesInDir = (baseSource.siblingNamesInDir + extraSmbSiblings).distinct(),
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

            // 1. 仅在 AUTO 模式下执行 <50ms 容器轻探测决定主核或兼容核；超时取消时同步 abort 底层 SMB/HTTP 阻塞读
            val probe = if (settings.enginePreference == EnginePreference.AUTO) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { probeMediaContainer(prepared) }
                } ?: ContainerProbeResult()
            } else {
                ContainerProbeResult()
            }

            val decision = PlaybackEngineRouter.decide(
                preference = settings.enginePreference,
                probe = probe,
                hdrCaps = platformInfo.hdrCapabilities,
                displayName = prepared.playTitle.ifBlank { prepared.recordTitle },
            )
            logger?.appEvent("Router", "Routed '${prepared.playTitle}' -> ${decision.engineKind} (${decision.mpvProfile}): ${decision.reason}", LogLevel.INFO)
            PlaybackDiagLog.route(
                engine = decision.engineKind,
                mpvProfile = decision.mpvProfile,
                container = resolveDiagContainerLabel(probe.containerKind, prepared.playTitle),
                hdr = probe.dolbyVisionProfile?.let { "dv$it" } ?: "probe",
                reasonCode = if (settings.enginePreference == EnginePreference.AUTO) "auto" else settings.enginePreference.name.lowercase(),
            )

            // 远端有序章节 / 片段链接 MKV：按需扫描同目录真实 .mkv/.mka 文件名，覆盖队列外的 OP/ED 外部片段
            // （同时兼容用户强制选择 MPV 跳过播前探测的 MKV 场景）
            val smbConn = prepared.smbConnection
            val smbRelPath = prepared.smbRelativePath
            val shouldScanSmbSiblings = decision.engineKind == PlaybackEngineKind.MPV &&
                smbConn != null && smbRelPath != null &&
                (probe.hasOrderedChapters || probe.hasSegmentLinking ||
                    (settings.enginePreference == EnginePreference.MPV &&
                        smbRelPath.endsWith(".mkv", ignoreCase = true)))
            val extraSmbSiblings = if (shouldScanSmbSiblings) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        listSmbOrderedChapterSiblings(smbConn, smbRelPath)
                    }
                }.orEmpty()
            } else {
                emptyList()
            }
            val mergedSiblings = (baseSource.siblingNamesInDir + extraSmbSiblings).distinct()
            val reuseProbe = probe.takeIf { it.containerKind != ProbedContainerKind.UNKNOWN }
            val mediaSource = baseSource.copy(
                mpvProfile = decision.mpvProfile,
                siblingNamesInDir = mergedSiblings,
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
            settings.enginePreference == EnginePreference.AUTO &&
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
            onShowToast("已自动切换兼容内核播放")
            val playerConfig = buildPlayerConfig(settings, prepared)
            val fallbackSource = mediaSource.copy(mpvProfile = fallbackProfile)
            engine.ensureEngine(PlaybackEngineKind.MPV, playerConfig, fallbackProfile)
            engine.load(fallbackSource)

            readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
                engine.awaitCurrentLoadTerminal()
            }
            if (!isRequestActive()) return false
        }

        if (readyState == null) {
            engine.forceError("加载超时")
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
                engine.forceError("播放内核不可用")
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

    private fun openProbeByteSource(prepared: PreparedEpisodeInfo): Triple<MediaByteSource, () -> Unit, () -> Unit>? {
        val smbConn = prepared.smbConnection
        val smbRel = prepared.smbRelativePath
        if (prepared.sourceKind == MediaSourceKind.SMB && smbConn != null && smbRel != null) {
            val session = SmbPlaybackSession(smbConn)
            val src = try {
                PrefetchingMediaByteSource(session.openByteSource(smbRel), 128 * 1024)
            } catch (t: Throwable) {
                runCatching { session.close() }
                throw t
            }
            return Triple(src, { session.abortSession() }, { session.close() })
        }
        if (prepared.playUrl.startsWith("http://", ignoreCase = true) ||
            prepared.playUrl.startsWith("https://", ignoreCase = true)
        ) {
            val client = PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = prepared.playUrl,
                redirectPolicy = prepared.httpRedirectPolicy,
                allowInsecureTls = prepared.allowInsecureTls,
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

    private fun listSmbOrderedChapterSiblings(conn: SmbConnection, smbRelPath: String): List<String> {
        val parentDir = smbRelPath.replace('\\', '/').substringBeforeLast('/', "")
        val currentFileName = smbRelPath.replace('\\', '/').substringAfterLast('/')
        return runCatching {
            AndroidSmbClient(conn).use { client ->
                client.list(parentDir)
                    .asSequence()
                    .filter { !it.isDirectory }
                    .map { it.name }
                    .filter { name ->
                        !name.equals(currentFileName, ignoreCase = true) &&
                            (name.endsWith(".mkv", ignoreCase = true) || name.endsWith(".mka", ignoreCase = true))
                    }
                    .take(64)
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    private fun buildMediaSource(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue?,
        profile: MpvLaunchProfile,
    ): PlaybackMediaSource {
        val siblingNames = queue?.items?.mapNotNull(::extractRealMediaFileName).orEmpty().distinct()
        val smbConn = prepared.smbConnection
        val smbRel = prepared.smbRelativePath
        val siblingOpener: ((String) -> MediaByteSource?)? = when {
            smbConn != null && smbRel != null -> {
                val parentDir = smbRel.replace('\\', '/').substringBeforeLast('/', "")
                val opener: (String) -> MediaByteSource? = { sibName ->
                    val sibPath = if (parentDir.isEmpty()) sibName else "$parentDir/$sibName"
                    val s = SmbPlaybackSession(smbConn)
                    val inner = try {
                        s.openByteSource(sibPath)
                    } catch (t: Throwable) {
                        runCatching { s.close() }
                        throw t
                    }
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
                opener
            }
            else -> null
        }

        return PlaybackMediaSource(
            url = prepared.playUrl,
            displayName = prepared.playTitle.ifBlank { prepared.recordTitle },
            sourceKind = prepared.sourceKind,
            headers = prepared.headers,
            redirectPolicy = prepared.httpRedirectPolicy,
            contentUri = prepared.contentUri,
            fileSizeBytes = prepared.fileSizeBytes,
            smbConnection = smbConn,
            smbRelativePath = smbRel,
            siblingNamesInDir = siblingNames,
            siblingByteSourceOpener = siblingOpener,
            mpvProfile = profile,
            allowInsecureTls = prepared.allowInsecureTls,
        )
    }

    suspend fun attachExtensions(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue? = null,
        siblingFileNamesFlow: StateFlow<List<String>>,
        overlayBrightnessFlow: StateFlow<Float>,
        isRequestActive: () -> Boolean,
        playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
        seekEvents: SharedFlow<Long>,
        isTvDevice: Boolean,
        logger: AppLogger?,
        onSeekTo: (Long) -> Unit,
        onShowToast: (String) -> Unit,
        onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
    ): Map<String, ExtensionSessionController>? {
        PlayerExtensionHost.ensureInitialized {
            SettingsRepositoryProvider.extensionHostServices(appContext)
        }
        if (!PlayerExtensionHost.initialized.value) {
            PlayerExtensionHost.initialized.first { it }
        }
        if (!isRequestActive()) return null

        val extensions = PlayerExtensionHost.extensions.value
        val mediaContext = buildMediaPlaybackContext(prepared, queue)
        val session = object : ExtensionPlayerSession {
            override val context: Context = appContext
            override val media: MediaPlaybackContext = mediaContext
            override val positionMs: StateFlow<Long> = engine.position
            override val playbackState: StateFlow<PlaybackStatusSnapshot> = playbackSnapshotFlow
            override val seekEvents = seekEvents
            override val siblingFileNamesFlow: StateFlow<List<String>> = siblingFileNamesFlow
            override val overlayBrightness: StateFlow<Float> = overlayBrightnessFlow
            override val isTvDevice: Boolean = isTvDevice
            override fun seekTo(targetPositionMs: Long) = onSeekTo(targetPositionMs)
            override fun showToast(message: String) = onShowToast(message)
            override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {
                onPickLocalFile(mimeTypes, onUriSelected)
            }
        }
        val created = LinkedHashMap<String, ExtensionSessionController>(extensions.size)
        extensions.forEach { ext ->
            runCatching { ext.createSession(session) }
                .onSuccess { ctrl -> created[ext.id] = ctrl }
                .onFailure { err ->
                    logger?.appEvent("extension", "初始化插件会话失败 id=${ext.id}: ${err.message}", LogLevel.WARN)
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
            computePrefixMd5AndSize = { maxBytes ->
                val result: MediaPrefixHashResult? = hashProvider.computePrefixMd5AndSize(currentPlayable, maxBytes)
                result
            },
            loadSiblingSidecar = { suffixes, maxBytes ->
                val provider = MediaSourceRegistry.find(prepared.providerId)
                provider?.loadSiblingSidecar(appContext, currentPlayable, suffixes, maxBytes)
            },
        )
    }

    suspend fun executeEpisodePipeline(
        scope: CoroutineScope,
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings,
        hadNonZeroZoom: Boolean,
        siblingFileNamesFlow: StateFlow<List<String>>,
        overlayBrightnessFlow: StateFlow<Float>,
        isRequestActive: () -> Boolean,
        playbackSnapshotFlow: StateFlow<PlaybackStatusSnapshot>,
        seekEvents: SharedFlow<Long>,
        isTvDevice: Boolean,
        logger: AppLogger?,
        onPrepared: (PreparedEpisodeInfo) -> Unit,
        onError: (String) -> Unit,
        onAttachJobStarted: (Job) -> Unit,
        onControllersAttached: (Map<String, ExtensionSessionController>) -> Unit,
        onSeekEvent: (Long) -> Unit,
        onResumeApplied: (Long?) -> Unit,
        onSeekTo: (Long) -> Unit,
        onShowToast: (String) -> Unit,
        onPickLocalFile: (Array<String>, (String) -> Unit) -> Unit,
        engineOverride: SessionEngineOverride? = null,
        explicitResumeMs: Long? = null,
    ): Pair<ActiveEpisodeSnapshot, PreparedEpisodeInfo>? {
        val (_, prepared) = prepareEpisode(request).getOrElse { err ->
            if (isRequestActive()) onError(err.message ?: "无法加载播放凭据")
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
            onError(err.message ?: "加载播放源失败")
            return null
        }
        if (!isRequestActive()) return null
        progressCoordinator.activateEpisode(episodeSnapshot)

        val attachJob = scope.launch {
            val created = attachExtensions(
                prepared = prepared,
                queue = request.queue,
                siblingFileNamesFlow = siblingFileNamesFlow,
                overlayBrightnessFlow = overlayBrightnessFlow,
                isRequestActive = isRequestActive,
                playbackSnapshotFlow = playbackSnapshotFlow,
                seekEvents = seekEvents,
                isTvDevice = isTvDevice,
                logger = logger,
                onSeekTo = onSeekTo,
                onShowToast = onShowToast,
                onPickLocalFile = onPickLocalFile,
            )
            if (created != null && isRequestActive()) onControllersAttached(created)
        }
        onAttachJobStarted(attachJob)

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
        hwdec = settings.hwdec,
        audioOutput = settings.audioOutput,
        cacheSize = if (platformInfo.isConstrainedMemoryDevice) settings.cacheSize.coerceAtMost(24) else settings.cacheSize,
        cacheSecs = settings.cacheSecs,
        enableLogs = settings.enableLogs,
        logLevel = settings.logLevel,
        subtitleFont = settings.subtitleFont,
        subtitleFontDir = settings.subtitleFontDir,
        subtitleScale = settings.subtitleScale,
        subtitleColor = settings.subtitleColor,
        subtitleBorderSize = settings.subtitleBorderSize,
        subtitleBold = settings.subtitleBold,
        subtitleStyleOverride = settings.subtitleStyleOverride,
    )

    private fun buildPlayerConfig(
        settings: PlayerSessionSettings,
        prepared: PreparedEpisodeInfo,
    ): PlayerConfig = buildRuntimePlayerConfig(settings).copy(
        httpHeaders = prepared.headers,
        httpRedirectPolicy = prepared.httpRedirectPolicy,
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

        /** 为远端有序章节 MKV 从队列项提取真实文件名（优先解析 `smbfd://` 定位与真实单冒号 `MediaKeys`，避免用清洗标题拼路径）。 */
        internal fun extractRealMediaFileName(item: PlayableMedia): String? {
            val fromSmbLocator = SmbPlaybackLocator.parse(item.url)
                ?.path
                ?.replace('\\', '/')
                ?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() && '.' in it }
            if (fromSmbLocator != null) return fromSmbLocator

            val fromMediaKey = item.mediaKey?.let { key ->
                val rawPath = when {
                    key.startsWith("smb:") -> key.removePrefix("smb:").substringAfter(':', "")
                    key.startsWith("webdav:") -> key.removePrefix("webdav:").substringAfter(':', "")
                    else -> ""
                }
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
        "连接失败", "无法连接", "网络", "network", "unknownhost", "unreachable", "connection refused",
        "tls", "ssl", "证书", "certificate", "handshake", "pkix", "trust anchor",
        "enoent", "文件不存在", "找不到文件", "no such file", "file not found",
    )
    return nonEligibleTokens.none { it in lower }
}
