package io.github.beingnoability.uvuplayer.core.media3

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.MpvConfigSpec
import io.github.beingnoability.uvuplayer.core.player.MpvEngineActor
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VolumeBoostAndMpvParityTest {

    @Test
    fun `softClipSample is linear below knee and bounded below 1_0 above knee`() {
        assertEquals(0.5f, VolumeBoostAudioProcessor.softClipSample(0.5f), 1e-6f)
        assertEquals(-0.75f, VolumeBoostAudioProcessor.softClipSample(-0.75f), 1e-6f)
        val clippedPos = VolumeBoostAudioProcessor.softClipSample(2.0f)
        assertTrue(clippedPos > 0.75f && clippedPos < 1.0f)
        val clippedNeg = VolumeBoostAudioProcessor.softClipSample(-2.0f)
        assertTrue(clippedNeg < -0.75f && clippedNeg > -1.0f)
    }

    @Test
    fun `VolumeBoostAudioProcessor boosts PCM16 without overflow and supports night DRC`() {
        val processor = VolumeBoostAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        processor.setGainLinear(2.0f)

        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        input.putShort(4000)
        input.putShort(-4000)
        input.putShort(25000)
        input.putShort(-25000)
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(8, out.remaining())
        // 4000 * 2 = 8000 (below 0.75 knee -> linear ~2x)
        assertTrue(out.short in 7900..8100)
        assertTrue(out.short in -8100..-7900)
        // 25000 * 2 would hard-clip at 32767; soft clip keeps below 32767 smoothly
        val loudPos = out.short.toInt()
        val loudNeg = out.short.toInt()
        assertTrue(loudPos in 24576..32766)
        assertTrue(loudNeg in -32766..-24576)

        // Night DRC lifts quiet audio without NaN/crash
        processor.setGainLinear(1.0f)
        processor.setNightDrcEnabled(true)
        val quiet = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
        repeat(32) { quiet.putShort(1200) }
        quiet.flip()
        processor.queueInput(quiet)
        val quietOut = processor.output
        assertEquals(64, quietOut.remaining())
        assertTrue(abs(quietOut.short.toInt()) >= 1200)
    }

    @Test
    fun `MpvConfigSpec emits volume-max=200 and maps AudioPassthroughMode to audio-spdif`() {
        val autoOpts = MpvConfigSpec.initOptions(
            config = PlayerConfig(audioPassthroughMode = AudioPassthroughMode.AUTO),
            profile = MpvLaunchProfile.COMPAT_SW,
            isConstrainedMemory = false,
        ).toMap()
        assertEquals("200", autoOpts["volume-max"])
        assertEquals("ac3,eac3,dts,dts-hd,truehd", autoOpts["audio-spdif"])

        val offOpts = MpvConfigSpec.initOptions(
            config = PlayerConfig(audioPassthroughMode = AudioPassthroughMode.OFF),
            profile = MpvLaunchProfile.COMPAT_SW,
            isConstrainedMemory = false,
        ).toMap()
        assertEquals("", offOpts["audio-spdif"])
    }

    @Test
    fun `scaleHexColorLuminance preserves alpha and scales RGB channels cleanly`() {
        assertEquals("#FF808080", MpvEngineActor.scaleHexColorLuminance("#FFFFFFFF", 0.5f))
        assertEquals("#80CC6600", MpvEngineActor.scaleHexColorLuminance("#80FF8000", 0.8f))
    }
}
