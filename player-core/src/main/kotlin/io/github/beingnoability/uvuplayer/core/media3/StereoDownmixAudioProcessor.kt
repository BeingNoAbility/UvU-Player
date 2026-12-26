package io.github.beingnoability.uvuplayer.core.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Media3 `DefaultAudioSink` 首位多声道智能立体声下混处理器（`3..8ch -> 2ch Stereo`）：
 * - 位于 `AudioProcessor[]` 首位，同时覆盖 Android 硬解 5.1 AAC 与 `UvuFfmpegAudioRenderer` 解码的全部多声道编码；
 * - HDMI 源码直通（AC3/EAC3/TrueHD/DTS）由 `DefaultAudioSink` 自动旁路 `AudioProcessor[]`，绝不破坏比特流；
 * - 生产路径通过 `DirectByteBuffer` 零拷贝直调纯 C11 `uvu_audio_downmix_{f32,s16}`，JVM 单测无 `.so` 时回退 1:1 Kotlin 实现；
 * - `STANDARD <-> DIALOGUE_BOOST` 经 `@Volatile` 零卡顿热切；`<= 2ch` 输入严格旁路。
 */
@OptIn(UnstableApi::class)
internal class StereoDownmixAudioProcessor(
    private val nativeDownmixer: NativeDownmixer = NativeDownmixer { inBuf, inOff, outBuf, outOff, frames, inCh, isFloat, mode ->
        UvuFfmpegAudioBridge.downmixToStereo(inBuf, inOff, outBuf, outOff, frames, inCh, isFloat, mode)
    },
) : BaseAudioProcessor() {

    fun interface NativeDownmixer {
        fun downmix(
            inBuf: ByteBuffer,
            inOff: Int,
            outBuf: ByteBuffer,
            outOff: Int,
            frames: Int,
            inChannels: Int,
            isFloat: Boolean,
            mode: Int,
        ): Boolean
    }

    @Volatile private var mode: StereoDownmixMode = StereoDownmixMode.OFF

    private var inChannels: Int = 0
    private var encoding: Int = C.ENCODING_INVALID

    fun setMode(newMode: StereoDownmixMode) {
        mode = newMode
    }

    fun currentMode(): StereoDownmixMode = mode

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val current = mode
        if (current == StereoDownmixMode.OFF) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 2 || inputAudioFormat.channelCount > MAX_SUPPORTED_CHANNELS) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        inChannels = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, OUTPUT_STEREO_CHANNELS, inputAudioFormat.encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0 || inChannels !in 3..MAX_SUPPORTED_CHANNELS) return

        val isFloat = encoding == C.ENCODING_PCM_FLOAT
        val sampleBytes = if (isFloat) 4 else 2
        val inFrameBytes = inChannels * sampleBytes
        val frameCount = remaining / inFrameBytes
        if (frameCount <= 0) return

        val outBytes = frameCount * OUTPUT_STEREO_CHANNELS * sampleBytes
        val out = replaceOutputBuffer(outBytes)
        val activeMode = when (mode) {
            StereoDownmixMode.DIALOGUE_BOOST -> MODE_DIALOGUE_BOOST
            StereoDownmixMode.STANDARD,
            StereoDownmixMode.OFF,
            -> MODE_STANDARD
        }

        val inPos = inputBuffer.position()
        val outPos = out.position()
        val handledNatively = nativeDownmixer.downmix(
            inBuf = inputBuffer,
            inOff = inPos,
            outBuf = out,
            outOff = outPos,
            frames = frameCount,
            inChannels = inChannels,
            isFloat = isFloat,
            mode = activeMode,
        )
        if (handledNatively) {
            inputBuffer.position(inPos + frameCount * inFrameBytes)
            out.position(outPos + outBytes)
        } else if (isFloat) {
            downmixFallbackF32(inputBuffer, out, frameCount, inChannels, activeMode)
        } else {
            downmixFallbackS16(inputBuffer, out, frameCount, inChannels, activeMode)
        }
        out.flip()
    }

    override fun onReset() {
        inChannels = 0
        encoding = C.ENCODING_INVALID
    }

    private fun downmixFallbackF32(
        input: ByteBuffer,
        output: ByteBuffer,
        frames: Int,
        channels: Int,
        modeCode: Int,
    ) {
        val w = resolveWeights(channels, modeCode)
        val frame = FloatArray(channels)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val v = input.float
                frame[c] = if (v.isFinite()) v else 0f
            }
            val (l, r) = mixFrame(frame, channels, w)
            output.putFloat(l)
            output.putFloat(r)
        }
    }

    private fun downmixFallbackS16(
        input: ByteBuffer,
        output: ByteBuffer,
        frames: Int,
        channels: Int,
        modeCode: Int,
    ) {
        val w = resolveWeights(channels, modeCode)
        val frame = FloatArray(channels)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                frame[c] = input.short / 32768.0f
            }
            val (l, r) = mixFrame(frame, channels, w)
            output.putShort(floatToS16(l))
            output.putShort(floatToS16(r))
        }
    }

    private data class DownmixWeights(
        val front: Float,
        val center: Float,
        val back: Float,
        val side: Float,
        val backCenter: Float,
    )

    private fun resolveWeights(channels: Int, modeCode: Int): DownmixWeights =
        if (modeCode == MODE_DIALOGUE_BOOST) {
            when (channels) {
                8 -> DownmixWeights(0.58f, 0.78f, 0.22f, 0.28f, 0f)
                7 -> DownmixWeights(0.58f, 0.78f, 0.28f, 0f, 0.28f)
                else -> DownmixWeights(0.58f, 0.78f, 0.35f, 0f, 0f)
            }
        } else {
            when (channels) {
                8 -> DownmixWeights(0.70710678f, 0.50f, 0.35355339f, 0.35355339f, 0f)
                7 -> DownmixWeights(0.70710678f, 0.50f, 0.35355339f, 0f, 0.35355339f)
                else -> DownmixWeights(0.70710678f, 0.50f, 0.50f, 0f, 0f)
            }
        }

    private fun mixFrame(frame: FloatArray, channels: Int, w: DownmixWeights): Pair<Float, Float> {
        var l = w.front * frame[0]
        var r = w.front * frame[1]
        when (channels) {
            3 -> {
                l += w.center * frame[2]
                r += w.center * frame[2]
            }
            4 -> {
                l += w.back * frame[2]
                r += w.back * frame[3]
            }
            5, 6 -> {
                val backIdx = if (channels == 6) 4 else 3
                l += w.center * frame[2] + w.back * frame[backIdx]
                r += w.center * frame[2] + w.back * frame[backIdx + 1]
            }
            7 -> {
                l += w.center * frame[2] + w.back * frame[4] + w.backCenter * frame[6]
                r += w.center * frame[2] + w.back * frame[5] + w.backCenter * frame[6]
            }
            8 -> {
                l += w.center * frame[2] + w.back * frame[4] + w.side * frame[6]
                r += w.center * frame[2] + w.back * frame[5] + w.side * frame[7]
            }
        }
        return softClip(l) to softClip(r)
    }

    private fun softClip(x: Float): Float {
        if (!x.isFinite()) return 0f
        val ax = abs(x)
        if (ax <= SOFT_CLIP_KNEE) return x
        val headroom = 1.0f - SOFT_CLIP_KNEE
        val excess = ax - SOFT_CLIP_KNEE
        val compressed = SOFT_CLIP_KNEE + headroom * (excess / (excess + headroom))
        return if (x >= 0f) compressed else -compressed
    }

    private fun floatToS16(v: Float): Short {
        val scaled = (v * 32767.0f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        return scaled.toShort()
    }

    companion object {
        private const val OUTPUT_STEREO_CHANNELS = 2
        private const val MAX_SUPPORTED_CHANNELS = 8
        private const val SOFT_CLIP_KNEE = 0.85f
        private const val MODE_STANDARD = 1
        private const val MODE_DIALOGUE_BOOST = 2
    }
}
