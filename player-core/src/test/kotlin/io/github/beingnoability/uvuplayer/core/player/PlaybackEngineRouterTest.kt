package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.media3.ProbedContainerKind
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackEngineRouterTest {

    private val sdrPhoneCaps = DisplayHdrCapabilities(
        supportsHdr10 = true,
        supportsHlg = true,
        supportsDolbyVisionDisplay = false,
        supportedDvProfiles = emptySet(),
        hwSupportedVideoMimeTypes = setOf("video/avc", "video/hevc", "video/x-vnd.on2.vp9"),
    )

    private val tclDvTvCaps = DisplayHdrCapabilities(
        supportsHdr10 = true,
        supportsHlg = true,
        supportsDolbyVisionDisplay = true,
        supportedDvProfiles = setOf(5, 7, 8),
        hwSupportedVideoMimeTypes = setOf("video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01"),
    )

    @Test
    fun `4K HDR10, DV8_1 and DV7 MKV route to Media3 primary engine`() {
        val hdr10 = ContainerProbeResult(containerKind = ProbedContainerKind.MATROSKA, videoCodec = "V_MPEGH/ISO/HEVC")
        assertEquals(
            PlaybackEngineKind.MEDIA3,
            PlaybackEngineRouter.decide(EnginePreference.AUTO, hdr10, sdrPhoneCaps, "suzume.mkv").engineKind,
        )

        val dv7 = hdr10.copy(dolbyVisionProfile = 7)
        assertEquals(
            PlaybackEngineKind.MEDIA3,
            PlaybackEngineRouter.decide(EnginePreference.AUTO, dv7, sdrPhoneCaps, "remux.mkv").engineKind,
        )
        assertEquals(
            PlaybackEngineKind.MEDIA3,
            PlaybackEngineRouter.decide(EnginePreference.AUTO, dv7, tclDvTvCaps, "remux.mkv").engineKind,
        )
    }

    @Test
    fun `DV Profile 5 routes to MPV DV5_TONEMAP on non-DV phone and to Media3 on DV-capable TV`() {
        val dv5Mp4 = ContainerProbeResult(
            containerKind = ProbedContainerKind.MP4,
            videoCodec = "dvh1",
            dolbyVisionProfile = 5,
        )
        val phoneDecision = PlaybackEngineRouter.decide(EnginePreference.AUTO, dv5Mp4, sdrPhoneCaps, "apple.mp4")
        assertEquals(PlaybackEngineKind.MPV, phoneDecision.engineKind)
        assertEquals(MpvLaunchProfile.DV5_TONEMAP, phoneDecision.mpvProfile)

        val tvDecision = PlaybackEngineRouter.decide(EnginePreference.AUTO, dv5Mp4, tclDvTvCaps, "apple.mp4")
        assertEquals(PlaybackEngineKind.MEDIA3, tvDecision.engineKind)
    }

    @Test
    fun `Hi10P, VC-1, SW-only AV1, RMVB and ordered-chapter MKVs route to MPV COMPAT_SW`() {
        val cases = listOf(
            ContainerProbeResult(ProbedContainerKind.MATROSKA, isHi10P = true) to "old_anime.mkv",
            ContainerProbeResult(ProbedContainerKind.MATROSKA, isVc1OrRealVideo = true) to "bd_vc1.mkv",
            ContainerProbeResult(ProbedContainerKind.MATROSKA, isAv1 = true) to "av1.mkv",
            ContainerProbeResult(ProbedContainerKind.RMVB) to "classic.rmvb",
            ContainerProbeResult(ProbedContainerKind.ASF_WMV) to "clip.wmv",
            ContainerProbeResult(ProbedContainerKind.FLV) to "stream.flv",
            ContainerProbeResult(ProbedContainerKind.MATROSKA, hasOrderedChapters = true) to "ep01_ordered.mkv",
            ContainerProbeResult(ProbedContainerKind.MATROSKA, hasSegmentLinking = true) to "ep01_linked.mkv",
        )
        for ((probe, name) in cases) {
            val d = PlaybackEngineRouter.decide(EnginePreference.AUTO, probe, sdrPhoneCaps, name)
            assertEquals("Expected MPV for $name", PlaybackEngineKind.MPV, d.engineKind)
            assertEquals("Expected COMPAT_SW for $name", MpvLaunchProfile.COMPAT_SW, d.mpvProfile)
        }
        // AV1 on HW-AV1 TV stays on Media3
        val av1Tv = PlaybackEngineRouter.decide(
            EnginePreference.AUTO,
            ContainerProbeResult(ProbedContainerKind.MATROSKA, isAv1 = true),
            tclDvTvCaps,
            "av1.mkv",
        )
        assertEquals(PlaybackEngineKind.MEDIA3, av1Tv.engineKind)
    }

    @Test
    fun `explicit user engine preferences override AUTO routing`() {
        val hi10p = ContainerProbeResult(ProbedContainerKind.MATROSKA, isHi10P = true)
        assertEquals(
            PlaybackEngineKind.MEDIA3,
            PlaybackEngineRouter.decide(EnginePreference.MEDIA3, hi10p, sdrPhoneCaps, "hi10p.mkv").engineKind,
        )
        val normal = ContainerProbeResult(ProbedContainerKind.MP4, videoCodec = "avc1")
        assertEquals(
            PlaybackEngineKind.MPV,
            PlaybackEngineRouter.decide(EnginePreference.MPV, normal, sdrPhoneCaps, "normal.mp4").engineKind,
        )
    }
}
