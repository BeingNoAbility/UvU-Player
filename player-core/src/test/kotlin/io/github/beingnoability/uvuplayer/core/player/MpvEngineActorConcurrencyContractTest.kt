package io.github.beingnoability.uvuplayer.core.player

import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import io.github.beingnoability.uvuplayer.ui.player.PlaybackAction
import io.github.beingnoability.uvuplayer.ui.player.PlaybackIntent
import io.github.beingnoability.uvuplayer.ui.player.reconcile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
 * Phase 3 黑盒并发契约测试套件（覆盖契约 ①–⑥ 与截图/短超时读属性）。
 * 全部通过真实后台线程与 [MpvPlayerEngine] 公共外观验证，不依赖 JNI libmpv.so。
 */
class MpvEngineActorConcurrencyContractTest {

    private val hdrPlatform = object : PlatformInfo {
        override val supportsHdr: Boolean = true
    }

    private class FakeDetachedFdAccess(
        private val onOpen: (url: String) -> Int = { 42 },
    ) : MpvDetachedFdAccess {
        val openedUrls = CopyOnWriteArrayList<String>()
        val openThreadNames = CopyOnWriteArrayList<String>()
        val closedFds = CopyOnWriteArrayList<Int>()

        override fun openReadOnly(contentUrl: String): Int {
            openedUrls += contentUrl
            openThreadNames += Thread.currentThread().name
            return onOpen(contentUrl)
        }

        override fun close(fd: Int) {
            closedFds += fd
        }
    }

    private class FakeNativeMpv(
        val id: Int,
        private val failInit: Boolean = false,
        private val startEventStorm: Boolean = false,
        private val onDestroyHook: (() -> Unit)? = null,
        private val onPropertyReadHook: ((String) -> Double?)? = null,
    ) : NativeMpv {
        val options = linkedMapOf<String, String>()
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

        override fun setOptionString(name: String, value: String) {
            recordThread()
            options[name] = value
        }

        override fun init() {
            recordThread()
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

        fun emitProperty(name: String, value: Any?) {
            if (bridgesActive) sink?.onNativeProperty(this, name, value)
        }

        fun emitTimePos(posMs: Long) {
            if (bridgesActive) sink?.onFastTimePos(this, posMs)
        }

        fun emitErrorLog(prefix: String, text: String, level: Int = MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
            if (bridgesActive) sink?.onNativeErrorLog(this, prefix, level, text)
        }
    }

    private fun createEngine(
        instances: CopyOnWriteArrayList<FakeNativeMpv>,
        fdAccess: MpvDetachedFdAccess = FakeDetachedFdAccess(),
        remoteFdAccess: MpvRemoteFdAccess? = null,
        factoryOverride: ((Int) -> FakeNativeMpv)? = null,
    ): MpvPlayerEngine {
        val seq = AtomicInteger(0)
        return MpvPlayerEngine(
            platformInfo = hdrPlatform,
            logger = null,
            remoteFdAccess = remoteFdAccess,
            nativeFactory = NativeMpvFactory {
                val id = seq.incrementAndGet()
                val created = factoryOverride?.invoke(id) ?: FakeNativeMpv(id)
                instances += created
                created
            },
            fdAccess = fdAccess,
            caBundleProvider = { "/fake/ca.pem" },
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
    fun `contract 1 - concurrent init and destroy with active native event storm has zero AB-BA deadlock`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances) { id -> FakeNativeMpv(id, startEventStorm = true) }

        repeat(15) { round ->
            engine.init(PlayerConfig())
            engine.load("https://example.test/ep_$round.mkv")
            waitUntil { instances.size >= round + 1 }
            instances[round].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
            engine.play()
            engine.pause()
            engine.destroyAndAwait()
        }

        engine.releaseAndAwait()
        assertEquals(15, instances.size)
        assertTrue(instances.all { it.destroyCalls.get() == 1 })
        assertTrue(instances.all { inst -> inst.observedThreads.all { it.startsWith("mpv-actor-") } })
    }

    @Test
    fun `contract 2 - early Surface during Idle, Failed retry, and HDR Reinit is preserved in SurfaceSlot and auto-attached`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances) { id ->
            // 1st init fails, 2nd succeeds (OpenGL), 3rd succeeds (Vulkan HDR Reinit)
            FakeNativeMpv(id, failInit = (id == 1))
        }
        val surface1 = Any()
        val surface2 = Any()

