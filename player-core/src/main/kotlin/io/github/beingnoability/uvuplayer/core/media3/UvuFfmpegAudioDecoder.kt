package io.github.beingnoability.uvuplayer.core.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
internal class UvuFfmpegAudioDecoderException(
    message: String,
    cause: Throwable? = null,
) : DecoderException(message, cause)

/**
 * 基于 `UvuFfmpegAudioBridge`（复用 AAR 内 FFmpeg 9.0.2）的 Media3 音频解码器：
 * - 完整支持 AC-3 / E-AC-3 / TrueHD / MLP / DTS / DTS-HD / FLAC / Opus / Vorbis / ALAC / WMA / AAC / MP3 / MP2；
 * - 严格按 Media3 `FfmpegLibrary.getExtraData()` 规范打包 Vorbis / ALAC / FLAC / Opus / AAC extradata；
 * - C 层循环 drain `avcodec_receive_frame()` 覆盖 TrueHD/MLP/DTS 单包多帧输出。
 */
@OptIn(UnstableApi::class)
internal class UvuFfmpegAudioDecoder(
    format: Format,
    numInputBuffers: Int = 16,
    numOutputBuffers: Int = 16,
    initialInputBufferSize: Int = 64 * 1024,
    val outputFloat: Boolean,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, UvuFfmpegAudioDecoderException>(
    arrayOfNulls(numInputBuffers),
    arrayOfNulls(numOutputBuffers),
) {
    private val codecName: String = mapMimeTypeToFfmpegCodec(format.sampleMimeType, format.pcmEncoding)
        ?: throw UvuFfmpegAudioDecoderException("Unsupported FFmpeg audio MIME: ${format.sampleMimeType}")

    private var nativeHandle: Long
    private val outMeta = IntArray(4)

    @Volatile var sampleRate: Int = format.sampleRate.takeIf { it > 0 } ?: 48_000
        private set
    @Volatile var channelCount: Int = format.channelCount.takeIf { it > 0 }?.coerceAtMost(8) ?: 2
        private set
    @Volatile var encoding: Int = if (outputFloat) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        private set

    init {
        val extraData = buildFfmpegExtraData(format.sampleMimeType, format.initializationData)
        nativeHandle = UvuFfmpegAudioBridge.createDecoder(
            codecName = codecName,
            extraData = extraData,
            outputFloat = outputFloat,
            rawSampleRate = format.sampleRate.coerceAtLeast(0),
            rawChannelCount = format.channelCount.coerceAtLeast(0),
        )
        if (nativeHandle == 0L) {
            throw UvuFfmpegAudioDecoderException("Failed to open FFmpeg audio decoder '$codecName'")
        }
        setInitialInputBufferSize(initialInputBufferSize)
    }

    override fun getName(): String = "uvu-ffmpeg-$codecName"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer { buffer -> releaseOutputBuffer(buffer) }

    override fun createUnexpectedDecodeException(error: Throwable): UvuFfmpegAudioDecoderException =
        UvuFfmpegAudioDecoderException("Unexpected FFmpeg decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): UvuFfmpegAudioDecoderException? {
        val handle = nativeHandle
        if (handle == 0L) {
            return UvuFfmpegAudioDecoderException("Decoder already released")
        }
        if (reset) {
            UvuFfmpegAudioBridge.flushDecoder(handle)
        }
        val inData = inputBuffer.data
        val hasInput = inData != null && inData.hasRemaining()
        val inputOffset = if (hasInput) inData.position() else 0
        // inputSize = -1 显式标记 EOS 排空哨兵，驱动 Native 调用 avcodec_send_packet(ctx, NULL)；普通空包传 0 避免提前锁死 EOF
        val inputSize = when {
            hasInput -> inData.remaining()
            inputBuffer.isEndOfStream -> -1
            else -> 0
        }
        val status = UvuFfmpegAudioBridge.decodePacket(
            handle = handle,
            inputBuffer = if (hasInput) inData else EMPTY_DIRECT_BUFFER,
            inputOffset = inputOffset,
            inputSize = inputSize,
            outMeta = outMeta,
        )
        if (status == UvuFfmpegAudioBridge.AUDIO_ERR_FATAL) {
            return UvuFfmpegAudioDecoderException("FFmpeg fatal decode error in '$codecName'")
        }
        if (status == UvuFfmpegAudioBridge.AUDIO_ERR_RECOVERABLE) {
            // 损坏包跳过而不崩溃（与 Media3 官方 FfmpegAudioDecoder 行为一致）
            outputBuffer.init(inputBuffer.timeUs, 0)
            outputBuffer.shouldBeSkipped = true
            return null
        }

        val outBytes = outMeta[0]
        if (outMeta[1] > 0) sampleRate = outMeta[1]
        if (outMeta[2] > 0) channelCount = outMeta[2]
        if (outMeta[3] == C.ENCODING_PCM_FLOAT || outMeta[3] == C.ENCODING_PCM_16BIT) {
            encoding = outMeta[3]
        }

        if (outBytes <= 0) {
            outputBuffer.init(inputBuffer.timeUs, 0)
            outputBuffer.shouldBeSkipped = true
            return null
        }

        val dst = outputBuffer.init(inputBuffer.timeUs, outBytes)
        val copied = UvuFfmpegAudioBridge.copyDecodedPcm(handle, dst, outBytes)
        if (!copied) {
            return UvuFfmpegAudioDecoderException("Failed to copy $outBytes decoded PCM bytes")
        }
        dst.position(0)
        dst.limit(outBytes)
        return null
    }

    override fun release() {
        super.release()
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            UvuFfmpegAudioBridge.releaseDecoder(handle)
        }
    }

    companion object {
        private val EMPTY_DIRECT_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0)

        fun mapMimeTypeToFfmpegCodec(mimeType: String?, pcmEncoding: Int = Format.NO_VALUE): String? =
            when (mimeType?.lowercase()) {
                MimeTypes.AUDIO_AC3 -> "ac3"
                MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
                MimeTypes.AUDIO_TRUEHD -> "truehd"
                "audio/mlp" -> "mlp"
                MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, "audio/vnd.dts.uhd;profile=p2" -> "dca"
                MimeTypes.AUDIO_FLAC -> "flac"
                MimeTypes.AUDIO_OPUS -> "opus"
                MimeTypes.AUDIO_VORBIS -> "vorbis"
                MimeTypes.AUDIO_ALAC -> "alac"
                MimeTypes.AUDIO_AAC -> "aac"
                MimeTypes.AUDIO_MPEG -> "mp3"
                MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2 -> "mp2"
                MimeTypes.AUDIO_AMR_NB -> "amrnb"
                MimeTypes.AUDIO_AMR_WB -> "amrwb"
                MimeTypes.AUDIO_MLAW -> "pcm_mulaw"
                MimeTypes.AUDIO_ALAW -> "pcm_alaw"
                "audio/x-ms-wma" -> "wmav2"
                "audio/x-ms-wmapro" -> "wmapro"
                "audio/x-ms-wmalossless" -> "wmalossless"
                MimeTypes.AUDIO_RAW -> when (pcmEncoding) {
                    C.ENCODING_PCM_24BIT -> "pcm_s24le"
                    C.ENCODING_PCM_32BIT -> "pcm_s32le"
                    else -> null
                }
                else -> null
            }

        /**
         * 移植官方 Media3 `FfmpegLibrary.getExtraData()`：
         * - Vorbis: 16-bit 大端三段头（`len0 + idHeader + 0x0000 + len1 + setupHeader`）供 FFmpeg `avpriv_split_xiph_headers` 解析；
         * - ALAC: 若仅含 24B magic cookie，则补齐 12B `alac` atom 头为 36B；
         * - FLAC / Opus / AAC / WMA: 直接透传首段 `initializationData`。
         */
        fun buildFfmpegExtraData(mimeType: String?, initializationData: List<ByteArray>): ByteArray? {
            if (initializationData.isEmpty()) return null
            return when (mimeType?.lowercase()) {
                MimeTypes.AUDIO_VORBIS -> buildVorbisExtraData(initializationData)
                MimeTypes.AUDIO_ALAC -> buildAlacExtraData(initializationData)
                MimeTypes.AUDIO_AAC,
                MimeTypes.AUDIO_OPUS,
                MimeTypes.AUDIO_FLAC,
                "audio/x-ms-wma",
                "audio/x-ms-wmapro",
                "audio/x-ms-wmalossless",
                -> initializationData[0]
                else -> null
            }
        }

        private fun buildVorbisExtraData(initializationData: List<ByteArray>): ByteArray {
            if (initializationData.size == 1) return initializationData[0]
            val header0 = initializationData[0]
            val header1 = initializationData[1]
            val out = ByteArray(header0.size + header1.size + 6)
            out[0] = (header0.size ushr 8).toByte()
            out[1] = (header0.size and 0xFF).toByte()
            System.arraycopy(header0, 0, out, 2, header0.size)
            out[header0.size + 2] = 0
            out[header0.size + 3] = 0
            out[header0.size + 4] = (header1.size ushr 8).toByte()
            out[header0.size + 5] = (header1.size and 0xFF).toByte()
            System.arraycopy(header1, 0, out, header0.size + 6, header1.size)
            return out
        }

        private fun buildAlacExtraData(initializationData: List<ByteArray>): ByteArray {
            val raw = initializationData[0]
            if (raw.size >= 36) return raw
            if (raw.size != 24) return raw
            val atom = ByteArray(36)
            // 4B atom size (36) + 4B 'alac' + 4B version/flags (0) + 24B ALACSpecificConfig
            atom[3] = 36
            atom[4] = 'a'.code.toByte()
            atom[5] = 'l'.code.toByte()
            atom[6] = 'a'.code.toByte()
            atom[7] = 'c'.code.toByte()
            System.arraycopy(raw, 0, atom, 12, 24)
            return atom
        }
    }
}
