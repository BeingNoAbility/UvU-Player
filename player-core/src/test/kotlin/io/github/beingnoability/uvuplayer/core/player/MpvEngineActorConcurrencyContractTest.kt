package io.github.beingnoability.uvuplayer.core.player

import android.view.Surface
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.ui.player.PlaybackAction
import io.github.beingnoability.uvuplayer.ui.player.PlaybackIntent
import io.github.beingnoability.uvuplayer.ui.player.reconcile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 瘦身版 `MpvPlayerEngine` 与双核外衣 `SwitchablePlaybackEngine` 黑盒并发契约测试套件。
 * 全部通过真实后台线程验证，不依赖 JNI libmpv.so。
 */
class MpvEngineActorConcurrencyContractTest {

    private fun platform(constrained: Boolean = false) = object : PlatformInfo {
        override val supportsHdr: Boolean = true
        override val isConstrainedMemoryDevice: Boolean = constrained
    }

    private class FakeNativeMpv(
        val id: Int,
        private val failInit: Boolean = false,
        private val startEventStorm: Boolean = false,
        private val onDestroyHook: (() -> Unit)? = null,
        private val onPropertyReadHook: ((String) -> Double?)? = null,
    ) : NativeMpv {
        val options = linkedMapOf<String, String>()
        val requestedLogLevels = CopyOnWriteArrayList<String>()
        val callOrder = CopyOnWriteArrayList<String>()
        val properties = CopyOnWriteArrayList<Pair<String, Any?>>()
        val commands = CopyOnWriteArrayList<List<String>>()
        val attachedSurfaces = CopyOnWriteArrayList<Any>()
        val detachSurfaceCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)
        val observedThreads = CopyOnWriteArrayList<String>()
        val propValues = Collections.synchronizedMap(mutableMapOf<String, Any?>())

        @Volatile var sink: NativeMpvEventSink? = null
        @Volatile private var bridgesActive = true
        private val stopStorm = AtomicBoolean(false)
        private var stormThread: Thread? = null

        private fun recordThread() {
            observedThreads += Thread.currentThread().name
        }

        override fun requestLogMessages(minLevel: String): Int {
            recordThread()
            requestedLogLevels += minLevel
            callOrder += "requestLogMessages:$minLevel"
            return 0
        }

        override fun setOptionString(name: String, value: String) {
            recordThread()
            options[name] = value
            callOrder += "setOptionString:$name"
        }

        override fun init() {
            recordThread()
            callOrder += "init"
            if (failInit) throw IllegalStateException("simulated native init failure")
        }