        // (a) Surface + size arrive while Idle before init()
        engine.attachSurfaceAny(surface1)
        engine.updateSurfaceSize(1920, 1080)
        assertTrue(engine.needsInit())

        // (b) 1st init fails -> phase=Failed, needsInit() stays true, SurfaceSlot preserves surface1 + size
        engine.init(PlayerConfig())
        engine.state.first { it.status == PlaybackStatus.ERROR }
        assertEquals("mpv init failed", engine.state.value.error)
        assertTrue(engine.needsInit())
        assertFalse(engine.surfaceAttached.value)

        // Retry init() without re-calling attachSurface -> surface1 + 1920x1080 auto-attached on instance #2!
        engine.init(PlayerConfig())
        engine.surfaceAttached.first { it }
        val openglMpv = instances[1]
        assertSame(surface1, openglMpv.attachedSurfaces.single())
        assertTrue(openglMpv.properties.any { it.first == "android-surface-size" && it.second == "1920x1080" })
        assertFalse(engine.needsInit())

        // (c) Trigger HDR Reinit on non-FD URL, then verify same surface1 + size re-applied;
        //     also test new surface2 arriving while SMB HDR Reinit is mid-IO!
        engine.close()

        val reinitGate = CountDownLatch(1)
        val reinitOpened = CountDownLatch(1)
        val fdCount = AtomicInteger(100)
        val fdAccess = FakeDetachedFdAccess {
            val fd = fdCount.incrementAndGet()
            if (fd == 102) {
                reinitOpened.countDown()
                reinitGate.await(5, TimeUnit.SECONDS)
            }
            fd
        }
        val instances2 = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine2 = createEngine(instances2, fdAccess = fdAccess)
        engine2.attachSurfaceAny(surface1)
        engine2.updateSurfaceSize(1920, 1080)
        engine2.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine2.surfaceAttached.first { it }

        engine2.load("smbfd://nas/hdr_movie.mkv")
        val gl = instances2[0]
        waitUntil { gl.commands.any { it.firstOrNull() == "loadfile" } }
        gl.propValues["video-params/gamma"] = "pq"
        gl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        assertTrue(reinitOpened.await(5, TimeUnit.SECONDS), "HDR Reinit should reopen SMB FD on IO")
        // New surface2 + new size arrive mid-reinit while phase is waiting on IO
        engine2.attachSurfaceAny(surface2)
        engine2.updateSurfaceSize(2400, 1080)
        reinitGate.countDown()

        waitUntil { instances2.size == 2 }
        engine2.surfaceAttached.first { it }
        val vk = instances2[1]
        assertEquals("vulkan", vk.options["gpu-api"])
        assertSame(surface2, vk.attachedSurfaces.single())
        assertTrue(vk.properties.any { it.first == "android-surface-size" && it.second == "2400x1080" })

