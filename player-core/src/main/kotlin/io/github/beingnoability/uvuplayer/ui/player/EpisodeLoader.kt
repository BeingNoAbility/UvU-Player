package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.OrderedChapterSibling
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.MediaContainerProbe
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.core.media3.RuntimeIncompatibleTrack
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.ExternalAudioSource
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.StreamPrefixHashProvider
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val SESSION_LOAD_WAIT_TIMEOUT_MS = 30_000L
private const val PRE_PLAY_PROBE_TIMEOUT_MS = 1_500L
private const val MAX_EXTENSION_SIBLING_FILES = 250
internal const val RESUME_METADATA_WAIT_TIMEOUT_MS = 15_000L
internal const val VIDEO_DIMENSIONS_GRACE_MS = 3_000L

internal fun resolveRuntimeFallbackResumeMs(currentPositionMs: Long): Long? =
    currentPositionMs.takeIf { it > 0L }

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
 * 剧集准备、`<50ms` 容器轻探测、确定性双核路由、播前异常应用内透明回退与续播起播协作类。
 */
internal class EpisodeLoader(
    private val appContext: Context,
    private val engine: SwitchablePlaybackEngine,
    private val platformInfo: PlatformInfo,
    private val progressCoordinator: PlaybackProgressCoordinator,
    hashProvider: StreamPrefixHashProvider = StreamPrefixHashProvider(context = appContext),
) {
    private val extensionBridge = PlayerExtensionSessionBridge(appContext, engine, hashProvider)
    @Volatile private var pendingRuntimeFallback: RuntimeIncompatibleTrack? = null

    fun notifyRuntimeFallbackNeeded(signal: RuntimeIncompatibleTrack) {
        pendingRuntimeFallback = signal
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
        pendingRuntimeFallback = null
        val playerConfig = buildRuntimePlayerConfig(settings)
        val baseSource = buildMediaSource(prepared, queue, MpvLaunchProfile.COMPAT_SW)

        return runSuspendCatching {
            if (!engine.needsInit()) {
                engine.beginSourceSwitch()
            }
            if (engineOverride != null) {
                return@runSuspendCatching loadWithEngineOverride(
                    prepared = prepared,
                    playerConfig = playerConfig,
                    baseSource = baseSource,
                    hadNonZeroZoom = hadNonZeroZoom,
                    engineOverride = engineOverride,
                )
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
                hasExternalAudio = baseSource.externalAudioTracks.isNotEmpty(),
            )
            logger?.appEvent("Router", "Routed '${prepared.playTitle}' -> ${decision.engineKind} (${decision.mpvProfile}): ${decision.reason}", LogLevel.INFO)
            PlaybackDiagLog.route(
                engine = decision.engineKind,
                mpvProfile = decision.mpvProfile,
                container = resolveDiagContainerLabel(probe.containerKind, prepared.playTitle),
                hdr = probe.dolbyVisionProfile?.let { "dv$it" } ?: "probe",
                reasonCode = if (enginePref == EnginePreference.AUTO) decision.reasonCode else enginePref.name.lowercase(),
            )

            // 远端有序章节 / 片段链接 MKV：通过数据源无关 SPI 钩子扫描同目录真实 .mkv/.mka 兄弟片段
            val shouldScanSiblings = decision.engineKind == PlaybackEngineKind.MPV &&
                (probe.hasOrderedChapters || probe.hasSegmentLinking ||
                    (enginePref == EnginePreference.MPV && isMkvMediaCandidate(prepared)))
            val orderedSiblings = if (shouldScanSiblings) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { listProviderOrderedChapterSiblings(prepared) }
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
            if (hadNonZeroZoom) engine.setVideoZoom(1.0f)
            engine.load(mediaSource)
            decision.engineKind to mediaSource
        }
    }

    private suspend fun loadWithEngineOverride(
        prepared: PreparedEpisodeInfo,
        playerConfig: PlayerConfig,
        baseSource: PlaybackMediaSource,
        hadNonZeroZoom: Boolean,
        engineOverride: SessionEngineOverride,
    ): Pair<PlaybackEngineKind, PlaybackMediaSource> = when (engineOverride) {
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
                    withContext(Dispatchers.IO) { listProviderOrderedChapterSiblings(prepared) }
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
            if (hadNonZeroZoom) engine.setVideoZoom(1.0f)
            engine.load(mediaSource)
            PlaybackEngineKind.MPV to mediaSource
        }
        SessionEngineOverride.ForceMedia3 -> {
            val mediaSource = baseSource.copy(mpvProfile = MpvLaunchProfile.COMPAT_SW)
            engine.ensureEngine(PlaybackEngineKind.MEDIA3, playerConfig, MpvLaunchProfile.COMPAT_SW)
            if (hadNonZeroZoom) engine.setVideoZoom(1.0f)
            engine.load(mediaSource)
            PlaybackEngineKind.MEDIA3 to mediaSource
        }
    }

    suspend fun completeResumeSeekAndStart(context: ResumeSeekContext): Boolean {
        var readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
            engine.awaitCurrentLoadTerminal()
        }
        if (!context.isRequestActive()) return false

        val runtimeFallback = pendingRuntimeFallback
        pendingRuntimeFallback = null
        val shouldFallbackToMpv = context.engineOverride !is SessionEngineOverride.ForceMedia3 &&
            context.loadedKind == PlaybackEngineKind.MEDIA3 &&
            context.settings.playback.enginePreference == EnginePreference.AUTO &&
            (runtimeFallback != null ||
                (readyState == PlaybackStatus.ERROR && isFallbackEligibleError(engine.state.value.error)))

        if (shouldFallbackToMpv) {
            val fallbackProfile = runtimeFallback?.profile ?: MpvLaunchProfile.COMPAT_SW
            context.logger?.appEvent("Router", "Auto in-app fallback Media3 -> MPV ($fallbackProfile): ${runtimeFallback?.reason ?: engine.state.value.error}", LogLevel.WARN)
            PlaybackDiagLog.fallback(
                from = PlaybackEngineKind.MEDIA3,
                to = PlaybackEngineKind.MPV,
                stage = runtimeFallback?.diagStage ?: "preparing",
                profile = fallbackProfile,
            )
            context.onShowToast(
                appContext.localizedStringOrFallback(
                    R.string.player_toast_auto_fallback_mpv,
                    "Switched automatically to Compatibility Engine",
                ),
            )
            val playerConfig = buildRuntimePlayerConfig(context.settings)
            val fallbackSiblings = if (isMkvMediaCandidate(context.prepared)) {
                withTimeoutOrNull(PRE_PLAY_PROBE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { listProviderOrderedChapterSiblings(context.prepared) }
                }.orEmpty()
            } else {
                emptyList()
            }
            val fallbackSource = withOrderedChapterSiblings(context.mediaSource, fallbackSiblings)
                .copy(mpvProfile = fallbackProfile)
            engine.ensureEngine(PlaybackEngineKind.MPV, playerConfig, fallbackProfile)
            engine.load(fallbackSource)

            readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
                engine.awaitCurrentLoadTerminal()
            }
            if (!context.isRequestActive()) return false
        }

        if (readyState == null) {
            engine.forceError(appContext.localizedStringOrFallback(R.string.player_err_load_timeout, "Load timed out"))
            return false
        }
        if (readyState == PlaybackStatus.ERROR) return false

        val resumePosition = progressCoordinator.readResumePositionMs(context.prepared, context.explicitResumeMs)
        var startPositionMs: Long? = null
        if (resumePosition != null) {
            awaitMediaMetadataReady(engine.state, engine.mediaInfo, RESUME_METADATA_WAIT_TIMEOUT_MS)
            if (!context.isRequestActive()) return false
            if (engine.state.value.status != PlaybackStatus.ERROR) startPositionMs = resumePosition
        }
        if (!context.isRequestActive() || engine.state.value.status == PlaybackStatus.ERROR) return false

        val started = engine.startPlaybackAt(startPositionMs, autoUnpause = false)
        if (!context.isRequestActive()) return false
        if (!started) {
            if (engine.state.value.status != PlaybackStatus.ERROR) {
                engine.forceError(
                    appContext.localizedStringOrFallback(R.string.player_err_engine_unavailable, "Playback engine unavailable"),
                )
            }
            return false
        }
        if (startPositionMs != null) context.onSeekEvent(startPositionMs)
        context.onResumeApplied(startPositionMs)
        return true
    }

    suspend fun attachExtensions(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue? = null,
        persistHistory: Boolean = true,
        hooks: ExtensionAttachHooks,
    ): Map<String, ExtensionSessionController>? =
        extensionBridge.attachExtensions(prepared, queue, persistHistory, hooks)

    suspend fun executeEpisodePipeline(
        scope: CoroutineScope,
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings,
        flows: EpisodePipelineFlows,
        options: EpisodePipelineOptions,
        isRequestActive: () -> Boolean,
        callbacks: EpisodePipelineCallbacks,
    ): Pair<ActiveEpisodeSnapshot, PreparedEpisodeInfo>? {
        val (_, prepared) = prepareEpisode(request).getOrElse { err ->
            if (isRequestActive()) {
                callbacks.onError(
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
        callbacks.onPrepared(prepared)

        val (loadedKind, mediaSource) = loadIntoEngine(
            prepared = prepared,
            settings = settings,
            queue = request.queue,
            hadNonZeroZoom = options.hadNonZeroZoom,
            logger = options.logger,
            engineOverride = options.engineOverride,
        ).getOrElse { err ->
            callbacks.onError(
                err.message ?: appContext.localizedStringOrFallback(
                    R.string.player_err_load_source,
                    "Failed to load media source",
                ),
            )
            return null
        }
        if (!isRequestActive()) return null
        progressCoordinator.activateEpisode(episodeSnapshot)

        if (!options.skipExtensionAttach) {
            val effectivePersistHistory = settings.recordPlaybackHistory && prepared.persistHistoryOverride != false
            val attachJob = scope.launch {
                val created = extensionBridge.attachExtensions(
                    prepared = prepared,
                    queue = request.queue,
                    persistHistory = effectivePersistHistory,
                    hooks = ExtensionAttachHooks(
                        siblingFileNamesFlow = flows.siblingFileNamesFlow,
                        overlayBrightnessFlow = flows.overlayBrightnessFlow,
                        mediaInfoFlow = flows.mediaInfoFlow,
                        isRequestActive = isRequestActive,
                        playbackSnapshotFlow = flows.playbackSnapshotFlow,
                        seekEvents = flows.seekEvents,
                        isTvDevice = options.isTvDevice,
                        logger = options.logger,
                        onSeekTo = callbacks.onSeekTo,
                        onShowToast = callbacks.onShowToast,
                        onPickLocalFile = callbacks.onPickLocalFile,
                        onReadActiveOrSiblingTextSubtitle = { maxBytes ->
                            callbacks.onReadActiveOrSiblingTextSubtitle(prepared, maxBytes)
                        },
                        onAttachGeneratedSubtitle = callbacks.onAttachGeneratedSubtitle,
                    ),
                )
                if (created != null && isRequestActive()) callbacks.onControllersAttached(created)
            }
            callbacks.onAttachJobStarted(attachJob)
        }

        val started = completeResumeSeekAndStart(
            ResumeSeekContext(
                prepared = prepared,
                settings = settings,
                loadedKind = loadedKind,
                mediaSource = mediaSource,
                isRequestActive = isRequestActive,
                logger = options.logger,
                onShowToast = callbacks.onShowToast,
                onSeekEvent = callbacks.onSeekEvent,
                onResumeApplied = callbacks.onResumeApplied,
                engineOverride = options.engineOverride,
                explicitResumeMs = options.explicitResumeMs,
            ),
        )
        return if (started && isRequestActive()) episodeSnapshot to prepared else null
    }

    internal fun buildRuntimePlayerConfig(settings: PlayerSessionSettings): PlayerConfig = PlayerConfig(
        hwdec = settings.playback.hwdec,
        audioOutput = settings.playback.audioOutput,
        audioPassthroughMode = settings.playback.audioPassthroughMode,
        stereoDownmixMode = settings.playback.stereoDownmixMode,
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
            val pfd = runCatching { appContext.contentResolver.openFileDescriptor(contentUri.toUri(), "r") }.getOrNull()
                ?: return null
            val len = prepared.fileSizeBytes?.takeIf { it > 0L } ?: pfd.statSize
            return Triple(SafParcelFdByteSource(pfd, len), {}, {})
        }
        val path = when {
            prepared.playUrl.startsWith("file://", ignoreCase = true) -> prepared.playUrl.toUri().path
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

    internal companion object {
        internal fun extractExtensionSiblingNames(queue: PlaybackQueue?): List<String> = queue?.items
            ?.asSequence()
            ?.map { item -> item.title.ifBlank { item.url.substringBefore('?').substringAfterLast('/') } }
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
            if (kind != ProbedContainerKind.UNKNOWN) return kind.name.lowercase()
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
    return !PlayerCjkLexicon.containsAnyToken(lower, PlayerCjkLexicon.SWITCH_ENGINE_NON_ELIGIBLE_ERROR_TOKENS)
}
