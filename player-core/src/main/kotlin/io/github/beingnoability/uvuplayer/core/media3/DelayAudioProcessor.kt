package io.github.beingnoability.uvuplayer.core.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * 轻量 PCM 音频延迟处理器（`Media3PlayerEngine` 专用，支持正/负 `delayMs`）：
 * - 正延迟（音频延后）：在流开头或延迟调大时注入精确帧数的静音采样；
 * - 负延迟（音频提前）：丢弃对应帧数的初始 PCM 采样；
 * - `delayMs == 0` 时退化为透明直通（零额外拷贝）。
 */
@OptIn(UnstableApi::class)
internal class DelayAudioProcessor : BaseAudioProcessor() {

    @Volatile private var targetDelayMs: Long = 0L
    private var bytesPerFrame: Int = 0
    private var sampleRateHz: Int = 0
    private var pendingSilenceBytes: Long = 0L
    private var pendingDropBytes: Long = 0L
    private var appliedDelayMs: Long = 0L

    fun setDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(-10_000L, 10_000L)
        val prev = targetDelayMs
        targetDelayMs = clamped
        if (clamped != prev && sampleRateHz > 0 && bytesPerFrame > 0) {
            val deltaMs = clamped - appliedDelayMs
            if (deltaMs > 0L) {
                pendingSilenceBytes += msToAlignedBytes(deltaMs)
                pendingDropBytes = 0L
            } else if (deltaMs < 0L) {
                pendingDropBytes += msToAlignedBytes(-deltaMs)
                pendingSilenceBytes = 0L
            }
            appliedDelayMs = clamped
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRateHz = inputAudioFormat.sampleRate
        bytesPerFrame = inputAudioFormat.bytesPerFrame
        return inputAudioFormat
    }

    override fun isActive(): Boolean =
        super.isActive() && (targetDelayMs != 0L || pendingSilenceBytes > 0L || pendingDropBytes > 0L)

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        // Handle negative delay (skip samples)
        if (pendingDropBytes > 0L) {
            val toDrop = pendingDropBytes.coerceAtMost(remaining.toLong()).toInt()
            val alignedDrop = if (bytesPerFrame > 0) (toDrop / bytesPerFrame) * bytesPerFrame else toDrop
            if (alignedDrop > 0) {
                inputBuffer.position(inputBuffer.position() + alignedDrop)
                pendingDropBytes = (pendingDropBytes - alignedDrop).coerceAtLeast(0L)
            }
            if (!inputBuffer.hasRemaining()) return
        }

        // Handle positive delay (emit silence before input samples)
        val silenceChunk = pendingSilenceBytes.coerceAtMost(MAX_SILENCE_CHUNK_BYTES.toLong()).toInt()
        val alignedSilence = if (bytesPerFrame > 0) (silenceChunk / bytesPerFrame) * bytesPerFrame else silenceChunk
        val availIn = inputBuffer.remaining()
        val totalOut = alignedSilence + availIn
        val out = replaceOutputBuffer(totalOut)

        if (alignedSilence > 0) {
            var left = alignedSilence
            while (left > 0) {
                val step = left.coerceAtMost(ZERO_BLOCK.size)
                out.put(ZERO_BLOCK, 0, step)
                left -= step
            }
            pendingSilenceBytes = (pendingSilenceBytes - alignedSilence).coerceAtLeast(0L)
        }
        out.put(inputBuffer)
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        recomputePendingFromZero()
    }

    override fun onReset() {
        sampleRateHz = 0
        bytesPerFrame = 0
        pendingSilenceBytes = 0L
        pendingDropBytes = 0L
        appliedDelayMs = 0L
    }

    private fun recomputePendingFromZero() {
        val delay = targetDelayMs
        appliedDelayMs = delay
        if (sampleRateHz <= 0 || bytesPerFrame <= 0 || delay == 0L) {
            pendingSilenceBytes = 0L
            pendingDropBytes = 0L
            return
        }
        val bytes = msToAlignedBytes(abs(delay))
        if (delay > 0L) {
            pendingSilenceBytes = bytes
            pendingDropBytes = 0L
        } else {
            pendingDropBytes = bytes
            pendingSilenceBytes = 0L
        }
    }

    private fun msToAlignedBytes(ms: Long): Long {
        if (sampleRateHz <= 0 || bytesPerFrame <= 0) return 0L
        val frames = (ms * sampleRateHz) / 1000L
        return frames * bytesPerFrame.toLong()
    }

    private companion object {
        const val MAX_SILENCE_CHUNK_BYTES = 64 * 1024
        val ZERO_BLOCK = ByteArray(4096)
    }
}
