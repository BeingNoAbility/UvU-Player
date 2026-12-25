package io.github.beingnoability.uvuplayer.core.subtitle

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.SampleStream

/**
 * 自定义 Media3 文本轨道渲染器（通过 `UvURenderersFactory.buildTextRenderers()` 注册）：
 * - 配合 `MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA` 与 `setTextTrackTranscodingEnabled(false)`，
 *   直接消费原始 `TEXT_SSA` / `APPLICATION_PGS` / `APPLICATION_VOBSUB` / `APPLICATION_SUBRIP` / `TEXT_VTT` 样本，
 *   实时喂给独立于视频管线的 [SubtitleEngine]；
 * - 绝不阻塞视频渲染，支持 Media3 原生轨道列表、瞬间内封切轨与 Seek 自动同步。
 */
@OptIn(UnstableApi::class)
internal class UvuSubtitleRenderer(
    private val subtitleEngine: SubtitleEngine,
) : BaseRenderer(C.TRACK_TYPE_TEXT) {

    private val formatHolder = FormatHolder()
    private val sampleBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var inputStreamEnded = false
    private var streamOffsetUs = 0L

    override fun getName(): String = "UvuSubtitleRenderer"

    override fun supportsFormat(format: Format): Int {
        val mime = format.sampleMimeType ?: return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        return if (isSupportedSubtitleMime(mime)) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    ) {
        streamOffsetUs = offsetUs
        val format = formats.firstOrNull()
        val mime = format?.sampleMimeType
        if (format != null && mime != null) {
            subtitleEngine.onEmbeddedFormatChanged(mime, format.initializationData)
        }
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        inputStreamEnded = false
        val relMs = ((positionUs - streamOffsetUs) / 1000L).coerceAtLeast(0L)
        subtitleEngine.onSeek(relMs)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (inputStreamEnded) return

        // 每次 render 最多读取有限个样本包，避免单帧在海量特效字幕处阻塞 ExoPlayer 内部播放线程
        var drained = 0
        while (drained < 64) {
            sampleBuffer.clear()
            val result = readSource(formatHolder, sampleBuffer, /* readFlags = */ 0)
            when (result) {
                C.RESULT_BUFFER_READ -> {
                    if (sampleBuffer.isEndOfStream) {
                        inputStreamEnded = true
                        return
                    }
                    sampleBuffer.flip()
                    val dataBuf = sampleBuffer.data
                    if (dataBuf != null && dataBuf.hasRemaining()) {
                        val len = dataBuf.remaining()
                        val bytes = ByteArray(len)
                        dataBuf.get(bytes)
                        val ptsMs = ((sampleBuffer.timeUs - streamOffsetUs) / 1000L).coerceAtLeast(0L)
                        subtitleEngine.onEmbeddedSample(ptsMs, bytes, len)
                    }
                    drained++
                    // 默认超前缓存 1.5s，并根据用户负字幕延迟动态放宽至最多 32s（避免负延迟下内封字幕被滞后解复用而全空）
                    val negDelayUs = (-subtitleEngine.currentDelayMs).coerceAtLeast(0L) * 1_000L
                    val leadUs = (1_500_000L + negDelayUs).coerceAtMost(32_000_000L)
                    if (sampleBuffer.timeUs > positionUs + leadUs) {
                        return
                    }
                }
                C.RESULT_FORMAT_READ -> {
                    val fmt = formatHolder.format
                    val mimeType = fmt?.sampleMimeType
                    if (mimeType != null) {
                        subtitleEngine.onEmbeddedFormatChanged(mimeType, fmt.initializationData)
                    }
                }
                C.RESULT_NOTHING_READ -> return
                else -> return
            }
        }
    }

    override fun onDisabled() {
        inputStreamEnded = false
    }

    override fun isReady(): Boolean = true

    override fun isEnded(): Boolean = inputStreamEnded

    companion object {
        internal fun isSupportedSubtitleMime(mime: String): Boolean = when (mime.lowercase()) {
            MimeTypes.TEXT_SSA,
            "text/x-ass",
            MimeTypes.APPLICATION_PGS,
            MimeTypes.APPLICATION_VOBSUB,
            MimeTypes.APPLICATION_SUBRIP,
            MimeTypes.TEXT_VTT,
            MimeTypes.APPLICATION_TX3G,
            -> true
            else -> false
        }
    }
}
