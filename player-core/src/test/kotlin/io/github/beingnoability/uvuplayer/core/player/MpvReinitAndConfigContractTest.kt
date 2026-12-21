package io.github.beingnoability.uvuplayer.core.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvReinitAndConfigContractTest {

    @Test
    fun `reinit restore transaction skips premature unpause while initial start is waiting and honors explicit pause`() {
        var awaitingInitialStarts = 1
        var desiredPaused: Boolean? = false
        val resolver: (Boolean) -> Boolean? = { fallback ->
            if (awaitingInitialStarts > 0) null else (desiredPaused ?: fallback)
        }

        // 1) Initial playback start waiting on HDR reinit -> FILE_LOADED must NOT unpause before seek
        val whileStartWaiting = resolveMpvReinitRestoreTransaction(
            pendingSeekMs = 12_000L,
            pendingFallbackPaused = true,
            resolvePauseTarget = resolver,
        )
        assertEquals(12_000L, whileStartWaiting.seekMs)
        assertNull(whileStartWaiting.targetPaused)

        // 2) Once initial start finishes, later reinit restores playing state atomically after seek
        awaitingInitialStarts = 0
        val afterPlaying = resolveMpvReinitRestoreTransaction(
            pendingSeekMs = 45_000L,
            pendingFallbackPaused = false,
            resolvePauseTarget = resolver,
        )
        assertEquals(45_000L, afterPlaying.seekMs)
        assertEquals(false, afterPlaying.targetPaused)

        // 3) User pauses during reinit -> restore honors explicit pause even though fallbackPaused was false
        desiredPaused = true
        val pausedDuringReinit = resolveMpvReinitRestoreTransaction(
            pendingSeekMs = 45_000L,
            pendingFallbackPaused = false,
            resolvePauseTarget = resolver,
        )
        assertEquals(45_000L, pausedDuringReinit.seekMs)
        assertEquals(true, pausedDuringReinit.targetPaused)

        // 4) Sub-500ms position does not trigger seek, only restores pause state
        val nearStart = resolveMpvReinitRestoreTransaction(
            pendingSeekMs = 300L,
            pendingFallbackPaused = true,
            resolvePauseTarget = resolver,
        )
        assertNull(nearStart.seekMs)
        assertEquals(true, nearStart.targetPaused)
    }

    @Test
    fun `trackRestoreState preserves externalSubtitles and picked tracks across reinit and honors manual change via generation`() {
        val state = MpvTrackRestoreState()
        val initialTracks = TrackList(
            audio = listOf(
                TrackInfo(id = 1, type = TrackType.AUDIO, title = "JP", lang = "jpn"),
                TrackInfo(id = 2, type = TrackType.AUDIO, title = "CN", lang = "chi"),
            ),
            subtitle = listOf(
                TrackInfo(id = 1, type = TrackType.SUBTITLE, title = "CHS", lang = "chi", external = true),
            ),
        )

        state.recordExternalSubtitle("/cache/sub_auto_1.ass", "CHS")
        state.recordAudioSelection(2, initialTracks.audio[1])
        state.recordSubtitleSelection(1, initialTracks.subtitle[0])

        val snapshot1 = state.captureForReinit("https://example.test/ep1.mkv")
        assertNotNull(snapshot1)
        assertEquals(1, state.currentExternalSubtitles().size)

        // Reinit restores external subs, audio, and subtitle (even when IDs shifted on new backend!)
        val reinitTracks = TrackList(
            audio = listOf(
                TrackInfo(id = 10, type = TrackType.AUDIO, title = "CN", lang = "chi"),
            ),
            subtitle = listOf(
                TrackInfo(id = 20, type = TrackType.SUBTITLE, title = "CHS", lang = "chi", external = true),
            ),
        )
        val actions = state.nextRestoreActions("https://example.test/ep1.mkv", reinitTracks)
        assertEquals(1, actions.externalSubtitlesToAdd.size)
        assertEquals("/cache/sub_auto_1.ass", actions.externalSubtitlesToAdd[0].path)
        assertEquals(10, actions.audioTrackIdToApply)
        assertEquals(20, actions.subtitleTrackIdToApply)
        assertEquals(10, state.pickedAudioId)
        assertEquals(20, state.pickedSubtitleId)
        assertEquals(1, state.currentExternalSubtitles().size)

        // Second reinit where user manually changes ONLY subtitle during reinit window
        assertNotNull(state.captureForReinit("https://example.test/ep1.mkv"))
        state.recordSubtitleSelection(0, null)
        val actions2 = state.nextRestoreActions("https://example.test/ep1.mkv", reinitTracks)
        assertEquals(10, actions2.audioTrackIdToApply)
        assertNull(actions2.subtitleTrackIdToApply)

        // Non-reinit new file load clears everything
        state.onNewFileLoad()
        assertNull(state.pickedAudioId)
        assertNull(state.pickedSubtitleId)
        assertTrue(state.currentExternalSubtitles().isEmpty())
    }

    @Test
    fun `replacingFile suppresses stale log error and end-file false error`() {
        assertNull(
            extractMpvLoadLogError(
                prefix = "ffmpeg",
                level = 20,
                errorThresholdLevel = 20,
                text = "Connection reset by peer",
                awaitingFileLoad = true,
                replacingFile = true,
            ),
        )
        assertEquals(
            "ffmpeg: Connection reset by peer",
            extractMpvLoadLogError(
                prefix = "ffmpeg",
                level = 20,
                errorThresholdLevel = 20,
                text = "Connection reset by peer",
                awaitingFileLoad = true,
                replacingFile = false,
            ),
        )
        assertNull(
            resolveMpvEndFileError(
                recentLoadError = "stale error",
                awaitingFileLoad = true,
                replacingFile = true,
                released = false,
            ),
        )
        assertEquals(
            "real error",
            resolveMpvEndFileError(
                recentLoadError = "real error",
                awaitingFileLoad = true,
                replacingFile = false,
                released = false,
            ),
        )
    }

    @Test
    fun `MpvConfigSpec unifies initOptions and runtimeProperties and clears headers across source switches`() {
        val webDavConfig = PlayerConfig(
            httpHeaders = mapOf("Authorization" to "Basic c2VjcmV0"),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            allowTlsInsecure = false,
            hdrMode = HdrMode.AUTO,
            hwdec = "mediacodec",
        )
        val initOpts = MpvConfigSpec.initOptions(
            config = webDavConfig,
            backend = RenderBackend.VULKAN,
            hdrCapable = true,
            caBundlePath = "/cache/system-ca-bundle.pem",
            hasLogger = true,
        ).toMap()
        val runtimeProps = buildMpvRuntimeConfigProperties(
            config = webDavConfig,
            previousConfig = null,
            caBundlePath = "/cache/system-ca-bundle.pem",
            currentBackend = RenderBackend.VULKAN,
            hdrCapable = true,
        ).toMap()

        // Shared mutable keys match identically between initOptions and runtimeProperties!
        for (key in listOf("hwdec", "ao", "target-colorspace-hint", "tone-mapping", "hdr-compute-peak", "http-header-fields", "stream-lavf-o", "tls-ca-file", "tls-verify")) {
            assertEquals(initOpts[key], runtimeProps[key], "MpvConfigSpec mismatch on key=$key")
        }
        assertEquals("mediacodec-copy", initOpts["hwdec"])
        assertEquals("rgba16f", initOpts["fbo-format"])
        assertTrue("http-redirect" !in runtimeProps.keys)
        assertEquals("Authorization: Basic c2VjcmV0", runtimeProps["http-header-fields"])
        assertEquals("max_redirects=0", runtimeProps["stream-lavf-o"])

        // Switch from WebDAV to unauthenticated external HTTP URL with allowTlsInsecure=true
        val externalConfig = PlayerConfig(
            httpHeaders = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            allowTlsInsecure = true,
            hdrMode = HdrMode.AUTO,
            hwdec = "mediacodec",
        )
        val externalProps = buildMpvRuntimeConfigProperties(
            config = externalConfig,
            previousConfig = webDavConfig,
            caBundlePath = null,
            currentBackend = RenderBackend.OPENGL,
            hdrCapable = true,
        ).toMap()

        assertEquals("", externalProps["http-header-fields"])
        assertEquals("", externalProps["stream-lavf-o"])
        assertEquals("", externalProps["tls-ca-file"])
        assertEquals("no", externalProps["tls-verify"])
        assertTrue("target-colorspace-hint" !in externalProps.keys && "sub-scale" !in externalProps.keys)

        // When HDR mode or subtitle scale changes, those properties ARE emitted
        val changedConfig = externalConfig.copy(hdrMode = HdrMode.OFF, subtitleScale = 1.25f)
        val changedProps = buildMpvRuntimeConfigProperties(
            config = changedConfig,
            previousConfig = externalConfig,
            caBundlePath = null,
            currentBackend = RenderBackend.VULKAN,
            hdrCapable = true,
        ).toMap()
        assertEquals("clip", changedProps["tone-mapping"])
        assertEquals("1.25", changedProps["sub-scale"])
    }

    @Test
    fun `MpvNativeFileReplaceTracker does not swallow retry error after failed load while absorbing real replace END_FILE`() {
        val tracker = MpvNativeFileReplaceTracker()

        assertFalse(tracker.onNativeLoadDispatched())
        assertFalse(tracker.isReplacingActive)
        assertFalse(tracker.onEndFile())
        assertFalse(tracker.hasActiveNativeFile)

        tracker.onBeginSourceSwitch()
        assertFalse(tracker.isReplacingActive)
        assertFalse(tracker.onNativeLoadDispatched())
        assertFalse(tracker.isReplacingActive)
        assertFalse(tracker.onEndFile())

        assertFalse(tracker.onNativeLoadDispatched())
        tracker.onFileLoaded()
        assertTrue(tracker.hasActiveNativeFile)
        assertTrue(tracker.onNativeLoadDispatched())
        assertTrue(tracker.isReplacingActive)
        assertTrue(tracker.onEndFile())
        assertFalse(tracker.isReplacingActive)
        assertFalse(tracker.onEndFile())

        assertFalse(tracker.onNativeLoadDispatched())
        tracker.onFileLoaded()
        tracker.onBeginSourceSwitch()
        assertTrue(tracker.isReplacingActive)
        assertTrue(tracker.onEndFile())
        assertFalse(tracker.isReplacingActive)
        assertFalse(tracker.onNativeLoadDispatched())
        assertFalse(tracker.onEndFile())
    }
}
