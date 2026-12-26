package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.OptIn
import androidx.media3.common.C
import java.io.File
import java.nio.file.Files
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.ui.player.isSwitchEngineEligibleError
import io.github.beingnoability.uvuplayer.ui.player.resolveRuntimeFallbackResumeMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class DynamicRoutingAndPassthroughFallbackTest {

    private fun format(
        mime: String,
        codecs: String? = null,
        cryptoType: Int = C.CRYPTO_TYPE_NONE,
        pcmEncoding: Int = Format.NO_VALUE,
    ): Format = Format.Builder()
        .setSampleMimeType(mime)
        .setCodecs(codecs)
        .setCryptoType(cryptoType)
        .setPcmEncoding(pcmEncoding)
        .build()

    private fun group(
        vararg specs: Triple<Format, Int, Boolean>,
    ): Tracks.Group {
        val tg = TrackGroup(*specs.map { it.first }.toTypedArray())
        val supports = specs.map { it.second }.toIntArray()
        val selected = specs.map { it.third }.toBooleanArray()
        return Tracks.Group(tg, false, supports, selected)
    }

    private fun sdrCaps(hwMimes: Set<String> = emptySet()) = DisplayHdrCapabilities(
        supportsHdr10 = false,
        supportsHlg = false,
        supportsDolbyVisionDisplay = false,
        supportedDvProfiles = emptySet(),
        hwSupportedVideoMimeTypes = hwMimes,
    )

    // ==================== Track A: Runtime Track Detection & Router ====================

    @Test
    fun `detectRuntimeIncompatibleTrack handles silent videos, partial audio support, all-unsupported audio, and DRM`() {
        val supportedVideo = group(Triple(format(MimeTypes.VIDEO_H265), C.FORMAT_HANDLED, true))

        // 1. Legitimate 0-audio-track silent video -> never falls back
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(supportedVideo)), sdrCaps()))

        // 2. Mixed 1 supported + 1 unsupported audio track -> stays on Media3
        val mixedAudio = group(
            Triple(format("audio/x-unknown"), C.FORMAT_UNSUPPORTED_SUBTYPE, false),
            Triple(format(MimeTypes.AUDIO_AAC), C.FORMAT_HANDLED, true),
        )
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(supportedVideo, mixedAudio)), sdrCaps()))

        // 3. All non-DRM audio tracks unsupported -> falls back with tracks_audio
        val unsupportedAudio = group(Triple(format("audio/x-unknown"), C.FORMAT_UNSUPPORTED_SUBTYPE, false))
        val audioFallback = Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(
            Tracks(listOf(supportedVideo, unsupportedAudio)),
            sdrCaps(),
        )
        assertNotNull(audioFallback)
        assertEquals(MpvLaunchProfile.COMPAT_SW, audioFallback!!.profile)
        assertEquals("tracks_audio", audioFallback.diagStage)

        // 4. DRM-protected unsupported audio track -> never falls back to MPV
        val drmAudioByCrypto = group(
            Triple(format(MimeTypes.AUDIO_AC4, cryptoType = C.CRYPTO_TYPE_FRAMEWORK), C.FORMAT_UNSUPPORTED_SUBTYPE, false),
        )
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(supportedVideo, drmAudioByCrypto)), sdrCaps()))

        val drmAudioBySupport = group(Triple(format(MimeTypes.AUDIO_AC4), C.FORMAT_UNSUPPORTED_DRM, false))
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(supportedVideo, drmAudioBySupport)), sdrCaps()))
    }

    @Test
    fun `detectRuntimeIncompatibleTrack handles real unsupported video vs still cover art and DV5 or Hi10P`() {
        val supportedAudio = group(Triple(format(MimeTypes.AUDIO_FLAC), C.FORMAT_HANDLED, true))

        // 1. Pure audio file with unsupported JPEG/MJPEG cover art -> never falls back
        val mjpegCover = group(Triple(format("video/mjpeg"), C.FORMAT_UNSUPPORTED_SUBTYPE, false))
        val imageCover = group(Triple(format("image/jpeg"), C.FORMAT_UNSUPPORTED_TYPE, false))
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(mjpegCover, supportedAudio)), sdrCaps()))
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(imageCover, supportedAudio)), sdrCaps()))

        // 2. Real unsupported video track (e.g. VC-1 in .ts/.m2ts) -> falls back with tracks_video
        val unsupportedVc1 = group(Triple(format(MimeTypes.VIDEO_VC1), C.FORMAT_UNSUPPORTED_SUBTYPE, false))
        val videoFallback = Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(
            Tracks(listOf(unsupportedVc1, supportedAudio)),
            sdrCaps(),
        )
        assertNotNull(videoFallback)
        assertEquals(MpvLaunchProfile.COMPAT_SW, videoFallback!!.profile)
        assertEquals("tracks_video", videoFallback.diagStage)

        // 3. DRM unsupported video track -> never falls back
        val drmVideo = group(Triple(format(MimeTypes.VIDEO_H265, cryptoType = C.CRYPTO_TYPE_FRAMEWORK), C.FORMAT_UNSUPPORTED_DRM, false))
        assertNull(Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(drmVideo, supportedAudio)), sdrCaps()))

        // 4. DV Profile 5 on non-DV device -> DV5_TONEMAP + tracks_video
        val dv5Video = group(Triple(format(MimeTypes.VIDEO_DOLBY_VISION, codecs = "dvhe.05.06"), C.FORMAT_HANDLED, true))
        val dv5Fallback = Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(dv5Video)), sdrCaps())
        assertEquals(MpvLaunchProfile.DV5_TONEMAP, dv5Fallback?.profile)
        assertEquals("tracks_video", dv5Fallback?.diagStage)

        // 5. H.264 Hi10P -> COMPAT_SW + tracks_video
        val hi10pVideo = group(Triple(format(MimeTypes.VIDEO_H264, codecs = "avc1.6e0028"), C.FORMAT_HANDLED, true))
        val hi10pFallback = Media3TrackAndStatsMapper.detectRuntimeIncompatibleTrack(Tracks(listOf(hi10pVideo)), sdrCaps())
        assertEquals(MpvLaunchProfile.COMPAT_SW, hi10pFallback?.profile)
        assertEquals("tracks_video", hi10pFallback?.diagStage)
    }

    @Test
    fun `PlaybackEngineRouter routes unsupported MKV audio, respects external audio and adaptive streams, and emits reasonCodes`() {
        val probeUnsupportedAudio = ContainerProbeResult(
            containerKind = ProbedContainerKind.MATROSKA,
            videoCodec = "V_MPEGH/ISO/HEVC",
            hasUnsupportedAudioOnly = true,
        )

        val mpvDecision = PlaybackEngineRouter.decide(
            preference = EnginePreference.AUTO,
            probe = probeUnsupportedAudio,
            hdrCaps = sdrCaps(),
            displayName = "anime.mkv",
            hasExternalAudio = false,
        )
        assertEquals(PlaybackEngineKind.MPV, mpvDecision.engineKind)
        assertEquals(MpvLaunchProfile.COMPAT_SW, mpvDecision.mpvProfile)
        assertEquals("unsupported_audio", mpvDecision.reasonCode)

        // External audio supplied -> Media3 can play with external audio, stays primary
        val withExtAudio = PlaybackEngineRouter.decide(
            preference = EnginePreference.AUTO,
            probe = probeUnsupportedAudio,
            hdrCaps = sdrCaps(),
            displayName = "anime.mkv",
            hasExternalAudio = true,
        )
        assertEquals(PlaybackEngineKind.MEDIA3, withExtAudio.engineKind)
        assertEquals("primary", withExtAudio.reasonCode)

        // HLS/DASH always stays Media3 even if probe flag were set
        val hlsDecision = PlaybackEngineRouter.decide(
            preference = EnginePreference.AUTO,
            probe = probeUnsupportedAudio,
            hdrCaps = sdrCaps(),
            displayName = "live.m3u8",
            urlOrPath = "https://cdn.example/live.m3u8?token=abc",
        )
        assertEquals(PlaybackEngineKind.MEDIA3, hlsDecision.engineKind)
        assertEquals("adaptive_hls_dash", hlsDecision.reasonCode)
        assertTrue(PlaybackEngineRouter.isAdaptiveStreamingMedia("https://cdn.example/stream.mpd?sig=1", "stream"))
    }

    @Test
    fun `resolveRuntimeFallbackResumeMs returns null for zero or negative position so DB resume is preserved`() {
        assertNull(resolveRuntimeFallbackResumeMs(0L))
        assertNull(resolveRuntimeFallbackResumeMs(-100L))
        assertEquals(42_500L, resolveRuntimeFallbackResumeMs(42_500L))
    }

    @Test
    fun `Media3TrackSelectionRegistry ignores unsupported external audio during auto-selection`() {
        val registry = Media3TrackSelectionRegistry()
        val cacheDir = Files.createTempDirectory("uvu_track_reg_test").toFile()
        val fakeCtx = object : ContextWrapper(null) {
            override fun getCacheDir(): File = cacheDir
            override fun getApplicationContext(): Context = this
        }
        try {
            SubtitleEngine(context = fakeCtx, isConstrainedMemory = false, appLogger = null).use { subtitleEngine ->
                val primaryAudio = group(Triple(format(MimeTypes.AUDIO_AAC), C.FORMAT_HANDLED, true))
                val brokenExternalAudio = group(Triple(format("audio/x-unknown"), C.FORMAT_UNSUPPORTED_SUBTYPE, false))
                val brokenResult = registry.rebuildTracksSnapshot(
                    tracks = Tracks(listOf(primaryAudio, brokenExternalAudio)),
                    externalAudioLabels = listOf("Broken.mka"),
                    subtitleEngine = subtitleEngine,
                )
                assertNull("Unsupported external audio must not be auto-selected", brokenResult.firstExternalAudioId)
                assertTrue(registry.isAudioTrackSupported(1))
                assertFalse(registry.isAudioTrackSupported(2))

                val validExternalAudio = group(Triple(format(MimeTypes.AUDIO_FLAC), C.FORMAT_HANDLED, false))
                val validResult = registry.rebuildTracksSnapshot(
                    tracks = Tracks(listOf(primaryAudio, validExternalAudio)),
                    externalAudioLabels = listOf("Commentary.flac"),
                    subtitleEngine = subtitleEngine,
                )
                assertEquals(2, validResult.firstExternalAudioId)
                assertFalse(validResult.firstExternalAudioSelected)
                assertTrue(registry.isAudioTrackSupported(2))
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    // ==================== Track B: HDMI Passthrough In-Place FFmpeg Downgrade ====================

    private fun initExceptionError(fmt: Format, errorCode: Int = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED): PlaybackException {
        val initEx = AudioSink.InitializationException("AudioTrack init failed", 0, fmt, false, null)
        return PlaybackException("init failed", initEx, errorCode)
    }

    private fun configExceptionError(fmt: Format): PlaybackException {
        val cfgEx = AudioSink.ConfigurationException("AudioTrack config failed", fmt)
        return PlaybackException("config failed", cfgEx, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
    }

    @Test
    fun `PassthroughFallbackTracker allows single downgrade per load for AUTO and FORCE then blocks retries until reset`() {
        val tracker = PassthroughFallbackTracker()
        val truehdErr = initExceptionError(format(MimeTypes.AUDIO_TRUEHD))

        // First failure under FORCE succeeds and locks tracker
        assertEquals(
            "truehd",
            tracker.tryAcquireFallback(truehdErr, AudioPassthroughMode.FORCE, audioDelayMs = 0L) { true },
        )
        assertTrue(tracker.isDowngraded())

        // Second failure in same load is blocked (anti-storm single-attempt lock)
        assertNull(tracker.tryAcquireFallback(truehdErr, AudioPassthroughMode.FORCE, audioDelayMs = 0L) { true })

        // Reset on next episode restores eligibility and handles ConfigurationException under AUTO
        tracker.reset()
        assertFalse(tracker.isDowngraded())
        val dtsHdCfgErr = configExceptionError(format(MimeTypes.AUDIO_DTS_HD))
        assertEquals(
            "dca",
            tracker.tryAcquireFallback(dtsHdCfgErr, AudioPassthroughMode.AUTO, audioDelayMs = 0L) { it == "dca" },
        )
        assertTrue(tracker.isDowngraded())
    }

    @Test
    fun `PassthroughFallbackTracker rejects AC-4, raw PCM, WriteException, OFF mode, non-zero audio delay, and missing FFmpeg codec`() {
        val tracker = PassthroughFallbackTracker()

        // 1. AUDIO_AC4 is a passthrough candidate MIME but unsupported by UvuFfmpegAudioDecoder -> MUST reject!
        val ac4Err = initExceptionError(format(MimeTypes.AUDIO_AC4))
        assertNull(tracker.tryAcquireFallback(ac4Err, AudioPassthroughMode.FORCE, audioDelayMs = 0L) { true })
        assertFalse(tracker.isDowngraded())

        // 2. audio/raw is not a passthrough candidate -> reject
        val rawErr = initExceptionError(format(MimeTypes.AUDIO_RAW, pcmEncoding = C.ENCODING_PCM_16BIT))
        assertNull(tracker.tryAcquireFallback(rawErr, AudioPassthroughMode.AUTO, audioDelayMs = 0L) { true })

        // 3. AudioSink.WriteException -> reject (do not downgrade on transient write jitter)
        val writeErr = PlaybackException(
            "write failed",
            AudioSink.WriteException(-32, format(MimeTypes.AUDIO_E_AC3), false),
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        )
        assertNull(tracker.tryAcquireFallback(writeErr, AudioPassthroughMode.AUTO, audioDelayMs = 0L) { true })

        // 4. OFF mode -> reject
        val eac3Err = initExceptionError(format(MimeTypes.AUDIO_E_AC3))
        assertNull(tracker.tryAcquireFallback(eac3Err, AudioPassthroughMode.OFF, audioDelayMs = 0L) { true })

        // 5. Non-zero audioDelayMs -> reject (renderer already bypassed passthrough)
        assertNull(tracker.tryAcquireFallback(eac3Err, AudioPassthroughMode.AUTO, audioDelayMs = 150L) { true })

        // 6. Native FFmpeg codec unavailable -> reject
        assertNull(tracker.tryAcquireFallback(eac3Err, AudioPassthroughMode.AUTO, audioDelayMs = 0L) { false })
        assertFalse(tracker.isDowngraded())
    }

    @Test
    fun `PassthroughFallbackTracker builds 3-state subtitle and audio restore plans and clears across episodes`() {
        val audioTracks = listOf(
            TrackInfo(1, TrackType.AUDIO, "Japanese", "jpn", "truehd", false, false),
            TrackInfo(2, TrackType.AUDIO, "English", "eng", "eac3", false, true),
        )
        val embeddedSubSelected = listOf(
            TrackInfo(1, TrackType.SUBTITLE, "CHS", "zho", "ass", false, true),
        )
        val embeddedSubUnselected = listOf(
            TrackInfo(1, TrackType.SUBTITLE, "CHS", "zho", "ass", false, false),
        )

        // Case 1: External subtitle active -> DISABLE_TEXT (prevents double subtitles after rebuild)
        val extPlan = PassthroughFallbackTracker.buildTrackRestorePlan(
            generation = 5L,
            awaitingTerminal = false,
            userSelectedAudioTrackId = null,
            activeExternalSubTrackId = 10_001,
            tracks = TrackList(audio = audioTracks, subtitle = embeddedSubUnselected),
        )
        assertEquals(2, extPlan.audioTrackId)
        assertEquals(PassthroughSubtitleRestoreMode.DISABLE_TEXT, extPlan.subtitleMode)
        assertNull(extPlan.embeddedSubTrackId)

        // Case 2: Post-load with subtitles turned OFF -> DISABLE_TEXT (prevents embedded sub resurrection)
        val offPlan = PassthroughFallbackTracker.buildTrackRestorePlan(
            generation = 5L,
            awaitingTerminal = false,
            userSelectedAudioTrackId = 1,
            activeExternalSubTrackId = null,
            tracks = TrackList(audio = audioTracks, subtitle = embeddedSubUnselected),
        )
        assertEquals(1, offPlan.audioTrackId)
        assertEquals(PassthroughSubtitleRestoreMode.DISABLE_TEXT, offPlan.subtitleMode)

        // Case 3: Embedded subtitle selected -> REAPPLY_EMBEDDED
        val embeddedPlan = PassthroughFallbackTracker.buildTrackRestorePlan(
            generation = 5L,
            awaitingTerminal = false,
            userSelectedAudioTrackId = null,
            activeExternalSubTrackId = null,
            tracks = TrackList(audio = audioTracks, subtitle = embeddedSubSelected),
        )
        assertEquals(PassthroughSubtitleRestoreMode.REAPPLY_EMBEDDED, embeddedPlan.subtitleMode)
        assertEquals(1, embeddedPlan.embeddedSubTrackId)

        // Case 4: Pre-terminal initial load with no subtitles yet -> DEFAULT
        val initialPlan = PassthroughFallbackTracker.buildTrackRestorePlan(
            generation = 5L,
            awaitingTerminal = true,
            userSelectedAudioTrackId = null,
            activeExternalSubTrackId = null,
            tracks = TrackList(),
        )
        assertNull(initialPlan.audioTrackId)
        assertEquals(PassthroughSubtitleRestoreMode.DEFAULT, initialPlan.subtitleMode)

        // Generation matching & cross-episode clearing
        val tracker = PassthroughFallbackTracker()
        tracker.armTrackRestore(embeddedPlan)
        assertNull("Stale generation must be discarded", tracker.consumeTrackRestore(currentGeneration = 6L))

        tracker.armTrackRestore(embeddedPlan)
        assertEquals(embeddedPlan, tracker.consumeTrackRestore(currentGeneration = 5L))
        assertNull("Consume must be one-shot", tracker.consumeTrackRestore(currentGeneration = 5L))

        tracker.armTrackRestore(embeddedPlan)
        tracker.reset()
        assertNull("reset() must clear pending restore across episodes", tracker.consumeTrackRestore(currentGeneration = 5L))
    }

    @Test
    fun `UvuMedia3RenderersFactory buildAudioSink enforces explicit AudioCapabilities for FORCE and OFF`() {
        val cacheDir = Files.createTempDirectory("uvu_sink_caps_test").toFile()
        val fakeCtx = object : ContextWrapper(null) {
            override fun getCacheDir(): File = cacheDir
            override fun getApplicationContext(): Context = this
        }
        try {
            SubtitleEngine(context = fakeCtx, isConstrainedMemory = false, appLogger = null).use { subEngine ->
                var mode = AudioPassthroughMode.FORCE
                val factory = UvuMedia3RenderersFactory(
                    context = fakeCtx,
                    audioPipeline = Media3AudioPipelineConfig(
                        stereoDownmixAudioProcessor = StereoDownmixAudioProcessor(),
                        delayAudioProcessor = DelayAudioProcessor(),
                        volumeBoostAudioProcessor = VolumeBoostAudioProcessor(),
                        passthroughModeProvider = { mode },
                        audioDelayMsProvider = { 0L },
                    ),
                    videoEventListener = Media3TelemetryVideoListener(Media3PlaybackTelemetry(), {}, {}),
                    audioEventListener = Media3TelemetryAudioListener(Media3PlaybackTelemetry(), {}),
                    subtitleEngine = subEngine,
                )

                val forceSink = factory.buildAudioSink(fakeCtx, enableFloatOutput = false, enableAudioTrackPlaybackParams = false) as DefaultAudioSink
                val forceCaps = forceSink.audioCapabilities
                assertNotNull(
                    "FORCE passthrough AudioSink must retain explicit AudioCapabilities (must not pass context to DefaultAudioSink.Builder)",
                    forceCaps,
                )
                assertNotSame(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES, forceCaps)

                mode = AudioPassthroughMode.OFF
                val offSink = factory.buildAudioSink(fakeCtx, enableFloatOutput = false, enableAudioTrackPlaybackParams = false) as DefaultAudioSink
                assertSame(
                    "OFF passthrough AudioSink must retain DEFAULT_AUDIO_CAPABILITIES",
                    AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES,
                    offSink.audioCapabilities,
                )

                mode = AudioPassthroughMode.AUTO
                val autoSink = factory.buildAudioSink(fakeCtx, enableFloatOutput = false, enableAudioTrackPlaybackParams = false) as DefaultAudioSink
                assertNull(
                    "AUTO passthrough AudioSink delegates to context AudioCapabilitiesReceiver",
                    autoSink.audioCapabilities,
                )
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `buildUserErrorMessage maps missing SAF files and permission errors without triggering MPV fallback`() {
        val fakeCtx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val missingSafCause = IllegalArgumentException(
            "Failed to determine if primary:Movies/test.mkv is child: java.io.FileNotFoundException: Missing file for primary:Movies/test.mkv",
        )
        val missingSafErr = PlaybackException("Source error", missingSafCause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val missingMsg = Media3TrackAndStatsMapper.buildUserErrorMessage(fakeCtx, missingSafErr)
        assertTrue(missingMsg.contains("File not found", ignoreCase = true))
        assertFalse("Missing SAF file must not trigger MPV engine fallback", isSwitchEngineEligibleError(missingMsg))

        val revokedCause = SecurityException("Permission Denial: reading ExternalStorageProvider")
        val revokedErr = PlaybackException("Source error", revokedCause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val revokedMsg = Media3TrackAndStatsMapper.buildUserErrorMessage(fakeCtx, revokedErr)
        assertTrue(revokedMsg.contains("Access denied", ignoreCase = true))
        assertFalse("Revoked permission must not trigger MPV engine fallback", isSwitchEngineEligibleError(revokedMsg))
    }
}
