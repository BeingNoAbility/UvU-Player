package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.player.MpvRemoteFdAccessSession
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerSessionAndOverlayPolicyTest {

    @Test
    fun `in-place episode switch persists previous episode completion and progress deterministically`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        val repo = PlaybackRecordRepositoryImpl.forDatabase(UvuPureDatabase(driver))

        val ep1 = ActiveEpisodeSnapshot(
            recordKey = "webdav:c1:/ep1.mkv",
            providerId = "WEBDAV",
            mediaIdentityUrl = "https://nas.example.test/ep1.mkv",
            contentUri = null,
            recordTitle = "EP 01",
            lastValidPositionMs = 1_410_000L,
            lastValidDurationMs = 1_440_000L,
        )

        // EOF AUTO_NEXT saves ep1 with is_completed=1 and full duration even if current position reported 0
        assertTrue(
            persistEpisodePlaybackProgress(
                episode = ep1,
                positionMs = 0L,
                durationMs = 0L,
                eof = true,
                recordRepo = repo,
            ),
        )
        val savedEp1 = repo.getByMediaKey(ep1.recordKey)
        assertNotNull(savedEp1)
        assertEquals(1L, savedEp1.is_completed)
        assertEquals(1_440_000L, savedEp1.position_ms)
        assertEquals(1.0, savedEp1.watch_progress, 0.0001)

        // Manual switch mid-episode saves partial progress with is_completed=0
        val ep2 = ActiveEpisodeSnapshot(
            recordKey = "webdav:c1:/ep2.mkv",
            providerId = "WEBDAV",
            mediaIdentityUrl = "https://nas.example.test/ep2.mkv",
            contentUri = null,
            recordTitle = "EP 02",
        )
        assertTrue(
            persistEpisodePlaybackProgress(
                episode = ep2,
                positionMs = 300_000L,
                durationMs = 1_440_000L,
                eof = false,
                recordRepo = repo,
            ),
        )
        val savedEp2 = repo.getByMediaKey(ep2.recordKey)
        assertNotNull(savedEp2)
        assertEquals(0L, savedEp2.is_completed)
        assertEquals(300_000L, savedEp2.position_ms)

        // Zero-position non-EOF episode does not create noisy 0ms record
        val ep3 = ActiveEpisodeSnapshot(
            recordKey = "webdav:c1:/ep3.mkv",
            providerId = "WEBDAV",
            mediaIdentityUrl = "https://nas.example.test/ep3.mkv",
            contentUri = null,
            recordTitle = "EP 03",
        )
        assertFalse(
            persistEpisodePlaybackProgress(
                episode = ep3,
                positionMs = 0L,
                durationMs = 1_440_000L,
                eof = false,
                recordRepo = repo,
            ),
        )
        assertNull(repo.getByMediaKey(ep3.recordKey))
    }

    @Test
    fun `DelegatingMpvRemoteFdAccess switches dynamically from WebDAV to SMB and retires old session cleanly`() = runBlocking {
        val events = mutableListOf<String>()
        var smbSessionClosed = false
        var smbSessionAborted = false
        val smbSession = object : MpvRemoteFdAccessSession {
            override suspend fun prepare(target: PreparedPlaybackTarget) {
                events += "smb:prepare:${target.url}"
            }
            override fun openReadOnly(url: String): Int? = if (url.startsWith("smbfd://")) 42 else null
            override fun abortActive() {
                smbSessionAborted = true
                events += "smb:abort"
            }
            override fun close() {
                smbSessionClosed = true
                events += "smb:close"
            }
        }

        val delegate = DelegatingMpvRemoteFdAccess { providerId ->
            when (providerId) {
                "SMB" -> smbSession
                else -> null
            }
        }

        // Start with WebDAV (no remote FD delegate needed)
        assertNull(delegate.switchProvider("WEBDAV"))
        assertFalse(delegate.hasActiveDelegate())
        assertNull(delegate.openReadOnly("https://dav.example.test/ep1.mkv"))

        // Switch via onNewIntent to SMB on the SAME engine -> SMB delegate activates dynamically
        assertNull(delegate.switchProvider("SMB"))
        assertTrue(delegate.hasActiveDelegate())
        delegate.prepare(
            PreparedPlaybackTarget(
                url = "smbfd://conn1/anime/ep1.mkv",
                providerId = "SMB",
                sourceKind = MediaSourceKind.SMB,
            ),
        )
        assertEquals(listOf("smb:prepare:smbfd://conn1/anime/ep1.mkv"), events)
        assertEquals(42, delegate.openReadOnly("smbfd://conn1/anime/ep1.mkv"))
        // Switching SMB -> SMB reuses the active delegate without retiring it
        assertNull(delegate.switchProvider("SMB"))
        assertFalse(smbSessionClosed)

        // Switch SMB -> LOCAL returns the previous SMB delegate for controlled abort + close
        val retired = delegate.switchProvider("LOCAL")
        assertEquals(smbSession, retired)
        delegate.abortActive()
        assertTrue(smbSessionAborted)
        delegate.finishRetire(retired)
        assertTrue(smbSessionClosed)
        assertNull(delegate.openReadOnly("smbfd://conn1/anime/ep1.mkv"))
    }

    @Test
    fun `PORTRAIT_COMPANION suppresses duplicate opensSideDrawer actions for companion extensions only`() {
        val actions = listOf(
            ControlBarActionSlotItem(
                extensionId = "anime-danmaku",
                action = ExtensionControlAction("toggle", "弹幕", ExtensionActionIcon.SUBTITLES, onClick = {}),
            ),
            ControlBarActionSlotItem(
                extensionId = "anime-danmaku",
                action = ExtensionControlAction("comments", "评论", ExtensionActionIcon.COMMENT, opensSideDrawer = true, onClick = {}),
            ),
            ControlBarActionSlotItem(
                extensionId = "other-ext",
                action = ExtensionControlAction("other-drawer", "侧栏", ExtensionActionIcon.EXTENSION, opensSideDrawer = true, onClick = {}),
            ),
        )

        val portraitFiltered = filterControlBarActionsForPresentation(
            actions = actions,
            presentation = PlayerPresentation.PORTRAIT_COMPANION,
            portraitCompanionExtIds = setOf("anime-danmaku"),
        )
        assertEquals(listOf("toggle", "other-drawer"), portraitFiltered.map { it.action.actionId })

        val fullscreenUnfiltered = filterControlBarActionsForPresentation(
            actions = actions,
            presentation = PlayerPresentation.FULLSCREEN,
            portraitCompanionExtIds = setOf("anime-danmaku"),
        )
        assertEquals(listOf("toggle", "comments", "other-drawer"), fullscreenUnfiltered.map { it.action.actionId })
    }

    @Test
    fun `modal or drawer suppresses SPACE INFO and extension key forwarding while BackKeyEventSymmetryFilter pairs DOWN and UP`() {
        assertEquals(
            TvRemoteKeyCommand.NONE,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_SPACE, 0, hudVisible = false, hasModalOrDrawer = true).command,
        )
        assertEquals(
            TvRemoteKeyCommand.NONE,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_INFO, 0, hudVisible = false, hasModalOrDrawer = true).command,
        )
        // When ONLY TechInfoPanel is open, pressing INFO again must toggle it closed
        assertEquals(
            TvRemoteKeyCommand.TOGGLE_INFO,
            resolveTvRemoteKeyDown(
                KeyEvent.KEYCODE_INFO,
                0,
                hudVisible = false,
                hasModalOrDrawer = true,
                infoPanelOnlyOpen = true,
            ).command,
        )
        assertEquals(
            TvRemoteKeyCommand.NONE,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_CAPTIONS, 0, hudVisible = false, hasModalOrDrawer = true).command,
        )
        // Without modal/drawer, keys remain active
        assertEquals(
            TvRemoteKeyCommand.PLAY_PAUSE,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_SPACE, 0, hudVisible = false, hasModalOrDrawer = false).command,
        )
        assertEquals(
            TvRemoteKeyCommand.TOGGLE_INFO,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_INFO, 0, hudVisible = false, hasModalOrDrawer = false).command,
        )
        assertEquals(
            TvRemoteKeyCommand.FORWARD_TO_EXTENSION,
            resolveTvRemoteKeyDown(KeyEvent.KEYCODE_CAPTIONS, 0, hudVisible = false, hasModalOrDrawer = false).command,
        )

        // Back key symmetry filter: consumed DOWN swallows repeats & paired UP; unconsumed DOWN leaves UP untouched
        val filter = BackKeyEventSymmetryFilter()
        assertTrue(filter.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, repeatCount = 0) { true })
        assertTrue(filter.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, repeatCount = 1) { error("repeat DOWN must not re-invoke onKeyDown") })
        assertTrue(filter.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP) { error("must not invoke onKeyDown for UP") })
        // Next BACK DOWN unconsumed -> paired UP must NOT be swallowed
        assertFalse(filter.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, repeatCount = 0) { false })
        assertFalse(filter.dispatch(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP) { error("must not invoke onKeyDown for UP") })
    }

    @Test
    fun `VideoZoomThrottleState throttles sub-threshold rapid zoom events and flushes final zoom`() {
        val throttler = VideoZoomThrottleState()
        assertEquals("0.050", throttler.onZoomFactor(1.05f, nowMs = 100L))
        // Small delta within 50ms window is suppressed
        assertNull(throttler.onZoomFactor(1.003f, nowMs = 120L))
        // Final flush emits pending exact value
        assertEquals("0.053", throttler.flushPending())
        assertNull(throttler.flushPending())
        // Clamped within [-1.0, 2.0]
        assertEquals("2.000", throttler.onZoomFactor(5.0f, nowMs = 200L))
        throttler.reset()
        assertEquals(0f, throttler.currentZoom)
    }
}
