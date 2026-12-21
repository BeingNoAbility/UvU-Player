package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.player.HdrMode
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.MpvRemoteFdAccessSession
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    val hdrMode: HdrMode = HdrMode.AUTO,
    val hwdec: String = "auto-copy",
    val audioOutput: String = "audiotrack",
    val cacheSize: Int = 64,
    val cacheSecs: Int = 20,
    val allowTlsInsecure: Boolean = false,
    val logLevel: String = "info",
    val enableLogs: Boolean = false,
    val subtitleFont: String = "",
    val subtitleFontDir: String? = null,
    val subtitleScale: Float = 1.0f,
    val subtitleColor: String = "#FFFFFFFF",
    val subtitleBorderSize: Float = 2.0f,
    val subtitleBold: Boolean = false,
    val subtitleStyleOverride: String = "no",
    val defaultSubtitleTrackPattern: String = DEFAULT_SUBTITLE_TRACK_PATTERN,
    val defaultAudioTrackPattern: String = DEFAULT_AUDIO_TRACK_PATTERN,
    val autoLoadSiblingSubtitle: Boolean = true,
    val subtitleLanguagePreference: String = "sc",
    val playbackEndBehavior: PlaybackEndBehavior = PlaybackEndBehavior.AUTO_NEXT,
) {
    /** 将全局设置更新合并到当前会话设置中，保留会话内临时覆盖项直到对应全局项真正变更。 */
    fun mergeGlobalUpdate(
        previousGlobal: PlayerSessionSettings?,
        incoming: PlayerSessionSettings,
    ): PlayerSessionSettings = if (previousGlobal == null) {
        incoming
    } else {
        incoming.copy(
            hdrMode = if (incoming.hdrMode != previousGlobal.hdrMode) incoming.hdrMode else hdrMode,
            hwdec = if (incoming.hwdec != previousGlobal.hwdec) incoming.hwdec else hwdec,
            audioOutput = if (incoming.audioOutput != previousGlobal.audioOutput) incoming.audioOutput else audioOutput,
            subtitleScale = if (incoming.subtitleScale != previousGlobal.subtitleScale) incoming.subtitleScale else subtitleScale,
            subtitleBorderSize = if (incoming.subtitleBorderSize != previousGlobal.subtitleBorderSize) incoming.subtitleBorderSize else subtitleBorderSize,
            subtitleBold = if (incoming.subtitleBold != previousGlobal.subtitleBold) incoming.subtitleBold else subtitleBold,
            subtitleStyleOverride = if (incoming.subtitleStyleOverride != previousGlobal.subtitleStyleOverride) incoming.subtitleStyleOverride else subtitleStyleOverride,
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
) {
    override fun toString(): String =
        "PreparedEpisodeInfo(recordKey=$recordKey, providerId=$providerId, playTitle=$playTitle, headers=<redacted>)"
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
    val currentHdrMode: HdrMode = HdrMode.AUTO,
    val currentAudioOutput: String = "audiotrack",
    val subScale: Float = 1.0f,
    val subBorder: Float = 2.0f,
    val subBold: Boolean = false,
    val subStyleOverride: String = "no",
    val subDelaySec: Double = 0.0,
    val videoAspectMode: io.github.beingnoability.uvuplayer.core.player.VideoAspectMode =
        io.github.beingnoability.uvuplayer.core.player.VideoAspectMode.FIT,
    val activeVideoZoom: Float = 1f,
    val activeSideDrawerExtId: String? = null,
    val selectedPortraitCompanionExtId: String? = null,
    val episodeGeneration: Long = 0L,
) {
    fun syncFromSettings(previous: PlayerSessionSettings, effective: PlayerSessionSettings): PlayerSessionUiState {
        val initialized = currentRequest != null
        return copy(
            currentHwdec = if (!initialized || previous.hwdec != effective.hwdec) effective.hwdec else currentHwdec,
            currentHdrMode = if (!initialized || previous.hdrMode != effective.hdrMode) effective.hdrMode else currentHdrMode,
            currentAudioOutput = if (!initialized || previous.audioOutput != effective.audioOutput) effective.audioOutput else currentAudioOutput,
            subScale = if (!initialized || previous.subtitleScale != effective.subtitleScale) effective.subtitleScale else subScale,
            subBorder = if (!initialized || previous.subtitleBorderSize != effective.subtitleBorderSize) effective.subtitleBorderSize else subBorder,
            subBold = if (!initialized || previous.subtitleBold != effective.subtitleBold) effective.subtitleBold else subBold,
            subStyleOverride = if (!initialized || previous.subtitleStyleOverride != effective.subtitleStyleOverride) {
                effective.subtitleStyleOverride
            } else {
                subStyleOverride
            },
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
            currentHdrMode = settings.hdrMode,
            currentAudioOutput = settings.audioOutput,
            subScale = settings.subtitleScale,
            subBorder = settings.subtitleBorderSize,
            subBold = settings.subtitleBold,
            subStyleOverride = settings.subtitleStyleOverride,
            episodeGeneration = requestId,
            toastMessage = preservedToast,
        )
    }
}

private const val SESSION_LOAD_WAIT_TIMEOUT_MS = 30_000L
private const val MAX_EXTENSION_SIBLING_FILES = 250
internal const val RESUME_METADATA_WAIT_TIMEOUT_MS = 15_000L
internal const val VIDEO_DIMENSIONS_GRACE_MS = 3_000L

/**
 * 响应式等待媒体元数据（durationMs 与可选视频宽高）就绪，彻底取代 `while { delay(100) }` 轮询：
 * 1) 第一阶段等待至出错或 `durationMs > 0`；若首帧宽高已同步到达则立即返回 `true`；
 * 2) 第二阶段（仅 durationMs 已到但宽高尚未报出，如纯音频流或晚到视频帧）宽限 [videoDimensionsGraceMs] 等待宽高就绪。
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
 * 可按 providerId 动态切换的远程 FD 委托会话：
 * 解决单引擎复用下 WebDAV/Local 启动后 onNewIntent 切到 SMB 无法打开 FD 的问题，
 * 并在切源时安全中止并回收旧源会话而不销毁 MpvPlayerEngine。
 */
internal class DelegatingMpvRemoteFdAccess(
    private val sessionFactory: (providerId: String) -> MpvRemoteFdAccessSession?,
) : MpvRemoteFdAccessSession {
    private val lock = Any()
    private var activeProviderId: String? = null
    private var activeDelegate: MpvRemoteFdAccessSession? = null
    private val retiringDelegates = LinkedHashSet<MpvRemoteFdAccessSession>()
    private var closed = false

    fun activeProviderIdOrNull(): String? = synchronized(lock) { activeProviderId }

    fun hasActiveDelegate(): Boolean = synchronized(lock) { activeDelegate != null }

    /**
     * 切换至目标来源的远程 FD 会话。若同 providerId 已激活则复用；若切换了 providerId，
     * 返回需在替换加载时中止与关闭的旧会话。
     */
    fun switchProvider(providerId: String): MpvRemoteFdAccessSession? = synchronized(lock) {
        if (closed) return@synchronized null
        if (activeProviderId == providerId && (activeDelegate != null || sessionFactoryIsNoOp(providerId))) {
            return@synchronized null
        }
        val previous = activeDelegate
        val next = sessionFactory(providerId)
        activeDelegate = next
        activeProviderId = providerId
        if (previous != null) {
            retiringDelegates.add(previous)
        }
        previous
    }

    private fun sessionFactoryIsNoOp(providerId: String): Boolean =
        activeProviderId == providerId && activeDelegate == null

    fun finishRetire(retired: MpvRemoteFdAccessSession?) {
        if (retired == null) return
        val shouldClose = synchronized(lock) { retiringDelegates.remove(retired) }
        if (shouldClose) {
            runCatching { retired.close() }
        }
    }

    override suspend fun prepare(target: PreparedPlaybackTarget) {
        val delegate = synchronized(lock) { activeDelegate }
        delegate?.prepare(target)
    }

    override fun openReadOnly(url: String): Int? {
        val delegate = synchronized(lock) { activeDelegate }
        return delegate?.openReadOnly(url)
    }

    override fun abortActive() {
        val targets = synchronized(lock) {
            buildList {
                activeDelegate?.let(::add)
                addAll(retiringDelegates)
            }
        }
        targets.forEach { target -> runCatching { target.abortActive() } }
    }

    override fun close() {
        val targets = synchronized(lock) {
            if (closed) return
            closed = true
            buildList {
                activeDelegate?.let(::add)
                addAll(retiringDelegates)
            }.also {
                activeDelegate = null
                activeProviderId = null
                retiringDelegates.clear()
            }
        }
        targets.forEach { target ->
            runCatching { target.abortActive() }
            runCatching { target.close() }
        }
    }
}

/**
 * 剧集准备、远程 FD 切换、引擎加载、续播起播与插件会话挂载协作类。
 */
internal class EpisodeLoader(
    private val appContext: Context,
    private val engine: MpvPlayerEngine,
    private val remoteFdDelegate: DelegatingMpvRemoteFdAccess,
    private val progressCoordinator: PlaybackProgressCoordinator,
    private val hashProvider: StreamPrefixHashProvider = StreamPrefixHashProvider(context = appContext),
    private val isLowRamDevice: () -> Boolean = { false },
) {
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
            )
            target to episodeInfo
        }
    }

    suspend fun loadIntoEngine(
        preparedTarget: PreparedPlaybackTarget,
        prepared: PreparedEpisodeInfo,
        settings: PlayerSessionSettings,
        hadNonZeroZoom: Boolean,
    ): Result<Unit> {
        val playerConfig = buildPlayerConfig(settings, prepared)
        val retiredDelegate = remoteFdDelegate.switchProvider(prepared.providerId)
        val loadResult = withContext(Dispatchers.IO) {
            runSuspendCatching {
                // 切集/跨源/重试前在 IO 线程无锁中止活跃远端读（含 SMB->SMB 卡死场景），
                // 避免在主线程调 Socket.close() 或因旧流阻塞 read(fd) 拖慢新集加载。
                if (!engine.needsInit()) {
                    if (retiredDelegate != null) {
                        engine.beginSourceSwitch()
                        runCatching { retiredDelegate.abortActive() }
                    } else if (remoteFdDelegate.hasActiveDelegate()) {
                        engine.beginSourceSwitch()
                        runCatching { remoteFdDelegate.abortActive() }
                    }
                }
                remoteFdDelegate.prepare(preparedTarget)
                if (engine.needsInit()) {
                    engine.init(playerConfig)
                } else {
                    if (hadNonZeroZoom) {
                        engine.setPropertyString("video-zoom", "0.000")
                    }
                    engine.applyRuntimeConfig(playerConfig)
                }
                engine.load(prepared.playUrl)
            }
        }
        if (retiredDelegate != null) {
            withContext(Dispatchers.IO) {
                remoteFdDelegate.finishRetire(retiredDelegate)
            }
        }
        return loadResult
    }

    suspend fun completeResumeSeekAndStart(
        prepared: PreparedEpisodeInfo,
        isRequestActive: () -> Boolean,
        onSeekEvent: (Long) -> Unit,
        onResumeApplied: (Long?) -> Unit,
    ): Boolean {
        val readyState = withTimeoutOrNull(SESSION_LOAD_WAIT_TIMEOUT_MS) {
            engine.awaitCurrentLoadTerminal()
        }
        if (!isRequestActive()) return false
        if (readyState == null) {
            engine.forceError("加载超时")
            return false
        }
        if (readyState == PlaybackStatus.ERROR) return false

        val resumePosition = progressCoordinator.readResumePositionMs(prepared)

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

        // 保持暂停态完成续播 seek（若遇 HDR Reinit 自动等待重建后执行），最终是否起播统一由声明式 PlaybackIntent.reconcile 决定。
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

    suspend fun attachExtensions(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue? = null,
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
        val siblingFileNames = queue?.items
            ?.asSequence()
            ?.map { item ->
                item.title.ifBlank { item.url.substringBefore('?').substringAfterLast('/') }
            }
            ?.filter { it.isNotBlank() }
            ?.take(MAX_EXTENSION_SIBLING_FILES)
            ?.toList()
            .orEmpty()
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
        )
    }

    /**
     * 完整单集加载管线：准备凭据 -> 切换远程 FD 并 load 引擎 -> 异步挂载扩展 -> 等待终态并续播起播。
     * 成功起播后返回激活的 `(ActiveEpisodeSnapshot, PreparedEpisodeInfo)`，否则返回 null。
     */
    suspend fun executeEpisodePipeline(
        scope: CoroutineScope,
        request: PlayerLaunchRequest,
        settings: PlayerSessionSettings,
        hadNonZeroZoom: Boolean,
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
    ): Pair<ActiveEpisodeSnapshot, PreparedEpisodeInfo>? {
        val (preparedTarget, prepared) = prepareEpisode(request).getOrElse { err ->
            if (isRequestActive()) onError(err.message ?: "无法加载播放凭据")
            return null
        }
        if (!isRequestActive()) return null

        val episodeSnapshot = ActiveEpisodeSnapshot.from(prepared)
        onPrepared(prepared)

        val loadResult = loadIntoEngine(preparedTarget, prepared, settings, hadNonZeroZoom)
        if (loadResult.isFailure) {
            onError(loadResult.exceptionOrNull()?.message ?: "加载播放源失败")
            return null
        }
        if (!isRequestActive()) return null
        progressCoordinator.activateEpisode(episodeSnapshot)

        val attachJob = scope.launch {
            val created = attachExtensions(
                prepared = prepared,
                queue = request.queue,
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
            isRequestActive = isRequestActive,
            onSeekEvent = onSeekEvent,
            onResumeApplied = onResumeApplied,
        )
        return if (started && isRequestActive()) episodeSnapshot to prepared else null
    }

    private fun buildPlayerConfig(
        settings: PlayerSessionSettings,
        prepared: PreparedEpisodeInfo,
    ): PlayerConfig = PlayerConfig(
        hwdec = settings.hwdec,
        audioOutput = settings.audioOutput,
        hdrMode = settings.hdrMode,
        cacheSize = if (isLowRamDevice()) settings.cacheSize.coerceAtMost(32) else settings.cacheSize,
        cacheSecs = settings.cacheSecs,
        allowTlsInsecure = settings.allowTlsInsecure,
        httpHeaders = prepared.headers,
        httpRedirectPolicy = prepared.httpRedirectPolicy,
        logLevel = settings.logLevel,
        subtitleFont = settings.subtitleFont,
        subtitleFontDir = settings.subtitleFontDir,
        subtitleScale = settings.subtitleScale,
        subtitleColor = settings.subtitleColor,
        subtitleBorderSize = settings.subtitleBorderSize,
        subtitleBold = settings.subtitleBold,
        subtitleStyleOverride = settings.subtitleStyleOverride,
    )
}
