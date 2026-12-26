package io.github.beingnoability.uvuplayer.core.media3

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import io.github.beingnoability.uvuplayer.core.player.MpvActorTrackAndInfoReader
import io.github.beingnoability.uvuplayer.core.player.MpvConfigSpec
import io.github.beingnoability.uvuplayer.core.player.MpvEngineActor
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.NativeMpv
import io.github.beingnoability.uvuplayer.core.player.NativeMpvEventSink
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StereoDownmixAndMpvAudioTest {

    private fun newJvmFallbackProcessor(): StereoDownmixAudioProcessor =
        StereoDownmixAudioProcessor(nativeDownmixer = { _, _, _, _, _, _, _, _ -> false })

    @Test
    fun `StereoDownmixAudioProcessor bypasses when OFF or input has at most 2 channels`() {
        val processor = newJvmFallbackProcessor()
        val fmt51 = AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT)
        val fmtStereo = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)
        val fmtMono = AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT)

        // Mode OFF -> inactive even for 5.1
        processor.setMode(StereoDownmixMode.OFF)
        processor.configure(fmt51)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertFalse(processor.isActive)

        // Mode STANDARD -> <=2ch strictly bypassed, 5.1 downmixed to 2ch
        processor.setMode(StereoDownmixMode.STANDARD)
        processor.configure(fmtStereo)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertFalse(processor.isActive)

        processor.configure(fmtMono)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertFalse(processor.isActive)

        val outFmt = processor.configure(fmt51)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertTrue(processor.isActive)
        assertEquals(2, outFmt.channelCount)
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(C.ENCODING_PCM_FLOAT, outFmt.encoding)
    }

    @Test
    fun `StereoDownmixAudioProcessor boosts center dialogue and suppresses LFE cleanly`() {
        val processor = newJvmFallbackProcessor()
        processor.setMode(StereoDownmixMode.STANDARD)
        processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Frame 0: center=1.0 only; Frame 1: LFE=1.0 only
        val input = ByteBuffer.allocateDirect(2 * 6 * 4).order(ByteOrder.nativeOrder())
        // Frame 0: FL, FR, FC, LFE, BL, BR
        input.putFloat(0f); input.putFloat(0f); input.putFloat(1.0f); input.putFloat(0f); input.putFloat(0f); input.putFloat(0f)
        // Frame 1: LFE only
        input.putFloat(0f); input.putFloat(0f); input.putFloat(0f); input.putFloat(1.0f); input.putFloat(0f); input.putFloat(0f)
        input.flip()

        processor.queueInput(input)
        val stdOut = processor.output
        assertEquals(2 * 2 * 4, stdOut.remaining())
        val stdCenterL = stdOut.float
        val stdCenterR = stdOut.float
        val stdLfeL = stdOut.float
        val stdLfeR = stdOut.float
        assertTrue(abs(stdCenterL - 0.50f) < 1e-4f, "stdCenterL=$stdCenterL")
        assertTrue(abs(stdCenterR - 0.50f) < 1e-4f, "stdCenterR=$stdCenterR")
        assertEquals(0f, stdLfeL)
        assertEquals(0f, stdLfeR)

        // Hot-switch STANDARD -> DIALOGUE_BOOST without reconfigure
        processor.setMode(StereoDownmixMode.DIALOGUE_BOOST)
        input.rewind()
        processor.queueInput(input)
        val dlgOut = processor.output
        val dlgCenterL = dlgOut.float
        val dlgCenterR = dlgOut.float
        val dlgLfeL = dlgOut.float
        val dlgLfeR = dlgOut.float
        assertTrue(abs(dlgCenterL - 0.78f) < 1e-4f, "dlgCenterL=$dlgCenterL")
        assertTrue(abs(dlgCenterR - 0.78f) < 1e-4f, "dlgCenterR=$dlgCenterR")
        assertTrue(dlgCenterL > stdCenterL)
        assertEquals(0f, dlgLfeL)
        assertEquals(0f, dlgLfeR)
    }

    @Test
    fun `StereoDownmixAudioProcessor handles s16 PCM without clipping overflow`() {
        val processor = newJvmFallbackProcessor()
        processor.setMode(StereoDownmixMode.DIALOGUE_BOOST)
        processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val input = ByteBuffer.allocateDirect(6 * 2).order(ByteOrder.nativeOrder())
        repeat(6) { input.putShort(Short.MIN_VALUE) }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(4, out.remaining())
        val l = out.short
        val r = out.short
        assertTrue(l < -27_000, "Expected strong negative sample, got $l")
        assertEquals(l, r)
    }

    @Test
    fun `MpvConfigSpec aligns stereoDownmixMode options across init and runtime diffs`() {
        val offOpts = MpvConfigSpec.initOptions(
            PlayerConfig(stereoDownmixMode = StereoDownmixMode.OFF),
            MpvLaunchProfile.COMPAT_SW,
            isConstrainedMemory = false,
        ).toMap()
        assertEquals("7.1,5.1,stereo", offOpts["audio-channels"])
        assertEquals("no", offOpts["audio-normalize-downmix"])
        assertEquals("", offOpts["audio-swresample-o"])
        assertFalse("lfe-mix-level" in offOpts)

        val stdOpts = MpvConfigSpec.initOptions(
            PlayerConfig(stereoDownmixMode = StereoDownmixMode.STANDARD),
            MpvLaunchProfile.COMPAT_SW,
            isConstrainedMemory = false,
        ).toMap()
        assertEquals("stereo", stdOpts["audio-channels"])
        assertEquals("yes", stdOpts["audio-normalize-downmix"])
        assertEquals("lfe_mix_level=0", stdOpts["audio-swresample-o"])
        assertFalse("lfe-mix-level" in stdOpts)

        val diff = MpvConfigSpec.runtimeProperties(
            config = PlayerConfig(stereoDownmixMode = StereoDownmixMode.DIALOGUE_BOOST),
            previousConfig = PlayerConfig(stereoDownmixMode = StereoDownmixMode.OFF),
        ).toMap()
        assertEquals("stereo", diff["audio-channels"])
        assertEquals("yes", diff["audio-normalize-downmix"])
        assertEquals(
            "center_mix_level=1.345,surround_mix_level=0.603,lfe_mix_level=0",
            diff["audio-swresample-o"],
        )
        assertFalse("lfe-mix-level" in diff)
    }

    private class RecordingNativeMpv : NativeMpv {
        val options: MutableMap<String, String> = Collections.synchronizedMap(linkedMapOf())
        val stringProps: MutableMap<String, String> = Collections.synchronizedMap(linkedMapOf())
        val events = CopyOnWriteArrayList<String>()

        override fun requestLogMessages(minLevel: String): Int = 0
        override fun setOptionString(name: String, value: String) {
            options[name] = value
            events += "opt:$name=$value"
        }
        override fun init() = Unit
        override fun attachBridges(sink: NativeMpvEventSink) = Unit
        override fun deactivateBridges() = Unit
        override fun observeProperty(name: String, format: Int) = Unit
        override fun attachSurface(surface: Any) = Unit
        override fun detachSurface() = Unit
        override fun destroy() = Unit
        override fun command(args: Array<String>) {
            events += "cmd:${args.joinToString(" ")}"
        }
        override fun setPropertyString(name: String, value: String) {
            stringProps[name] = value
            events += "prop:$name=$value"
        }
        override fun setPropertyBoolean(name: String, value: Boolean) = Unit
        override fun setPropertyInt(name: String, value: Int) = Unit
        override fun setPropertyDouble(name: String, value: Double) = Unit
        override fun getPropertyString(name: String): String? = stringProps[name]
        override fun getPropertyInt(name: String): Int? = null
        override fun getPropertyDouble(name: String): Double? = null
        override fun getPropertyBoolean(name: String): Boolean? = null
    }

    @Test
    fun `MpvActorTrackAndInfoReader uses pure libswresample without lavfi filters and resets vid on load`() {
        val mpv = RecordingNativeMpv()
        MpvActorTrackAndInfoReader.applyStereoDownmixProperties(mpv, StereoDownmixMode.DIALOGUE_BOOST)
        assertEquals("stereo", mpv.stringProps["audio-channels"])
        assertEquals("yes", mpv.stringProps["audio-normalize-downmix"])
        assertEquals(
            "center_mix_level=1.345,surround_mix_level=0.603,lfe_mix_level=0",
            mpv.stringProps["audio-swresample-o"],
        )
        assertFalse("lfe-mix-level" in mpv.stringProps)

        MpvActorTrackAndInfoReader.applyStereoDownmixProperties(mpv, StereoDownmixMode.STANDARD)
        assertEquals("lfe_mix_level=0", mpv.stringProps["audio-swresample-o"])

        MpvActorTrackAndInfoReader.rebuildAudioFilters(
            mpv = mpv,
            config = PlayerConfig(),
            scaletempoActive = false,
        )
        assertEquals("", mpv.stringProps["af"])
        assertFalse(mpv.stringProps["af"].orEmpty().contains("lavfi="))

        MpvActorTrackAndInfoReader.rebuildAudioFilters(
            mpv = mpv,
            config = PlayerConfig(),
            scaletempoActive = true,
        )
        assertTrue(mpv.stringProps["af"].orEmpty().startsWith("scaletempo2="))
        assertFalse(mpv.stringProps["af"].orEmpty().contains("lavfi="))

        MpvActorTrackAndInfoReader.applyStereoDownmixProperties(mpv, StereoDownmixMode.OFF)
        assertEquals("", mpv.stringProps["audio-swresample-o"])

        val loadMpv = RecordingNativeMpv()
        MpvActorTrackAndInfoReader.dispatchLoadFile(
            mpv = loadMpv,
            url = "https://example.test/ep2.mkv",
            orderedChaptersPlaylistPath = null,
            onBeforeCommand = {},
        )
        val vidIdx = loadMpv.events.indexOf("prop:vid=auto")
        val loadIdx = loadMpv.events.indexOfFirst { it.startsWith("cmd:loadfile ") }
        assertTrue(vidIdx >= 0, "Expected vid=auto before loadfile")
        assertTrue(loadIdx > vidIdx, "Expected vid=auto ($vidIdx) before loadfile ($loadIdx)")
    }

    @Test
    fun `MpvEngineActor syncs ready config on downmix change and updates libswresample on runtime config`() = runBlocking {
        val compatMpv = RecordingNativeMpv()
        val dv5Mpv = RecordingNativeMpv()
        val queue = ArrayDeque<NativeMpv>(listOf(compatMpv, dv5Mpv))
        val actor = MpvEngineActor(
            nativeFactory = { queue.removeFirstOrNull() },
            isConstrainedMemory = { false },
            logger = null,
        )
        try {
            suspend fun awaitActorBarrier() {
                val done = CompletableDeferred<Unit>()
                actor.postAction { done.complete(Unit) }
                done.await()
            }

            actor.submitInit(
                PlayerConfig(stereoDownmixMode = StereoDownmixMode.DIALOGUE_BOOST),
                MpvLaunchProfile.COMPAT_SW,
            )
            actor.postAction { setStereoDownmixModeOnActor(StereoDownmixMode.OFF) }
            // Profile switch rebuilds native instance from ready.config; must NOT resurrect stale DIALOGUE_BOOST
            actor.submitLoad("file:///dv5.mkv", profile = MpvLaunchProfile.DV5_TONEMAP)
            awaitActorBarrier()

            assertEquals("7.1,5.1,stereo", dv5Mpv.options["audio-channels"])
            assertEquals("no", dv5Mpv.options["audio-normalize-downmix"])
            assertEquals("", dv5Mpv.options["audio-swresample-o"])
            assertFalse(dv5Mpv.stringProps["af"].orEmpty().contains("lavfi="))

            // applyRuntimeConfig changing stereoDownmixMode must update libswresample immediately without lavfi
            actor.submitApplyRuntimeConfig(PlayerConfig(stereoDownmixMode = StereoDownmixMode.DIALOGUE_BOOST))
            awaitActorBarrier()
            assertEquals("stereo", dv5Mpv.stringProps["audio-channels"])
            assertEquals("yes", dv5Mpv.stringProps["audio-normalize-downmix"])
            assertEquals(
                "center_mix_level=1.345,surround_mix_level=0.603,lfe_mix_level=0",
                dv5Mpv.stringProps["audio-swresample-o"],
            )
            assertFalse(dv5Mpv.stringProps["af"].orEmpty().contains("lavfi="))
        } finally {
            actor.releaseAsync().await()
        }
    }
}
