package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.toDisplayMessage

import android.view.KeyEvent
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiUxPolishContractTest {

    @Test
    fun `computeAssRenderSize swaps portrait limits to prevent 273p blur while keeping landscape caps`() {
        // 1080x2400 portrait phone (64-bit): capped to 1080x1920 -> 864x1920 (NOT 486x1080 / 273p!)
        val (pw, ph) = computeAssRenderSize(containerW = 1080, containerH = 2400, isConstrainedMemory = false)
        assertEquals(864, pw)
        assertEquals(1920, ph)

        // 1080x1920 portrait phone: native 1:1
        assertEquals(1080 to 1920, computeAssRenderSize(1080, 1920, isConstrainedMemory = false))

        // 1080x2400 constrained 32-bit portrait: capped to 720x1280 -> 576x1280
        assertEquals(576 to 1280, computeAssRenderSize(1080, 2400, isConstrainedMemory = true))

        // Landscape 1920x1080 & 4K TV constrained 3840x2160 unchanged
        assertEquals(1920 to 1080, computeAssRenderSize(1920, 1080, isConstrainedMemory = false))
        assertEquals(1280 to 720, computeAssRenderSize(3840, 2160, isConstrainedMemory = true))
    }

    @Test
    fun `formatTrackCodecBadge and trackLabel normalize Media3 MIME, external ext, and MPV FFmpeg names`() {
        assertEquals("ASS", formatTrackCodecBadge("text/x-ssa"))
        assertEquals("ASS", formatTrackCodecBadge("text/x-ass"))
        assertEquals("ASS", formatTrackCodecBadge("ass"))
        assertEquals("SRT", formatTrackCodecBadge("application/x-subrip"))
        assertEquals("SRT", formatTrackCodecBadge("subrip"))
        assertEquals("VTT", formatTrackCodecBadge("text/vtt"))
        assertEquals("PGS", formatTrackCodecBadge("hdmv_pgs_subtitle"))
        assertEquals("PGS", formatTrackCodecBadge("application/pgs"))
        assertEquals("PGS", formatTrackCodecBadge("sup"))
        assertEquals("VobSub", formatTrackCodecBadge("dvd_subtitle"))
        assertEquals("VobSub", formatTrackCodecBadge("application/vobsub"))
        assertEquals("EAC3", formatTrackCodecBadge("audio/eac3"))
        assertEquals("EAC3", formatTrackCodecBadge("e-ac-3"))
        assertEquals("AC3", formatTrackCodecBadge("audio/ac3"))
        assertEquals("TrueHD", formatTrackCodecBadge("audio/true-hd"))
        assertEquals("TrueHD", formatTrackCodecBadge("truehd"))
        assertEquals("DTS", formatTrackCodecBadge("audio/vnd.dts.hd"))
        assertEquals("FLAC", formatTrackCodecBadge("audio/flac"))
        assertEquals("PCM", formatTrackCodecBadge("pcm_s24le"))
        assertNull(formatTrackCodecBadge(null))
        assertNull(formatTrackCodecBadge("   "))

        val pgTrack = TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "简体中文", lang = "chi", codec = "hdmv_pgs_subtitle")
        assertEquals("简体中文 · chi · PGS", trackLabel(pgTrack))

        // Title already mentioning ASS must not duplicate "· ASS"
        val dedupTrack = TrackInfo(id = 2, type = TrackType.SUBTITLE, title = "简日双语 ASS", lang = "zho", codec = "text/x-ssa")
        assertEquals("简日双语 ASS · zho", trackLabel(dedupTrack))

        // Word-boundary dedup: substrings like "Classroom" / "Assassination" / "Isaac" must NOT strip "· ASS" or "· AAC"
        val classroomTrack = TrackInfo(id = 4, type = TrackType.SUBTITLE, title = "Classroom of the Elite", codec = "text/x-ssa")
        assertEquals("Classroom of the Elite · ASS", trackLabel(classroomTrack))
        val assassinationTrack = TrackInfo(id = 5, type = TrackType.SUBTITLE, title = "Assassination Classroom", codec = "ass")
        assertEquals("Assassination Classroom · ASS", trackLabel(assassinationTrack))
        val isaacAudio = TrackInfo(id = 6, type = TrackType.AUDIO, title = "Isaac", codec = "audio/mp4a-latm")
        assertEquals("Isaac · AAC", trackLabel(isaacAudio))

        // dvbsub maps to DVB (distinct from PGS)
        assertEquals("DVB", formatTrackCodecBadge("dvbsub"))
        assertEquals("DVB", formatTrackCodecBadge("dvb_subtitle"))

        val extTrack = TrackInfo(id = 3, type = TrackType.SUBTITLE, title = "ep01.srt", codec = "srt", external = true)
        assertEquals("ep01.srt · External", trackLabel(extTrack))
    }

    @Test
    fun `validateExternalSubtitleFileName accepts valid extensions and strictly rejects non-subtitle files`() {
        listOf("ep01.ass", "ep01.SSA", "movie.srt", "sub.vtt", "bluray.sup").forEach { valid ->
            assertTrue(validateExternalSubtitleFileName(valid).isSuccess, "should accept $valid")
        }

        // Non-subtitle files must NEVER silently fallback to "ass"
        listOf("photo.jpg", "document.pdf", "video.mkv", "noextension", "", "   ", null).forEach { invalid ->
            assertTrue(validateExternalSubtitleFileName(invalid).isFailure, "must reject $invalid")
        }

        // .idx and bare .sub via SAF return clear guidance to sibling picker
        listOf("movie.idx", "movie.sub", "MOVIE.SUB").forEach { vobsub ->
            val res = validateExternalSubtitleFileName(vobsub)
            assertTrue(res.isFailure, "must reject $vobsub")
            assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("Pick from Folder"))
        }
    }

    @Test
    fun `PlaybackIntent allows pausing during active buffering and resuming afterwards`() {
        val intent = PlaybackIntent(
            loadId = 1L,
            foreground = true,
            surfaceAttached = true,
            userWantPlay = true,
            resumeApplied = true,
        )
        val bufferingPlaying = PlayerState(
            status = PlaybackStatus.PLAYING,
            paused = false,
            buffering = true,
        )
        val pausedIntent = intent.onUserPause()
        assertEquals(PlaybackAction.PAUSE, reconcile(pausedIntent, bufferingPlaying))

        val bufferingPaused = bufferingPlaying.copy(paused = true)
        assertEquals(PlaybackAction.NONE, reconcile(pausedIntent, bufferingPaused))
        assertEquals(PlaybackAction.PLAY, reconcile(pausedIntent.onUserPlay(), bufferingPaused))
    }

    @Test
    fun `PlayerOverlayState prioritizes AUTO_NEXT countdown above playback error and counts as non-info modal`() {
        val countdownOnly = PlayerOverlayState(hasAutoNextCountdown = true)
        assertTrue(countdownOnly.hasNonInfoModal)
        assertTrue(countdownOnly.hasAnyModal)
        assertEquals(TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN, resolveTopOverlayCloseAction(countdownOnly))

        val countdownAndError = PlayerOverlayState(hasAutoNextCountdown = true, hasPlaybackError = true)
        assertEquals(TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN, resolveTopOverlayCloseAction(countdownAndError))

        val moreAndCountdown = PlayerOverlayState(
            hostModal = HostPlayerModalKind.MORE_ACTIONS,
            hasAutoNextCountdown = true,
        )
        assertEquals(TopOverlayCloseAction.CLOSE_MORE_ACTIONS, resolveTopOverlayCloseAction(moreAndCountdown))
    }

    @Test
    fun `TvRemoteKeyCommand maps episode skip and channel keys and swallows key repeats with CONSUME`() {
        val nextKeys = listOf(
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            KeyEvent.KEYCODE_CHANNEL_UP,
        )
        val prevKeys = listOf(
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
        )
        nextKeys.forEach { code ->
            assertEquals(
                TvRemoteKeyCommand.NEXT_EPISODE,
                resolveTvRemoteKeyDown(code, repeatCount = 0, hudVisible = false, hasModalOrDrawer = false).command,
            )
            assertEquals(
                TvRemoteKeyCommand.CONSUME,
                resolveTvRemoteKeyDown(code, repeatCount = 1, hudVisible = false, hasModalOrDrawer = false).command,
            )
            assertEquals(
                TvRemoteKeyCommand.NONE,
                resolveTvRemoteKeyDown(code, repeatCount = 0, hudVisible = true, hasModalOrDrawer = true).command,
            )
        }
        prevKeys.forEach { code ->
            assertEquals(
                TvRemoteKeyCommand.PREVIOUS_EPISODE,
                resolveTvRemoteKeyDown(code, repeatCount = 0, hudVisible = false, hasModalOrDrawer = false).command,
            )
            assertEquals(
                TvRemoteKeyCommand.CONSUME,
                resolveTvRemoteKeyDown(code, repeatCount = 2, hudVisible = false, hasModalOrDrawer = false).command,
            )
            assertEquals(
                TvRemoteKeyCommand.NONE,
                resolveTvRemoteKeyDown(code, repeatCount = 0, hudVisible = true, hasModalOrDrawer = true).command,
            )
        }
    }

    @Test
    fun `PlaybackProgressCoordinator explicitResumeMs overrides DB ownResume for mid-playback engine switch`() = runBlocking {
        val fakeRepo = object : PlaybackRecordRepository {
            private val stored = PlaybackRecord(
                id = 1L,
                media_key = "local:ep01",
                source_kind = "LOCAL",
                url = "file:///ep01.mkv",
                content_uri = null,
                title = "ep01.mkv",
                position_ms = 60_000L,
                duration_ms = 1_440_000L,
                watch_progress = 0.04,
                is_completed = 0L,
                last_played_at = 1_000L,
            )
            override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord = stored.copy(media_key = mediaKey)
            override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> =
                mediaKeys.associateWith { stored.copy(media_key = it) }
            override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> = listOf(stored)
            override suspend fun listAll(): List<PlaybackRecord> = listOf(stored)
            override suspend fun upsert(record: PlaybackRecord) = Unit
            override suspend fun updatePosition(mediaKey: String, positionMs: Long, watchProgress: Double, lastPlayedAt: Long) = Unit
            override suspend fun finishPlayback(mediaKey: String, positionMs: Long, durationMs: Long, watchProgress: Double, isCompleted: Long, lastPlayedAt: Long) = Unit
            override suspend fun deleteByKey(mediaKey: String) = Unit
            override suspend fun deleteByPrefix(prefix: String) = Unit
            override suspend fun deleteAll() = Unit
            override suspend fun count(): Long = 1L
        }
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = PlaybackProgressWriter(writerScope)
            val coordinator = PlaybackProgressCoordinator(fakeRepo, writer)
            val prepared = PreparedEpisodeInfo(
                playUrl = "file:///ep01.mkv",
                recordUrl = "file:///ep01.mkv",
                recordKey = "local:ep01",
                recordTitle = "ep01.mkv",
                playTitle = "ep01.mkv",
                headers = emptyMap(),
                httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
                contentUri = null,
                mediaKey = "local:ep01",
                sourceKind = MediaSourceKind.LOCAL,
                providerId = "LOCAL",
                fileSizeBytes = null,
                metadataBag = null,
                initialPositionMs = 15_000L,
            )

            // Mid-playback engine switch: explicitResumeMs overrides DB ownResume (60_000)
            assertEquals(245_000L, coordinator.readResumePositionMs(prepared, explicitResumeMs = 245_000L))
            // Error-overlay engine switch (explicitResumeMs = null): preserves DB ownResume (60_000)
            assertEquals(60_000L, coordinator.readResumePositionMs(prepared, explicitResumeMs = null))
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun `PlayerControlsUiModel hasEpisodeQueue reflects queue size strictly greater than 1`() {
        val base = PlayerControlsUiModel(
            isTv = false,
            showControls = true,
            hasAnyModal = false,
            state = PlayerState(),
            mediaInfo = null,
            playTitle = "Ep 01",
            showInfoPanel = false,
            screenshotEnabled = false,
            screenshotInProgress = false,
            isPortraitCompanion = false,
            portraitFullscreenRequested = false,
            longPressSpeed = 2f,
            visibleExtensionActions = emptyList(),
        )
        assertFalse(base.hasEpisodeQueue)
        assertFalse(base.copy(queueIndex = 0, queueSize = 1).hasEpisodeQueue)
        assertTrue(base.copy(queueIndex = 0, queueSize = 2).hasEpisodeQueue)
    }

    @Test
    fun `resolveEofHandlingDecision is strictly edge-triggered and ignores buffering-eof bounce`() {
        // 1. First EOF on active load triggers once and latches loadId=1
        val firstEof = resolveEofHandlingDecision(
            eof = true,
            currentLoadId = 1L,
            eofHandledForLoadId = -1L,
            resumeReady = true,
        )
        assertTrue(firstEof.shouldTriggerEof)
        assertEquals(1L, firstEof.nextEofHandledForLoadId)

        // 2. Intermediate buffering/paused frame still reporting eof=true must NOT re-trigger
        val staleEof = resolveEofHandlingDecision(
            eof = true,
            currentLoadId = 1L,
            eofHandledForLoadId = firstEof.nextEofHandledForLoadId,
            resumeReady = true,
        )
        assertFalse(staleEof.shouldTriggerEof)
        assertEquals(1L, staleEof.nextEofHandledForLoadId)

        // 3. Leaving EOF (replay / seek back -> eof=false) naturally resets latch to -1
        val leftEof = resolveEofHandlingDecision(
            eof = false,
            currentLoadId = 1L,
            eofHandledForLoadId = staleEof.nextEofHandledForLoadId,
            resumeReady = true,
        )
        assertFalse(leftEof.shouldTriggerEof)
        assertEquals(-1L, leftEof.nextEofHandledForLoadId)

        // 4. Second real EOF on same load triggers cleanly
        val secondEof = resolveEofHandlingDecision(
            eof = true,
            currentLoadId = 1L,
            eofHandledForLoadId = leftEof.nextEofHandledForLoadId,
            resumeReady = true,
        )
        assertTrue(secondEof.shouldTriggerEof)
        assertEquals(1L, secondEof.nextEofHandledForLoadId)
    }

    @Test
    fun `isSwitchEngineEligibleError rejects network auth TLS and missing-file errors but allows codec failures`() {
        listOf(
            null,
            "",
            "连接超时",
            "HTTP 401 Unauthorized",
            "HTTP 403 Forbidden",
            "HTTP 404 Not Found",
            "凭据已失效，请重新输入密码",
            "TLS 证书校验失败 (PKIX path building failed)",
            "SSLHandshakeException",
            "文件不存在 (ENOENT)",
            "网络连接失败: UnknownHostException",
            "Network connection timed out or interrupted",
            "Media server denied access or file not found",
            "WebDAV credentials expired; please re-enter your password",
            "SMB connection does not exist",
            "Source plugin not installed (EMBY)",
        ).forEach { err ->
            assertFalse(isSwitchEngineEligibleError(err), "must NOT offer engine switch for: $err")
        }

        listOf(
            "Decoder init failed: OMX.qcom.video.decoder.hevc",
            "MediaCodecVideoRenderer error: Unsupported format",
            "UnrecognizedInputFormatException",
            "音频轨解码失败",
            "Hardware decoder initialization failed",
            "Current media format is not supported",
        ).forEach { err ->
            assertTrue(isSwitchEngineEligibleError(err), "should offer engine switch for: $err")
        }
    }

    @Test
    fun `ConnectionTestResult toDisplayMessage formats diagnostic states cleanly`() {
        assertEquals("Connection successful", ConnectionTestResult.Success.toDisplayMessage(true))
        assertTrue(
            ConnectionTestResult.TlsUntrusted()
                .toDisplayMessage(isWebDavHttps = true)
                .contains("self-signed HTTPS"),
        )
        assertTrue(
            ConnectionTestResult.AuthFailed()
                .toDisplayMessage(isWebDavHttps = false)
                .contains("Authentication failed"),
        )
        assertTrue(
            ConnectionTestResult.Unreachable("Connection refused")
                .toDisplayMessage(isWebDavHttps = false)
                .contains("Connection refused"),
        )
    }
}
