package io.github.beingnoability.uvuplayer.core.media3

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import com.google.common.primitives.ImmutableIntArray
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode

/**
 * 基于 `UvuFfmpegAudioDecoder` 的 Media3 `1.11.2` 音频软解渲染器：
 * - 当 HDMI 直通开启且 `AudioSink` 支持当前编码直通（AC3/EAC3/TrueHD/DTS 等）时，主动退让给 `MediaCodecAudioRenderer` 走 IEC61937 直通；
 * - 否则接管非直通轨做高精度 FFmpeg PCM 解码，绕过低端电视有缺陷的厂商 OMX 音频解码器（如无声/爆音/声道错乱）。
 */
@OptIn(UnstableApi::class)
internal class UvuFfmpegAudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
    private val passthroughModeProvider: () -> AudioPassthroughMode,
    private val audioDelayMsProvider: () -> Long = { 0L },
    private val stereoDownmixModeProvider: () -> StereoDownmixMode = { StereoDownmixMode.OFF },
) : DecoderAudioRenderer<UvuFfmpegAudioDecoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "UvuFfmpegAudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        val mime = format.sampleMimeType ?: return C.FORMAT_UNSUPPORTED_TYPE
        if (!MimeTypes.isAudio(mime)) return C.FORMAT_UNSUPPORTED_TYPE
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return C.FORMAT_UNSUPPORTED_DRM
        // Raw PCM 直接由 MediaCodecAudioRenderer / DefaultAudioSink 处理，避免无谓拷贝。
        if (mime == MimeTypes.AUDIO_RAW &&
            (format.pcmEncoding == C.ENCODING_PCM_16BIT || format.pcmEncoding == C.ENCODING_PCM_FLOAT)
        ) {
            return C.FORMAT_UNSUPPORTED_TYPE
        }

        val codecName = UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(mime, format.pcmEncoding)
            ?: return C.FORMAT_UNSUPPORTED_TYPE

        // 若启用了 HDMI 直通（且未设置非零 PCM 音频延迟），且 AudioSink 支持该编码直通，则让给 MediaCodecAudioRenderer 走直通。
        val ptMode = passthroughModeProvider()
        val hasAudioDelay = audioDelayMsProvider() != 0L
        if (ptMode != AudioPassthroughMode.OFF && !hasAudioDelay && isPassthroughCandidateMime(mime)) {
            if (sinkSupportsFormat(format)) {
                return C.FORMAT_UNSUPPORTED_TYPE
            }
        }

        if (!UvuFfmpegAudioBridge.supportsCodec(codecName)) {
            return C.FORMAT_UNSUPPORTED_TYPE
        }

        val sampleRate = format.sampleRate.takeIf { it > 0 } ?: 48_000
        val channels = format.channelCount.takeIf { it > 0 }?.coerceAtMost(8) ?: 2
        val sinkCheckChannels = if (stereoDownmixModeProvider() != StereoDownmixMode.OFF && channels > 2) 2 else channels
        val pcm16Format = Util.getPcmFormat(C.ENCODING_PCM_16BIT, sinkCheckChannels, sampleRate)
        val pcmFloatFormat = Util.getPcmFormat(C.ENCODING_PCM_FLOAT, sinkCheckChannels, sampleRate)
        if (!sinkSupportsFormat(pcm16Format) && !sinkSupportsFormat(pcmFloatFormat)) {
            return C.FORMAT_UNSUPPORTED_SUBTYPE
        }

        return C.FORMAT_HANDLED
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): UvuFfmpegAudioDecoder {
        val sampleRate = format.sampleRate.takeIf { it > 0 } ?: 48_000
        val channels = format.channelCount.takeIf { it > 0 }?.coerceAtMost(8) ?: 2
        val sinkCheckChannels = if (stereoDownmixModeProvider() != StereoDownmixMode.OFF && channels > 2) 2 else channels
        val wantFloat = shouldOutputFloat(format, sinkCheckChannels, sampleRate)
        return UvuFfmpegAudioDecoder(
            format = format,
            outputFloat = wantFloat,
        )
    }

    override fun getOutputFormat(decoder: UvuFfmpegAudioDecoder): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.channelCount)
            .setSampleRate(decoder.sampleRate)
            .setPcmEncoding(decoder.encoding)
            .build()

    override fun getChannelMapping(decoder: UvuFfmpegAudioDecoder): ImmutableIntArray? = null

    private fun shouldOutputFloat(format: Format, channels: Int, sampleRate: Int): Boolean {
        val floatFormat = Util.getPcmFormat(C.ENCODING_PCM_FLOAT, channels, sampleRate)
        if (getSinkFormatSupport(floatFormat) != AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            return false
        }
        return when (format.sampleMimeType?.lowercase()) {
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3,
            MimeTypes.AUDIO_E_AC3_JOC,
            MimeTypes.AUDIO_TRUEHD,
            "audio/mlp",
            MimeTypes.AUDIO_DTS,
            MimeTypes.AUDIO_DTS_HD,
            MimeTypes.AUDIO_FLAC,
            MimeTypes.AUDIO_OPUS,
            MimeTypes.AUDIO_VORBIS,
            MimeTypes.AUDIO_ALAC,
            MimeTypes.AUDIO_AAC,
            -> true
            else -> false
        }
    }

    companion object {
        internal fun isPassthroughCandidateMime(mimeType: String): Boolean =
            when (mimeType.lowercase()) {
                MimeTypes.AUDIO_AC3,
                MimeTypes.AUDIO_E_AC3,
                MimeTypes.AUDIO_E_AC3_JOC,
                MimeTypes.AUDIO_AC4,
                MimeTypes.AUDIO_TRUEHD,
                "audio/mlp",
                MimeTypes.AUDIO_DTS,
                MimeTypes.AUDIO_DTS_HD,
                MimeTypes.AUDIO_DTS_EXPRESS,
                "audio/vnd.dts.uhd;profile=p2",
                -> true
                else -> false
            }
    }
}
