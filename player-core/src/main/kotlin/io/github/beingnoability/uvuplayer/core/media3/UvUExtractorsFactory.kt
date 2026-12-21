package io.github.beingnoability.uvuplayer.core.media3

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge
import java.io.ByteArrayOutputStream
import java.io.IOException

internal enum class Dv7TransformMode {
    /** 非 DV Profile 7 或设备原生支持 DV7 直出：零拦截。 */
    NONE,
    /** 设备支持 DV 8.1：剥离 NAL 63 EL 并用 MIT `libdovi` 将 NAL 62 RPU 实时转写为 Profile 8.1。 */
    CONVERT_TO_DV81,
    /** 设备不支持杜比视界：剥离 NAL 62/63 并重写为标准 `video/hevc` 安全回退 HDR10 基层。 */
    STRIP_TO_HDR10,
}

/**
 * 增强型 Media3 `ExtractorsFactory`：
 * 1. 关闭官方字幕预转码并启用 `MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA`（消除多轨 PGS 预解码 OOM，
 *    将原始 ASS / PGS / VobSub / SRT / VTT 样本直通给 `UvuSubtitleRenderer`）；
 * 2. 轻量 `TrackOutput` 装饰器**仅作用于 Dolby Vision Profile 7 视频轨**，同时兼容 HVCC 长度前缀（MKV/MP4）
 *    与 Annex-B `00 00 00 01`（TS/M2TS）。
 */
@OptIn(UnstableApi::class)
internal class UvUExtractorsFactory(
    private val dv7TransformMode: Dv7TransformMode = Dv7TransformMode.NONE,
    private val rpuConverter: (ByteArray, Int, Int) -> ByteArray? = { nalu, off, len ->
        UvuDoviBridge.convertDv7RpuTo81(nalu, off, len)
    },
) : ExtractorsFactory {

    @Suppress("DEPRECATION")
    private val baseFactory = DefaultExtractorsFactory()
        .setTextTrackTranscodingEnabled(false)
        .setMatroskaExtractorFlags(MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA)

    override fun createExtractors(): Array<Extractor> =
        wrapExtractors(baseFactory.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: MutableMap<String, MutableList<String>>): Array<Extractor> =
        wrapExtractors(baseFactory.createExtractors(uri, responseHeaders))

    private fun wrapExtractors(extractors: Array<Extractor>): Array<Extractor> {
        if (dv7TransformMode == Dv7TransformMode.NONE) return extractors
        return Array(extractors.size) { i ->
            Dv7TransformingExtractor(extractors[i], dv7TransformMode, rpuConverter)
        }
    }
}

