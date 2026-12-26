package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 瘦身版单线程双通道兼容核 Actor：
 * - 独占线程 `mpv-actor-<id>` 串行执行全部 native 调用，0 内部锁、0 AB-BA 死锁；
 * - 保留 `onSurfaceDestroyed` 对 `vo=gpu-next` 不调 `MPVLib.detachSurface()` 护栏（防后台恢复黑屏）；
 * - 倍速 `!= 1.0x` 才按需挂载 `scaletempo2`，默认 `1.0x` 省去 32 位电视音频重采样开销；
 * - 远程 SMB / WebDAV / SAF 统一由上层经 `LoopbackRangeBridge` 喂入标准 `http://127.0.0.1` URL。
 */
internal class MpvEngineActor(
    private val nativeFactory: NativeMpvFactory,
    private val isConstrainedMemory: () -> Boolean,
    private val logger: AppLogger?,
    private val androidContext: Context? = null,
) : NativeMpvEventSink {

    private val actorId = nextActorId.incrementAndGet()
    private val actorExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpv-actor-$actorId").apply { isDaemon = true }
    }
    private val actorDispatcher = actorExecutor.asCoroutineDispatcher()
    private val actorScope = CoroutineScope(SupervisorJob() + actorDispatcher)

    private val nativeEvents = Channel<EngineCmd.Native>(Channel.UNLIMITED)
    private val commands = Channel<EngineCmd.User>(Channel.UNLIMITED)

    private val loadIdCounter = AtomicLong(0L)
    private val releaseRequested = AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()
    private val loadReadyGate = MpvLoadReadyGate()

    @Volatile var released: Boolean = false
        private set
    @Volatile var logsEnabled: Boolean = false
        private set
    @Volatile private var phaseSnapshot: EnginePhaseSnapshot = EnginePhaseSnapshot.IDLE
    @Volatile private var activeNativeOwner: NativeMpv? = null
    @Volatile private var hasUnconfirmedSeek: Boolean = false
    private var lastDiagDecoderKey: String = ""

    // 仅由 mpv-actor-<id> 单线程访问
    private var surface: SurfaceSlot = SurfaceSlot()
    private var nativeHasSurface: Boolean = false
    private var phase: EnginePhase = EnginePhase.Idle
    private var launchProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW
    private var scaletempoActive: Boolean = false
    private var stereoDownmixMode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode =
        io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF
    private var desiredVolume: Int? = null
    private var desiredMuted: Boolean? = null
    private var activeSecondarySubId: Int? = null
    private var lastSubtitleStyle: SubtitleStyleConfig = SubtitleStyleConfig()

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()
    private val _mediaInfo = MutableStateFlow<MediaInfo?>(null)
    val mediaInfo: StateFlow<MediaInfo?> = _mediaInfo.asStateFlow()
    private val _tracks = MutableStateFlow(TrackList())
    val tracks: StateFlow<TrackList> = _tracks.asStateFlow()
    private val _chapters = MutableStateFlow<List<ChapterInfo>>(emptyList())
    val chapters: StateFlow<List<ChapterInfo>> = _chapters.asStateFlow()
    private val _surfaceAttached = MutableStateFlow(false)
    val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    init {
        actorScope.launch { runActorLoop() }
    }

    fun needsInit(): Boolean = phaseSnapshot == EnginePhaseSnapshot.IDLE || phaseSnapshot == EnginePhaseSnapshot.FAILED
    fun currentProfile(): MpvLaunchProfile = launchProfile
    fun emitUserMessage(message: String) { _userMessages.tryEmit(message) }

    fun postAction(block: MpvEngineActor.() -> Unit) {
        if (releaseRequested.get()) return
        commands.trySend(EngineCmd.User.Action(block))
    }

    fun submitInit(config: PlayerConfig, profile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW) {
        if (releaseRequested.get()) return
        launchProfile = profile
        phaseSnapshot = EnginePhaseSnapshot.INITIALIZING
        postAction { initOnActor(config, profile) }
    }

    fun submitApplyRuntimeConfig(config: PlayerConfig) {
        postAction { applyRuntimeConfigOnActor(config) }
    }

    fun submitLoad(
        url: String,
        orderedChaptersPlaylistPath: String? = null,
        profile: MpvLaunchProfile? = null,
    ) {
        if (releaseRequested.get()) return
        val newLoadId = loadIdCounter.incrementAndGet()
        loadReadyGate.onLoadStarted()
        postAction { loadOnActor(newLoadId, url, orderedChaptersPlaylistPath, profile) }
    }

    /**
     * 供异步准备 URL/Loopback 的调用方同步推进 [loadReadyGate] 与占位 [ActiveLoad]：
     * 保证 `MpvPlayerEngine.load()` 返回瞬间 `awaitCurrentLoadTerminal()` 已等待新代次、
     * 且早到的 `startPlaybackAt()` 排队挂起而非撞上上一集残余状态或 `activeLoad == null`。
     */
    fun prepareAsyncLoad(): Long {
        if (releaseRequested.get()) return -1L
        val newLoadId = loadIdCounter.incrementAndGet()
        loadReadyGate.onLoadStarted()
        postAction {
            if (newLoadId != loadIdCounter.get()) return@postAction
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
            ready.activeLoad = ActiveLoad(loadId = newLoadId, url = "", awaitingFileLoad = true)
        }
        return newLoadId
    }

    fun dispatchPreparedLoad(
        loadId: Long,
        url: String,
        orderedChaptersPlaylistPath: String? = null,
        profile: MpvLaunchProfile? = null,
        externalAudios: List<PendingExternalAudio> = emptyList(),
    ) {
        if (releaseRequested.get()) return
        postAction {
            if (loadId != loadIdCounter.get()) return@postAction
            loadOnActor(loadId, url, orderedChaptersPlaylistPath, profile, externalAudios)
        }
    }

    fun failPreparedLoad(loadId: Long, message: String) {
        if (releaseRequested.get() || loadId != loadIdCounter.get()) return
        forceError(message)
    }

    suspend fun beginSourceSwitch() {
        if (releaseRequested.get()) return
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(EngineCmd.User.BeginSourceSwitch(done)).isSuccess) {
            done.await()
        }
    }

    suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean = true): Boolean {
        if (releaseRequested.get()) return false
        val done = CompletableDeferred<Boolean>()
        if (!commands.trySend(EngineCmd.User.StartPlaybackAt(positionMs, autoUnpause, done)).isSuccess) {
            return false
        }
        return done.await()
    }

    suspend fun readLiveStats(timeoutMs: Long = 200L): LivePlaybackStats {
        if (releaseRequested.get() || phaseSnapshot != EnginePhaseSnapshot.READY) return LivePlaybackStats()
        val done = CompletableDeferred<LivePlaybackStats>()
        if (!commands.trySend(EngineCmd.User.ReadLiveStats(done)).isSuccess) return LivePlaybackStats()
        return withTimeoutOrNull(timeoutMs) { done.await() } ?: LivePlaybackStats()
    }

    fun forceError(message: String) {
        if (releaseRequested.get()) return
        loadReadyGate.publishError {
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = message, buffering = false, paused = true) }
        }
        postAction {
            val ready = phase as? EnginePhase.Ready ?: return@postAction
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
            runCatching { ready.mpv.command(arrayOf("stop")) }
        }
    }

    suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = loadReadyGate.awaitCurrentTerminal()

    fun releaseAsync(): Deferred<Unit> {
        if (releaseRequested.compareAndSet(false, true)) {
            released = true
            phaseSnapshot = EnginePhaseSnapshot.RELEASED
            activeNativeOwner?.deactivateBridges()
            loadReadyGate.publishError {}
            if (!commands.trySend(EngineCmd.User.Release).isSuccess) {
                releaseDone.complete(Unit)
            }
        }
        return releaseDone
    }

    // ==================== NativeMpvEventSink (mpv event_thread -> UNLIMITED Channel) ====================

    override fun onNativeEvent(owner: NativeMpv, eventId: Int) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.Event(owner, eventId))
    }

    override fun onNativeEndFile(owner: NativeMpv, reason: Int, error: Int) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.EndFile(owner, reason, error))
    }

    override fun onNativeProperty(owner: NativeMpv, name: String, value: Any?) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.Property(owner, name, value))
    }

    override fun onFastTimePos(owner: NativeMpv, positionMs: Long) {
        if (released || owner !== activeNativeOwner) return
        if (hasUnconfirmedSeek) {
            nativeEvents.trySend(EngineCmd.Native.PositionConfirmed(owner, positionMs))
            return
        }
        _position.value = positionMs.coerceAtLeast(0L)
    }

    override fun onNativeErrorLog(owner: NativeMpv, prefix: String, level: Int, text: String) {
        if (released || owner !== activeNativeOwner) return
        nativeEvents.trySend(EngineCmd.Native.ErrorLog(owner, prefix, level, text))
    }

    // ==================== Actor Loop ====================

    private suspend fun runActorLoop() {
        try {
            while (true) {
                val cmd = selectUnbiased<EngineCmd> {
                    nativeEvents.onReceive { it }
                    commands.onReceive { it }
                }
                when (cmd) {
                    is EngineCmd.Native -> handleNativeCmd(cmd)
                    is EngineCmd.User.Action -> runCatching { cmd.run(this) }.onFailure { logActorError("action", it) }
                    is EngineCmd.User.BeginSourceSwitch -> {
                        beginSourceSwitchOnActor()
                        cmd.completion.complete(Unit)
                    }
                    is EngineCmd.User.StartPlaybackAt -> handleStartPlaybackAt(cmd)
                    is EngineCmd.User.ReadLiveStats -> {
                        val stats = (phase as? EnginePhase.Ready)?.let {
                            MpvActorTrackAndInfoReader.readLiveStats(it.mpv)
                        } ?: LivePlaybackStats()
                        cmd.completion.complete(stats)
                    }
                    EngineCmd.User.Release -> {
                        destroyNativeOnActor()
                        phase = EnginePhase.Released
                        phaseSnapshot = EnginePhaseSnapshot.RELEASED
                        break
                    }
                }
            }
        } catch (_: CancellationException) {
            destroyNativeOnActor()
        } finally {
            drainPendingUserCommandsOnShutdown(commands)
            releaseDone.complete(Unit)
            actorScope.cancel()
            actorExecutor.shutdown()
        }
    }

    // ==================== Init / Load / Destroy ====================

    private fun initOnActor(config: PlayerConfig, profile: MpvLaunchProfile) {
        val current = phase
        if (current is EnginePhase.Ready) {
            if (current.profile == profile) {
                applyRuntimeConfigOnActor(config)
                return
            }
            destroyNativeOnActor()
        }

        val mpv = runCatching { nativeFactory.create() }.getOrElse { err ->
            failInit(formatMpvCreateError(androidContext, err.message.orEmpty()))
            return
        }
        if (mpv == null) {
            failInit(formatMpvCreateError(androidContext, reason = null))
            return
        }

        try {
            logsEnabled = config.enableLogs
            activeNativeOwner = mpv
            MpvActorTrackAndInfoReader.initializeNativeInstance(
                mpv = mpv,
                config = config,
                profile = profile,
                isConstrainedMemory = isConstrainedMemory(),
                sink = this,
                logger = logger,
            )

            phase = EnginePhase.Ready(mpv = mpv, profile = profile, config = config)
            launchProfile = profile
            lastSubtitleStyle = MpvActorTrackAndInfoReader.toSubtitleStyleConfig(config, lastSubtitleStyle.hdrBrightness)
            scaletempoActive = false
            val effectiveDownmix = if (stereoDownmixMode != io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF) {
                stereoDownmixMode
            } else {
                config.stereoDownmixMode
            }
            stereoDownmixMode = effectiveDownmix
            if (effectiveDownmix != io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF) {
                MpvActorTrackAndInfoReader.applyStereoDownmixProperties(mpv, effectiveDownmix)
            }
            desiredVolume?.let { vol -> runCatching { mpv.setPropertyDouble("volume", vol.toDouble()) } }
            desiredMuted?.let { muted -> runCatching { mpv.setPropertyBoolean("mute", muted) } }
            phaseSnapshot = EnginePhaseSnapshot.READY
            surface.current?.let { s -> attachSurfaceToMpv(mpv, s) }
        } catch (err: Throwable) {
            runCatching { mpv.deactivateBridges() }
            runCatching { mpv.destroy() }
            activeNativeOwner = null
            failInit(formatMpvInitError(androidContext, err.message.orEmpty()))
        }
    }

    private fun failInit(message: String) {
        phase = EnginePhase.Failed(message)
        phaseSnapshot = EnginePhaseSnapshot.FAILED
        loadReadyGate.publishError {
            _state.update { it.copy(status = PlaybackStatus.ERROR, error = message, buffering = false, paused = true) }
        }
    }

    private fun applyRuntimeConfigOnActor(config: PlayerConfig) {
        val ready = phase as? EnginePhase.Ready ?: return
        logsEnabled = config.enableLogs
        MpvActorTrackAndInfoReader.applyRuntimeConfig(ready, config, isConstrainedMemory(), logger)
        if (stereoDownmixMode != config.stereoDownmixMode) {
            stereoDownmixMode = config.stereoDownmixMode
            MpvActorTrackAndInfoReader.applyStereoDownmixProperties(ready.mpv, stereoDownmixMode)
        }
        lastSubtitleStyle = MpvActorTrackAndInfoReader.toSubtitleStyleConfig(config, lastSubtitleStyle.hdrBrightness)
        ready.config = config
    }

    private fun beginSourceSwitchOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
        ready.activeLoad = null
        hasUnconfirmedSeek = false
        ready.nativeFileSlots.onBeginSourceSwitch()
        runCatching { ready.mpv.command(arrayOf("stop")) }
    }

    private fun loadOnActor(
        loadId: Long,
        url: String,
        orderedChaptersPlaylistPath: String?,
        requestedProfile: MpvLaunchProfile?,
        externalAudios: List<PendingExternalAudio> = emptyList(),
    ) {
        var ready = phase as? EnginePhase.Ready
        // 保留在 prepareAsyncLoad() 占位期间已提前排队的 startPlaybackAt() 等待者，防止切 profile 重建或替换 ActiveLoad 时误 fail
        val preservedPendingStarts = if (ready?.activeLoad?.loadId == loadId) {
            ready.activeLoad?.pendingInitialStarts?.let { list ->
                list.toMutableList().also { list.clear() }
            } ?: mutableListOf()
        } else {
            mutableListOf()
        }
        if (ready != null && requestedProfile != null && ready.profile != requestedProfile) {
            initOnActor(ready.config, requestedProfile)
            ready = phase as? EnginePhase.Ready
        }
        if (ready == null) {
            preservedPendingStarts.forEach { it.completion.complete(false) }
            loadReadyGate.publishError {
                _state.update {
                    it.copy(status = PlaybackStatus.ERROR, error = formatMpvNotInitializedError(androidContext), buffering = false)
                }
            }
            return
        }

        if (ready.activeLoad?.loadId != loadId) {
            ready.activeLoad?.let { finishPendingInitialStarts(it, false) }
        }
        val active = ActiveLoad(
            loadId = loadId,
            url = url,
            pendingExternalAudios = externalAudios,
            pendingInitialStarts = preservedPendingStarts,
        )
        ready.activeLoad = active
        hasUnconfirmedSeek = false
        lastDiagDecoderKey = ""
        activeSecondarySubId = null
        _mediaInfo.value = null
        _position.value = 0L
        _tracks.value = TrackList()
        _chapters.value = emptyList()
        _state.update {
            it.copy(status = PlaybackStatus.LOADING, durationMs = 0L, paused = true, buffering = true, eof = false, error = null)
        }

        runCatching {
            MpvActorTrackAndInfoReader.dispatchLoadFile(ready.mpv, url, orderedChaptersPlaylistPath) {
                active.nativeDispatched = true
                ready.nativeFileSlots.onNativeLoadDispatched()
            }
        }.onFailure { err ->
            active.awaitingFileLoad = false
            finishPendingInitialStarts(active, false)
            loadReadyGate.publishError {
                val errMsg = formatMpvLoadFailedError(androidContext, err.message.orEmpty())
                _state.update { it.copy(status = PlaybackStatus.ERROR, error = errMsg, buffering = false) }
            }
        }
    }

    private fun destroyNativeOnActor() {
        val current = phase
        if (current is EnginePhase.Ready) {
            current.activeLoad?.let { finishPendingInitialStarts(it, false) }
            current.activeLoad = null
            activeNativeOwner = null
            runCatching { current.mpv.deactivateBridges() }
            if (nativeHasSurface) {
                runCatching { current.mpv.detachSurface() }
                nativeHasSurface = false
            }
            runCatching { current.mpv.destroy() }
        }
        surface = surface.copy(attached = false, appliedSize = null)
        _surfaceAttached.value = false
        hasUnconfirmedSeek = false
        if (phase !is EnginePhase.Released) {
            phase = EnginePhase.Idle
            phaseSnapshot = EnginePhaseSnapshot.IDLE
        }
    }

    // ==================== Surface Management ====================

    fun onSurfaceAvailable(newSurface: Any) {
        surface = surface.copy(current = newSurface, attached = false, appliedSize = null)
        val ready = phase as? EnginePhase.Ready ?: return
        attachSurfaceToMpv(ready.mpv, newSurface)
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surface = surface.copy(latestSize = SurfaceSize(width, height))
        val ready = phase as? EnginePhase.Ready ?: return
        applyPendingSurfaceSize(ready.mpv)
    }

    /**
     * 经 actor 线程收敛 Surface 销毁：先暂停播放降低渲染竞态，
     * 仅对 `vo=gpu`（COMPAT_SW）安全解绑 Surface；对 `vo=gpu-next`（DV5_TONEMAP）保留护栏不主动 `detachSurface()` 防黑屏。
     */
    fun onSurfaceDestroyed() {
        val ready = phase as? EnginePhase.Ready
        if (ready != null) {
            if (!_state.value.paused) {
                runCatching { ready.mpv.setPropertyBoolean("pause", true) }
            }
            if (ready.profile != MpvLaunchProfile.DV5_TONEMAP && nativeHasSurface) {
                runCatching { ready.mpv.detachSurface() }
                nativeHasSurface = false
            }
        }
        surface = surface.copy(current = null, attached = false, appliedSize = null)
        _surfaceAttached.value = false
    }

    private fun attachSurfaceToMpv(mpv: NativeMpv, target: Any) {
        runCatching {
            mpv.attachSurface(target)
            nativeHasSurface = true
            surface = surface.copy(attached = true)
            applyPendingSurfaceSize(mpv)
            _surfaceAttached.value = true
        }.onFailure { logActorError("attachSurface", it) }
    }

    private fun applyPendingSurfaceSize(mpv: NativeMpv) {
        val pending = surface.pendingSize ?: return
        runCatching {
            mpv.setPropertyString("android-surface-size", "${pending.width}x${pending.height}")
            surface = surface.copy(appliedSize = pending)
        }.onFailure { logActorError("surfaceSize", it) }
    }

    // ==================== Playback Controls ====================

    fun playOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.desiredPaused = false
        if (_state.value.eof) {
            runCatching { ready.mpv.command(arrayOf("seek", "0", "absolute")) }
            _state.update { it.copy(eof = false) }
        }
        runCatching { ready.mpv.setPropertyBoolean("pause", false) }
    }

    fun pauseOnActor() {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.desiredPaused = true
        runCatching { ready.mpv.setPropertyBoolean("pause", true) }
    }

    fun seekOnActor(positionMs: Long, exact: Boolean = true) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        val secStr = "%.3f".format(java.util.Locale.US, clamped / 1000.0)
        val mode = if (exact) "absolute+exact" else "absolute+keyframes"
        ready.activeLoad?.unconfirmedSeekMs = clamped
        hasUnconfirmedSeek = true
        _position.value = clamped
        if (_state.value.eof) _state.update { it.copy(eof = false) }
        runCatching { ready.mpv.command(arrayOf("seek", secStr, mode)) }
    }

    private fun handleStartPlaybackAt(cmd: EngineCmd.User.StartPlaybackAt) {
        val ready = phase as? EnginePhase.Ready
        val active = ready?.activeLoad
        if (ready == null || active == null) {
            cmd.completion.complete(false)
            return
        }
        if (active.awaitingFileLoad) {
            active.pendingInitialStarts += PendingInitialStart(cmd.positionMs, cmd.autoUnpause, cmd.completion)
            return
        }
        applyInitialStartNow(ready, active, cmd.positionMs, cmd.autoUnpause)
        cmd.completion.complete(true)
    }

    private fun applyInitialStartNow(
        ready: EnginePhase.Ready,
        active: ActiveLoad,
        positionMs: Long?,
        autoUnpause: Boolean,
    ) {
        if (positionMs != null && positionMs > 0L) seekOnActor(positionMs, exact = true)
        active.desiredPaused = !autoUnpause
        runCatching { ready.mpv.setPropertyBoolean("pause", !autoUnpause) }
    }

    private fun finishPendingInitialStarts(active: ActiveLoad, result: Boolean) {
        val list = active.pendingInitialStarts.toList()
        active.pendingInitialStarts.clear()
        list.forEach { it.completion.complete(result) }
    }

    fun setVolumeOnActor(volume: Int) {
        val clamped = volume.coerceIn(0, 200)
        desiredVolume = clamped
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyDouble("volume", clamped.toDouble()) }
    }

    fun setMutedOnActor(muted: Boolean) {
        desiredMuted = muted
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyBoolean("mute", muted) }
    }

    fun setStereoDownmixModeOnActor(mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) {
        stereoDownmixMode = mode
        val ready = phase as? EnginePhase.Ready ?: return
        ready.config = ready.config.copy(stereoDownmixMode = mode)
        MpvActorTrackAndInfoReader.applyStereoDownmixProperties(ready.mpv, mode)
    }

    /** 倍速 `!= 1.0x` 才动态挂载 `scaletempo2`，默认 `1.0x` 卸下滤镜节省 32 位电视 CPU。 */
    fun setRateOnActor(rate: Float) {
        val ready = phase as? EnginePhase.Ready ?: return
        val clamped = rate.coerceIn(0.25f, 8.0f)
        val needFilter = kotlin.math.abs(clamped - 1.0f) > 0.01f
        if (needFilter != scaletempoActive) {
            scaletempoActive = needFilter
            MpvActorTrackAndInfoReader.rebuildAudioFilters(ready.mpv, ready.config, scaletempoActive)
        }
        runCatching { ready.mpv.setPropertyDouble("speed", clamped.toDouble()) }
    }

    fun setAudioTrackOnActor(id: Int) = setTrackPropertyOnActor("aid", id)
    fun setSubtitleTrackOnActor(id: Int) = setTrackPropertyOnActor("sid", id)
    fun setVideoTrackOnActor(id: Int) = setTrackPropertyOnActor("vid", id)

    private fun setTrackPropertyOnActor(prop: String, id: Int) {
        val ready = phase as? EnginePhase.Ready ?: return
        runCatching { ready.mpv.setPropertyString(prop, if (id <= 0) "no" else id.toString()) }
        refreshTracksOnActor(ready.mpv)
    }

    fun addExternalAudioOnActor(pathOrUrl: String, title: String?, select: Boolean) {
        val ready = phase as? EnginePhase.Ready ?: return
        MpvActorTrackAndInfoReader.dispatchExternalMediaCommand(ready.mpv, "audio-add", pathOrUrl, title, select)
    }

    fun addExternalSubtitleOnActor(pathOrUrl: String, title: String?, select: Boolean = true) {
        val ready = phase as? EnginePhase.Ready ?: return
        MpvActorTrackAndInfoReader.dispatchExternalMediaCommand(ready.mpv, "sub-add", pathOrUrl, title, select)
        refreshTracksOnActor(ready.mpv)
    }

    fun setSecondarySubtitleOnActor(pathOrUrl: String?, title: String?) {
        val ready = phase as? EnginePhase.Ready ?: return
        activeSecondarySubId = MpvActorTrackAndInfoReader.applySecondarySubtitle(
            ready.mpv, activeSecondarySubId, pathOrUrl, title, lastSubtitleStyle,
        )
        refreshTracksOnActor(ready.mpv)
    }

    fun applySubtitleStyleOnActor(style: SubtitleStyleConfig) {
        lastSubtitleStyle = style
        val ready = phase as? EnginePhase.Ready ?: return
        MpvActorTrackAndInfoReader.applySubtitleStyle(ready.mpv, style, _mediaInfo.value?.hdrInfo?.isHDR == true)
    }

    fun setSubDelayMsOnActor(delayMs: Long) {
        val ready = phase as? EnginePhase.Ready ?: return
        val sec = delayMs / 1000.0
        ready.activeLoad?.subDelaySec = sec
        runCatching { ready.mpv.setPropertyDouble("sub-delay", sec) }
    }

    fun setAudioDelayMsOnActor(delayMs: Long) {
        val ready = phase as? EnginePhase.Ready ?: return
        val sec = delayMs / 1000.0
        ready.activeLoad?.audioDelaySec = sec
        runCatching { ready.mpv.setPropertyDouble("audio-delay", sec) }
    }

    fun setVideoAspectModeOnActor(mode: VideoAspectMode) {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.videoAspectMode = mode
        MpvActorTrackAndInfoReader.applyVideoAspectMode(ready.mpv, mode)
    }

    fun setVideoZoomOnActor(zoomFactor: Float) {
        val ready = phase as? EnginePhase.Ready ?: return
        ready.activeLoad?.videoZoom = MpvActorTrackAndInfoReader.applyVideoZoom(ready.mpv, zoomFactor)
    }

    // ==================== Native Event Handling ====================

    private fun handleNativeCmd(cmd: EngineCmd.Native) {
        val ready = phase as? EnginePhase.Ready ?: return
        if (cmd.owner !== ready.mpv) return
        when (cmd) {
            is EngineCmd.Native.Event -> handleMpvEvent(ready, cmd.eventId)
            is EngineCmd.Native.EndFile -> handleMpvEndFile(ready, cmd.reason, cmd.error)
            is EngineCmd.Native.Property -> handleMpvProperty(ready, cmd.name, cmd.value)
            is EngineCmd.Native.ErrorLog -> {
                val active = ready.activeLoad ?: return
                extractMpvLoadLogError(
                    prefix = cmd.prefix,
                    level = cmd.level,
                    errorThresholdLevel = MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR,
                    text = cmd.text,
                    awaitingFileLoad = active.awaitingFileLoad,
                    replacingFile = ready.nativeFileSlots.isReplacingActive,
                )?.let { active.recentMpvLoadError = it }
            }
            is EngineCmd.Native.PositionConfirmed -> {
                hasUnconfirmedSeek = false
                ready.activeLoad?.unconfirmedSeekMs = null
                _position.value = cmd.positionMs.coerceAtLeast(0L)
            }
        }
    }

    private fun handleMpvEvent(ready: EnginePhase.Ready, eventId: Int) {
        val active = ready.activeLoad
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                ready.nativeFileSlots.onFileLoaded()
                if (active != null) {
                    active.awaitingFileLoad = false
                    for (extAudio in active.pendingExternalAudios) {
                        addExternalAudioOnActor(extAudio.pathOrUrl, extAudio.title, extAudio.select)
                    }
                    refreshMediaInfoOnActor(ready)
                    refreshTracksOnActor(ready.mpv)
                    refreshChaptersOnActor(ready.mpv)
                    loadReadyGate.tryPublishReady {
                        _state.update {
                            it.copy(
                                status = if (it.paused) PlaybackStatus.READY else PlaybackStatus.PLAYING,
                                buffering = false,
                                eof = false,
                                error = null,
                            )
                        }
                    }
                    val starts = active.pendingInitialStarts.toList()
                    active.pendingInitialStarts.clear()
                    starts.forEach { p ->
                        applyInitialStartNow(ready, active, p.positionMs, p.autoUnpause)
                        p.completion.complete(true)
                    }
                }
            }
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> hasUnconfirmedSeek = true
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                hasUnconfirmedSeek = false
                active?.unconfirmedSeekMs = null
                refreshMediaInfoOnActor(ready)
            }
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> refreshMediaInfoOnActor(ready)
        }
    }

    private fun handleMpvEndFile(ready: EnginePhase.Ready, reason: Int, error: Int) {
        val active = ready.activeLoad
        val outcome = MpvActorTrackAndInfoReader.resolveEndFileOutcome(
            ready, reason, error, released, loadReadyGate.shouldPublishTerminalEvent(), androidContext,
        )
        when (outcome) {
            MpvEndFileOutcome.Ignore -> Unit
            MpvEndFileOutcome.AbortAwaitingLoad -> active?.let {
                it.awaitingFileLoad = false
                finishPendingInitialStarts(it, false)
            }
            is MpvEndFileOutcome.Error -> {
                active?.let {
                    it.awaitingFileLoad = false
                    finishPendingInitialStarts(it, false)
                }
                loadReadyGate.publishError {
                    _state.update { it.copy(status = PlaybackStatus.ERROR, error = outcome.message, paused = true, buffering = false) }
                }
            }
            MpvEndFileOutcome.Ended -> _state.update {
                it.copy(status = PlaybackStatus.ENDED, eof = true, paused = true, buffering = false)
            }
        }
    }

    private fun handleMpvProperty(ready: EnginePhase.Ready, name: String, value: Any?) {
        when (name) {
            "track-list/count" -> refreshTracksOnActor(ready.mpv)
            "chapter-list/count" -> refreshChaptersOnActor(ready.mpv)
            "hwdec-current", "video-params/w", "video-params/h" -> refreshMediaInfoOnActor(ready)
            else -> {
                val awaiting = ready.activeLoad?.awaitingFileLoad == true
                _state.update { cur ->
                    MpvActorTrackAndInfoReader.applyObservedStateProperty(cur, name, value, awaiting) ?: cur
                }
            }
        }
    }

    private fun refreshMediaInfoOnActor(ready: EnginePhase.Ready) {
        val info = MpvActorTrackAndInfoReader.readMediaInfo(ready, _mediaInfo.value?.hdrInfo, _state.value.durationMs)
        _mediaInfo.value = info
        MpvActorTrackAndInfoReader.applyHdrSubtitleDimming(ready.mpv, info.hdrInfo?.isHDR == true, lastSubtitleStyle)
        lastDiagDecoderKey = MpvActorTrackAndInfoReader.emitDecoderDiagIfChanged(info, lastDiagDecoderKey)
    }

    private fun refreshTracksOnActor(mpv: NativeMpv) {
        MpvActorTrackAndInfoReader.readTrackList(mpv, activeSecondarySubId)?.let { _tracks.value = it }
    }

    private fun refreshChaptersOnActor(mpv: NativeMpv) {
        MpvActorTrackAndInfoReader.readChapters(mpv, androidContext)?.let { _chapters.value = it }
    }

    private fun logActorError(where: String, err: Throwable) {
        logger?.appEvent("MpvActor", "$where failed: ${err.message}", LogLevel.WARN)
    }

    companion object {
        private val nextActorId = AtomicLong(0L)

        internal fun scaleHexColorLuminance(hex: String, factor: Float): String =
            MpvActorTrackAndInfoReader.scaleHexColorLuminance(hex, factor)
    }
}
