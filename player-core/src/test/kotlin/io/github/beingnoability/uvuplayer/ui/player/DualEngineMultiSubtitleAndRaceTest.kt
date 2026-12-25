package io.github.beingnoability.uvuplayer.ui.player

import android.content.ContextWrapper
import android.view.Surface
import io.github.beingnoability.uvuplayer.core.media.ExternalInitialSubtitle
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.NativeMpv
import io.github.beingnoability.uvuplayer.core.player.NativeMpvEventSink
import io.github.beingnoability.uvuplayer.core.player.NativeMpvFactory
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.domain.SubtitlePrefs
import io.github.beingnoability.uvuplayer.platform.PlatformInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class DualEngineMultiSubtitleAndRaceTest {

    @After
    fun tearDown() {
        ExternalLaunchSessionRegistry.clearAllForTesting()
    }

    private class RecordingEngine(
        initialState: PlayerState = PlayerState(status = PlaybackStatus.READY),
        initialTracks: TrackList = TrackList(),
    ) : PlaybackEngine {
        data class AddedSubCall(
            val source: ExternalSubtitleSource,
            val selectImmediately: Boolean,
            val silent: Boolean,
        )

        val addedSubtitles = CopyOnWriteArrayList<AddedSubCall>()

        override val engineKind = PlaybackEngineKind.MEDIA3
        override val kernelName = "FakeMedia3"
        override val state: StateFlow<PlayerState> = MutableStateFlow(initialState)
        override val position: StateFlow<Long> = MutableStateFlow(0L)
        override val mediaInfo: StateFlow<MediaInfo?> = MutableStateFlow(MediaInfo(width = 1920, height = 1080))
        override val tracks: StateFlow<TrackList> = MutableStateFlow(initialTracks)
        override val chapters: StateFlow<List<ChapterInfo>> = MutableStateFlow(emptyList())
        override val surfaceAttached: StateFlow<Boolean> = MutableStateFlow(true)
        override val userMessages: SharedFlow<String> = MutableSharedFlow()
        override val frameClockAnchor: StateFlow<FrameClockAnchor?> = MutableStateFlow(null)

        override fun needsInit() = false
        override fun init(config: PlayerConfig) = Unit
        override fun applyRuntimeConfig(config: PlayerConfig) = Unit
        override fun attachSurface(surface: Surface) = Unit
        override fun updateSurfaceSize(width: Int, height: Int) = Unit
        override fun detachSurface() = Unit
        override suspend fun beginSourceSwitch() = Unit
        override fun releaseAsync(): Deferred<Unit> = CompletableDeferred(Unit)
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
        ) {
            addedSubtitles += AddedSubCall(source, selectImmediately, silent)
        }
        override fun applySubtitleStyle(style: SubtitleStyleConfig) = Unit
        override fun setSubtitleDelayMs(delayMs: Long) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setVideoAspectMode(mode: VideoAspectMode) = Unit
        override fun setVideoZoom(zoomFactor: Float) = Unit
        override suspend fun readLiveStats() = LivePlaybackStats()
    }

    private fun fakeContext(cacheDir: File) = object : ContextWrapper(null) {
        private val dataRoot = File(cacheDir, "app_data").apply { mkdirs() }
        override fun getPackageName(): String = "io.github.beingnoability.uvuplayer"
        override fun getCacheDir(): File = cacheDir
        override fun getFilesDir(): File = cacheDir
        override fun getDataDir(): File = dataRoot
        override fun createDeviceProtectedStorageContext() = this
        override fun getApplicationContext() = this
    }

    private fun preparedEpisode(playUrl: String, providerId: String, token: String? = null) = PreparedEpisodeInfo(
        playUrl = playUrl,
        recordUrl = playUrl,
        recordKey = "test:$playUrl",
        recordTitle = "Pretty Title",
        playTitle = "Pretty Title",
        headers = emptyMap(),
        httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        contentUri = null,
        mediaKey = "test:$playUrl",
        sourceKind = MediaSourceKind.EXTERNAL,
        providerId = providerId,
        fileSizeBytes = null,
        metadataBag = null,
        initialPositionMs = 0L,
        launchSessionToken = token,
    )

    @Test
    fun `MpvPlayerEngine mounts multiple external subtitles serially with auto vs select mode and emits only one Toast`() = runBlocking {
        val subAddCommands = CopyOnWriteArrayList<List<String>>()
        val fakeNative = object : NativeMpv {
            override fun requestLogMessages(minLevel: String) = 0
            override fun setOptionString(name: String, value: String) = Unit
            override fun init() = Unit
            override fun attachBridges(sink: NativeMpvEventSink) = Unit
            override fun deactivateBridges() = Unit
            override fun observeProperty(name: String, format: Int) = Unit
            override fun attachSurface(surface: Any) = Unit
            override fun detachSurface() = Unit
            override fun destroy() = Unit
            override fun command(args: Array<String>) {
                if (args.firstOrNull() == "sub-add") {
                    subAddCommands += args.toList()
                }
            }
            override fun setPropertyString(name: String, value: String) = Unit
            override fun setPropertyBoolean(name: String, value: Boolean) = Unit
            override fun setPropertyInt(name: String, value: Int) = Unit
            override fun setPropertyDouble(name: String, value: Double) = Unit
            override fun getPropertyString(name: String): String? = null
            override fun getPropertyInt(name: String): Int? = 0
            override fun getPropertyDouble(name: String): Double? = null
            override fun getPropertyBoolean(name: String): Boolean? = null
        }
        val engine = MpvPlayerEngine(
            platformInfo = object : PlatformInfo {
                override val supportsHdr = true
                override val isConstrainedMemoryDevice = false
            },
            logger = null,
            androidContext = null,
            nativeFactory = NativeMpvFactory { fakeNative },
            ioDispatcher = Dispatchers.IO,
        )
        val toasts = CopyOnWriteArrayList<String>()
        val collectJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.userMessages.collect { toasts += it }
        }
        try {
            engine.init(PlayerConfig())
            engine.addExternalSubtitle(
                source = ExternalSubtitleSource(displayName = "Chs.Eng", localPath = "/tmp/sub1.ass"),
                selectImmediately = false,
                silent = true,
            )
            engine.addExternalSubtitle(
                source = ExternalSubtitleSource(displayName = "Japanese.srt", localPath = "/tmp/sub3.srt"),
                selectImmediately = false,
                silent = true,
            )
            engine.addExternalSubtitle(
                source = ExternalSubtitleSource(displayName = "Simplified Chinese", localPath = "/tmp/sub2.ass"),
                selectImmediately = true,
                silent = false,
            )
            withTimeout(5_000L) {
                while (subAddCommands.size < 3 || toasts.isEmpty()) {
                    delay(10)
                }
            }
            // Wait briefly to confirm no extra silent Toasts fire
            delay(80)
            assertEquals(3, subAddCommands.size)
            assertEquals(listOf("sub-add", "/tmp/sub1.ass", "auto", "Chs.Eng"), subAddCommands[0])
            assertEquals(listOf("sub-add", "/tmp/sub3.srt", "auto", "Japanese"), subAddCommands[1])
            assertEquals(listOf("sub-add", "/tmp/sub2.ass", "select", "Simplified Chinese"), subAddCommands[2])
            assertEquals("Only primary subtitle should emit a Toast", 1, toasts.size)
            assertTrue(toasts.single().contains("Simplified Chinese"))
        } finally {
            collectJob.cancel()
            engine.releaseAndAwait()
        }
    }

    @Test
    fun `SubtitleEngine resolveSourceExtension prioritizes formatExtension and localPath when displayName is decoupled`() {
        assertEquals(
            "sup",
            SubtitleEngine.resolveSourceExtension(
                ExternalSubtitleSource(displayName = "Chs.Eng", localPath = null, formatExtension = "sup"),
            ),
        )
        assertEquals(
            "ass",
            SubtitleEngine.resolveSourceExtension(
                ExternalSubtitleSource(displayName = "Chs.Eng", localPath = "/tmp/staged_sub_1.ass"),
            ),
        )
        assertEquals(
            "srt",
            SubtitleEngine.resolveSourceExtension(
                ExternalSubtitleSource(displayName = "movie.chs.srt", localPath = null),
            ),
        )
    }

    @Test
    fun `mountCallerExternalSubtitles mounts non-primary tracks silently, primary last, and exposes active text to extensions`() = runBlocking {
        val rootDir = Files.createTempDirectory("uvu_coord_subs").toFile()
        val cacheDir = File(rootDir, "cache").apply { mkdirs() }
        val mediaDir = File(rootDir, "media").apply { mkdirs() }
        try {
            val ass1 = File(mediaDir, "ep01_1.ass").apply {
                writeText("[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Track1")
            }
            val ass2 = File(mediaDir, "ep01_2.ass").apply {
                writeText("[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,PrimaryTrack")
            }
            val srt3 = File(mediaDir, "ep01_3.srt").apply {
                writeText("1\n00:00:01,000 --> 00:00:02,000\nTrack3")
            }
            val mainUrl = File(mediaDir, "ep01.mkv").path
            val token = ExternalLaunchSessionRegistry.register(
                mainOriginUrl = mainUrl,
                externalSubtitles = listOf(
                    ExternalInitialSubtitle(displayName = "Chs.Eng", uriOrPath = ass1.path, enabled = false, formatExtension = "ass"),
                    ExternalInitialSubtitle(displayName = "Simplified", uriOrPath = ass2.path, enabled = true, formatExtension = "ass"),
                    ExternalInitialSubtitle(displayName = "English", uriOrPath = srt3.path, enabled = false, formatExtension = "srt"),
                ),
            )
            val ctx = fakeContext(cacheDir)
            val coordinator = SubtitleAndTrackCoordinator(
                appContext = ctx,
                tempFileSession = PlaybackTempFileSession(cacheDir),
                siblingSubtitleLoader = SiblingSubtitleLoader(
                    context = ctx,
                    registry = MediaSourceRegistryStore(defaultProvidersFactory = { emptyList() }),
                ),
            )
            val engine = RecordingEngine()
            val prepared = preparedEpisode(mainUrl, "TEST", token)

            assertTrue(
                coordinator.mountCallerExternalSubtitles(
                    prepared = prepared,
                    episodeGeneration = 1L,
                    isRequestActive = { true },
                    engine = engine,
                ),
            )
            assertEquals(3, engine.addedSubtitles.size)
            assertEquals("Chs.Eng", engine.addedSubtitles[0].source.displayName)
            assertEquals(false, engine.addedSubtitles[0].selectImmediately)
            assertEquals(true, engine.addedSubtitles[0].silent)

            assertEquals("English", engine.addedSubtitles[1].source.displayName)
            assertEquals(false, engine.addedSubtitles[1].selectImmediately)
            assertEquals(true, engine.addedSubtitles[1].silent)

            assertEquals("Simplified", engine.addedSubtitles[2].source.displayName)
            assertEquals(true, engine.addedSubtitles[2].selectImmediately)
            assertEquals(false, engine.addedSubtitles[2].silent)

            // Extensions reading sibling text subtitle immediately receive the active mounted external text subtitle!
            val extText = coordinator.readFirstSiblingTextSubtitle(
                prepared = prepared,
                preference = "sc",
                maxBytes = 1024 * 1024,
                episodeGeneration = 1L,
            )
            assertNotNull(extText)
            assertEquals("Simplified", extText?.displayName)
            assertEquals("ass", extText?.format)
            assertTrue(extText?.content?.contains("PrimaryTrack") == true)
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `autoLoadSiblingSubtitleIfNeeded respects anti-hijack guard when user picks track during async probe`() = runBlocking {
        val rootDir = Files.createTempDirectory("uvu_race_test").toFile()
        val cacheDir = File(rootDir, "cache").apply { mkdirs() }
        try {
            val userPicked = AtomicBoolean(false)
            val fakeProvider = object : MediaSourceProvider {
                override val providerId = "FAKE_RACE"
                override val displayName = "Fake"
                override suspend fun preparePlayback(context: android.content.Context, request: PlaybackPrepareRequest): PreparedPlaybackTarget =
                    PreparedPlaybackTarget(url = request.url, providerId = providerId)
                override suspend fun listSiblingSubtitles(
                    context: android.content.Context?,
                    media: SiblingMediaContext,
                    preference: String,
                ): List<SiblingSubtitleCandidate> {
                    // Simulate user manually switching subtitle while async HTTP probe is in flight!
                    userPicked.set(true)
                    return listOf(
                        SiblingSubtitleCandidate("ep01.ass") { dest ->
                            dest.writeText("[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Late")
                            true
                        },
                    )
                }
            }
            val ctx = fakeContext(cacheDir)
            val coordinator = SubtitleAndTrackCoordinator(
                appContext = ctx,
                tempFileSession = PlaybackTempFileSession(cacheDir),
                siblingSubtitleLoader = SiblingSubtitleLoader(
                    context = ctx,
                    registry = MediaSourceRegistryStore(defaultProvidersFactory = { listOf(fakeProvider) }),
                ),
            )
            val engine = RecordingEngine(
                initialTracks = TrackList(
                    subtitle = listOf(
                        TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "Chinese", lang = "chi", codec = "hdmv_pgs_subtitle", selected = true),
                    ),
                ),
            )
            coordinator.autoLoadSiblingSubtitleIfNeeded(
                prepared = preparedEpisode("http://127.0.0.1/ep01.mkv", "FAKE_RACE"),
                episodeGeneration = 1L,
                settings = PlayerSessionSettings(subtitle = SubtitlePrefs(autoLoadSiblingSubtitle = true)),
                isRequestActive = { true },
                engine = engine,
                isUserPickedSubtitle = { userPicked.get() },
            )
            assertTrue("Async sibling load must NEVER hijack user-selected subtitle", engine.addedSubtitles.isEmpty())
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `SubtitleEngine resetForNewMedia increments mediaGeneration and rejects stale external subtitle registration`() {
        val cacheDir = Files.createTempDirectory("uvu_sub_gen_test").toFile()
        try {
            SubtitleEngine(
                context = fakeContext(cacheDir),
                isConstrainedMemory = false,
            ).use { subtitleEngine ->
                val gen0 = subtitleEngine.currentMediaGeneration()
                subtitleEngine.resetForNewMedia()
                val gen1 = subtitleEngine.currentMediaGeneration()
                assertTrue("resetForNewMedia must strictly increment mediaGeneration", gen1 > gen0)

                val staleTrackId = subtitleEngine.addExternalSubtitle(
                    source = ExternalSubtitleSource(displayName = "stale.ass", localPath = "/tmp/stale.ass"),
                    selectImmediately = false,
                    expectedMediaGeneration = gen0,
                )
                assertNull("Stale mediaGeneration registration must be rejected", staleTrackId)
                assertTrue(
                    "Rejected stale subtitle must not be added to external tracks",
                    subtitleEngine.externalTrackInfos().isEmpty(),
                )

                val currentTrackId = subtitleEngine.addExternalSubtitle(
                    source = ExternalSubtitleSource(displayName = "current.ass", localPath = "/tmp/current.ass"),
                    selectImmediately = false,
                    expectedMediaGeneration = gen1,
                )
                assertNotNull("Current mediaGeneration registration must succeed", currentTrackId)
                assertEquals(1, subtitleEngine.externalTrackInfos().size)

                subtitleEngine.resetForNewMedia()
                val gen2 = subtitleEngine.currentMediaGeneration()
                assertTrue("Subsequent resetForNewMedia must increment mediaGeneration", gen2 > gen1)
                assertTrue(
                    "resetForNewMedia must clear registered external tracks",
                    subtitleEngine.externalTrackInfos().isEmpty(),
                )
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
