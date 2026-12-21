package io.github.beingnoability.uvuplayer.core.player

import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MpvVulkanFallbackAndDv5ContractTest {

    private val hdrPlatform = object : PlatformInfo {
        override val supportsHdr: Boolean = true
    }

    private class FakeFdAccess : MpvDetachedFdAccess {
        private val seq = AtomicInteger(500)
        val opened = CopyOnWriteArrayList<String>()
        val closed = CopyOnWriteArrayList<Int>()
        override fun openReadOnly(contentUrl: String): Int {
            opened += contentUrl
            return seq.incrementAndGet()
        }
        override fun close(fd: Int) {
            closed += fd
        }
    }

    private class FakeMpv(
        val id: Int,
        private val failInitOnVulkan: Boolean = false,
        private val failLoadOnVulkan: Boolean = false,
    ) : NativeMpv {
        val options = linkedMapOf<String, String>()
        val properties = CopyOnWriteArrayList<Pair<String, Any?>>()
        val commands = CopyOnWriteArrayList<List<String>>()
        val propValues = Collections.synchronizedMap(mutableMapOf<String, Any?>())
        @Volatile var sink: NativeMpvEventSink? = null
        @Volatile private var active = true

        override fun setOptionString(name: String, value: String) { options[name] = value }
        override fun init() {
            if (failInitOnVulkan && options["gpu-api"] == "vulkan") {
                throw IllegalStateException("simulated vulkan init failure")
            }
        }
        override fun attachBridges(sink: NativeMpvEventSink) { this.sink = sink }
        override fun deactivateBridges() { active = false }
        override fun observeProperty(name: String, format: Int) = Unit
        override fun attachSurface(surface: Any) = Unit
        override fun detachSurface() = Unit
        override fun destroy() = Unit
        override fun command(args: Array<String>) {
            if (failLoadOnVulkan && options["gpu-api"] == "vulkan" && args.firstOrNull() == "loadfile") {
                throw IllegalStateException("simulated vulkan loadfile failure")
            }
            commands += args.toList()
        }
        override fun setPropertyString(name: String, value: String) { properties += name to value; propValues[name] = value }
        override fun setPropertyBoolean(name: String, value: Boolean) { properties += name to value; propValues[name] = value }
        override fun setPropertyInt(name: String, value: Int) { properties += name to value; propValues[name] = value }
        override fun setPropertyDouble(name: String, value: Double) { properties += name to value; propValues[name] = value }
        override fun getPropertyString(name: String): String? = propValues[name] as? String
        override fun getPropertyInt(name: String): Int? = propValues[name] as? Int
        override fun getPropertyDouble(name: String): Double? = propValues[name] as? Double
        override fun getPropertyBoolean(name: String): Boolean? = propValues[name] as? Boolean

        fun emitEvent(eventId: Int) { if (active) sink?.onNativeEvent(this, eventId) }
        fun emitProperty(name: String, value: Any?) { if (active) sink?.onNativeProperty(this, name, value) }
        fun emitErrorLog(prefix: String, text: String) {
            if (active) sink?.onNativeErrorLog(this, prefix, MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR, text)
        }
        fun setRealVideoTrack(dvProfile: Int? = null, includeAlbumArt: Boolean = false) {
            var idx = 0
            if (includeAlbumArt) {
                propValues["track-list/$idx/type"] = "video"
                propValues["track-list/$idx/id"] = 99
                propValues["track-list/$idx/albumart"] = true
                idx++
            }
            propValues["track-list/$idx/type"] = "video"
            propValues["track-list/$idx/id"] = 1
            propValues["track-list/$idx/selected"] = true
            propValues["track-list/$idx/albumart"] = false
            if (dvProfile != null) propValues["track-list/$idx/dolby-vision-profile"] = dvProfile
            idx++
            propValues["track-list/count"] = idx
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(5)
        }
    }

    @Test
    fun `Mode 1 - Vulkan init failure reuses detached FD and immediately falls back to OpenGL SDR with fuse`() = runBlocking {
        val fuse = AtomicBoolean(false)
        val fdAccess = FakeFdAccess()
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val engine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory {
                val inst = FakeMpv(seq.incrementAndGet(), failInitOnVulkan = true)
                instances += inst
                inst
            },
            fdAccess = fdAccess,
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = fuse,
            vulkanVoWatchdogTimeoutMs = 150L,
        )
        val messages = CopyOnWriteArrayList<String>()
        val msgJob = launch(start = CoroutineStart.UNDISPATCHED) { engine.userMessages.collect { messages += it } }

        engine.attachSurfaceAny(Any())
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("smbfd://nas/hdr_mode1.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it == listOf("loadfile", "fdclose://501", "replace") } }

        // Trigger OpenGL -> Vulkan reinit; Vulkan init fails -> immediately falls back to OpenGL reusing fd 502!
        instances[0].setRealVideoTrack()
        instances[0].propValues["video-params/gamma"] = "pq"
        instances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        waitUntil { instances.size == 3 && instances[2].commands.any { it == listOf("loadfile", "fdclose://502", "replace") } }
        assertTrue(fuse.get(), "Vulkan fuse must trip on Mode 1")
        assertEquals("vulkan", instances[1].options["gpu-api"])
        assertEquals("opengl", instances[2].options["gpu-api"])
        assertEquals("no", instances[2].options["target-colorspace-hint"])
        assertEquals("auto", instances[2].options["tone-mapping"])
        assertEquals(2, fdAccess.opened.size, "Mode 1 must reuse already-opened fd 502 without extra open")
        assertTrue(502 !in fdAccess.closed)
        waitUntil { messages.any { it.contains("SDR") } }

        // Subsequent HDR video must stay directly on OpenGL with ZERO Vulkan attempt
        engine.load("https://example.test/second_hdr.mkv")
        waitUntil { instances[2].commands.any { it == listOf("loadfile", "https://example.test/second_hdr.mkv", "replace") } }
        instances[2].propValues["video-params/gamma"] = "pq"
        instances[2].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        delay(80)
        assertEquals(3, instances.size, "Fuse must prevent any further Vulkan reinit attempts")

        msgJob.cancel()
        engine.releaseAndAwait()
    }

    @Test
    fun `Mode 2 - pre-load Vulkan VO END_FILE falls back to OpenGL while HTTP 404 never trips fuse`() = runBlocking {
        val fuse = AtomicBoolean(false)
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val engine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory { FakeMpv(seq.incrementAndGet()).also { instances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = fuse,
            vulkanVoWatchdogTimeoutMs = 150L,
        )

        engine.attachSurfaceAny(Any())
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("https://example.test/hdr_mode2.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it.firstOrNull() == "loadfile" } }

        instances[0].setRealVideoTrack()
        instances[0].propValues["video-params/gamma"] = "pq"
        instances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { instances.size == 2 && instances[1].commands.any { it.firstOrNull() == "loadfile" } }
        val vk = instances[1]
        assertEquals("vulkan", vk.options["gpu-api"])

        // Simulate Vulkan VO error + pre-load END_FILE -> Mode 2b fallback to OpenGL
        vk.emitErrorLog("vo/gpu-next", "Error opening/initializing the selected video_out (androidvk)")
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_END_FILE)

        waitUntil { instances.size == 3 && instances[2].commands.any { it.firstOrNull() == "loadfile" } }
        assertTrue(fuse.get())
        assertEquals("opengl", instances[2].options["gpu-api"])

        // Pure helper check: HTTP 401/403/404/timeout/ENOENT strictly excluded from Vulkan VO errors
        assertFalse(isVulkanVoErrorLog("ffmpeg", "HTTP error 401 Unauthorized"))
        assertFalse(isVulkanVoErrorLog("ffmpeg", "HTTP 404 Not Found"))
        assertFalse(isVulkanVoErrorLog("stream", "Connection timed out"))
        assertFalse(isVulkanVoErrorLog("file", "ENOENT: No such file or directory"))
        assertTrue(isVulkanVoErrorLog("vo/gpu-next", "Failed to initialize vulkan context"))

        engine.releaseAndAwait()
    }

    @Test
    fun `Mode 3a - Vulkan FILE_LOADED with VO error and blank current-vo immediately falls back to OpenGL`() = runBlocking {
        val fuse = AtomicBoolean(false)
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val engine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory { FakeMpv(seq.incrementAndGet()).also { instances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = fuse,
            vulkanVoWatchdogTimeoutMs = 2_000L,
        )

        engine.attachSurfaceAny(Any())
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("https://example.test/hdr_mode3a.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it.firstOrNull() == "loadfile" } }
        val startDeferred = async { engine.startPlaybackAt(30_000L, autoUnpause = true) }

        instances[0].setRealVideoTrack()
        instances[0].propValues["video-params/gamma"] = "pq"
        instances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        waitUntil { instances.size == 2 && instances[1].commands.any { it.firstOrNull() == "loadfile" } }
        val vk = instances[1]
        vk.setRealVideoTrack()
        vk.emitErrorLog("vo/gpu-next/vulkan", "vkCreateAndroidSurfaceKHR failed")
        // Silent video drop: current-vo is null, w is 0, FILE_LOADED fires anyway!
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        // Should fall back IMMEDIATELY without waiting 2_000ms watchdog!
        waitUntil(timeoutMs = 1_000L) { instances.size == 3 && instances[2].commands.any { it.firstOrNull() == "loadfile" } }
        assertTrue(fuse.get())
        val fallbackGl = instances[2]
        assertEquals("opengl", fallbackGl.options["gpu-api"])
        fallbackGl.setRealVideoTrack()
        fallbackGl.propValues["current-vo"] = "gpu-next"
        fallbackGl.propValues["video-params/w"] = 3840
        fallbackGl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        assertTrue(startDeferred.await())
        assertTrue(fallbackGl.commands.any { it == listOf("seek", "30.0", "absolute") })
        engine.releaseAndAwait()
    }

    @Test
    fun `Mode 3b - silent Vulkan black screen triggers watchdog fallback while healthy Phone VIDEO_RECONFIG never trips fuse`() = runBlocking {
        // Part A: Silent TV black screen (no VO log, current-vo=null, w=0, real video track) -> watchdog fires!
        val tvFuse = AtomicBoolean(false)
        val tvInstances = CopyOnWriteArrayList<FakeMpv>()
        val tvSeq = AtomicInteger(0)
        val tvEngine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory { FakeMpv(tvSeq.incrementAndGet()).also { tvInstances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = tvFuse,
            vulkanVoWatchdogTimeoutMs = 120L,
        )
        tvEngine.attachSurfaceAny(Any())
        tvEngine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        tvEngine.load("https://example.test/tv_blackscreen_hdr.mkv")
        waitUntil { tvInstances.isNotEmpty() && tvInstances[0].commands.any { it.firstOrNull() == "loadfile" } }
        val tvStart = async { tvEngine.startPlaybackAt(45_000L, autoUnpause = true) }

        tvInstances[0].setRealVideoTrack()
        tvInstances[0].propValues["video-params/gamma"] = "pq"
        tvInstances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { tvInstances.size == 2 && tvInstances[1].commands.any { it.firstOrNull() == "loadfile" } }

        // Vulkan FILE_LOADED fires with real video track but NO current-vo and NO w -> deferred, then watchdog falls back
        tvInstances[1].setRealVideoTrack()
        tvInstances[1].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        delay(40)
        assertFalse(tvStart.isCompleted, "Start must stay deferred during Vulkan watchdog window")

        waitUntil { tvInstances.size == 3 && tvInstances[2].commands.any { it.firstOrNull() == "loadfile" } }
        assertTrue(tvFuse.get(), "Silent black screen watchdog must trip fuse and fall back to OpenGL")
        val tvGl = tvInstances[2]
        assertEquals("opengl", tvGl.options["gpu-api"])
        tvGl.setRealVideoTrack()
        tvGl.propValues["current-vo"] = "gpu-next"
        tvGl.propValues["video-params/w"] = 1920
        tvGl.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        assertTrue(tvStart.await())
        assertTrue(tvGl.commands.any { it == listOf("seek", "45.0", "absolute") })
        tvEngine.releaseAndAwait()

        // Part B: Healthy Phone Vulkan where FILE_LOADED has w=0 transiently, then VIDEO_RECONFIG arrives in 40ms
        val phoneFuse = AtomicBoolean(false)
        val phoneInstances = CopyOnWriteArrayList<FakeMpv>()
        val phoneSeq = AtomicInteger(0)
        val phoneEngine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory { FakeMpv(phoneSeq.incrementAndGet()).also { phoneInstances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = phoneFuse,
            vulkanVoWatchdogTimeoutMs = 200L,
        )
        phoneEngine.attachSurfaceAny(Any())
        phoneEngine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        phoneEngine.load("https://example.test/phone_healthy_hdr.mkv")
        waitUntil { phoneInstances.isNotEmpty() && phoneInstances[0].commands.any { it.firstOrNull() == "loadfile" } }
        val phoneStart = async { phoneEngine.startPlaybackAt(15_000L, autoUnpause = false) }

        phoneInstances[0].setRealVideoTrack()
        phoneInstances[0].propValues["video-params/gamma"] = "pq"
        phoneInstances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { phoneInstances.size == 2 && phoneInstances[1].commands.any { it.firstOrNull() == "loadfile" } }

        val phoneVk = phoneInstances[1]
        phoneVk.setRealVideoTrack()
        phoneVk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        delay(40)
        // Healthy VIDEO_RECONFIG arrives with real dimensions -> cancels watchdog and releases start!
        phoneVk.propValues["current-vo"] = "gpu-next"
        phoneVk.propValues["video-params/w"] = 3840
        phoneVk.propValues["video-params/h"] = 2160
        phoneVk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG)

        assertTrue(phoneStart.await())
        delay(250) // wait past watchdog timeout to ensure watchdog was truly cancelled
        assertFalse(phoneFuse.get(), "Healthy Vulkan must NEVER be falsely fused")
        assertEquals(2, phoneInstances.size)
        assertTrue(phoneVk.commands.any { it == listOf("seek", "15.0", "absolute") })
        phoneEngine.releaseAndAwait()
    }

    @Test
    fun `Pure audio with albumart cover on Vulkan never trips Mode 3 watchdog and filters albumart tracks`() = runBlocking {
        val fuse = AtomicBoolean(false)
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val engine = MpvPlayerEngine(
            platformInfo = hdrPlatform,
            nativeFactory = NativeMpvFactory { FakeMpv(seq.incrementAndGet()).also { instances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = fuse,
            vulkanVoWatchdogTimeoutMs = 100L,
        )
        engine.attachSurfaceAny(Any())
        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO))
        engine.load("https://example.test/hdr_then_audio.mkv")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it.firstOrNull() == "loadfile" } }

        // First move engine onto Vulkan via a healthy HDR clip
        instances[0].setRealVideoTrack()
        instances[0].propValues["video-params/gamma"] = "pq"
        instances[0].emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { instances.size == 2 && instances[1].commands.any { it.firstOrNull() == "loadfile" } }
        val vk = instances[1]
        vk.setRealVideoTrack()
        vk.propValues["current-vo"] = "gpu-next"
        vk.propValues["video-params/w"] = 1920
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        // Now load a pure audio file with only an albumart cover MJPEG track (albumart=true)
        engine.load("https://example.test/song.flac")
        waitUntil { vk.commands.lastOrNull() == listOf("loadfile", "https://example.test/song.flac", "replace") }
        vk.propValues.clear()
        vk.propValues["track-list/count"] = 2
        vk.propValues["track-list/0/type"] = "video"
        vk.propValues["track-list/0/id"] = 1
        vk.propValues["track-list/0/albumart"] = true
        vk.propValues["track-list/1/type"] = "audio"
        vk.propValues["track-list/1/id"] = 1
        vk.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        delay(180)
        assertFalse(fuse.get(), "Pure audio file with albumart cover must never trip Vulkan fuse")
        assertTrue(engine.tracks.value.video.isEmpty(), "albumart cover tracks must be filtered from TrackList.video")
        assertEquals(1, engine.tracks.value.audio.size)
        engine.releaseAndAwait()
    }

    @Test
    fun `DV Profile 5 auto-swdec isolates per episode, respects manual override, keeps DV8 hwdec, and preserves runtime state across reinit`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val engine = MpvPlayerEngine(
            platformInfo = object : PlatformInfo { override val supportsHdr: Boolean = false },
            nativeFactory = NativeMpvFactory { FakeMpv(seq.incrementAndGet()).also { instances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
        )
        val messages = CopyOnWriteArrayList<String>()
        val msgJob = launch(start = CoroutineStart.UNDISPATCHED) { engine.userMessages.collect { messages += it } }

        engine.init(PlayerConfig(hdrMode = HdrMode.OFF, hwdec = "auto-copy"))
        engine.load("https://example.test/three_body_dv5.mp4")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it.firstOrNull() == "loadfile" } }
        val mpv = instances[0]

        // Emit DV Profile 5 + 2 chapters
        mpv.setRealVideoTrack(dvProfile = 5, includeAlbumArt = true)
        mpv.propValues["video-params/colormatrix"] = "dolbyvision"
        mpv.propValues["video-params/gamma"] = "pq"
        mpv.propValues["chapter-list/count"] = 2
        mpv.propValues["chapter-list/0/title"] = "OP"
        mpv.propValues["chapter-list/0/time"] = 0.0
        mpv.propValues["chapter-list/1/title"] = "Part A"
        mpv.propValues["chapter-list/1/time"] = 90.0
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)

        waitUntil { mpv.properties.any { it.first == "hwdec" && it.second == "no" } }
        waitUntil { engine.chapters.value.size == 2 }
        assertTrue(mpv.properties.any { it.first == "tone-mapping" && it.second == "auto" })
        val hdrInfo = assertNotNull(engine.mediaInfo.value?.hdrInfo)
        assertTrue(hdrInfo.isDolbyVision)
        assertEquals("杜比视界 (Profile 5)", hdrInfo.displayBadgeLabel)
        assertEquals(1, engine.tracks.value.video.size, "albumart track must be filtered")
        assertEquals(listOf("OP", "Part A"), engine.chapters.value.map { it.title })
        waitUntil { messages.any { it.contains("Profile 5") } }

        // User manual hwdec override must be respected immediately
        engine.setHardwareDecoding("mediacodec-copy")
        waitUntil { mpv.properties.lastOrNull { it.first == "hwdec" }?.second == "mediacodec-copy" }

        // Apply sub-delay + aspect mode, then switch to DV Profile 8 next episode -> all episode overrides reset!
        engine.setSubDelay(0.5)
        engine.setVideoAspectMode(VideoAspectMode.RATIO_16_9)
        waitUntil { mpv.properties.any { it.first == "video-aspect-override" && it.second == "16:9" } }

        mpv.properties.clear()
        engine.load("https://example.test/avatar2_dv8.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/avatar2_dv8.mkv", "replace") }
        assertTrue(engine.chapters.value.isEmpty(), "Chapters must clear on episode switch")
        assertTrue(mpv.properties.any { it.first == "sub-delay" && it.second == 0.0 })
        assertTrue(mpv.properties.any { it.first == "video-aspect-override" && it.second == "-1" })

        mpv.setRealVideoTrack(dvProfile = 8)
        mpv.propValues["video-params/colormatrix"] = "bt.2020-ncl"
        mpv.propValues["video-params/gamma"] = "pq"
        mpv.propValues["chapter-list/count"] = 0
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        delay(60)
        // DV Profile 8 must NOT force swdec!
        assertFalse(mpv.properties.any { it.first == "hwdec" && it.second == "no" })
        assertEquals("杜比视界 (Profile 8)", engine.mediaInfo.value?.hdrInfo?.displayBadgeLabel)

        msgJob.cancel()
        engine.releaseAndAwait()
    }

    @Test
    fun `effectiveHwdec upgrades mediacodec to mediacodec-copy on OpenGL when Vulkan fallback fuse is tripped`() {
        assertEquals("mediacodec", MpvConfigSpec.effectiveHwdec("mediacodec", RenderBackend.OPENGL, forceCopyOnOpenGl = false))
        assertEquals("mediacodec-copy", MpvConfigSpec.effectiveHwdec("mediacodec", RenderBackend.OPENGL, forceCopyOnOpenGl = true))
        assertEquals("mediacodec-copy", MpvConfigSpec.effectiveHwdec("auto", RenderBackend.OPENGL, forceCopyOnOpenGl = true))
        assertEquals("no", MpvConfigSpec.effectiveHwdec("no", RenderBackend.OPENGL, forceCopyOnOpenGl = true))
        assertEquals("mediacodec-copy", MpvConfigSpec.effectiveHwdec("mediacodec", RenderBackend.VULKAN, forceCopyOnOpenGl = false))
    }

    @Test
    fun `switching from DV5 to next episode after Vulkan fuse tripped restores mediacodec-copy instead of mediacodec`() = runBlocking {
        val instances = CopyOnWriteArrayList<FakeMpv>()
        val seq = AtomicInteger(0)
        val trippedFuse = AtomicBoolean(true)
        val engine = MpvPlayerEngine(
            platformInfo = object : PlatformInfo { override val supportsHdr: Boolean = true },
            nativeFactory = NativeMpvFactory { FakeMpv(seq.incrementAndGet()).also { instances += it } },
            fdAccess = FakeFdAccess(),
            caBundleProvider = { null },
            ioDispatcher = Dispatchers.IO,
            vulkanUnavailableFuse = trippedFuse,
        )

        engine.init(PlayerConfig(hdrMode = HdrMode.AUTO, hwdec = "mediacodec"))
        engine.load("https://example.test/three_body_dv5.mp4")
        waitUntil { instances.isNotEmpty() && instances[0].commands.any { it.firstOrNull() == "loadfile" } }
        val mpv = instances[0]
        assertEquals("mediacodec-copy", mpv.options["hwdec"])

        // DV5 triggers auto swdec
        mpv.setRealVideoTrack(dvProfile = 5)
        mpv.propValues["video-params/colormatrix"] = "dolbyvision"
        mpv.propValues["video-params/gamma"] = "pq"
        mpv.emitEvent(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED)
        waitUntil { mpv.properties.any { it.first == "hwdec" && it.second == "no" } }

        // Switching to next episode must restore mediacodec-copy (NOT zero-copy mediacodec)
        mpv.properties.clear()
        engine.load("https://example.test/avatar2_hdr.mkv")
        waitUntil { mpv.commands.lastOrNull() == listOf("loadfile", "https://example.test/avatar2_hdr.mkv", "replace") }
        assertTrue(
            mpv.properties.any { it.first == "hwdec" && it.second == "mediacodec-copy" },
            "Must restore mediacodec-copy when Vulkan fuse is tripped; got=${mpv.properties.filter { it.first == "hwdec" }}",
        )
        assertFalse(mpv.properties.any { it.first == "hwdec" && it.second == "mediacodec" })

        // Explicit setHardwareDecoding("mediacodec") under tripped fuse also resolves mediacodec-copy
        mpv.properties.clear()
        engine.setHardwareDecoding("mediacodec")
        waitUntil { mpv.properties.any { it.first == "hwdec" } }
        assertEquals("mediacodec-copy", mpv.properties.last { it.first == "hwdec" }.second)

        engine.releaseAndAwait()
    }
}
