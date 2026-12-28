package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import io.github.beingnoability.uvuplayer.ui.local.localPathToCrumbs
import io.github.beingnoability.uvuplayer.ui.navigation.MediaBrowserRoute
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerPipGestureAndTimerPolicyTest {

    @Test
    fun `clampPipAspectRatio clamps ultrawide and vertical ratios into Android legal bounds`() {
        // 2.40:1 cinema ultrawide -> clamped to 239:100
        assertEquals(239 to 100, clampPipAspectRatio(3840, 1600))
        // 9:19 tall vertical -> clamped to 100:239
        assertEquals(100 to 239, clampPipAspectRatio(900, 2400))
        // Normal 16:9 stays inside bounds (~1.778)
        val (w, h) = clampPipAspectRatio(1920, 1080)
        val ratio = w.toDouble() / h.toDouble()
        assertTrue(ratio in (100.0 / 239.0)..(239.0 / 100.0))
        // Invalid/zero falls back safely to 16:9
        assertEquals(16 to 9, clampPipAspectRatio(0, 0))
    }

    @Test
    fun `shouldAutoEnterPip allows only mobile non-finishing active playback`() {
        assertTrue(shouldAutoEnterPip(isTv = false, isFinishing = false, isPlaying = true))
        assertFalse(shouldAutoEnterPip(isTv = true, isFinishing = false, isPlaying = true))
        assertFalse(shouldAutoEnterPip(isTv = false, isFinishing = true, isPlaying = true))
        assertFalse(shouldAutoEnterPip(isTv = false, isFinishing = false, isPlaying = false))
    }

    @Test
    fun `resolvePlayerPresentation forces FULLSCREEN in PiP mode even with portrait companion`() {
        assertEquals(
            PlayerPresentation.FULLSCREEN,
            resolvePlayerPresentation(
                hasPortraitCompanion = true,
                fullscreenRequested = false,
                isPortraitOrientation = true,
                isTv = false,
                isInPipMode = true,
            ),
        )
    }

    @Test
    fun `vertical video including rotated 1920x1080 defaults to portrait FULLSCREEN with vertical gesture dead zone`() {
        val rawVertical = io.github.beingnoability.uvuplayer.core.player.MediaInfo(width = 1080, height = 1920, rotation = 0)
        assertTrue(rawVertical.isVerticalVideo)
        assertEquals(1080, rawVertical.effectiveDisplayWidth)
        assertEquals(1920, rawVertical.effectiveDisplayHeight)

        val rotatedPhoneClip = io.github.beingnoability.uvuplayer.core.player.MediaInfo(width = 1920, height = 1080, rotation = 90)
        assertTrue(rotatedPhoneClip.isVerticalVideo)
        assertEquals(1080, rotatedPhoneClip.effectiveDisplayWidth)
        assertEquals(1920, rotatedPhoneClip.effectiveDisplayHeight)

        val landscapeClip = io.github.beingnoability.uvuplayer.core.player.MediaInfo(width = 1920, height = 1080, rotation = 180)
        assertFalse(landscapeClip.isVerticalVideo)

        assertEquals(
            PlayerPresentation.FULLSCREEN,
            resolvePlayerPresentation(
                hasPortraitCompanion = true,
                fullscreenRequested = false,
                isPortraitOrientation = true,
                isTv = false,
                isInPipMode = false,
                isVerticalVideo = rotatedPhoneClip.isVerticalVideo,
            ),
        )
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = rotatedPhoneClip.effectiveDisplayWidth,
                    videoHeight = rotatedPhoneClip.effectiveDisplayHeight,
                    alreadyAppliedForEpisode = false,
                ),
            ),
        )
        assertTrue(
            shouldBlockPlayerGesture(
                presentation = PlayerPresentation.FULLSCREEN,
                intent = PlayerGestureIntent.VERTICAL_DRAG,
                isPortraitOrientation = true,
                downY = 12f,
                height = 2000f,
                topDeadZone = 80f,
                bottomDeadZone = 80f,
            ),
        )
        assertFalse(
            shouldBlockPlayerGesture(
                presentation = PlayerPresentation.PORTRAIT_COMPANION,
                intent = PlayerGestureIntent.VERTICAL_DRAG,
                isPortraitOrientation = true,
                downY = 12f,
                height = 600f,
                topDeadZone = 80f,
                bottomDeadZone = 80f,
            ),
        )
    }

    @Test
    fun `advanceDoubleTapSeek accumulates taps 2 3 4 inside continuation window`() {
        val tap2 = advanceDoubleTapSeek(
            current = DoubleTapSeekState(),
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 1_000L,
            currentPositionMs = 60_000L,
            durationMs = 300_000L,
        )
        assertEquals(10_000L, tap2.accumulatedDeltaMs)
        assertEquals(70_000L, tap2.targetMs)

        val tap3 = advanceDoubleTapSeek(
            current = tap2,
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 1_400L,
            currentPositionMs = 60_000L,
            durationMs = 300_000L,
        )
        assertEquals(20_000L, tap3.accumulatedDeltaMs)
        assertEquals(80_000L, tap3.targetMs)

        val tap4 = advanceDoubleTapSeek(
            current = tap3,
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 1_900L,
            currentPositionMs = 60_000L,
            durationMs = 300_000L,
        )
        assertEquals(30_000L, tap4.accumulatedDeltaMs)
        assertEquals(90_000L, tap4.targetMs)
    }

    @Test
    fun `advanceDoubleTapSeek honors custom 5s 15s and 30s steps with bounds clamping`() {
        // 5s step forward accumulation
        val s5a = advanceDoubleTapSeek(
            current = DoubleTapSeekState(),
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 1_000L,
            currentPositionMs = 40_000L,
            durationMs = 100_000L,
            stepDeltaMs = 5_000L,
        )
        val s5b = advanceDoubleTapSeek(
            current = s5a,
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 1_300L,
            currentPositionMs = 40_000L,
            durationMs = 100_000L,
            stepDeltaMs = 5_000L,
        )
        assertEquals(10_000L, s5b.accumulatedDeltaMs)
        assertEquals(50_000L, s5b.targetMs)

        // 15s step rewind clamps cleanly at 0ms
        val s15a = advanceDoubleTapSeek(
            current = DoubleTapSeekState(),
            zone = DoubleTapZone.LEFT_REWIND,
            nowMs = 2_000L,
            currentPositionMs = 20_000L,
            durationMs = 100_000L,
            stepDeltaMs = 15_000L,
        )
        assertEquals(-15_000L, s15a.accumulatedDeltaMs)
        assertEquals(5_000L, s15a.targetMs)
        val s15b = advanceDoubleTapSeek(
            current = s15a,
            zone = DoubleTapZone.LEFT_REWIND,
            nowMs = 2_400L,
            currentPositionMs = 20_000L,
            durationMs = 100_000L,
            stepDeltaMs = 15_000L,
        )
        assertEquals(-30_000L, s15b.accumulatedDeltaMs)
        assertEquals(0L, s15b.targetMs)

        // 30s step forward clamps cleanly at durationMs
        val s30a = advanceDoubleTapSeek(
            current = DoubleTapSeekState(),
            zone = DoubleTapZone.RIGHT_FORWARD,
            nowMs = 3_000L,
            currentPositionMs = 80_000L,
            durationMs = 100_000L,
            stepDeltaMs = 30_000L,
        )
        assertEquals(30_000L, s30a.accumulatedDeltaMs)
        assertEquals(100_000L, s30a.targetMs)
    }

    @Test
    fun `SettingBounds sanitizeDoubleTapSeekSeconds accepts presets and rejects invalid values`() {
        for (preset in listOf(5, 10, 15, 30)) {
            assertEquals(preset, SettingBounds.sanitizeDoubleTapSeekSeconds(preset))
        }
        for (invalid in listOf(0, -1, 7, 999, null)) {
            assertEquals(10, SettingBounds.sanitizeDoubleTapSeekSeconds(invalid))
            assertEquals(15, SettingBounds.sanitizeDoubleTapSeekSeconds(invalid, fallback = 15))
            assertEquals(10, SettingBounds.sanitizeDoubleTapSeekSeconds(invalid, fallback = 42))
        }
    }

    @Test
    fun `resolvePostPauseEofAction covers all 5 playback modes across single multi and sleep timer`() {
        // Sleep timer END_OF_EPISODE always wins across every mode
        for (mode in PlaybackEndBehavior.entries) {
            assertEquals(
                PostPauseEofAction.SLEEP_TIMER_END_OF_EPISODE,
                resolvePostPauseEofAction(SleepTimerMode.END_OF_EPISODE, mode, hasNextEpisode = true),
            )
            assertEquals(
                PostPauseEofAction.SLEEP_TIMER_END_OF_EPISODE,
                resolvePostPauseEofAction(SleepTimerMode.END_OF_EPISODE, mode, hasNextEpisode = false),
            )
        }

        // REPEAT_ONE always loops regardless of hasNextEpisode
        assertEquals(
            PostPauseEofAction.REPEAT_ONE,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.REPEAT_ONE, hasNextEpisode = true),
        )
        assertEquals(
            PostPauseEofAction.REPEAT_ONE,
            resolvePostPauseEofAction(SleepTimerMode.MINUTES_15, PlaybackEndBehavior.REPEAT_ONE, hasNextEpisode = false),
        )

        // AUTO_NEXT, LOOP_LIST, SHUFFLE advance when hasNextEpisode is true, else TERMINAL_PAUSE
        for (mode in listOf(PlaybackEndBehavior.AUTO_NEXT, PlaybackEndBehavior.LOOP_LIST, PlaybackEndBehavior.SHUFFLE)) {
            assertEquals(
                PostPauseEofAction.AUTO_NEXT,
                resolvePostPauseEofAction(SleepTimerMode.OFF, mode, hasNextEpisode = true),
            )
            assertEquals(
                PostPauseEofAction.TERMINAL_PAUSE,
                resolvePostPauseEofAction(SleepTimerMode.OFF, mode, hasNextEpisode = false),
            )
        }

        // PAUSE always ends at TERMINAL_PAUSE
        assertEquals(
            PostPauseEofAction.TERMINAL_PAUSE,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.PAUSE, hasNextEpisode = true),
        )
        assertEquals(
            PostPauseEofAction.TERMINAL_PAUSE,
            resolvePostPauseEofAction(SleepTimerMode.OFF, PlaybackEndBehavior.PAUSE, hasNextEpisode = false),
        )
    }

    @Test
    fun `shouldShowAuthorizeExternalLocalFolder enforces EXTERNAL content URI no-queue and SAF handler`() {
        assertTrue(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertTrue(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "CONTENT://com.android.externalstorage.documents/document/primary%3AMovies%2Fep1.mkv",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = true,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.LOCAL,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.WEBDAV,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = null,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "file:///storage/emulated/0/Movies/ep1.mkv",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "https://example.test/video.mp4",
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = null,
                hasOpenDocumentTreeHandler = true,
            ),
        )
        assertFalse(
            shouldShowAuthorizeExternalLocalFolder(
                hasQueue = false,
                sourceKind = MediaSourceKind.EXTERNAL,
                contentUri = "content://media/external/video/media/42",
                hasOpenDocumentTreeHandler = false,
            ),
        )
    }

    @Test
    fun `stepBlindSeekPreview accumulates and BACK cancels during pending window`() {
        val s1 = stepBlindSeekPreview(null, currentPositionMs = 120_000L, durationMs = 600_000L, deltaMs = 10_000L)
        val s2 = stepBlindSeekPreview(s1, currentPositionMs = 120_000L, durationMs = 600_000L, deltaMs = 15_000L)
        val s3 = stepBlindSeekPreview(s2, currentPositionMs = 120_000L, durationMs = 600_000L, deltaMs = 30_000L)
        assertEquals(55_000L, s3.accumulatedDeltaMs)
        assertEquals(175_000L, s3.targetPositionMs)

        assertEquals(
            TvRemoteKeyCommand.CLOSE_TOP_OVERLAY,
            resolveTvRemoteKeyDown(
                keyCode = KeyEvent.KEYCODE_BACK,
                repeatCount = 0,
                hudVisible = false,
                hasModalOrDrawer = false,
                hasPendingBlindSeek = true,
            ).command,
        )
        assertEquals(
            TvRemoteKeyCommand.STOP_AND_EXIT,
            resolveTvRemoteKeyDown(
                keyCode = KeyEvent.KEYCODE_MEDIA_STOP,
                repeatCount = 0,
                hudVisible = false,
                hasModalOrDrawer = false,
            ).command,
        )
    }

    @Test
    fun `chapter lookup and seek preview label include active chapter title`() {
        val chapters = listOf(
            ChapterInfo(0, "Prologue", 0L),
            ChapterInfo(1, "OP", 90_000L),
            ChapterInfo(2, "Part A", 180_000L),
        )
        assertEquals("OP", findChapterAtPosition(chapters, 120_000L)?.title)
        val preview = formatSeekPreviewLabel(targetMs = 120_000L, deltaMs = 30_000L, chapters = chapters)
        assertTrue(preview.contains("+30s"))
        assertTrue(preview.contains("02:00"))
        assertTrue(preview.contains("OP"))
    }

    @Test
    fun `sleep timer badge formatting covers all modes`() {
        assertNull(formatSleepTimerBadge(SleepTimerMode.OFF, null))
        assertEquals("End of ep", formatSleepTimerBadge(SleepTimerMode.END_OF_EPISODE, null))
        assertEquals("14:05", formatSleepTimerBadge(SleepTimerMode.MINUTES_15, 845))
    }

    @Test
    fun `MediaBrowserRoute encodes and decodes deep initialPath safely`() {
        val route = MediaBrowserRoute.create(
            providerId = "WEBDAV",
            itemId = "conn-1",
            initialPath = "/动画/2026新番/S01 (100%)/",
        )
        assertEquals("WEBDAV", route.decodeProviderId())
        assertEquals("conn-1", route.decodeItemId())
        assertEquals("/动画/2026新番/S01 (100%)/", route.decodeInitialPath())

        val rootRoute = MediaBrowserRoute.create("SMB", "smb-1")
        assertNull(rootRoute.decodeInitialPath())

        val crumbs = localPathToCrumbs("/storage/emulated/0/Movies", "Movies", "/storage/emulated/0/Movies/Anime/2026")
        assertEquals(listOf("Movies", "Anime", "2026"), crumbs.map { it.name })
    }

    @Test
    fun `PinnedFolderRepository supports generic upsert unpin and cascade deleteBySource`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            UvuPureDatabase.Schema.create(driver)
            val repo = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(UvuPureDatabase(driver)))
            repo.pin("WEBDAV", "c1", "/Anime/2026/", "2026新番")
            repo.pin("SMB", "s1", "/Movies/", "Movies")
            assertTrue(repo.isPinned("WEBDAV", "c1", "/Anime/2026/"))
            assertEquals(2, repo.listAll().size)

            repo.deleteBySource("WEBDAV", "c1")
            assertFalse(repo.isPinned("WEBDAV", "c1", "/Anime/2026/"))
            assertEquals(1, repo.listAll().size)

            repo.unpin("SMB", "s1", "/Movies/")
            assertTrue(repo.listAll().isEmpty())
        } finally {
            driver.close()
        }
    }
}
