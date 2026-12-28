package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import android.view.Surface
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SkipSegment
import io.github.beingnoability.uvuplayer.core.player.SkipSegmentKind
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.PlaybackPrefs
import io.github.beingnoability.uvuplayer.local.LocalDirectory
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.browser.buildWatchedPlaybackRecord
import io.github.beingnoability.uvuplayer.ui.browser.markBrowserEntryUnwatched
import io.github.beingnoability.uvuplayer.ui.browser.markBrowserEntryWatched
import io.github.beingnoability.uvuplayer.ui.browser.resolveBrowserFileMenuActions
import io.github.beingnoability.uvuplayer.ui.recent.isRecordEligibleForNextEpisode
import io.github.beingnoability.uvuplayer.ui.recent.resolveFolderRouteForRecord
import io.github.beingnoability.uvuplayer.ui.recent.selectNextEpisodeFromQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BingeLoopAndRecentNavTest {

    // ==================== 1. Pure-Clock A-B Loop ====================

    @Test
    fun `AbLoopController enforces 1s minimum span, 500ms debounce, and playing and scrubbing guards`() {
        val ab = AbLoopController()
        assertEquals(AbLoopState.Off, ab.state)
        assertEquals(AbLoopSetBResult.MissingPointA, ab.setPointB(15_000L))

        assertEquals(AbLoopState.PointA(10_000L), ab.setPointA(10_000L))
        assertEquals(AbLoopSetBResult.TooClose(1_000L), ab.setPointB(10_999L))

        val activeResult = ab.setPointB(20_000L)
        assertEquals(AbLoopSetBResult.Activated(10_000L, 20_000L), activeResult)
        assertEquals(AbLoopState.Active(10_000L, 20_000L), ab.state)

        // Before B, paused, or scrubbing -> no seek
        assertNull(ab.evaluatePosition(19_999L, nowMonoMs = 1_000L, isPlaying = true, isUserScrubbing = false))
        assertNull(ab.evaluatePosition(20_500L, nowMonoMs = 1_000L, isPlaying = false, isUserScrubbing = false))
        assertNull(ab.evaluatePosition(20_500L, nowMonoMs = 1_000L, isPlaying = true, isUserScrubbing = true))

        // At/past B while playing -> loops to A with 500ms debounce
        assertEquals(10_000L, ab.evaluatePosition(20_000L, nowMonoMs = 1_000L, isPlaying = true, isUserScrubbing = false))
        assertNull(ab.evaluatePosition(20_100L, nowMonoMs = 1_200L, isPlaying = true, isUserScrubbing = false))
        assertNull(ab.evaluatePosition(20_200L, nowMonoMs = 1_499L, isPlaying = true, isUserScrubbing = false))
        assertEquals(10_000L, ab.evaluatePosition(20_300L, nowMonoMs = 1_500L, isPlaying = true, isUserScrubbing = false))

        assertEquals(AbLoopState.Off, ab.clear())
        assertNull(ab.evaluatePosition(25_000L, nowMonoMs = 5_000L, isPlaying = true, isUserScrubbing = false))
    }

    // ==================== 2. Folder Track Signature Matching ====================

    @Test
    fun `FolderTrackSignatureMatcher matches audio and subtitle tracks stably across episodes`() {
        val audioTracks = listOf(
            TrackInfo(1, TrackType.AUDIO, "English 5.1", "eng", "eac3", false, true),
            TrackInfo(2, TrackType.AUDIO, "Japanese Stereo", "jpn", "aac", false, false),
        )
        val audioSig = FolderTrackSignatureMatcher.buildAudioSignature(audioTracks[1])
        assertEquals("jpn|japanese stereo", audioSig)
        assertEquals(2, FolderTrackSignatureMatcher.findMatchingAudioTrackId(audioTracks, audioSig))
        assertNull(FolderTrackSignatureMatcher.findMatchingAudioTrackId(audioTracks, "fra|french"))

        val subTracks = listOf(
            TrackInfo(10, TrackType.SUBTITLE, "Simplified Chinese", "chi", "ass", false, false),
            TrackInfo(11, TrackType.SUBTITLE, "English", "eng", "srt", true, true),
        )
        val subSig = FolderTrackSignatureMatcher.buildSubtitleSignature(subTracks[0])
        assertEquals("chi|simplified chinese|emb", subSig)
        assertEquals(10, FolderTrackSignatureMatcher.findMatchingSubtitleTrackId(subTracks, subSig))
        assertEquals(0, FolderTrackSignatureMatcher.findMatchingSubtitleTrackId(subTracks, "OFF"))
        assertNull(FolderTrackSignatureMatcher.findMatchingSubtitleTrackId(subTracks, "spa|spanish|emb"))
    }

    // ==================== 3. REPEAT_ONE & Overlay Priority ====================

    @Test
    fun `resolvePostPauseEofAction handles REPEAT_ONE and prioritizes END_OF_EPISODE sleep timer`() {
        assertEquals(
            PostPauseEofAction.REPEAT_ONE,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.REPEAT_ONE, hasNextEpisode = true),
        )
        assertEquals(
            PostPauseEofAction.SLEEP_TIMER_END_OF_EPISODE,
            resolvePostPauseEofAction(SleepTimerMode.END_OF_EPISODE, PlaybackEndBehavior.REPEAT_ONE, hasNextEpisode = true),
        )
        assertEquals(
            PostPauseEofAction.AUTO_NEXT,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.AUTO_NEXT, hasNextEpisode = true),
        )
        assertEquals(
            PostPauseEofAction.TERMINAL_PAUSE,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.AUTO_NEXT, hasNextEpisode = false),
        )
    }

    @Test
    fun `PlayerOverlayState places DISMISS_SKIP_SEGMENT_PILL between AUTO_NEXT and PLAYBACK_ERROR`() {
        val pillOnly = PlayerOverlayState(hasSkipSegmentPill = true)
        assertFalse(pillOnly.hasNonInfoModal)
        assertFalse(pillOnly.hasAnyModal)
        assertTrue(pillOnly.hasCloseableOverlay)
        assertEquals(TopOverlayCloseAction.DISMISS_SKIP_SEGMENT_PILL, resolveTopOverlayCloseAction(pillOnly))

        val pillAndError = PlayerOverlayState(hasSkipSegmentPill = true, hasPlaybackError = true)
        assertEquals(TopOverlayCloseAction.DISMISS_SKIP_SEGMENT_PILL, resolveTopOverlayCloseAction(pillAndError))

        val autoNextAndPill = PlayerOverlayState(hasAutoNextCountdown = true, hasSkipSegmentPill = true)
        assertEquals(TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN, resolveTopOverlayCloseAction(autoNextAndPill))

        var dismissed = false
        val handled = executeTopOverlayClose(
            OverlayCloseContext(
                overlayState = pillOnly,
                controllers = emptyMap(),
                onCloseSideDrawer = {},
                onCloseInfoPanel = {},
                onCloseSettings = {},
                onCloseEpisodeQueue = {},
                onCloseSiblingSubs = {},
                onDismissSkipSegmentPill = { dismissed = true },
                onClosePlaybackError = {},
            ),
        )
        assertTrue(handled)
        assertTrue(dismissed)

        // TV Back closes skip pill while Left/Right stays blind seek
        assertEquals(
            TvRemoteKeyCommand.CLOSE_TOP_OVERLAY,
            resolveTvRemoteKeyDown(
                keyCode = KeyEvent.KEYCODE_BACK,
                repeatCount = 0,
                hudVisible = false,
                hasModalOrDrawer = false,
                hasSkipSegmentPill = true,
            ).command,
        )
        assertEquals(
            TvRemoteKeyCommand.SEEK_DELTA,
            resolveTvRemoteKeyDown(
                keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
                repeatCount = 0,
                hudVisible = false,
                hasModalOrDrawer = false,
                hasSkipSegmentPill = true,
            ).command,
        )
    }

    @Test
    fun `TimelineDensityCurve uses content equality`() {
        val a = TimelineDensityCurve(floatArrayOf(0.1f, 0.8f, 0.4f))
        val b = TimelineDensityCurve(floatArrayOf(0.1f, 0.8f, 0.4f))
        val c = TimelineDensityCurve(floatArrayOf(0.1f, 0.5f, 0.4f))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == c)
        assertTrue(TimelineDensityCurve.EMPTY.isEmpty)
    }

    // ==================== 4. Continue Watching Folder & Next Episode Navigation ====================

    private fun sampleRecord(
        mediaKey: String,
        sourceKind: String,
        url: String = "",
        contentUri: String? = null,
        progress: Double = 0.5,
        completed: Long = 0L,
    ): PlaybackRecord = PlaybackRecord(
        id = 1L,
        media_key = mediaKey,
        source_kind = sourceKind,
        url = url,
        content_uri = contentUri,
        title = "Ep01.mkv",
        position_ms = 60_000L,
        duration_ms = 120_000L,
        watch_progress = progress,
        is_completed = completed,
        last_played_at = 1_000L,
    )

    @Test
    fun `resolveFolderRouteForRecord handles WebDAV, SMB, Local longest-prefix, unmatched Local and External`() {
        val webdavRoute = resolveFolderRouteForRecord(
            sampleRecord("webdav:conn-1:/Anime/S01/ep01.mkv", "WEBDAV"),
            savedLocalDirs = emptyList(),
        )
        assertNotNull(webdavRoute)
        assertEquals("WEBDAV", webdavRoute?.decodeProviderId())
        assertEquals("conn-1", webdavRoute?.decodeItemId())
        assertEquals("/Anime/S01/", webdavRoute?.decodeInitialPath())

        val smbRootRoute = resolveFolderRouteForRecord(
            sampleRecord("smb:nas-2:/movie.mkv", "SMB"),
            savedLocalDirs = emptyList(),
        )
        assertNotNull(smbRootRoute)
        assertEquals("SMB", smbRootRoute?.decodeProviderId())
        assertEquals("nas-2", smbRootRoute?.decodeItemId())
        assertNull(smbRootRoute?.decodeInitialPath())

        val savedDirs = listOf(
            LocalDirectory("/storage/emulated/0/Movies", "Movies"),
            LocalDirectory("/storage/emulated/0/Movies/Anime", "Anime"),
            LocalDirectory("content://com.android.externalstorage.documents/tree/primary%3AVideo", "Video"),
        )
        // Longest prefix picks /Movies/Anime over /Movies
        val localDirect = resolveFolderRouteForRecord(
            sampleRecord("local:/storage/emulated/0/Movies/Anime/S02/ep01.mkv", "LOCAL"),
            savedLocalDirs = savedDirs,
        )
        assertNotNull(localDirect)
        assertEquals("LOCAL", localDirect?.decodeProviderId())
        assertEquals("/storage/emulated/0/Movies/Anime", localDirect?.decodeItemId())
        assertEquals("/storage/emulated/0/Movies/Anime/S02", localDirect?.decodeInitialPath())

        // SAF content URI matches saved tree and resolves parent document URI
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AVideo/document/primary%3AVideo%2FSub%2Fep01.mkv"
        val localSaf = resolveFolderRouteForRecord(
            sampleRecord("local:$safUri", "LOCAL", contentUri = safUri),
            savedLocalDirs = savedDirs,
        )
        assertNotNull(localSaf)
        assertEquals("content://com.android.externalstorage.documents/tree/primary%3AVideo", localSaf?.decodeItemId())
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3AVideo/document/primary%3AVideo%2FSub",
            localSaf?.decodeInitialPath(),
        )

        // Unmatched local directory and EXTERNAL return null (no dead links)
        assertNull(
            resolveFolderRouteForRecord(
                sampleRecord("local:/storage/emulated/0/Downloads/ep01.mkv", "LOCAL"),
                savedLocalDirs = savedDirs,
            ),
        )
        assertNull(
            resolveFolderRouteForRecord(
                sampleRecord("ext:https://example.com/a.mp4", "EXTERNAL"),
                savedLocalDirs = savedDirs,
            ),
        )
    }

    @Test
    fun `next episode eligibility and queue selection pick currentIndex + 1 cleanly`() {
        assertFalse(isRecordEligibleForNextEpisode(sampleRecord("k1", "WEBDAV", progress = 0.89, completed = 0L)))
        assertTrue(isRecordEligibleForNextEpisode(sampleRecord("k2", "WEBDAV", progress = 0.90, completed = 0L)))
        assertTrue(isRecordEligibleForNextEpisode(sampleRecord("k3", "WEBDAV", progress = 0.20, completed = 1L)))
        assertFalse(isRecordEligibleForNextEpisode(sampleRecord("ext1", "EXTERNAL", progress = 1.0, completed = 1L)))
        assertFalse(isRecordEligibleForNextEpisode(sampleRecord("ext2", "external", progress = 0.95, completed = 0L)))

        val ep1 = PlayableMedia(url = "u1", title = "Ep01", sourceKind = MediaSourceKind.WEBDAV)
        val ep2 = PlayableMedia(url = "u2", title = "Ep02", sourceKind = MediaSourceKind.WEBDAV)
        val queue = PlaybackQueue(items = listOf(ep1, ep2), currentIndex = 0)
        val next = selectNextEpisodeFromQueue(queue)
        assertNotNull(next)
        assertEquals("Ep02", next?.title)
        assertEquals(1, next?.playbackQueue?.currentIndex)

        assertNull(selectNextEpisodeFromQueue(queue.copy(currentIndex = 1)))
        assertNull(selectNextEpisodeFromQueue(null))
    }

    // ==================== 5. Browser File Action Menu & Incognito Guard ====================

    @Test
    fun `resolveBrowserFileMenuActions hides history writes in incognito and serial writer updates repo`() = runBlocking {
        // Incognito: ONLY Play from start
        val incog = resolveBrowserFileMenuActions(playbackRecord = null, recordPlaybackHistory = false)
        assertTrue(incog.showPlayFromStart)
        assertFalse(incog.showMarkWatched)
        assertFalse(incog.showMarkUnwatched)

        // Normal unwatched -> Play from start + Mark watched
        val unwatched = resolveBrowserFileMenuActions(playbackRecord = null, recordPlaybackHistory = true)
        assertTrue(unwatched.showMarkWatched)
        assertFalse(unwatched.showMarkUnwatched)

        // Normal watched -> Play from start + Mark unwatched
        val watchedRec = sampleRecord("webdav:c1:/a.mkv", "WEBDAV", progress = 1.0, completed = 1L)
        val watched = resolveBrowserFileMenuActions(playbackRecord = watchedRec, recordPlaybackHistory = true)
        assertFalse(watched.showMarkWatched)
        assertTrue(watched.showMarkUnwatched)

        // Serial writer test with in-memory repository
        val records = LinkedHashMap<String, PlaybackRecord>()
        val fakeRepo = object : PlaybackRecordRepository {
            override suspend fun getByMediaKey(mediaKey: String) = records[mediaKey]
            override suspend fun getByMediaKeys(mediaKeys: List<String>) = mediaKeys.mapNotNull { k -> records[k]?.let { k to it } }.toMap()
            override suspend fun upsert(record: PlaybackRecord) { records[record.media_key] = record }
            override suspend fun finishPlayback(mediaKey: String, positionMs: Long, durationMs: Long, watchProgress: Double, isCompleted: Long, lastPlayedAt: Long) = Unit
            override suspend fun updatePosition(mediaKey: String, positionMs: Long, watchProgress: Double, lastPlayedAt: Long) = Unit
            override suspend fun listPage(limit: Long, offset: Long) = records.values.toList()
            override suspend fun listAll() = records.values.toList()
            override suspend fun deleteByKey(mediaKey: String) { records.remove(mediaKey) }
            override suspend fun deleteByPrefix(prefix: String) = Unit
            override suspend fun deleteAll() = records.clear()
            override suspend fun count() = records.size.toLong()
        }
        val fakeSource = object : MediaSource {
            override val kind = MediaSourceKind.WEBDAV
            override val displayName = "DAV"
            override suspend fun listFolder(path: String) = emptyList<MediaEntry>()
            override suspend fun resolvePlayMedia(entry: MediaEntry) = PlayableMedia(
                url = "https://dav.example${entry.path}",
                title = entry.name,
                sourceKind = MediaSourceKind.WEBDAV,
                providerId = "WEBDAV",
                mediaKey = "webdav:c1:${entry.path}",
            )
            override suspend fun testConnection() = true
            override fun close() = Unit
        }

        val entry = MediaEntry(name = "Ep01.mkv", path = "/Anime/Ep01.mkv", isDirectory = false)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = PlaybackProgressWriter(writerScope)
        try {
            // Incognito must NOT write
            markBrowserEntryWatched(entry, "webdav:c1:/Anime/Ep01.mkv", fakeSource, null, fakeRepo, recordPlaybackHistory = false, progressWriter = writer)
            assertTrue(records.isEmpty())

            // Normal mode writes completed record serially
            markBrowserEntryWatched(entry, "webdav:c1:/Anime/Ep01.mkv", fakeSource, null, fakeRepo, recordPlaybackHistory = true, progressWriter = writer)
            val saved = records["webdav:c1:/Anime/Ep01.mkv"]
            assertNotNull(saved)
            assertEquals(1L, saved?.is_completed)
            assertEquals(1.0, saved?.watch_progress ?: 0.0, 0.001)

            // Mark unwatched deletes serially and notifies callback
            var notifiedKey: String? = null
            markBrowserEntryUnwatched(
                mediaKey = "webdav:c1:/Anime/Ep01.mkv",
                playbackRepository = fakeRepo,
                recordPlaybackHistory = true,
                progressWriter = writer,
                onNotifyHistoryRemoved = { notifiedKey = it },
            )
            assertNull(records["webdav:c1:/Anime/Ep01.mkv"])
            assertEquals("webdav:c1:/Anime/Ep01.mkv", notifiedKey)

            // Pure builder preserves existing duration_ms
            val existing = sampleRecord("webdav:c1:/Anime/Ep01.mkv", "WEBDAV", progress = 0.4, completed = 0L)
            val built = buildWatchedPlaybackRecord("webdav:c1:/Anime/Ep01.mkv", entry, null, existing, nowMs = 9_999L)
            assertEquals(120_000L, built.position_ms)
            assertEquals(120_000L, built.duration_ms)
            assertEquals(1L, built.is_completed)
        } finally {
            writer.closeAndJoin()
        }
    }

    // ==================== 6. Outro Skip, Folder Subtitle & Settings Guard Tests ====================

    private class FakeStubEngine : PlaybackEngine {
        override val engineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3
        override val kernelName: String = "Fake"
        val mutableState = MutableStateFlow(PlayerState(status = PlaybackStatus.PLAYING, durationMs = 150_000L))
        val mutablePosition = MutableStateFlow(0L)
        val mutableTracks = MutableStateFlow(TrackList())
        override val state: StateFlow<PlayerState> = mutableState
        override val position: StateFlow<Long> = mutablePosition
        override val mediaInfo: StateFlow<MediaInfo?> = MutableStateFlow(null)
        override val tracks: StateFlow<TrackList> = mutableTracks
        override val chapters: StateFlow<List<ChapterInfo>> = MutableStateFlow(emptyList())
        override val surfaceAttached: StateFlow<Boolean> = MutableStateFlow(true)
        override val userMessages: SharedFlow<String> = MutableSharedFlow()
        override val frameClockAnchor: StateFlow<FrameClockAnchor?> = MutableStateFlow(null)
        val selectedSubTrackIds = mutableListOf<Int>()

        override fun needsInit(): Boolean = false
        override fun init(config: PlayerConfig) = Unit
        override fun applyRuntimeConfig(config: PlayerConfig) = Unit
        override fun attachSurface(surface: Surface) = Unit
        override fun updateSurfaceSize(width: Int, height: Int) = Unit
        override fun detachSurface() = Unit
        override suspend fun beginSourceSwitch() = Unit
        override fun releaseAsync(): Deferred<Unit> = CompletableDeferred(Unit)
        override fun load(source: PlaybackMediaSource) = Unit
        override suspend fun awaitCurrentLoadTerminal(): PlaybackStatus = PlaybackStatus.READY
        override suspend fun startPlaybackAt(positionMs: Long?, autoUnpause: Boolean): Boolean = true
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long, exact: Boolean) = Unit
        override fun setVolume(volume: Int) = Unit
        override fun setMuted(muted: Boolean) = Unit
        override fun setRate(rate: Float) = Unit
        override fun forceError(message: String) = Unit
        override fun setAudioTrack(id: Int) = Unit
        override fun setSubtitleTrack(id: Int) { selectedSubTrackIds += id }
        override fun setVideoTrack(id: Int) = Unit
        override fun addExternalSubtitle(source: ExternalSubtitleSource, selectImmediately: Boolean, silent: Boolean) = Unit
        override fun applySubtitleStyle(style: SubtitleStyleConfig) = Unit
        override fun setSubtitleDelayMs(delayMs: Long) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setVideoAspectMode(mode: VideoAspectMode) = Unit
        override fun setVideoZoom(zoomFactor: Float) = Unit
        override suspend fun readLiveStats(): LivePlaybackStats = LivePlaybackStats()
        override fun close() = Unit
    }

    private class InMemoryFolderPrefsRepo(initial: Map<String, FolderPlaybackPrefs> = emptyMap()) : FolderPlaybackPrefsRepository {
        private val map = LinkedHashMap(initial)
        private val version = MutableStateFlow(0L)
        override val changeVersion: StateFlow<Long> = version
        override suspend fun get(folderKey: String, historyEnabled: Boolean): FolderPlaybackPrefs? =
            if (historyEnabled) map[folderKey] else null
        override suspend fun listAll(historyEnabled: Boolean): List<FolderPlaybackPrefs> =
            if (historyEnabled) map.values.toList() else emptyList()
        override suspend fun upsert(prefs: FolderPlaybackPrefs, historyEnabled: Boolean) {
            if (historyEnabled) map[prefs.folderKey] = prefs
        }
        override suspend fun upsertAllIfNewer(items: List<FolderPlaybackPrefs>, historyEnabled: Boolean) = Unit
        override suspend fun delete(folderKey: String) { map.remove(folderKey) }
        override suspend fun deleteByPrefix(prefix: String) {
            map.keys.filter { it.startsWith(prefix) }.forEach { map.remove(it) }
        }
        override suspend fun deleteAll() { map.clear() }
    }

    private class FakeBingeHost(
        initialUi: PlayerSessionUiState,
        initialSettings: PlayerSessionSettings = PlayerSessionSettings(),
        override var activeLoadRequestId: Long = 1L,
        private val navigator: PlaybackQueueNavigator = PlaybackQueueNavigator(kotlin.random.Random(42)),
    ) : BingeAndLoopHost {
        override var currentUiState: PlayerSessionUiState = initialUi
        override var latestSettings: PlayerSessionSettings = initialSettings
        val jumpedQueueIndices = mutableListOf<Int>()
        val internalSeeks = mutableListOf<Long>()
        val toasts = mutableListOf<String>()

        override fun effectivePersistHistory(): Boolean = true
        override fun hasNextEpisode(): Boolean =
            navigator.hasNext(currentUiState.queue, latestSettings.playback.playbackEndBehavior)
        override fun resolveNextEpisodeIndex(): Int? =
            navigator.peekNextAutoIndex(currentUiState.queue, latestSettings.playback.playbackEndBehavior)
        override fun updateUiState(transform: (PlayerSessionUiState) -> PlayerSessionUiState) {
            currentUiState = transform(currentUiState)
        }
        override fun updateRuntimeSettings(transform: (PlayerSessionSettings) -> PlayerSessionSettings) {
            latestSettings = transform(latestSettings)
        }
        override fun performInternalSeekTo(targetMs: Long) { internalSeeks += targetMs }
        override fun selectQueueIndexImmediate(index: Int) { jumpedQueueIndices += index }
        override fun showToast(message: String) { toasts += message }
    }

    @Test
    fun `OUTRO skip jumps immediately via selectQueueIndexImmediate and honors END_OF_EPISODE sleep timer`() = runBlocking {
        assertTrue(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.AUTO_NEXT, SleepTimerMode.OFF, hasNextEpisode = true))
        assertTrue(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.LOOP_LIST, SleepTimerMode.OFF, hasNextEpisode = true))
        assertTrue(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.SHUFFLE, SleepTimerMode.OFF, hasNextEpisode = true))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.AUTO_NEXT, SleepTimerMode.END_OF_EPISODE, hasNextEpisode = true))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.LOOP_LIST, SleepTimerMode.END_OF_EPISODE, hasNextEpisode = true))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.SHUFFLE, SleepTimerMode.END_OF_EPISODE, hasNextEpisode = true))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.LOOP_LIST, SleepTimerMode.OFF, hasNextEpisode = false))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.SHUFFLE, SleepTimerMode.OFF, hasNextEpisode = false))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.PAUSE, SleepTimerMode.OFF, hasNextEpisode = true))
        assertFalse(shouldOutroSkipJumpNextEpisode(PlaybackEndBehavior.REPEAT_ONE, SleepTimerMode.OFF, hasNextEpisode = true))

        val ep1 = PlayableMedia(url = "u1", title = "Ep01", sourceKind = MediaSourceKind.WEBDAV)
        val ep2 = PlayableMedia(url = "u2", title = "Ep02", sourceKind = MediaSourceKind.WEBDAV)
        val ep3 = PlayableMedia(url = "u3", title = "Ep03", sourceKind = MediaSourceKind.WEBDAV)
        val queue = PlaybackQueue(items = listOf(ep1, ep2), currentIndex = 0)
        val fakeEngine = FakeStubEngine()
        val switchable = SwitchablePlaybackEngine({ fakeEngine }, { fakeEngine }, PlaybackEngineKind.MEDIA3, Dispatchers.Unconfined)
        switchable.init(PlayerConfig())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeBingeHost(
                initialUi = PlayerSessionUiState(queue = queue, sleepTimerMode = SleepTimerMode.OFF),
                initialSettings = PlayerSessionSettings(playback = PlaybackPrefs(playbackEndBehavior = PlaybackEndBehavior.AUTO_NEXT)),
            )
            val coordinator = PlayerBingeAndLoopCoordinator(null, scope, switchable, host, InMemoryFolderPrefsRepo())
            val outro = SkipSegment("ch:outro", SkipSegmentKind.OUTRO, 120_000L, 140_000L, isManual = false)

            // Normal AUTO_NEXT -> immediate jump to index 1 with preserved skip toast
            coordinator.triggerSkipSegment(outro)
            assertEquals(listOf(1), host.jumpedQueueIndices)
            assertTrue(host.internalSeeks.isEmpty())
            assertEquals(listOf("Skipped outro · Playing next episode"), host.toasts)

            // LOOP_LIST on last episode wraps to index 0
            host.jumpedQueueIndices.clear()
            host.internalSeeks.clear()
            host.updateUiState { it.copy(queue = queue.copy(currentIndex = 1)) }
            host.updateRuntimeSettings { it.copy(playback = it.playback.copy(playbackEndBehavior = PlaybackEndBehavior.LOOP_LIST)) }
            coordinator.triggerSkipSegment(outro)
            assertEquals(listOf(0), host.jumpedQueueIndices)

            // SHUFFLE jumps to navigator-resolved next index rather than linear currentIndex + 1
            val shuffleQueue = PlaybackQueue(items = listOf(ep1, ep2, ep3), currentIndex = 0)
            val expectedShuffleNext = PlaybackQueueNavigator(kotlin.random.Random(42))
                .peekNextAutoIndex(shuffleQueue, PlaybackEndBehavior.SHUFFLE)
            host.jumpedQueueIndices.clear()
            host.updateUiState { it.copy(queue = shuffleQueue) }
            host.updateRuntimeSettings { it.copy(playback = it.playback.copy(playbackEndBehavior = PlaybackEndBehavior.SHUFFLE)) }
            coordinator.triggerSkipSegment(outro)
            assertEquals(listOf(expectedShuffleNext), host.jumpedQueueIndices)

            // END_OF_EPISODE sleep timer active -> must NOT jump next, seeks to durationMs - 500ms for EOF sleep pause
            host.jumpedQueueIndices.clear()
            host.internalSeeks.clear()
            host.toasts.clear()
            host.updateUiState { it.copy(queue = queue, sleepTimerMode = SleepTimerMode.END_OF_EPISODE) }
            host.updateRuntimeSettings { it.copy(playback = it.playback.copy(playbackEndBehavior = PlaybackEndBehavior.AUTO_NEXT)) }
            coordinator.triggerSkipSegment(outro)
            assertTrue(host.jumpedQueueIndices.isEmpty())
            assertEquals(listOf(149_500L), host.internalSeeks)
        } finally {
            scope.cancel()
            switchable.releaseAndAwait()
        }
    }

    @Test
    fun `tryApplyFolderTracks locks userPickedSubtitle for OFF on empty tracks and for embedded match`() = runBlocking {
        val fakeEngine = FakeStubEngine()
        val switchable = SwitchablePlaybackEngine({ fakeEngine }, { fakeEngine }, PlaybackEngineKind.MEDIA3, Dispatchers.Unconfined)
        switchable.init(PlayerConfig())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val folderKey = "webdav:c1:/Anime"
            val prepared = PreparedEpisodeInfo(
                playUrl = "https://example.test/Anime/ep02.mkv",
                recordUrl = "https://example.test/Anime/ep02.mkv",
                recordKey = "webdav:c1:/Anime/ep02.mkv",
                recordTitle = "ep02.mkv",
                playTitle = "ep02.mkv",
                headers = emptyMap(),
                httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
                contentUri = null,
                mediaKey = "webdav:c1:/Anime/ep02.mkv",
                sourceKind = MediaSourceKind.WEBDAV,
                providerId = "WEBDAV",
                fileSizeBytes = null,
                metadataBag = null,
                initialPositionMs = 0L,
            )

            // Case 1: folder prefers OFF, subtitle trackList is empty -> disables immediately & locks userPickedSubtitle
            val offRepo = InMemoryFolderPrefsRepo(
                mapOf(folderKey to FolderPlaybackPrefs(folderKey, subtitleTrackSignature = FolderTrackSignatureMatcher.SUBTITLE_OFF_SIGNATURE)),
            )
            val offHost = FakeBingeHost(initialUi = PlayerSessionUiState(), activeLoadRequestId = 1L)
            val offCoord = PlayerBingeAndLoopCoordinator(null, scope, switchable, offHost, offRepo)
            fakeEngine.mutableTracks.value = TrackList(subtitle = emptyList())
            offCoord.onNewEpisode(1L, keepActiveExtensions = false)
            offCoord.onEpisodePrepared(1L, prepared)
            assertEquals(listOf(0), fakeEngine.selectedSubTrackIds)
            assertTrue(offHost.currentUiState.userPickedSubtitle)

            // Case 2: folder prefers embedded subtitle (id > 0) -> selects embedded track & locks userPickedSubtitle
            fakeEngine.selectedSubTrackIds.clear()
            val embRepo = InMemoryFolderPrefsRepo(
                mapOf(folderKey to FolderPlaybackPrefs(folderKey, subtitleTrackSignature = "chi|simplified chinese|emb")),
            )
            val embHost = FakeBingeHost(initialUi = PlayerSessionUiState(), activeLoadRequestId = 2L)
            val embCoord = PlayerBingeAndLoopCoordinator(null, scope, switchable, embHost, embRepo)
            fakeEngine.mutableTracks.value = TrackList(
                subtitle = listOf(
                    TrackInfo(7, TrackType.SUBTITLE, "Simplified Chinese", "chi", "ass", external = false, selected = false),
                ),
            )
            embCoord.onNewEpisode(2L, keepActiveExtensions = false)
            embCoord.onEpisodePrepared(2L, prepared)
            assertEquals(listOf(7), fakeEngine.selectedSubTrackIds)
            assertTrue(embHost.currentUiState.userPickedSubtitle)
        } finally {
            scope.cancel()
            switchable.releaseAndAwait()
        }
    }

    @Test
    fun `PlayerSessionSettings mergeGlobalUpdate preserves autoSkipIntro and autoSkipOutro overrides`() {
        val prevGlobal = PlayerSessionSettings(
            playback = PlaybackPrefs(autoSkipIntro = false, autoSkipOutro = false, cacheSize = 32),
        )
        val currentSession = PlayerSessionSettings(
            playback = PlaybackPrefs(autoSkipIntro = true, autoSkipOutro = true, cacheSize = 32),
        )
        val incomingUnrelated = PlayerSessionSettings(
            playback = PlaybackPrefs(autoSkipIntro = false, autoSkipOutro = false, cacheSize = 64),
        )
        val merged = currentSession.mergeGlobalUpdate(prevGlobal, incomingUnrelated)
        assertTrue(merged.playback.autoSkipIntro)
        assertTrue(merged.playback.autoSkipOutro)
        assertEquals(64, merged.playback.cacheSize)

        val incomingChanged = PlayerSessionSettings(
            playback = PlaybackPrefs(autoSkipIntro = true, autoSkipOutro = false, cacheSize = 64),
        )
        val mergedChanged = currentSession.mergeGlobalUpdate(
            previousGlobal = PlayerSessionSettings(playback = PlaybackPrefs(autoSkipIntro = false, autoSkipOutro = true)),
            incoming = incomingChanged,
        )
        assertTrue(mergedChanged.playback.autoSkipIntro)
        assertFalse(mergedChanged.playback.autoSkipOutro)
    }
}
