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
        // 仅在主线程写入 @Volatile 目标值；字节级增减完全由 ExoPlayer 播放线程在 queueInput/onFlush 中单线程结算，彻底消除数据竞争。
        targetDelayMs = delayMs.coerceIn(-10_000L, 10_000L)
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

    // 始终保持活跃（PCM 配置后加入 AudioProcessingPipeline），确保播放中途从 0ms 调整延迟立即生效；
    // 0 延迟且无待补/待丢字节时直接整块透传，无额外分配。
    override fun isActive(): Boolean = super.isActive()

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val desired = targetDelayMs
        if (desired != appliedDelayMs && sampleRateHz > 0 && bytesPerFrame > 0) {
            val deltaMs = desired - appliedDelayMs
            val deltaBytes = msToAlignedBytes(abs(deltaMs))
            if (deltaMs > 0L) {
                if (pendingDropBytes >= deltaBytes) {
                    pendingDropBytes -= deltaBytes
                } else {
                    pendingSilenceBytes += (deltaBytes - pendingDropBytes)
                    pendingDropBytes = 0L
                }
            } else if (deltaMs < 0L) {
                if (pendingSilenceBytes >= deltaBytes) {
                    pendingSilenceBytes -= deltaBytes
                } else {
                    pendingDropBytes += (deltaBytes - pendingSilenceBytes)
                    pendingSilenceBytes = 0L
                }
            }
            appliedDelayMs = desired
        }

        // Fast pass-through when zero delay and no pending adjustments
        if (pendingDropBytes == 0L && pendingSilenceBytes == 0L) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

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
