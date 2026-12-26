package io.github.beingnoability.uvuplayer.core.player

import android.view.Surface
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 可切换双核外衣（对上层 UI 与 ViewModel 暴露稳定不变的 StateFlow/SharedFlow）：
 * - 惰性创建引擎：默认 95% 路径仅创建 `Media3PlayerEngine`，零 `MPVLib.create()` 开销；
 * - 严格 Surface 互斥：切换引擎时先 `await` 旧引擎 `detachSurface()` + `releaseAsync()`，
 *   再递增 [engineGeneration] 触发 Compose `key(activeEngineKind, engineGeneration)` 重建干净 `SurfaceView`，
 *   彻底杜绝 `Surface was already connected` 与 `EGL_BAD_ALLOC`。
 */
class SwitchablePlaybackEngine internal constructor(
    private val createMedia3: () -> PlaybackEngine,
    private val createMpv: () -> PlaybackEngine,
    initialKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    relayDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : PlaybackEngine {

    constructor(
        createMedia3: () -> PlaybackEngine,
        createMpv: () -> PlaybackEngine,
        initialKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    ) : this(createMedia3, createMpv, initialKind, Dispatchers.Main.immediate)

    private val relayScope = CoroutineScope(SupervisorJob() + relayDispatcher)
    private val switchMutex = Mutex()
    private val surfaceLock = Any()
    private val releaseRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val releaseDone = CompletableDeferred<Unit>()

    @Volatile private var current: PlaybackEngine? = null
    @Volatile private var currentConfig: PlayerConfig? = null
    @Volatile private var currentSurface: Surface? = null
    @Volatile private var currentSurfaceSize: Pair<Int, Int>? = null
    @Volatile private var desiredVolume: Int? = null
    @Volatile private var desiredMuted: Boolean? = null
    @Volatile private var desiredNightAudioDrc: Boolean = false
    @Volatile private var desiredStereoDownmixMode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode =
        io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF
    @Volatile private var desiredRate: Float? = null
    @Volatile private var desiredAspectMode: VideoAspectMode? = null
    @Volatile private var desiredZoom: Float? = null
    @Volatile private var desiredSubDelayMs: Long? = null
    @Volatile private var desiredAudioDelayMs: Long? = null
    private var relayJobs: List<Job> = emptyList()

    private val _activeEngineKind = MutableStateFlow(initialKind)
    val activeEngineKind: StateFlow<PlaybackEngineKind> = _activeEngineKind.asStateFlow()

    /** 每次真正切换底层引擎时自增，供 UI `key(activeEngineKind, engineGeneration)` 申请全新 SurfaceView。 */
    private val _engineGeneration = MutableStateFlow(0L)
    val engineGeneration: StateFlow<Long> = _engineGeneration.asStateFlow()

    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    private val _position = MutableStateFlow(0L)
    override val position: StateFlow<Long> = _position.asStateFlow()

    private val _mediaInfo = MutableStateFlow<MediaInfo?>(null)
    override val mediaInfo: StateFlow<MediaInfo?> = _mediaInfo.asStateFlow()

    private val _tracks = MutableStateFlow(TrackList())
    override val tracks: StateFlow<TrackList> = _tracks.asStateFlow()

    private val _chapters = MutableStateFlow<List<ChapterInfo>>(emptyList())
    override val chapters: StateFlow<List<ChapterInfo>> = _chapters.asStateFlow()

    private val _surfaceAttached = MutableStateFlow(false)
    override val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()

    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    private val _frameClockAnchor = MutableStateFlow<FrameClockAnchor?>(null)
    override val frameClockAnchor: StateFlow<FrameClockAnchor?> = _frameClockAnchor.asStateFlow()

    private val _activeMedia3SubtitleEngine =
        MutableStateFlow<io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine?>(null)
    internal val activeMedia3SubtitleEngine:
        StateFlow<io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine?> =
        _activeMedia3SubtitleEngine.asStateFlow()

    override val engineKind: PlaybackEngineKind
        get() = _activeEngineKind.value

    override val kernelName: String
        get() = current?.kernelName ?: engineKind.displayName

    /**
     * 确保活跃引擎为 [targetKind]：
     * - 若相同且未释放，零开销直接复用；
     * - 若不同，严格排空释放旧引擎（释放旧 Surface Producer），再惰性创建并初始化新引擎。
     */
    suspend fun ensureEngine(
        targetKind: PlaybackEngineKind,
        config: PlayerConfig,
        mpvProfile: MpvLaunchProfile = MpvLaunchProfile.COMPAT_SW,
    ): PlaybackEngine =
        switchMutex.withLock {
            currentConfig = config
            val existing = current
            val sameProfile = existing !is MpvPlayerEngine || existing.currentProfile() == mpvProfile
            if (existing != null && existing.engineKind == targetKind && sameProfile) {
                if (existing.needsInit()) {
                    if (existing is MpvPlayerEngine) existing.init(config, mpvProfile) else existing.init(config)
                } else {
                    existing.applyRuntimeConfig(config)
                }
                return@withLock existing
            }

            if (existing != null) {
                stopRelays()
                runCatching { existing.detachSurface() }
                runSuspendCatching { existing.releaseAndAwait() }
                current = null
                synchronized(surfaceLock) { currentSurface = null }
                _activeMedia3SubtitleEngine.value = null
                _surfaceAttached.value = false
                _frameClockAnchor.value = null
                _tracks.value = TrackList()
                _chapters.value = emptyList()
                _mediaInfo.value = null
            }

            val created = when (targetKind) {
                PlaybackEngineKind.MEDIA3 -> createMedia3()
                PlaybackEngineKind.MPV -> createMpv()
            }
            if (created is MpvPlayerEngine) {
                created.init(config, mpvProfile)
            } else {
                created.init(config)
            }
            replayCachedControls(created)
            current = created
            _activeMedia3SubtitleEngine.value =
                (created as? io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine)?.subtitleEngine
            startRelays(created)
            val changedKind = _activeEngineKind.value != targetKind || existing != null
            _activeEngineKind.value = targetKind
            if (changedKind) {
                // 通知 Compose 重建全新 SurfaceView，等待新 Surface 回调自动 attachSurface
                _engineGeneration.value += 1L
            } else {
                val (surf, size) = synchronized(surfaceLock) { currentSurface to currentSurfaceSize }
                surf?.let {
                    created.attachSurface(it)
                    size?.let { (w, h) -> created.updateSurfaceSize(w, h) }
                }
            }
            created
        }

    private fun startRelays(delegate: PlaybackEngine) {
        stopRelays()
        relayJobs = listOf(
            relayScope.launch { delegate.state.collect { _state.value = it } },
            relayScope.launch { delegate.position.collect { _position.value = it } },
            relayScope.launch { delegate.mediaInfo.collect { _mediaInfo.value = it } },
            relayScope.launch { delegate.tracks.collect { _tracks.value = it } },
            relayScope.launch { delegate.chapters.collect { _chapters.value = it } },
            relayScope.launch { delegate.surfaceAttached.collect { _surfaceAttached.value = it } },
            relayScope.launch { delegate.frameClockAnchor.collect { _frameClockAnchor.value = it } },
            relayScope.launch { delegate.userMessages.collect { _userMessages.tryEmit(it) } },
        )
    }

    private fun stopRelays() {
        relayJobs.forEach { it.cancel() }
        relayJobs = emptyList()
    }

    override fun needsInit(): Boolean = current?.needsInit() ?: true

    override fun init(config: PlayerConfig) {
        currentConfig = config
        if (switchMutex.tryLock()) {
            try {
                initLocked(config)
            } finally {
                switchMutex.unlock()
            }
        } else {
            relayScope.launch {
                switchMutex.withLock { initLocked(config) }
            }
        }
    }

    private fun initLocked(config: PlayerConfig) {
        val existed = current != null
        val delegate = current ?: when (_activeEngineKind.value) {
            PlaybackEngineKind.MEDIA3 -> createMedia3()
            PlaybackEngineKind.MPV -> createMpv()
        }.also {
            current = it
            _activeMedia3SubtitleEngine.value =
                (it as? io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine)?.subtitleEngine
            startRelays(it)
        }
        delegate.init(config)
        replayCachedControls(delegate)
        if (!existed) {
            val (surf, size) = synchronized(surfaceLock) { currentSurface to currentSurfaceSize }
            surf?.let {
                delegate.attachSurface(it)
                size?.let { (w, h) -> delegate.updateSurfaceSize(w, h) }
            }
        }
    }

    override fun applyRuntimeConfig(config: PlayerConfig) {
        currentConfig = config
        current?.applyRuntimeConfig(config)
    }

    override fun attachSurface(surface: Surface) {
        val delegate = synchronized(surfaceLock) {
            currentSurface = surface
            current
        }
        delegate?.attachSurface(surface)
    }

    override fun updateSurfaceSize(width: Int, height: Int) {
        val delegate = synchronized(surfaceLock) {
            currentSurfaceSize = width to height
            current
        }
        delegate?.updateSurfaceSize(width, height)
    }

    override fun detachSurface() {
        val delegate = synchronized(surfaceLock) {
            currentSurface = null
            current
        }
        delegate?.detachSurface()
    }

    override fun detachSurface(surface: Surface) {
        // 校验 Surface 身份：防止切内核重建 SurfaceView 时，旧 SurfaceView 的 surfaceDestroyed 误卸新内核的表面
        val delegate = synchronized(surfaceLock) {
            if (currentSurface !== surface) return
            currentSurface = null
            current
        }
        delegate?.detachSurface(surface)
    }

    override suspend fun beginSourceSwitch() {
        clearTransitionalEpisodeState()
        current?.beginSourceSwitch()
    }

    override fun releaseAsync(): Deferred<Unit> {
        if (!releaseRequested.compareAndSet(false, true)) {
            return releaseDone
        }
        val launched = runCatching {
            val job = relayScope.launch {
                try {
                    switchMutex.withLock {
                        stopRelays()
                        val active = current
                        current = null
                        synchronized(surfaceLock) { currentSurface = null }
                        _activeMedia3SubtitleEngine.value = null
                        _surfaceAttached.value = false
                        active?.releaseAndAwait()
                    }
                } finally {
                    relayScope.cancel()
                    releaseDone.complete(Unit)
                }
            }
            if (job.isCancelled) {
                releaseDone.complete(Unit)
            }
        }.isSuccess
        if (!launched) {
            releaseDone.complete(Unit)
        }
        return releaseDone
    }

    override fun close() {
        releaseRequested.set(true)
        stopRelays()
        val active = current
        current = null
        synchronized(surfaceLock) { currentSurface = null }
        _activeMedia3SubtitleEngine.value = null
        active?.close()
        relayScope.cancel()
        releaseDone.complete(Unit)
    }

    override fun load(source: PlaybackMediaSource) {
        val delegate = current ?: return
        delegate.load(source)
        // Media3 / MPV 的 load() 都会清零音画/字幕偏移；正常切集前已 resetPerEpisodeControlCaches()，仅同媒资热切引擎时在此重放非零偏移。
        desiredSubDelayMs?.takeIf { it != 0L }?.let { delegate.setSubtitleDelayMs(it) }
        desiredAudioDelayMs?.takeIf { it != 0L }?.let { delegate.setAudioDelayMs(it) }
    }

    override suspend fun awaitCurrentLoadTerminal(): PlaybackStatus =
        current?.awaitCurrentLoadTerminal() ?: PlaybackStatus.ERROR

    override suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean): Boolean =
        current?.startPlaybackAt(positionMs, autoUnpause) ?: false

    override fun play() { current?.play() }
    override fun pause() { current?.pause() }
    override fun seekTo(positionMs: Long, exact: Boolean) { current?.seekTo(positionMs, exact) }
    override fun setVolume(volume: Int) {
        desiredVolume = volume
        current?.setVolume(volume)
    }

    override fun setMuted(muted: Boolean) {
        desiredMuted = muted
        current?.setMuted(muted)
    }

    override fun setNightAudioDrc(enabled: Boolean) {
        desiredNightAudioDrc = enabled
        current?.setNightAudioDrc(enabled)
    }

    override fun setStereoDownmixMode(mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode) {
        desiredStereoDownmixMode = mode
        current?.setStereoDownmixMode(mode)
    }

    private fun replayCachedControls(delegate: PlaybackEngine) {
        desiredVolume?.let { delegate.setVolume(it) }
        desiredMuted?.let { delegate.setMuted(it) }
        if (desiredNightAudioDrc) delegate.setNightAudioDrc(true)
        if (desiredStereoDownmixMode != io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF) {
            delegate.setStereoDownmixMode(desiredStereoDownmixMode)
        }
        desiredRate?.takeIf { it != 1.0f }?.let { delegate.setRate(it) }
        desiredAspectMode?.let { delegate.setVideoAspectMode(it) }
        desiredZoom?.takeIf { it != 1.0f }?.let { delegate.setVideoZoom(it) }
        desiredSubDelayMs?.takeIf { it != 0L }?.let { delegate.setSubtitleDelayMs(it) }
        desiredAudioDelayMs?.takeIf { it != 0L }?.let { delegate.setAudioDelayMs(it) }
    }

    fun resetPerEpisodeControlCaches() {
        desiredSubDelayMs = null
        desiredAudioDelayMs = null
        desiredZoom = null
        clearTransitionalEpisodeState()
    }

    private fun clearTransitionalEpisodeState() {
        _state.value = PlayerState(status = PlaybackStatus.LOADING)
        _position.value = 0L
        _frameClockAnchor.value = null
        _mediaInfo.value = null
        _tracks.value = TrackList()
        _chapters.value = emptyList()
    }

    override fun setRate(rate: Float) {
        desiredRate = rate
        current?.setRate(rate)
    }
    override fun forceError(message: String) { current?.forceError(message) }
    override fun setAudioTrack(id: Int) { current?.setAudioTrack(id) }
    override fun setSubtitleTrack(id: Int) { current?.setSubtitleTrack(id) }
    override fun setVideoTrack(id: Int) { current?.setVideoTrack(id) }
    override fun addExternalSubtitle(
        source: ExternalSubtitleSource,
        selectImmediately: Boolean,
        silent: Boolean,
    ) {
        current?.addExternalSubtitle(source, selectImmediately, silent)
    }
    override fun setSecondarySubtitle(source: ExternalSubtitleSource?) { current?.setSecondarySubtitle(source) }
    override fun applySubtitleStyle(style: SubtitleStyleConfig) { current?.applySubtitleStyle(style) }
    override fun setSubtitleDelayMs(delayMs: Long) {
        desiredSubDelayMs = delayMs
        current?.setSubtitleDelayMs(delayMs)
    }
    override fun setAudioDelayMs(delayMs: Long) {
        desiredAudioDelayMs = delayMs
        current?.setAudioDelayMs(delayMs)
    }
    override fun setVideoAspectMode(mode: VideoAspectMode) {
        desiredAspectMode = mode
        current?.setVideoAspectMode(mode)
    }
    override fun setVideoZoom(zoomFactor: Float) {
        desiredZoom = zoomFactor
        current?.setVideoZoom(zoomFactor)
    }
    override suspend fun readLiveStats(): LivePlaybackStats = current?.readLiveStats() ?: LivePlaybackStats()
}