        engine2.releaseAndAwait()
    }

    @Test
    fun `contract 3 - background surfaceDestroyed retains stale wid and foreground return waits for surfaceAttached`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        val surface1 = Any()
        val surface2 = Any()

        engine.attachSurfaceAny(surface1)
        engine.init(PlayerConfig())
        engine.surfaceAttached.first { it }
        engine.load("https://example.test/video.mkv")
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
        // RED LINE #1: background surfaceDestroyed MUST NOT call native detachSurface()!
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
    fun `contract 4 - HDR Reinit reopens SMB fd on IO outside Actor, restores tracks and unconfirmedSeekMs, suppresses premature unpause, and fences stale fds`() = runBlocking {
        val reinitIoStarted = CountDownLatch(1)
        val allowReinitIoFinish = CountDownLatch(1)
        val fdSeq = AtomicInteger(100)
        val fdAccess = FakeDetachedFdAccess {
            val fd = fdSeq.incrementAndGet()
            if (fd == 102) {
                reinitIoStarted.countDown()
                allowReinitIoFinish.await(5, TimeUnit.SECONDS)
            }
            fd
        }
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances, fdAccess = fdAccess)
        val surface = Any()

        engine.attachSurfaceAny(surface)
        engine.updateSurfaceSize(1920, 1080)
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO, hwdec = "mediacodec"))
        engine.surfaceAttached.first { it }

        engine.load("smbfd://nas/ep01_hdr.mkv")
        val gl = instances[0]
        waitUntil { gl.commands.any { it == listOf("loadfile", "fdclose://101", "replace") } }
        assertTrue(fdAccess.openThreadNames.all { !it.startsWith("mpv-actor-") })

        // Select external sub, audio, subtitle and trigger an unconfirmed seek before HDR triggers
        gl.propValues["track-list/count"] = 2
        gl.propValues["track-list/0/type"] = "audio"
        gl.propValues["track-list/0/id"] = 2
        gl.propValues["track-list/0/title"] = "Japanese"
        gl.propValues["track-list/0/lang"] = "jpn"
        gl.propValues["track-list/1/type"] = "sub"
        gl.propValues["track-list/1/id"] = 3
        gl.propValues["track-list/1/title"] = "CHS"
        gl.propValues["track-list/1/lang"] = "chi"
        gl.propValues["track-list/1/external"] = true
        gl.emitProperty("track-list/count", 2L)
        engine.tracks.first { it.audio.isNotEmpty() && it.subtitle.isNotEmpty() }

        engine.addExternalSubtitle("/cache/play_session_1/sub_auto_0.ass", "CHS")
        engine.setAudioTrack(2)
        engine.setSubtitleTrack(3)
        waitUntil {
            gl.properties.any { it.first == "aid" && it.second == 2 } &&
                gl.properties.any { it.first == "sid" && it.second == 3 }
        }

        // Start HDR Reinit on FILE_LOADED with gamma=pq
        gl.propValues["video-params/gamma"] = "pq"
        gl.propValues["video-params/primaries"] = "bt.2020"
        gl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        assertTrue(reinitIoStarted.await(5, TimeUnit.SECONDS))
        // Verify openReadOnly ran on IO thread OUTSIDE mpv-actor!
        assertEquals(2, fdAccess.openThreadNames.size)
        assertTrue(fdAccess.openThreadNames.all { !it.startsWith("mpv-actor-") })

        // While IO openReadOnly is blocked, Actor must STILL stay responsive AND accept startPlaybackAt!
        val startDeferred = async { engine.startPlaybackAt(42_000L, autoUnpause = false) }
        engine.updateSurfaceSize(2560, 1440) // Actor handles this without blocking on IO!
        delay(30)
        assertFalse(startDeferred.isCompleted, "startPlaybackAt must suspend cleanly across HDR Reinit")

        // Release IO reopen -> Vulkan instance #2 builds and loads fdclose://102
        allowReinitIoFinish.countDown()
        waitUntil { instances.size == 2 && instances[1].commands.any { it == listOf("loadfile", "fdclose://102", "replace") } }
        val vk = instances[1]
        assertEquals("vulkan", vk.options["gpu-api"])
        assertEquals("rgba16f", vk.options["fbo-format"])
        assertEquals("mediacodec-copy", vk.options["hwdec"])

        // Shifted track IDs on Vulkan instance (audio 2->10, sub 3->20)
        vk.propValues["track-list/count"] = 2
        vk.propValues["track-list/0/type"] = "audio"
        vk.propValues["track-list/0/id"] = 10
        vk.propValues["track-list/0/title"] = "Japanese"
        vk.propValues["track-list/0/lang"] = "jpn"
        vk.propValues["track-list/1/type"] = "sub"
        vk.propValues["track-list/1/id"] = 20
        vk.propValues["track-list/1/title"] = "CHS"
        vk.propValues["track-list/1/lang"] = "chi"
        vk.propValues["track-list/1/external"] = true

        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertTrue(startDeferred.await())

        // Verify: tracks & external subs restored, seek 42.0 issued, NO premature pause=false!
        assertTrue(vk.commands.any { it == listOf("sub-add", "/cache/play_session_1/sub_auto_0.ass", "cached", "CHS") })
        assertTrue(vk.properties.any { it.first == "aid" && it.second == 10 })
        assertTrue(vk.properties.any { it.first == "sid" && it.second == 20 })
        assertTrue(vk.commands.any { it == listOf("seek", "42.0", "absolute") })
        assertFalse(vk.properties.any { it.first == "pause" && it.second == false })
        assertTrue(vk.properties.any { it.first == "android-surface-size" && it.second == "2560x1440" })

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 4b - stale HDR Reinit FD is closed immediately on new loadId or engine release and abortActive runs before destroy`() = runBlocking {
        val reinitIoStarted = CountDownLatch(1)
        val allowReinitIoFinish = CountDownLatch(1)
        val fdSeq = AtomicInteger(200)
        val fdAccess = FakeDetachedFdAccess {
            val fd = fdSeq.incrementAndGet()
            if (fd == 202) {
                reinitIoStarted.countDown()
                allowReinitIoFinish.await(5, TimeUnit.SECONDS)
            }
            fd
        }
        val events = CopyOnWriteArrayList<String>()
        val remoteFd = object : MpvRemoteFdAccess {
            override fun openReadOnly(url: String): Int? = null
            override fun abortActive() {
                events += "abortActive"
            }
        }
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances, fdAccess = fdAccess, remoteFdAccess = remoteFd) { id ->
            FakeNativeMpv(id, onDestroyHook = { events += "destroy-$id" })
        }

        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("smbfd://nas/hdr1.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it == listOf("loadfile", "fdclose://201", "replace") } }

        // Trigger HDR Reinit
        instances[0].propValues["video-params/gamma"] = "pq"
        instances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertTrue(reinitIoStarted.await(5, TimeUnit.SECONDS))

        // Switch to new episode (bumps loadId!) BEFORE reinit IO finishes
        engine.load("https://example.test/ep2_sdr.mkv")
        waitUntil { instances.size == 2 && instances[1].commands.any { it == listOf("loadfile", "https://example.test/ep2_sdr.mkv", "replace") } }

        // Now late fd 202 arrives -> fence MUST immediately close fd 202!
        allowReinitIoFinish.countDown()
        waitUntil { 202 in fdAccess.closedFds }
        assertTrue(202 in fdAccess.closedFds)

        // Release engine -> abortActive MUST run before final destroy!
        events.clear()
        engine.releaseAndAwait()
        val abortIdx = events.indexOf("abortActive")
        val destroyIdx = events.indexOf("destroy-2")
        assertTrue(abortIdx >= 0 && destroyIdx > abortIdx, "abortActive must run before destroy: $events")
    }

    @Test
    fun `contract 4d - external subtitle added during HDR Vulkan reinit awaitingFileLoad window is deferred until Vulkan FILE_LOADED`() = runBlocking {
        val fdSeq = AtomicInteger(300)
        val fdAccess = FakeDetachedFdAccess { fdSeq.incrementAndGet() }
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances, fdAccess = fdAccess)

        engine.attachSurfaceAny(Any())
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO, hwdec = "mediacodec"))
        engine.surfaceAttached.first { it }

        engine.load("smbfd://nas/Gate2HDR - 01.mp4")
        val gl = instances[0]
        waitUntil { gl.commands.any { it == listOf("loadfile", "fdclose://301", "replace") } }

        // OpenGL FILE_LOADED triggers immediate HDR Vulkan reinit before sibling subtitle finishes downloading
        gl.propValues["video-params/gamma"] = "pq"
        gl.propValues["video-params/primaries"] = "bt.2020"
        gl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        // Wait until Vulkan mpv instance #2 has dispatched loadfile (phase=Ready, awaitingFileLoad=true)
        waitUntil { instances.size == 2 && instances[1].commands.any { it == listOf("loadfile", "fdclose://302", "replace") } }
        val vk = instances[1]

        // Now sibling subtitle download finishes while Vulkan mpv is still awaitingFileLoad=true!
        engine.addExternalSubtitle("/cache/play_session_hdr/sub_auto_0.srt", "Gate2HDR - 01.sc")
        engine.addExternalSubtitle("/cache/play_session_hdr/sub_auto_0.srt", "Gate2HDR - 01.sc") // duplicate ignored
        // Drain actor queue via a quick sync action
        engine.updateSurfaceSize(1280, 720)
        waitUntil { vk.properties.any { it.first == "android-surface-size" && it.second == "1280x720" } }

        // MUST NOT have fired sub-add prematurely into unloaded Vulkan mpv before FILE_LOADED
        assertFalse(
            vk.commands.any { it.firstOrNull() == "sub-add" },
            "sub-add must be deferred until Vulkan FILE_LOADED when awaitingFileLoad=true",
        )

        // Once Vulkan FILE_LOADED arrives, deferred external subtitle MUST be replayed exactly once!
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { vk.commands.any { it == listOf("sub-add", "/cache/play_session_hdr/sub_auto_0.srt", "cached", "Gate2HDR - 01.sc") } }
        assertEquals(
            1,
            vk.commands.count { it.firstOrNull() == "sub-add" },
            "Deferred external subtitle must replay exactly once on Vulkan FILE_LOADED",
        )

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 5 - MpvLogBridge ERROR arrives on same unbounded FIFO nativeEvents before END_FILE and never misclassifies as EOF`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]

        // Repeat 50 times back-to-back to guarantee strict FIFO ordering between ErrorLog and END_FILE
        repeat(50) { i ->
            engine.load("https://example.test/forbidden_$i.mkv")
            waitUntil { mpv.commands.count { it.firstOrNull() == "loadfile" } == i + 1 }
            val expectedMsg = "HTTP 403 Forbidden #$i"
            mpv.emitErrorLog("ffmpeg", expectedMsg)
            mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_END_FILE)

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
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        engine.state.first { it.status == PlaybackStatus.ENDED && it.eof }
        assertNull(engine.state.value.error)

        // beginSourceSwitch absorbs aborted old source error+END_FILE while surfacing new source error
        engine.load("https://example.test/active.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/active.mkv", "replace") }
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertEquals(PlaybackStatus.READY, withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() })

        engine.beginSourceSwitch()
        mpv.emitErrorLog("ffmpeg", "Connection reset by abort")
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        engine.load("https://example.test/next_fail.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/next_fail.mkv", "replace") }
        mpv.emitErrorLog("ffmpeg", "HTTP 404 Not Found")
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_END_FILE)
        assertEquals(PlaybackStatus.ERROR, withTimeout(3_000L) { engine.awaitCurrentLoadTerminal() })
        assertEquals("ffmpeg: HTTP 404 Not Found", engine.state.value.error)

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 6 - strict FIFO command ordering across Main and IO callers with zero queue jumping`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances)
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]

        val total = 200
        // Deterministic alternating enqueue on current thread + IO thread barrier
        val expectedSeq = (0 until total).map { it.toString() }
        val handoff = CountDownLatch(1)
        val ioCaller = Thread({
            handoff.await(5, TimeUnit.SECONDS)
            for (i in 100 until total) {
                engine.setPropertyString("fifo-seq", i.toString())
                if (i % 2 == 0) engine.play() else engine.pause()
            }
        }, "io-caller")
        ioCaller.start()

        for (i in 0 until 100) {
            engine.setPropertyString("fifo-seq", i.toString())
            if (i % 2 == 0) engine.play() else engine.pause()
        }
        handoff.countDown()
        ioCaller.join(5_000)

        waitUntil { mpv.properties.count { it.first == "fifo-seq" } == total }
        val observed = mpv.properties.filter { it.first == "fifo-seq" }.map { it.second as String }
        assertEquals(expectedSeq, observed, "Actor commands must preserve strict FIFO with zero tryLock queue jumping")
        // Verify pause/play order matches exact last command (199 is odd -> pause=true)
        val lastPause = mpv.properties.last { it.first == "pause" }.second as Boolean
        assertTrue(lastPause)

        engine.releaseAndAwait()
    }

    @Test
    fun `screenshot prepare suspends and restore is fire-and-forget while getPropertyDouble times out safely when busy`() = runBlocking {
        val blockRead = CountDownLatch(1)
        val readEntered = CountDownLatch(1)
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances) { id ->
            FakeNativeMpv(
                id = id,
                onPropertyReadHook = { name ->
                    if (name == "slow-prop") {
                        readEntered.countDown()
                        blockRead.await(5, TimeUnit.SECONDS)
                        99.0
                    } else if (name == "video-bitrate") {
                        4_500_000.0
                    } else {
                        null
                    }
                },
            )
        }
        engine.init(PlayerConfig())
        waitUntil { instances.isNotEmpty() }
        val mpv = instances[0]
        mpv.propValues["sub-visibility"] = true
        mpv.propValues["osd-level"] = 2

        val snap = engine.prepareCleanVideoScreenshot()
        assertNotNull(snap)
        assertEquals(true, snap.subtitleVisible)
        assertEquals(2, snap.osdLevel)
        assertEquals(false, mpv.propValues["sub-visibility"])
        assertEquals(0, mpv.propValues["osd-level"])

        engine.restoreAfterCleanVideoScreenshot(snap)
        waitUntil { mpv.propValues["sub-visibility"] == true && mpv.propValues["osd-level"] == 2 }

        // Fast property read succeeds
        assertEquals(4_500_000.0, engine.getPropertyDouble("video-bitrate", timeoutMs = 1_000L))

        // When Actor is busy on a slow call, short try-read returns null cleanly without hanging
        val busyJob = async(Dispatchers.IO) { engine.getPropertyDouble("slow-prop", timeoutMs = 5_000L) }
        assertTrue(readEntered.await(5, TimeUnit.SECONDS))
        assertNull(engine.getPropertyDouble("video-bitrate", timeoutMs = 40L))
        blockRead.countDown()
        assertEquals(99.0, busyJob.await())

        engine.releaseAndAwait()
    }

    @Test
    fun `contract 4c - user pause during HDR Reinit overrides previous playing state on Vulkan FILE_LOADED`() = runBlocking {
        val reinitIoStarted = CountDownLatch(1)
        val allowReinitIoFinish = CountDownLatch(1)
        val fdSeq = AtomicInteger(300)
        val fdAccess = FakeDetachedFdAccess {
            val fd = fdSeq.incrementAndGet()
            if (fd == 302) {
                reinitIoStarted.countDown()
                allowReinitIoFinish.await(5, TimeUnit.SECONDS)
            }
            fd
        }
        val instances = CopyOnWriteArrayList<FakeNativeMpv>()
        val engine = createEngine(instances, fdAccess = fdAccess)

        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("smbfd://nas/hdr_pause_test.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it == listOf("loadfile", "fdclose://301", "replace") } }
        val gl = instances[0]
        gl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        gl.emitProperty("pause", false)
        engine.state.first { it.status == PlaybackStatus.PLAYING && !it.paused }

        // Mid-playback VIDEO_RECONFIG detects HDR -> triggers HDR Reinit while playing at 30s
        gl.emitTimePos(30_000L)
        gl.propValues["video-params/gamma"] = "pq"
        gl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG)

        assertTrue(reinitIoStarted.await(5, TimeUnit.SECONDS))
        // User explicitly pauses DURING HDR Reinit IO window
        engine.pause()
        allowReinitIoFinish.countDown()

        waitUntil { instances.size == 2 }
        val vk = instances[1]
        waitUntil { vk.commands.any { it == listOf("loadfile", "fdclose://302", "replace") } }
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        waitUntil { vk.commands.any { it == listOf("seek", "30.0", "absolute") } }
        val lastPause = vk.properties.lastOrNull { it.first == "pause" }?.second as? Boolean
        assertEquals(true, lastPause, "User pause during HDR Reinit must override previous playing state")

        engine.releaseAndAwait()
    }
}