        override fun attachBridges(sink: NativeMpvEventSink) {
            recordThread()
            this.sink = sink
            if (startEventStorm) {
                stormThread = Thread({
                    var tick = 1
                    while (!stopStorm.get()) {
                        if (bridgesActive) {
                            sink.onFastTimePos(this, tick * 16L)
                            sink.onNativeProperty(this, "duration", 120.0)
                            if (tick % 4 == 0) {
                                sink.onNativeEvent(this, MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG)
                            }
                            if (tick % 5 == 0) {
                                sink.onNativeErrorLog(this, "ffmpeg", MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR, "transient")
                            }
                        }
                        tick++
                        Thread.yield()
                    }
                }, "fake-mpv-event-thread-$id").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        override fun deactivateBridges() {
            bridgesActive = false
        }

        override fun observeProperty(name: String, format: Int) {
            recordThread()
        }

        override fun attachSurface(surface: Any) {
            recordThread()
            attachedSurfaces += surface
        }

        override fun detachSurface() {
            recordThread()
            detachSurfaceCalls.incrementAndGet()
        }

        override fun destroy() {
            recordThread()
            onDestroyHook?.invoke()
            stopStorm.set(true)
            stormThread?.let { t ->
                t.join(5_000)
                if (t.isAlive) {
                    throw AssertionError("AB-BA deadlock in simulated pthread_join(event_thread)!")
                }
            }
            destroyCalls.incrementAndGet()
        }

        override fun command(args: Array<String>) {
            recordThread()
            commands += args.toList()
        }

        override fun setPropertyString(name: String, value: String) {
            recordThread()
            properties += name to value
            propValues[name] = value
        }

        override fun setPropertyBoolean(name: String, value: Boolean) {
            recordThread()
            properties += name to value
            propValues[name] = value
        }

        override fun setPropertyInt(name: String, value: Int) {
            recordThread()
            properties += name to value
            propValues[name] = value
        }

        override fun setPropertyDouble(name: String, value: Double) {
            recordThread()
            properties += name to value
            propValues[name] = value
        }

        override fun getPropertyString(name: String): String? = propValues[name] as? String
        override fun getPropertyInt(name: String): Int? = propValues[name] as? Int
        override fun getPropertyDouble(name: String): Double? =
            onPropertyReadHook?.invoke(name) ?: (propValues[name] as? Double)
        override fun getPropertyBoolean(name: String): Boolean? = propValues[name] as? Boolean

        fun emitEvent(eventId: Int) {
            if (bridgesActive) sink?.onNativeEvent(this, eventId)
        }

        fun emitEndFile(reason: Int, error: Int = 0) {
            if (bridgesActive) sink?.onNativeEndFile(this, reason, error)
        }

        fun emitProperty(name: String, value: Any?) {
            if (bridgesActive) sink?.onNativeProperty(this, name, value)
        }

        fun emitErrorLog(prefix: String, text: String, level: Int = MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
            if (bridgesActive) sink?.onNativeErrorLog(this, prefix, level, text)
        }
    }

    private fun createEngine(
        instances: CopyOnWriteArrayList<FakeNativeMpv>,
        constrained: Boolean = false,
        factoryOverride: ((Int) -> FakeNativeMpv)? = null,
    ): MpvPlayerEngine {
        val seq = AtomicInteger(0)
        return MpvPlayerEngine(
            platformInfo = platform(constrained),
            logger = null,
            androidContext = null,
            nativeFactory = NativeMpvFactory {
                val id = seq.incrementAndGet()
                val created = factoryOverride?.invoke(id) ?: FakeNativeMpv(id)
                instances += created
                created
            },
            ioDispatcher = Dispatchers.IO,
        )
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(5)
            }
        }
    }

    @Test
    fun `contract 1 - concurrent init and release with active native event storm has zero AB-BA deadlock`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()

        repeat(10) { round ->
            val engine = createEngine(instances) { id -> FakeNativeMpv(round * 10 + id, startEventStorm = true) }
            engine.init(PlayerConfig())
            engine.load("https://example.test/ep_$round.mkv")
            waitUntil { instances.size >= round + 1 }
            instances[round].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            engine.play()
            engine.pause()
            engine.releaseAndAwait()
        }

        assertEquals(10, instances.size)
        assertTrue(instances.all { it.destroyCalls.get() == 1 })
        assertTrue(instances.all { inst -> inst.observedThreads.all { it.startsWith("mpv-actor-") } })
    }

    @Test
    fun `contract 2 - early Surface preserved across Failed retry and static COMPAT_SW to DV5_TONEMAP profile switch`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances, constrained = true) { id ->
            // 1st init fails, 2nd succeeds (COMPAT_SW), 3rd succeeds (DV5_TONEMAP)
            FakeNativeMpv(id, failInit = (id == 1))
        }
        val surface1 = Any()

        // (a) Surface + size arrive while Idle before init()
        engine.attachSurfaceAny(surface1)
        engine.updateSurfaceSize(1920, 1080)
        assertTrue(engine.needsInit())

        // (b) 1st init fails -> phase=Failed, needsInit() stays true, SurfaceSlot preserves surface1 + size
        engine.init(PlayerConfig(cacheSize = 96), MpvLaunchProfile.COMPAT_SW)
        engine.state.first { it.status == PlaybackStatus.ERROR }
        assertTrue(engine.needsInit())
        assertFalse(engine.surfaceAttached.value)

        // Retry init() without re-calling attachSurface -> surface1 + 1920x1080 auto-attached on instance #2!
        engine.init(PlayerConfig(cacheSize = 96), MpvLaunchProfile.COMPAT_SW)
        engine.surfaceAttached.first { it }
        val compatMpv = instances[1]
        assertSame(surface1, compatMpv.attachedSurfaces.single())
        assertEquals("gpu", compatMpv.options["vo"])
        assertEquals("opengl", compatMpv.options["gpu-api"])
        assertEquals("bilinear", compatMpv.options["scale"])
        assertEquals("no", compatMpv.options["dither-depth"])
        assertEquals("no", compatMpv.options["deband"])
        assertEquals("24MiB", compatMpv.options["demuxer-max-bytes"]) // constrained 32-bit cap
        assertEquals("mediacodec", compatMpv.options["hwdec"])
        assertTrue(compatMpv.properties.any { it.first == "android-surface-size" && it.second == "1920x1080" })
        assertFalse(engine.needsInit())

        // (c) Static profile switch to DV5_TONEMAP cleanly detaches old surface before destroy & enables gpu-next
        engine.init(PlayerConfig(cacheSize = 96), MpvLaunchProfile.DV5_TONEMAP)
        waitUntil { instances.size == 3 }
        engine.surfaceAttached.first { it }
        assertEquals(1, compatMpv.detachSurfaceCalls.get())
        assertEquals(1, compatMpv.destroyCalls.get())
        val dv5Mpv = instances[2]
        assertEquals("gpu-next", dv5Mpv.options["vo"])
        assertEquals("opengl", dv5Mpv.options["gpu-api"])
        assertEquals("no", dv5Mpv.options["hwdec"])
        assertEquals("24MiB", dv5Mpv.options["demuxer-max-bytes"])
        assertSame(surface1, dv5Mpv.attachedSurfaces.single())

        engine.releaseAndAwait()
        assertEquals(1, dv5Mpv.detachSurfaceCalls.get())
        assertEquals(1, dv5Mpv.destroyCalls.get())
    }

    @Test
    fun `contract 3 - background surfaceDestroyed retains stale wid and foreground return waits for surfaceAttached`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        val surface1 = Any()
        val surface2 = Any()

        engine.attachSurfaceAny(surface1)
        engine.init(PlayerConfig(), MpvLaunchProfile.DV5_TONEMAP)
        engine.surfaceAttached.first { it }
        engine.load("https://example.test/dv5.mkv")
        val mpv = instances[0]
        waitUntil { mpv.commands.any { it.firstOrNull() == "loadfile" } }
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        mpv.emitProperty("pause", false)
        engine.state.first { it.status == PlaybackStatus.PLAYING }

        var intent = PlaybackIntent(
            loadId = 1L,
            foreground = true,
            surfaceAttached = engine.surfaceAttached.value,
            userWantPlay = true,
            resumeApplied = true,
        )
        assertEquals(PlaybackAction.NONE, reconcile(intent, engine.state.value))

        // Background: ON_STOP + surfaceDestroyed
        intent = intent.onForegroundChanged(false)
        assertEquals(PlaybackAction.PAUSE, reconcile(intent, engine.state.value))
        engine.pause()
        mpv.emitProperty("pause", true)
        engine.state.first { it.paused }

        engine.detachSurface()
        engine.surfaceAttached.first { !it }
        intent = intent.onSurfaceAttachedChanged(false)
        // RED LINE: background surfaceDestroyed MUST NOT call native detachSurface()!
        assertEquals(0, mpv.detachSurfaceCalls.get())

        // Foreground return BEFORE surfaceCreated -> MUST NOT play yet!
        intent = intent.onForegroundChanged(true)
        assertEquals(PlaybackAction.NONE, reconcile(intent, engine.state.value))

        // surfaceCreated attaches new wid -> surfaceAttached flips true -> reconcile emits PLAY!
        engine.attachSurfaceAny(surface2)
        engine.surfaceAttached.first { it }
        intent = intent.onSurfaceAttachedChanged(true)
        assertEquals(PlaybackAction.PLAY, reconcile(intent, engine.state.value))

        // Final engine release DOES call native detachSurface() once
        engine.releaseAndAwait()
        assertEquals(1, mpv.detachSurfaceCalls.get())
    }

    @Test
    fun `contract 4 - scaletempo2 is attached only when playback rate != 1x and cleared back at 1x`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]

        // Default 1.0x: no af filter set
        engine.setRate(1.0f)
        waitUntil { mpv.properties.any { it.first == "speed" && it.second == 1.0 } }
        assertFalse(mpv.properties.any { it.first == "af" })

        // Speed 1.5x: dynamically attaches scaletempo2
        engine.setRate(1.5f)
        waitUntil { mpv.properties.any { it.first == "speed" && it.second == 1.5 } }
        val afEnabled = mpv.properties.lastOrNull { it.first == "af" }?.second as? String
        assertNotNull(afEnabled)
        assertTrue(afEnabled.startsWith("scaletempo2="))

        // Back to 1.0x: detaches scaletempo2 to save 32-bit TV CPU
        engine.setRate(1.0f)
        waitUntil { mpv.properties.lastOrNull { it.first == "af" }?.second == "" }
        assertEquals("", mpv.propValues["af"])

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 5 - MpvLogBridge ERROR arrives on same unbounded FIFO nativeEvents before END_FILE and never misclassifies as EOF`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]

        // Repeat 30 times back-to-back to guarantee strict FIFO ordering between ErrorLog and END_FILE
        repeat(30) { i ->
            engine.load("https://example.test/forbidden_$i.mkv")
            waitUntil { mpv.commands.count { it.firstOrNull() == "loadfile" } == i + 1 }
            val expectedMsg = "HTTP 403 Forbidden #$i"
            mpv.emitErrorLog("ffmpeg", expectedMsg)
            mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR, MPVLib.MpvError.MPV_ERROR_LOADING_FAILED)

            val terminal = withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() }
            assertEquals(PlaybackStatus.ERROR, terminal)
            assertFalse(engine.state.value.eof, "Load error must NEVER be misclassified as EOF (round=$i)")
            assertEquals("ffmpeg: $expectedMsg", engine.state.value.error)
        }

        // Normal playback followed by END_FILE without error -> ENDED / eof=true
        engine.load("https://example.test/good.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/good.mkv", "replace") }
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertEquals(PlaybackStatus.READY, withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() })
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF, 0)
        engine.state.first { it.status == PlaybackStatus.ENDED && it.eof }
        assertNull(engine.state.value.error)

        // beginSourceSwitch absorbs aborted old source error+END_FILE while surfacing new source error
        engine.load("https://example.test/active.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/active.mkv", "replace") }
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertEquals(PlaybackStatus.READY, withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() })

        engine.beginSourceSwitch()
        mpv.emitErrorLog("ffmpeg", "Connection reset by abort")
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP, 0)
        engine.load("https://example.test/next_fail.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/next_fail.mkv", "replace") }
        mpv.emitErrorLog("ffmpeg", "HTTP 404 Not Found")
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR, MPVLib.MpvError.MPV_ERROR_LOADING_FAILED)
        assertEquals(PlaybackStatus.ERROR, withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() })
        assertEquals("ffmpeg: HTTP 404 Not Found", engine.state.value.error)

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 6 - strict FIFO command ordering and safe readLiveStats timeout when actor is busy`() = runBlocking {
        val blockRead = CountDownLatch(1)
        val readEntered = CountDownLatch(1)
        val shouldBlock = AtomicBoolean(false)
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances) { id ->
            FakeNativeMpv(
                id = id,
                onPropertyReadHook = { name ->
                    if (name == "estimated-vf-fps" && shouldBlock.get()) {
                        readEntered.countDown()
                        blockRead.await(5, TimeUnit.SECONDS)
                        23.976
                    } else if (name == "estimated-vf-fps") {
                        23.976
                    } else {
                        null
                    }
                },
            )
        }
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]

        val total = 100
        val handoff = CountDownLatch(1)
        val ioCaller = Thread({
            handoff.await(5, TimeUnit.SECONDS)
            for (i in 50 until total) {
                engine.setVolume(i)
                if (i % 2 == 0) engine.play() else engine.pause()
            }
        }, "io-caller")
        ioCaller.start()
        for (i in 0 until 50) {
            engine.setVolume(i)
            if (i % 2 == 0) engine.play() else engine.pause()
        }
        handoff.countDown()
        ioCaller.join(5_000)

        waitUntil { mpv.properties.count { it.first == "volume" } == total }
        val observed = mpv.properties.filter { it.first == "volume" }.map { (it.second as Double).toInt() }
        assertEquals((0 until total).toList(), observed)
        assertEquals(true, mpv.properties.last { it.first == "pause" }.second)

        // Fast readLiveStats succeeds
        val stats = engine.readLiveStats()
        assertEquals(23.976, stats.fps)

        // When Actor is busy on a slow read, concurrent readLiveStats times out cleanly with empty snapshot
        shouldBlock.set(true)
        val slowJob = async(Dispatchers.IO) { engine.readLiveStats(timeoutMs = 5_000L) }
        assertTrue(readEntered.await(5, TimeUnit.SECONDS))
        val timedOut = engine.readLiveStats(timeoutMs = 40L)
        assertNull(timedOut.fps)
        blockRead.countDown()
        assertEquals(23.976, slowJob.await().fps)

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 7 - SwitchablePlaybackEngine lazily creates engines and enforces strict Surface detach-before-release and generation bump`() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val media3Created = AtomicInteger(0)
        val mpvCreated = AtomicInteger(0)

        fun fakeEngine(kind: PlaybackEngineKind): PlaybackEngine = object : PlaybackEngine {
            override val engineKind = kind
            override val kernelName = kind.displayName
            override val state: StateFlow<PlayerState> = MutableStateFlow(PlayerState())
            override val position: StateFlow<Long> = MutableStateFlow(0L)
            override val mediaInfo: StateFlow<MediaInfo?> = MutableStateFlow(null)
            override val tracks: StateFlow<TrackList> = MutableStateFlow(TrackList())
            override val chapters: StateFlow<List<ChapterInfo>> = MutableStateFlow(emptyList())
            override val surfaceAttached: StateFlow<Boolean> = MutableStateFlow(false)
            override val userMessages: SharedFlow<String> = MutableSharedFlow()
            override val frameClockAnchor: StateFlow<FrameClockAnchor?> = MutableStateFlow(null)
            private var inited = false
            override fun needsInit() = !inited
            override fun init(config: PlayerConfig) { inited = true; events += "$kind:init" }
            override fun applyRuntimeConfig(config: PlayerConfig) { events += "$kind:applyConfig" }
            override fun attachSurface(surface: Surface) { events += "$kind:attach" }
            override fun updateSurfaceSize(width: Int, height: Int) = Unit
            override fun detachSurface() { events += "$kind:detach" }
            override suspend fun beginSourceSwitch() = Unit
            override fun releaseAsync(): Deferred<Unit> {
                events += "$kind:release"
                return CompletableDeferred(Unit)
            }
            override fun close() = Unit
            override fun load(source: PlaybackMediaSource) = Unit
            override suspend fun awaitCurrentLoadTerminal() = PlaybackStatus.READY
            override suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean) = true
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long, exact: Boolean) = Unit
            override fun setVolume(volume: Int) = Unit
            override fun setMuted(muted: Boolean) = Unit
            override fun setRate(rate: Float) = Unit
            override fun forceError(message: String) = Unit
            override fun setAudioTrack(id: Int) = Unit
            override fun setSubtitleTrack(id: Int) = Unit
            override fun setVideoTrack(id: Int) = Unit
            override fun addExternalSubtitle(
                source: ExternalSubtitleSource,
                selectImmediately: Boolean,
                silent: Boolean,
            ) = Unit
            override fun applySubtitleStyle(style: SubtitleStyleConfig) = Unit
            override fun setSubtitleDelayMs(delayMs: Long) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setVideoAspectMode(mode: VideoAspectMode) = Unit
            override fun setVideoZoom(zoomFactor: Float) = Unit
            override suspend fun readLiveStats() = LivePlaybackStats()
        }

        val switchable = SwitchablePlaybackEngine(
            createMedia3 = { media3Created.incrementAndGet(); fakeEngine(PlaybackEngineKind.MEDIA3) },
            createMpv = { mpvCreated.incrementAndGet(); fakeEngine(PlaybackEngineKind.MPV) },
            relayDispatcher = Dispatchers.Unconfined,
        )

        // Initially zero engines instantiated
        assertEquals(0, media3Created.get())
        assertEquals(0, mpvCreated.get())
        assertEquals(0L, switchable.engineGeneration.value)

        // Ensure Media3 -> MPV still never created (0 libmpv overhead for 95% plays!)
        switchable.ensureEngine(PlaybackEngineKind.MEDIA3, PlayerConfig())
        assertEquals(1, media3Created.get())
        assertEquals(0, mpvCreated.get())
        assertEquals(PlaybackEngineKind.MEDIA3, switchable.activeEngineKind.value)
        assertEquals(0L, switchable.engineGeneration.value)

        // Switching to MPV strictly detaches & releases Media3 BEFORE creating MPV, and bumps engineGeneration!
        switchable.ensureEngine(PlaybackEngineKind.MPV, PlayerConfig(), MpvLaunchProfile.DV5_TONEMAP)
        assertEquals(1, mpvCreated.get())
        assertEquals(PlaybackEngineKind.MPV, switchable.activeEngineKind.value)
        assertEquals(1L, switchable.engineGeneration.value)
        assertEquals(
            listOf("MEDIA3:init", "MEDIA3:detach", "MEDIA3:release", "MPV:init"),
            events.toList(),
        )

        switchable.releaseAndAwait()
        assertEquals("MPV:release", events.last())
    }

    @Test
    fun `contract 8 - CR-017 requestLogMessages runs before setOptionString and init, validates whitelist, and hot-toggles`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)

        // Default enableLogs=false -> requestLogMessages("no") MUST be the very first native call
        engine.init(PlayerConfig(enableLogs = false, logLevel = "v"), MpvLaunchProfile.COMPAT_SW)
        waitUntil { instances.size == 1 && instances[0].callOrder.contains("init") }
        val mpv = instances[0]

        val reqIdx = mpv.callOrder.indexOf("requestLogMessages:no")
        val firstOptIdx = mpv.callOrder.indexOfFirst { it.startsWith("setOptionString:") }
        val initIdx = mpv.callOrder.indexOf("init")
        assertTrue(reqIdx == 0, "requestLogMessages('no') must run BEFORE setOptionString and init, got ${mpv.callOrder.take(5)}")
        assertTrue(firstOptIdx > reqIdx && initIdx > firstOptIdx)
        // Verify removed invalid mpv 0.42 options are absent
        assertFalse(mpv.options.containsKey("log-level"))
        assertFalse(mpv.options.containsKey("demuxer-seekable-cache-min"))

        // Runtime toggle enableLogs=true with invalid level -> safely normalized to "info"
        engine.applyRuntimeConfig(PlayerConfig(enableLogs = true, logLevel = "bogus_level"))
        waitUntil { mpv.requestedLogLevels.size == 2 }
        assertEquals("info", mpv.requestedLogLevels[1])

        // Runtime toggle to valid "warn" and back to disabled "no"
        engine.applyRuntimeConfig(PlayerConfig(enableLogs = true, logLevel = "warn"))
        waitUntil { mpv.requestedLogLevels.size == 3 }
        assertEquals("warn", mpv.requestedLogLevels[2])

        engine.applyRuntimeConfig(PlayerConfig(enableLogs = false, logLevel = "warn"))
        waitUntil { mpv.requestedLogLevels.size == 4 }
        assertEquals("no", mpv.requestedLogLevels[3])

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 9 - libmpv 1_1_0 eventEndFile state machine handles REDIRECT, STOP, ERROR and EOF accurately`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)

        engine.init(PlayerConfig(enableLogs = false), MpvLaunchProfile.COMPAT_SW)
        waitUntil { instances.size == 1 && instances[0].callOrder.contains("init") }
        val mpv = instances[0]

        // (a) REDIRECT during load must NOT decrement nativeFileSlots or emit ERROR/ENDED
        engine.load("http://127.0.0.1/tok/main_1.mkv")
        waitUntil { mpv.commands.any { it.firstOrNull() == "loadfile" } }
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_REDIRECT, 0)
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertEquals(PlaybackStatus.READY, engine.awaitCurrentLoadTerminal())

        // (b) Replacing file absorbs old STOP event cleanly without publishing ERROR/ENDED
        engine.load("http://127.0.0.1/tok/main_2.mkv")
        waitUntil { mpv.commands.count { it.firstOrNull() == "loadfile" } == 2 }
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP, 0)
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertEquals(PlaybackStatus.READY, engine.awaitCurrentLoadTerminal())

        // (c) Normal playback EOF transitions to ENDED
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF, 0)
        engine.state.first { it.status == PlaybackStatus.ENDED && it.eof }

        // (d) Structured ERROR with enableLogs=false (no error log text) publishes clear error via MpvError code
        engine.load("http://127.0.0.1/tok/broken.mkv")
        waitUntil { mpv.commands.count { it.firstOrNull() == "loadfile" } == 3 }
        mpv.emitEndFile(
            MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR,
            MPVLib.MpvError.MPV_ERROR_UNSUPPORTED,
        )
        assertEquals(PlaybackStatus.ERROR, engine.awaitCurrentLoadTerminal())
        assertEquals("Current media format is not supported", engine.state.value.error)

        // (e) Unexpected STOP while awaitingFileLoad unblocks startPlaybackAt() cleanly instead of hanging
        engine.load("http://127.0.0.1/tok/aborted.mkv")
        waitUntil { mpv.commands.count { it.firstOrNull() == "loadfile" } == 4 }
        val startDeferred = async { engine.startPlaybackAt(0L, autoUnpause = true) }
        delay(50)
        mpv.emitEndFile(MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP, 0)
        assertFalse(withTimeout(3_000) { startDeferred.await() })

        engine.releaseAndAwait()
    }
}