@OptIn(UnstableApi::class)
private class Dv7TransformingExtractor(
    private val delegate: Extractor,
    private val mode: Dv7TransformMode,
    private val rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
) : Extractor {
    private var wrappedOutput: Dv7ExtractorOutput? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        val wrapped = Dv7ExtractorOutput(output, mode, rpuConverter)
        wrappedOutput = wrapped
        delegate.init(wrapped)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        wrappedOutput?.resetOnSeek()
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

@OptIn(UnstableApi::class)
private class Dv7ExtractorOutput(
    private val delegate: ExtractorOutput,
    private val mode: Dv7TransformMode,
    private val rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
) : ExtractorOutput {
    private val videoOutputs = ArrayList<Dv7VideoTrackOutput>()

    override fun track(id: Int, type: Int): TrackOutput {
        val raw = delegate.track(id, type)
        if (type != C.TRACK_TYPE_VIDEO) return raw
        return Dv7VideoTrackOutput(raw, mode, rpuConverter).also { videoOutputs += it }
    }

    fun resetOnSeek() {
        videoOutputs.forEach { it.resetOnSeek() }
    }

    override fun endTracks() = delegate.endTracks()

    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

/**
 * 仅对 DV Profile 7 HEVC 视频轨做样本级 NAL 62/63 重写的轻量 `TrackOutput` 装饰器：
 * 非 DV7 轨道在 `format()` 后置 `active = false`，所有样本零拷贝直通。
 */
@OptIn(UnstableApi::class)
internal class Dv7VideoTrackOutput(
    private val delegate: TrackOutput,
    private val mode: Dv7TransformMode,
    private val rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
) : TrackOutput {

    private var active = false
    private var hvccLengthFieldBytes: Int = 0 // 0 => Annex-B, 1..4 => HVCC length prefix
    private val sampleAccum = ByteArrayOutputStream(64 * 1024)
    private val scratchOut = ByteArrayOutputStream(64 * 1024)
    private val scratchRead = ByteArray(16 * 1024)

    override fun format(format: Format) {
        val isDv7 = isDolbyVisionProfile7(format)
        if (!isDv7 || mode == Dv7TransformMode.NONE) {
            active = false
            delegate.format(format)
            return
        }
        active = true
        hvccLengthFieldBytes = detectHvccLengthFieldSize(format.initializationData)

        val rewrittenFormat = when (mode) {
            Dv7TransformMode.CONVERT_TO_DV81 -> format.buildUpon()
                .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs(rewriteDv7CodecStringTo81(format.codecs))
                .build()
            Dv7TransformMode.STRIP_TO_HDR10 -> format.buildUpon()
                .setSampleMimeType(MimeTypes.VIDEO_H265)
                .setCodecs(null)
                .build()
            Dv7TransformMode.NONE -> format
        }
        delegate.format(rewrittenFormat)
    }

    @Throws(IOException::class)
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!active) return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        val toRead = length.coerceAtMost(scratchRead.size)
        val read = input.read(scratchRead, 0, toRead)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw IOException("Unexpected EOF while reading DV7 video sample")
        }
        if (read > 0) {
            sampleAccum.write(scratchRead, 0, read)
        }
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!active) {
            delegate.sampleData(data, length, sampleDataPart)
            return
        }
        val bytes = data.data
        val pos = data.position
        sampleAccum.write(bytes, pos, length)
        data.skipBytes(length)
    }

    fun resetOnSeek() {
        sampleAccum.reset()
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?,
    ) {
        if (!active) {
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val raw = sampleAccum.toByteArray()
        sampleAccum.reset()
        if (raw.isEmpty() || size <= 0) {
            if (offset > 0 && offset <= raw.size) {
                sampleAccum.write(raw, raw.size - offset, offset)
            }
            delegate.sampleMetadata(timeUs, flags, 0, 0, cryptoData)
            return
        }

        // MPEG-TS/M2TS H265Reader 会传入 offset > 0（已预推的下一 AU 起始码与 NAL 头）：
        // 仅转换 [raw.size - offset - size, raw.size - offset) 当前帧，并把尾部 offset 字节留回 sampleAccum。
        val sampleEnd = (raw.size - offset).coerceIn(0, raw.size)
        val sampleStart = (sampleEnd - size).coerceIn(0, sampleEnd)
        val trailingLen = raw.size - sampleEnd
        if (trailingLen > 0) {
            sampleAccum.write(raw, sampleEnd, trailingLen)
        }
        val currentSample = if (sampleStart == 0 && sampleEnd == raw.size) {
            raw
        } else {
            raw.copyOfRange(sampleStart, sampleEnd)
        }
        if (currentSample.isEmpty()) {
            delegate.sampleMetadata(timeUs, flags, 0, 0, cryptoData)
            return
        }

        val transformed = transformSample(
            sample = currentSample,
            hvccLenSize = hvccLengthFieldBytes,
            mode = mode,
            rpuConverter = rpuConverter,
            out = scratchOut,
        )
        val pba = ParsableByteArray(transformed, transformed.size)
        delegate.sampleData(pba, transformed.size)
        delegate.sampleMetadata(timeUs, flags, transformed.size, 0, cryptoData)
    }

    companion object {
        private const val HEVC_NAL_UNSPEC62_RPU = 62
        private const val HEVC_NAL_UNSPEC63_EL = 63

        internal fun isDolbyVisionProfile7(format: Format): Boolean {
            val mime = format.sampleMimeType
            val codecs = format.codecs.orEmpty().lowercase()
            if (mime == MimeTypes.VIDEO_DOLBY_VISION) {
                return codecs.startsWith("dvhe.07") || codecs.startsWith("dvh1.07") || codecs.startsWith("dvhe.7")
            }
            return codecs.startsWith("dvhe.07") || codecs.startsWith("dvh1.07")
        }

        internal fun rewriteDv7CodecStringTo81(codecs: String?): String {
            if (codecs.isNullOrBlank()) return "dvhe.08.06"
            val parts = codecs.split('.')
            return if (parts.size >= 3) {
                "${parts[0]}.08.${parts[2]}"
            } else {
                "dvhe.08.06"
            }
        }

        /** 解析 HEVCDecoderConfigurationRecord (`hvcC`) 字节 21 低两位得到 `nalUnitLengthFieldLength` (1..4)；无 hvcC 时返回 0 (Annex-B)。 */
        internal fun detectHvccLengthFieldSize(initData: List<ByteArray>): Int {
            val csd = initData.firstOrNull() ?: return 0
            // Annex-B starts with 00 00 01 or 00 00 00 01
            if (csd.size >= 4 && csd[0] == 0.toByte() && csd[1] == 0.toByte() &&
                (csd[2] == 1.toByte() || (csd[2] == 0.toByte() && csd[3] == 1.toByte()))
            ) {
                return 0
            }
            if (csd.size >= 23 && (csd[0].toInt() and 0xFF) == 1) {
                return ((csd[21].toInt() and 0x03) + 1)
            }
            return 4
        }

        internal fun transformSample(
            sample: ByteArray,
            hvccLenSize: Int,
            mode: Dv7TransformMode,
            rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
            out: ByteArrayOutputStream = ByteArrayOutputStream(sample.size),
        ): ByteArray {
            out.reset()
            if (hvccLenSize in 1..4) {
                transformHvccSample(sample, hvccLenSize, mode, rpuConverter, out)
            } else {
                transformAnnexBSample(sample, mode, rpuConverter, out)
            }
            return out.toByteArray()
        }

        private fun transformHvccSample(
            sample: ByteArray,
            lenSize: Int,
            mode: Dv7TransformMode,
            rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
            out: ByteArrayOutputStream,
        ) {
            var pos = 0
            while (pos + lenSize <= sample.size) {
                var nalLen = 0
                for (i in 0 until lenSize) {
                    nalLen = (nalLen shl 8) or (sample[pos + i].toInt() and 0xFF)
                }
                pos += lenSize
                if (nalLen <= 0 || pos + nalLen > sample.size) {
                    // 格式异常时按原样写回剩余字节避免画面花屏
                    val remain = sample.size - (pos - lenSize)
                    if (remain > 0) out.write(sample, pos - lenSize, remain)
                    break
                }
                val nalType = (sample[pos].toInt() and 0x7E) ushr 1
                when (nalType) {
                    HEVC_NAL_UNSPEC63_EL -> {
                        // 无论 DV8.1 还是 HDR10 均剥离 EL 增强层
                    }
                    HEVC_NAL_UNSPEC62_RPU -> {
                        if (mode == Dv7TransformMode.CONVERT_TO_DV81) {
                            val converted = rpuConverter(sample, pos, nalLen)
                            if (converted != null && converted.isNotEmpty()) {
                                writeHvccLength(out, lenSize, converted.size)
                                out.write(converted)
                            }
                        }
                        // STRIP_TO_HDR10 模式下直接剥离 RPU
                    }
                    else -> {
                        writeHvccLength(out, lenSize, nalLen)
                        out.write(sample, pos, nalLen)
                    }
                }
                pos += nalLen
            }
        }

        private fun writeHvccLength(out: ByteArrayOutputStream, lenSize: Int, value: Int) {
            for (shift in (lenSize - 1) downTo 0) {
                out.write((value ushr (shift * 8)) and 0xFF)
            }
        }

        private fun transformAnnexBSample(
            sample: ByteArray,
            mode: Dv7TransformMode,
            rpuConverter: (ByteArray, Int, Int) -> ByteArray?,
            out: ByteArrayOutputStream,
        ) {
            val starts = mutableListOf<Pair<Int, Int>>() // (startCodeOffset, nalPayloadOffset)
            var i = 0
            while (i + 3 < sample.size) {
                if (sample[i] == 0.toByte() && sample[i + 1] == 0.toByte()) {
                    if (sample[i + 2] == 1.toByte()) {
                        starts += i to (i + 3)
                        i += 3
                        continue
                    } else if (sample[i + 2] == 0.toByte() && i + 3 < sample.size && sample[i + 3] == 1.toByte()) {
                        starts += i to (i + 4)
                        i += 4
                        continue
                    }
                }
                i++
            }
            if (starts.isEmpty()) {
                out.write(sample)
                return
            }
            for (idx in starts.indices) {
                val (scOff, nalOff) = starts[idx]
                val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else sample.size
                val nalLen = nalEnd - nalOff
                if (nalLen <= 0) continue
                val nalType = (sample[nalOff].toInt() and 0x7E) ushr 1
                when (nalType) {
                    HEVC_NAL_UNSPEC63_EL -> Unit
                    HEVC_NAL_UNSPEC62_RPU -> {
                        if (mode == Dv7TransformMode.CONVERT_TO_DV81) {
                            val converted = rpuConverter(sample, nalOff, nalLen)
                            if (converted != null && converted.isNotEmpty()) {
                                out.write(sample, scOff, nalOff - scOff)
                                out.write(converted)
                            }
                        }
                    }
                    else -> {
                        out.write(sample, scOff, nalEnd - scOff)
                    }
                }
            }
        }
    }
}
