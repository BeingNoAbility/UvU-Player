package io.github.beingnoability.uvuplayer.core.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 轻量 PCM 软件音量增益（`100%–200%`）与夜间响度平衡（软限幅 + 轻度动态压缩）处理器：
 * - 仅在 PCM 输出管线生效，HDMI 源码直通（AC3/EAC3/TrueHD/DTS）由 `DefaultAudioSink` 自动旁路，绝不破坏比特流；
 * - 100% 增益且关闭夜间 DRC 时退化为透明直通；
 * - 增益 `>100%` 时采用平滑软削波限幅（knee = 0.75），避免爆音硬削波失真；
 * - 开启夜间 DRC 时使用单极 RMS 包络追踪温和拉升轻声对白并压制突发巨响（零堆分配，适配 32 位电视）。
 */
@OptIn(UnstableApi::class)
internal class VolumeBoostAudioProcessor : BaseAudioProcessor() {

    @Volatile private var gainLinear: Float = 1.0f
    @Volatile private var nightDrcEnabled: Boolean = false

    private var encoding: Int = C.ENCODING_INVALID
    private var channelCount: Int = 0
    private var sampleRateHz: Int = 0
    private var envelopeRms: Float = 0.1f

    fun setGainLinear(gain: Float) {
        gainLinear = gain.coerceIn(1.0f, 2.0f)
    }

    fun setNightDrcEnabled(enabled: Boolean) {
        nightDrcEnabled = enabled
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        encoding = inputAudioFormat.encoding
        channelCount = inputAudioFormat.channelCount
        sampleRateHz = inputAudioFormat.sampleRate
        return inputAudioFormat
    }

    override fun isActive(): Boolean = super.isActive()

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val gain = gainLinear
        val drc = nightDrcEnabled
        if (gain <= 1.001f && !drc) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = replaceOutputBuffer(remaining)
        when (encoding) {
            C.ENCODING_PCM_16BIT -> processPcm16(inputBuffer, out, gain, drc)
            C.ENCODING_PCM_FLOAT -> processPcmFloat(inputBuffer, out, gain, drc)
            else -> out.put(inputBuffer)
        }
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        envelopeRms = 0.1f
    }

    override fun onReset() {
        encoding = C.ENCODING_INVALID
        channelCount = 0
        sampleRateHz = 0
        envelopeRms = 0.1f
    }

    private fun processPcm16(input: ByteBuffer, output: ByteBuffer, gain: Float, drc: Boolean) {
        val drcGain = if (drc) computeBlockDrcGainPcm16(input) else 1.0f
        val totalGain = gain * drcGain
        while (input.remaining() >= 2) {
            val sample = input.short / 32768.0f
            val processed = softClipSample(sample * totalGain)
            val pcm = (processed * 32767.0f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output.putShort(pcm.toShort())
        }
        while (input.hasRemaining()) {
            output.put(input.get())
        }
    }

    private fun processPcmFloat(input: ByteBuffer, output: ByteBuffer, gain: Float, drc: Boolean) {
        val drcGain = if (drc) computeBlockDrcGainFloat(input) else 1.0f
        val totalGain = gain * drcGain
        while (input.remaining() >= 4) {
            val sample = input.float
            output.putFloat(softClipSample(sample * totalGain))
        }
        while (input.hasRemaining()) {
            output.put(input.get())
        }
    }

    private fun computeBlockDrcGainPcm16(buffer: ByteBuffer): Float {
        val start = buffer.position()
        val limit = buffer.limit()
        var sumSq = 0.0
        var count = 0
        var pos = start
        // 步进抽样（每 4 采样点取 1 点），极低 CPU 占满 32 位 TV 实时预算
        while (pos + 1 < limit) {
            val s = buffer.getShort(pos) / 32768.0
            sumSq += s * s
            count++
            pos += 8
        }
        return updateEnvelopeAndGain(if (count > 0) sqrt(sumSq / count).toFloat() else 0f)
    }

    private fun computeBlockDrcGainFloat(buffer: ByteBuffer): Float {
        val start = buffer.position()
        val limit = buffer.limit()
        var sumSq = 0.0
        var count = 0
        var pos = start
        while (pos + 3 < limit) {
            val s = buffer.getFloat(pos).toDouble()
            sumSq += s * s
            count++
            pos += 16
        }
        return updateEnvelopeAndGain(if (count > 0) sqrt(sumSq / count).toFloat() else 0f)
    }

    private fun updateEnvelopeAndGain(blockRms: Float): Float {
        if (blockRms < DRC_SILENCE_FLOOR) return 1.0f
        val alpha = if (blockRms > envelopeRms) 0.35f else 0.08f
        envelopeRms = envelopeRms + alpha * (blockRms - envelopeRms)
        val desired = DRC_TARGET_RMS / envelopeRms.coerceAtLeast(DRC_SILENCE_FLOOR)
        return desired.coerceIn(DRC_MIN_GAIN, DRC_MAX_GAIN)
    }

    companion object {
        private const val SOFT_CLIP_KNEE = 0.75f
        private const val DRC_SILENCE_FLOOR = 0.008f
        private const val DRC_TARGET_RMS = 0.16f
        private const val DRC_MIN_GAIN = 0.55f
        private const val DRC_MAX_GAIN = 1.65f

        /** 平滑软削波函数：`|x| <= 0.75` 完全线性无染色；超过 0.75 平滑渐近至 `±1.0` 避免硬削波破音。 */
        internal fun softClipSample(x: Float): Float {
            val ax = abs(x)
            if (ax <= SOFT_CLIP_KNEE) return x
            val excess = ax - SOFT_CLIP_KNEE
            val headroom = 1.0f - SOFT_CLIP_KNEE
            val compressed = SOFT_CLIP_KNEE + headroom * (excess / (excess + headroom))
            return if (x >= 0f) compressed else -compressed
        }
    }
}
