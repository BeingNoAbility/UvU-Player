package io.github.beingnoability.uvuplayer.core.media3

import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import java.nio.charset.StandardCharsets

enum class ProbedContainerKind {
    MATROSKA,
    MP4,
    MPEG_TS,
    RMVB,
    ASF_WMV,
    FLV,
    AVI,
    UNKNOWN,
}

data class ContainerProbeResult(
    val containerKind: ProbedContainerKind = ProbedContainerKind.UNKNOWN,
    val videoCodec: String? = null,
    val isHi10P: Boolean = false,
    val dolbyVisionProfile: Int? = null,
    val isAv1: Boolean = false,
    val isVp9: Boolean = false,
    val isVc1OrRealVideo: Boolean = false,
    val hasOrderedChapters: Boolean = false,
    val hasSegmentLinking: Boolean = false,
    val hasEmbeddedFontsHint: Boolean = false,
    val hasUnsupportedAudioOnly: Boolean = false,
    val attachmentsOffset: Long? = null,
    val attachmentsSize: Long? = null,
    val chapters: List<ChapterInfo> = emptyList(),
)

/**
 * 通用 `<50ms` 播前容器轻量探测器（基于统一 [MediaByteSource]）：
 * - MKV/WebM：支持深度 <=2（带防环集合）链式 `SeekHead` 跳转，探测 `Tracks`（Hi10P / DV 5·7·8 / VC-1 / RealVideo / AV1）、
 *   `Chapters`（`EditionFlagOrdered` / `ChapterSegmentUID` + 章节列表）、`Info`（`SegmentFamily`/`PrevUID`/`NextUID`）
 *   以及 `Attachments` 精确偏移（供 [MkvFontLoader] 异步抽取内嵌字体）；
 * - MP4/MOV：快速 box-walk（支持 EOF `moov` 跳转），探测 `dvh1`/`dvhe`/`dvcC`/`dvvC`（捕齐 `.mp4` DV5/7/8）与 `avcC` Hi10P；
 * - 旧容器（RMVB / WMV·ASF / FLV / AVI）：魔数 + 后缀识别。
 */
internal object MediaContainerProbe {

    private const val MAX_SEEKHEAD_DEPTH = 2
    private const val MAX_SECTION_READ_BYTES = 512 * 1024 // Tracks / Chapters / moov stsd 探测单段读上限
    private const val MAX_MOOV_WALK_BOXES = 256

    // EBML Element IDs
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_INFO = 0x1549A966L
    private const val ID_PREV_UID = 0x3CB923L
    private const val ID_NEXT_UID = 0x3EB923L
    private const val ID_SEGMENT_FAMILY = 0x4444L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_CODEC_PRIVATE = 0x63A2L
    private const val ID_BLOCK_ADDITION_MAPPING = 0x41E4L
    private const val ID_BLOCK_ADD_ID_TYPE = 0x41E7L
    private const val ID_BLOCK_ADD_ID_EXTRA_DATA = 0x41EDL
    private const val ID_CHAPTERS = 0x1043A770L
    private const val ID_EDITION_ENTRY = 0x45B9L
    private const val ID_EDITION_FLAG_ORDERED = 0x45DDL
    private const val ID_CHAPTER_ATOM = 0xB6L
    private const val ID_CHAPTER_TIME_START = 0x91L
    private const val ID_CHAPTER_SEGMENT_UID = 0x6E67L
    private const val ID_CHAPTER_DISPLAY = 0x80L
    private const val ID_CHAP_STRING = 0x85L
    private const val ID_ATTACHMENTS = 0x1941A469L
    private const val ID_CLUSTER = 0x1F43B675L

    private const val DVCC_FOURCC = 0x64766343L // 'dvcC'
    private const val DVVC_FOURCC = 0x64767643L // 'dvvC'

    fun probe(source: MediaByteSource, displayName: String = ""): ContainerProbeResult {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val head = ByteArray(64)
        val n = runCatching { source.readFullyAt(0L, head, 0, head.size) }.getOrDefault(0)
        if (n < 4) {
            return probeByExtensionOnly(ext)
        }

        // 1. EBML / Matroska / WebM: 1A 45 DF A3
        if (u32be(head, 0) == ID_EBML) {
            return runCatching { probeMatroska(source) }.getOrElse {
                ContainerProbeResult(containerKind = ProbedContainerKind.MATROSKA)
            }
        }

        // 2. ISO BMFF / MP4 / MOV: offset 4 == 'ftyp' / 'moov' / 'wide' / 'free' / 'mdat'
        if (n >= 8 && isMp4TopLevelBox(head, 4)) {
            return runCatching { probeMp4(source) }.getOrElse {
                ContainerProbeResult(containerKind = ProbedContainerKind.MP4)
            }
        }

        // 3. RMVB / RealMedia: ".RMF"
        if (head[0] == '.'.code.toByte() && head[1] == 'R'.code.toByte() &&
            head[2] == 'M'.code.toByte() && head[3] == 'F'.code.toByte()
        ) {
            return ContainerProbeResult(
                containerKind = ProbedContainerKind.RMVB,
                isVc1OrRealVideo = true,
            )
        }

        // 4. ASF / WMV: 30 26 B2 75 8E 66 CF 11
        if (n >= 8 &&
            (head[0].toInt() and 0xFF) == 0x30 &&
            (head[1].toInt() and 0xFF) == 0x26 &&
            (head[2].toInt() and 0xFF) == 0xB2 &&
            (head[3].toInt() and 0xFF) == 0x75
        ) {
            return ContainerProbeResult(
                containerKind = ProbedContainerKind.ASF_WMV,
                isVc1OrRealVideo = true,
            )
        }

        // 5. FLV: "FLV\x01"
        if (head[0] == 'F'.code.toByte() && head[1] == 'L'.code.toByte() &&
            head[2] == 'V'.code.toByte() && head[3] == 1.toByte()
        ) {
            return ContainerProbeResult(containerKind = ProbedContainerKind.FLV)
        }

        // 6. AVI: "RIFF" .... "AVI "
        if (n >= 12 &&
            head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte() &&
            head[8] == 'A'.code.toByte() && head[9] == 'V'.code.toByte() &&
            head[10] == 'I'.code.toByte() && head[11] == ' '.code.toByte()
        ) {
            return ContainerProbeResult(containerKind = ProbedContainerKind.AVI)
        }

        // 7. MPEG-TS / M2TS sync byte 0x47
        if (ext == "ts" || ext == "m2ts" || ext == "mts" || head[0] == 0x47.toByte() || (n >= 5 && head[4] == 0x47.toByte())) {
            return ContainerProbeResult(containerKind = ProbedContainerKind.MPEG_TS)
        }

        return probeByExtensionOnly(ext)
    }

    private fun probeByExtensionOnly(ext: String): ContainerProbeResult = when (ext) {
        "mkv", "mka", "mks", "webm" -> ContainerProbeResult(containerKind = ProbedContainerKind.MATROSKA)
        "mp4", "m4v", "mov", "3gp" -> ContainerProbeResult(containerKind = ProbedContainerKind.MP4)
        "ts", "m2ts", "mts" -> ContainerProbeResult(containerKind = ProbedContainerKind.MPEG_TS)
        "rmvb", "rm" -> ContainerProbeResult(containerKind = ProbedContainerKind.RMVB, isVc1OrRealVideo = true)
        "wmv", "asf" -> ContainerProbeResult(containerKind = ProbedContainerKind.ASF_WMV, isVc1OrRealVideo = true)
        "flv" -> ContainerProbeResult(containerKind = ProbedContainerKind.FLV)
        "avi" -> ContainerProbeResult(containerKind = ProbedContainerKind.AVI)
        else -> ContainerProbeResult()
    }

    // ==================== Matroska / EBML ====================

    private data class MatroskaSegmentBounds(
        val dataOffset: Long,
        val end: Long,
    )

    private data class MatroskaTracksInfo(
        val videoCodec: String? = null,
        val isHi10P: Boolean = false,
        val dvProfile: Int? = null,
        val isAv1: Boolean = false,
        val isVp9: Boolean = false,
        val isVc1OrReal: Boolean = false,
        val hasUnsupportedAudioOnly: Boolean = false,
    )

    private data class MatroskaChaptersInfo(
        val hasOrderedChapters: Boolean = false,
        val hasSegmentLinking: Boolean = false,
        val chapters: List<ChapterInfo> = emptyList(),
    )

    private fun probeMatroska(source: MediaByteSource): ContainerProbeResult {
        val fileLen = source.length
        val reader = ByteSourceCursor(source, fileLen)
        val segment = findMatroskaSegment(reader, fileLen) ?: return ContainerProbeResult(ProbedContainerKind.MATROSKA)
        val located = locateMatroskaTopElements(reader, segment)

        val infoLinking = located[ID_INFO]?.let { inspectMatroskaInfoSegmentLinking(reader, it) } ?: false
        val tracksInfo = located[ID_TRACKS]?.let { inspectMatroskaTracks(reader, it) } ?: MatroskaTracksInfo()
        val chaptersInfo = located[ID_CHAPTERS]?.let { inspectMatroskaChapters(reader, it) } ?: MatroskaChaptersInfo()

        var attDataOffset: Long? = null
        var attDataSize: Long? = null
        located[ID_ATTACHMENTS]?.let { attOff ->
            val hdr = reader.readElementHeader(attOff)
            if (hdr != null && hdr.id == ID_ATTACHMENTS && hdr.dataSize > 0) {
                attDataOffset = hdr.dataOffset
                attDataSize = hdr.dataSize
            }
        }

        return ContainerProbeResult(
            containerKind = ProbedContainerKind.MATROSKA,
            videoCodec = tracksInfo.videoCodec,
            isHi10P = tracksInfo.isHi10P,
            dolbyVisionProfile = tracksInfo.dvProfile,
            isAv1 = tracksInfo.isAv1,
            isVp9 = tracksInfo.isVp9,
            isVc1OrRealVideo = tracksInfo.isVc1OrReal,
            hasOrderedChapters = chaptersInfo.hasOrderedChapters,
            hasSegmentLinking = infoLinking || chaptersInfo.hasSegmentLinking,
            hasEmbeddedFontsHint = attDataOffset != null,
            hasUnsupportedAudioOnly = tracksInfo.hasUnsupportedAudioOnly,
            attachmentsOffset = attDataOffset,
            attachmentsSize = attDataSize,
            chapters = chaptersInfo.chapters.sortedBy { it.timeMs },
        )
    }

    private fun findMatroskaSegment(reader: ByteSourceCursor, fileLen: Long): MatroskaSegmentBounds? {
        val ebmlHdr = reader.readElementHeader(0L) ?: return null
        if (ebmlHdr.id != ID_EBML) return null
        var pos = ebmlHdr.dataOffset + ebmlHdr.dataSize
        repeat(8) {
            if (pos >= fileLen) return null
            val el = reader.readElementHeader(pos) ?: return null
            if (el.id == ID_SEGMENT) {
                val segmentEnd = if (el.dataSize > 0 && el.dataOffset + el.dataSize <= fileLen) {
                    el.dataOffset + el.dataSize
                } else {
                    fileLen
                }
                return MatroskaSegmentBounds(dataOffset = el.dataOffset, end = segmentEnd)
            }
            if (el.dataSize < 0) return null
            pos = el.dataOffset + el.dataSize
        }
        return null
    }

    private fun locateMatroskaTopElements(
        reader: ByteSourceCursor,
        segment: MatroskaSegmentBounds,
    ): Map<Long, Long> {
        val located = LinkedHashMap<Long, Long>()
        val visitedSeekHeads = HashSet<Long>()

        fun parseSeekHeadAt(absOffset: Long, depth: Int) {
            if (depth > MAX_SEEKHEAD_DEPTH || absOffset < 0 || absOffset >= segment.end) return
            if (!visitedSeekHeads.add(absOffset)) return
            val sh = reader.readElementHeader(absOffset) ?: return
            if (sh.id != ID_SEEK_HEAD || sh.dataSize <= 0 || sh.dataSize > MAX_SECTION_READ_BYTES) return
            val buf = reader.readBytes(sh.dataOffset, sh.dataSize.toInt()) ?: return
            val childSeekHeads = mutableListOf<Long>()
            parseEbmlChildren(buf, 0, buf.size) { childId, childStart, childLen ->
                if (childId == ID_SEEK) {
                    var targetId = -1L
                    var targetRelPos = -1L
                    parseEbmlChildren(buf, childStart, childStart + childLen) { subId, subStart, subLen ->
                        when (subId) {
                            ID_SEEK_ID -> targetId = readBigEndianUint(buf, subStart, subLen)
                            ID_SEEK_POSITION -> targetRelPos = readBigEndianUint(buf, subStart, subLen)
                        }
                    }
                    if (targetId > 0 && targetRelPos >= 0) {
                        val targetAbs = segment.dataOffset + targetRelPos
                        if (targetId == ID_SEEK_HEAD) {
                            childSeekHeads += targetAbs
                        } else if (targetId !in located) {
                            located[targetId] = targetAbs
                        }
                    }
                }
            }
            for (nextSh in childSeekHeads) {
                parseSeekHeadAt(nextSh, depth + 1)
            }
        }

        // Scan top-level elements before first Cluster (bounded to <= 32 elements)
        var scanPos = segment.dataOffset
        var steps = 0
        while (scanPos < segment.end && steps < 32) {
            steps++
            val el = reader.readElementHeader(scanPos) ?: break
            when (el.id) {
                ID_SEEK_HEAD -> parseSeekHeadAt(scanPos, depth = 0)
                ID_INFO, ID_TRACKS, ID_CHAPTERS, ID_ATTACHMENTS -> {
                    if (el.id !in located) located[el.id] = scanPos
                }
                ID_CLUSTER -> break
            }
            if (el.dataSize < 0) break
            val next = el.dataOffset + el.dataSize
            if (next <= scanPos) break
            scanPos = next
        }
        return located
    }

    private fun inspectMatroskaInfoSegmentLinking(reader: ByteSourceCursor, infoOff: Long): Boolean {
        val hdr = reader.readElementHeader(infoOff) ?: return false
        if (hdr.id != ID_INFO || hdr.dataSize !in 1..MAX_SECTION_READ_BYTES) return false
        val buf = reader.readBytes(hdr.dataOffset, hdr.dataSize.toInt()) ?: return false
        var hasSegmentLinking = false
        parseEbmlChildren(buf, 0, buf.size) { id, _, len ->
            if (len > 0 && (id == ID_PREV_UID || id == ID_NEXT_UID || id == ID_SEGMENT_FAMILY)) {
                hasSegmentLinking = true
            }
        }
        return hasSegmentLinking
    }

    private fun inspectMatroskaTracks(reader: ByteSourceCursor, tracksOff: Long): MatroskaTracksInfo {
        val hdr = reader.readElementHeader(tracksOff) ?: return MatroskaTracksInfo()
        if (hdr.id != ID_TRACKS || hdr.dataSize !in 1..MAX_SECTION_READ_BYTES) return MatroskaTracksInfo()
        val buf = reader.readBytes(hdr.dataOffset, hdr.dataSize.toInt()) ?: return MatroskaTracksInfo()
        var videoResult: MatroskaTracksInfo? = null
        var audioTrackCount = 0
        var supportedAudioCount = 0

        parseEbmlChildren(buf, 0, buf.size) { id, start, len ->
            if (id != ID_TRACK_ENTRY) return@parseEbmlChildren
            val entryEnd = start + len
            val trackTypeAndCodec = parseMatroskaTrackHeader(buf, start, entryEnd)
            when (trackTypeAndCodec.first) {
                1L -> if (videoResult == null) {
                    videoResult = parseMatroskaVideoTrackEntry(buf, start, entryEnd)
                }
                2L -> {
                    audioTrackCount += 1
                    val normalizedCodec = trackTypeAndCodec.second?.uppercase()
                    if (normalizedCodec != null && normalizedCodec in MATROSKA_SUPPORTED_AUDIO_CODECS) {
                        supportedAudioCount += 1
                    }
                }
            }
        }
        val base = videoResult ?: MatroskaTracksInfo()
        return base.copy(hasUnsupportedAudioOnly = audioTrackCount > 0 && supportedAudioCount == 0)
    }

    private fun parseMatroskaTrackHeader(buf: ByteArray, start: Int, end: Int): Pair<Long, String?> {
        var trackType = -1L
        var codecId: String? = null
        parseEbmlChildren(buf, start, end) { subId, subStart, subLen ->
            when (subId) {
                ID_TRACK_TYPE -> trackType = readBigEndianUint(buf, subStart, subLen)
                ID_CODEC_ID -> codecId = String(buf, subStart, subLen, StandardCharsets.US_ASCII).trim('\u0000')
            }
        }
        return trackType to codecId
    }

    private fun parseMatroskaVideoTrackEntry(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): MatroskaTracksInfo? {
        var trackType = -1L
        var codecId: String? = null
        var codecPrivateStart = -1
        var codecPrivateLen = 0
        var trackDvProfile: Int? = null

        parseEbmlChildren(buf, start, end) { subId, subStart, subLen ->
            when (subId) {
                ID_TRACK_TYPE -> trackType = readBigEndianUint(buf, subStart, subLen)
                ID_CODEC_ID -> codecId = String(buf, subStart, subLen, StandardCharsets.US_ASCII).trim('\u0000')
                ID_CODEC_PRIVATE -> {
                    codecPrivateStart = subStart
                    codecPrivateLen = subLen
                }
                ID_BLOCK_ADDITION_MAPPING -> {
                    var addType = -1L
                    var extraStart = -1
                    var extraLen = 0
                    parseEbmlChildren(buf, subStart, subStart + subLen) { bId, bStart, bLen ->
                        when (bId) {
                            ID_BLOCK_ADD_ID_TYPE -> addType = readBigEndianUint(buf, bStart, bLen)
                            ID_BLOCK_ADD_ID_EXTRA_DATA -> {
                                extraStart = bStart
                                extraLen = bLen
                            }
                        }
                    }
                    if ((addType == DVCC_FOURCC || addType == DVVC_FOURCC) && extraLen >= 4 && extraStart >= 0) {
                        // dvcC / dvvC byte 2: bits [7..1] = dv_profile
                        trackDvProfile = (buf[extraStart + 2].toInt() and 0xFF) ushr 1
                    }
                }
            }
        }

        // trackType == 1 => video；跳过静帧封面图轨（V_MJPEG/V_PNG/V_BMP 等）避免遮蔽主视频轨
        val isStillImageCover = codecId?.uppercase() in STILL_IMAGE_VIDEO_CODECS
        if (trackType != 1L || isStillImageCover) return null

        var isHi10P = false
        var isAv1 = false
        var isVp9 = false
        var isVc1OrReal = false
        when {
            codecId == "V_MPEG4/ISO/AVC" && codecPrivateLen >= 4 && codecPrivateStart >= 0 &&
                (buf[codecPrivateStart].toInt() and 0xFF) == 1 -> {
                // AVCDecoderConfigurationRecord: byte[0]=1, byte[1]=AVCProfileIndication (110 = High 10)
                val profileIdc = buf[codecPrivateStart + 1].toInt() and 0xFF
                if (profileIdc == 110 || profileIdc == 122 || profileIdc == 244) {
                    isHi10P = true
                }
            }
            codecId == "V_AV1" -> isAv1 = true
            codecId == "V_VP9" -> isVp9 = true
            codecId?.startsWith("V_REAL/") == true -> isVc1OrReal = true
            codecId == "V_MS/VFW/FOURCC" && codecPrivateLen >= 20 && codecPrivateStart >= 0 -> {
                // BITMAPINFOHEADER biCompression at offset 16..19
                val fourcc = String(buf, codecPrivateStart + 16, 4, StandardCharsets.US_ASCII).uppercase()
                if (fourcc == "WVC1" || fourcc == "WMV3" || fourcc == "WMV2" || fourcc == "WMV1" || fourcc.startsWith("RV")) {
                    isVc1OrReal = true
                }
            }
        }
        return MatroskaTracksInfo(
            videoCodec = codecId,
            isHi10P = isHi10P,
            dvProfile = trackDvProfile,
            isAv1 = isAv1,
            isVp9 = isVp9,
            isVc1OrReal = isVc1OrReal,
        )
    }

    private fun inspectMatroskaChapters(reader: ByteSourceCursor, chapOff: Long): MatroskaChaptersInfo {
        val hdr = reader.readElementHeader(chapOff) ?: return MatroskaChaptersInfo()
        if (hdr.id != ID_CHAPTERS || hdr.dataSize !in 1..MAX_SECTION_READ_BYTES) return MatroskaChaptersInfo()
        val buf = reader.readBytes(hdr.dataOffset, hdr.dataSize.toInt()) ?: return MatroskaChaptersInfo()

        var hasOrderedChapters = false
        var hasSegmentLinking = false
        val chapters = mutableListOf<ChapterInfo>()
        parseEbmlChildren(buf, 0, buf.size) { id, start, len ->
            if (id != ID_EDITION_ENTRY) return@parseEbmlChildren
            parseEbmlChildren(buf, start, start + len) { subId, subStart, subLen ->
                when (subId) {
                    ID_EDITION_FLAG_ORDERED -> {
                        if (readBigEndianUint(buf, subStart, subLen) == 1L) {
                            hasOrderedChapters = true
                        }
                    }
                    ID_CHAPTER_ATOM -> {
                        var timeStartNs = 0L
                        var title: String? = null
                        parseEbmlChildren(buf, subStart, subStart + subLen) { aId, aStart, aLen ->
                            when (aId) {
                                ID_CHAPTER_TIME_START -> timeStartNs = readBigEndianUint(buf, aStart, aLen)
                                ID_CHAPTER_SEGMENT_UID -> if (aLen > 0) hasSegmentLinking = true
                                ID_CHAPTER_DISPLAY -> {
                                    parseEbmlChildren(buf, aStart, aStart + aLen) { dId, dStart, dLen ->
                                        if (dId == ID_CHAP_STRING && title == null && dLen > 0) {
                                            title = String(buf, dStart, dLen, StandardCharsets.UTF_8).trim('\u0000')
                                        }
                                    }
                                }
                            }
                        }
                        chapters += ChapterInfo(
                            index = chapters.size,
                            title = title?.takeIf { it.isNotBlank() } ?: "Chapter ${chapters.size + 1}",
                            timeMs = timeStartNs / 1_000_000L,
                        )
                    }
                }
            }
        }
        return MatroskaChaptersInfo(
            hasOrderedChapters = hasOrderedChapters,
            hasSegmentLinking = hasSegmentLinking,
            chapters = chapters,
        )
    }

    // ==================== MP4 / MOV ISO BMFF ====================

    private val STILL_IMAGE_VIDEO_CODECS = setOf("V_MJPEG", "V_PNG", "V_BMP", "V_GIF", "V_TIFF", "V_WEBP")

    /** 与 Media3 1.11.2 `MatroskaExtractor.isCodecSupported()` 对齐的 17 项 MKV 音频 CodecID 白名单。 */
    private val MATROSKA_SUPPORTED_AUDIO_CODECS = setOf(
        "A_AAC",
        "A_AC3",
        "A_ALAC",
        "A_DTS",
        "A_DTS/EXPRESS",
        "A_DTS/LOSSLESS",
        "A_EAC3",
        "A_FLAC",
        "A_MPEG/L2",
        "A_MPEG/L3",
        "A_MS/ACM",
        "A_OPUS",
        "A_PCM/FLOAT/IEEE",
        "A_PCM/INT/BIG",
        "A_PCM/INT/LIT",
        "A_TRUEHD",
        "A_VORBIS",
    )

    private fun isMp4TopLevelBox(buf: ByteArray, typeOffset: Int): Boolean {
        val t = String(buf, typeOffset, 4, StandardCharsets.US_ASCII)
        return t == "ftyp" || t == "moov" || t == "wide" || t == "free" || t == "mdat" || t == "skip"
    }

    private fun findMp4MoovBox(source: MediaByteSource, fileLen: Long): Pair<Long, Long>? {
        val header = ByteArray(16)
        var pos = 0L
        var boxes = 0
        while (pos + 8 <= fileLen && boxes < MAX_MOOV_WALK_BOXES) {
            boxes++
            val read = source.readFullyAt(pos, header, 0, 16)
            if (read < 8) break
            var boxSize = u32be(header, 0)
            val boxType = String(header, 4, 4, StandardCharsets.US_ASCII)
            var hdrLen = 8L
            if (boxSize == 1L) {
                if (read < 16) break
                boxSize = u64be(header, 8)
                hdrLen = 16L
            } else if (boxSize == 0L) {
                boxSize = fileLen - pos
            }
            if (boxSize < hdrLen || boxSize > fileLen - pos) break
            if (boxType == "moov") {
                val dataSize = boxSize - hdrLen
                return if (dataSize > 0L) (pos + hdrLen) to dataSize else null
            }
            pos += boxSize
        }
        return null
    }

    private fun probeMp4(source: MediaByteSource): ContainerProbeResult {
        val fileLen = source.length
        val (moovDataOffset, moovDataSize) = findMp4MoovBox(source, fileLen)
            ?: return ContainerProbeResult(containerKind = ProbedContainerKind.MP4)

        var videoCodec: String? = null
        var isHi10P = false
        var dvProfile: Int? = null
        var isAv1 = false
        var isVp9 = false
        var isVc1 = false
        var chapters: List<ChapterInfo> = emptyList()
        var udtaBudget = Mp4ChapterProbe.MAX_TOTAL_READ_BYTES
        var udtaCount = 0
        val maxUdtaBoxes = 4

        // Walk moov -> trak -> mdia -> minf -> stbl -> stsd & udta -> chpl without loading whole sample tables!
        fun walkContainers(start: Long, end: Long, depth: Int) {
            if (depth > 6 || start >= end) return
            var cursor = start
            var count = 0
            val boxHdr = ByteArray(16)
            while (cursor + 8 <= end && count < MAX_MOOV_WALK_BOXES) {
                count++
                val r = source.readFullyAt(cursor, boxHdr, 0, 16)
                if (r < 8) break
                var sz = u32be(boxHdr, 0)
                val type = String(boxHdr, 4, 4, StandardCharsets.US_ASCII)
                var hLen = 8L
                if (sz == 1L) {
                    if (r < 16) break
                    sz = u64be(boxHdr, 8)
                    hLen = 16L
                } else if (sz == 0L) {
                    sz = end - cursor
                }
                if (sz < hLen || sz > end - cursor) break
                val childStart = cursor + hLen
                val childEnd = cursor + sz
                when (type) {
                    "trak", "mdia", "minf", "stbl" -> walkContainers(childStart, childEnd, depth + 1)
                    "udta" -> {
                        if (chapters.isEmpty() && udtaCount < maxUdtaBoxes && udtaBudget > 0) {
                            udtaCount++
                            val boxBudget = udtaBudget
                            val visitedBytes = sz.coerceAtMost(boxBudget.toLong()).toInt()
                            chapters = Mp4ChapterProbe.parseUdtaChapters(
                                source = source,
                                udtaStart = childStart,
                                udtaEnd = childEnd,
                                maxTotalBytesBudget = boxBudget,
                            )
                            udtaBudget = (udtaBudget - visitedBytes).coerceAtLeast(0)
                        }
                    }
                    "stsd" -> {
                        val stsdLen = (childEnd - childStart).coerceAtMost(64 * 1024L).toInt()
                        if (stsdLen >= 16) {
                            val buf = ByteArray(stsdLen)
                            val got = source.readFullyAt(childStart, buf, 0, stsdLen)
                            parseMp4Stsd(buf, got) { codec, hi10, dv, av1, vp9, vc1 ->
                                if (videoCodec == null && codec != null) videoCodec = codec
                                if (hi10) isHi10P = true
                                if (dv != null) dvProfile = dv
                                if (av1) isAv1 = true
                                if (vp9) isVp9 = true
                                if (vc1) isVc1 = true
                            }
                        }
                    }
                }
                cursor = childEnd
            }
        }

        walkContainers(moovDataOffset, (moovDataOffset + moovDataSize).coerceAtMost(fileLen), 0)

        return ContainerProbeResult(
            containerKind = ProbedContainerKind.MP4,
            videoCodec = videoCodec,
            isHi10P = isHi10P,
            dolbyVisionProfile = dvProfile,
            isAv1 = isAv1,
            isVp9 = isVp9,
            isVc1OrRealVideo = isVc1,
            chapters = chapters,
        )
    }

    private fun parseMp4Stsd(
        buf: ByteArray,
        len: Int,
        onFound: (codec: String?, hi10p: Boolean, dvProfile: Int?, av1: Boolean, vp9: Boolean, vc1: Boolean) -> Unit,
    ) {
        if (len < 16) return
        // FullBox: 4B version+flags, 4B entry_count
        val entryCount = u32be(buf, 4).coerceAtMost(16L).toInt()
        var pos = 8
        repeat(entryCount) {
            if (pos + 8 > len) return
            val entrySize = u32be(buf, pos).toInt()
            if (entrySize < 16 || pos + entrySize > len) return
            val entryType = String(buf, pos + 4, 4, StandardCharsets.US_ASCII)
            val isVideoEntry = entryType in setOf(
                "avc1", "avc3", "hvc1", "hev1", "dvh1", "dvhe", "dav1", "av01", "vp09", "vc-1", "mp4v",
            )
            if (isVideoEntry) {
                var hi10 = false
                var dv: Int? = null
                // VisualSampleEntry fixed header is 86 bytes (8B box + 78B fields)
                var childPos = pos + 86
                val entryEnd = pos + entrySize
                while (childPos + 8 <= entryEnd) {
                    val cSize = u32be(buf, childPos).toInt()
                    if (cSize < 8 || childPos + cSize > entryEnd) break
                    val cType = String(buf, childPos + 4, 4, StandardCharsets.US_ASCII)
                    when (cType) {
                        "dvcC", "dvvC" -> {
                            if (cSize >= 12) {
                                // byte 8..9 = version, byte 10 bits [7..1] = dv_profile
                                dv = (buf[childPos + 10].toInt() and 0xFF) ushr 1
                            }
                        }
                        "avcC" -> {
                            if (cSize >= 10) {
                                val profileIdc = buf[childPos + 9].toInt() and 0xFF
                                if (profileIdc == 110 || profileIdc == 122 || profileIdc == 244) {
                                    hi10 = true
                                }
                            }
                        }
                    }
                    childPos += cSize
                }
                onFound(
                    entryType,
                    hi10,
                    dv,
                    entryType == "av01" || entryType == "dav1",
                    entryType == "vp09",
                    entryType == "vc-1",
                )
            }
            pos += entrySize
        }
    }

    // ==================== EBML Low-level Helpers ====================

    private data class EbmlElementHeader(
        val id: Long,
        val dataOffset: Long,
        val dataSize: Long, // -1 if unknown size
    )

    private class ByteSourceCursor(
        private val source: MediaByteSource,
        private val fileLen: Long,
    ) {
        private val tmp = ByteArray(16)

        fun readElementHeader(offset: Long): EbmlElementHeader? {
            if (offset < 0 || offset >= fileLen) return null
            val avail = source.readFullyAt(offset, tmp, 0, 16)
            if (avail < 2) return null
            val (id, idLen) = readEbmlId(tmp, 0, avail) ?: return null
            if (idLen >= avail) return null
            val (size, szLen) = readEbmlSize(tmp, idLen, avail) ?: return null
            return EbmlElementHeader(id = id, dataOffset = offset + idLen + szLen, dataSize = size)
        }

        fun readBytes(offset: Long, size: Int): ByteArray? {
            if (size <= 0 || offset < 0 || offset + size > fileLen) return null
            val out = ByteArray(size)
            val got = source.readFullyAt(offset, out, 0, size)
            return if (got == size) out else null
        }
    }

    internal fun parseEbmlChildren(
        buf: ByteArray,
        start: Int,
        end: Int,
        visitor: (id: Long, dataStart: Int, dataLen: Int) -> Unit,
    ) {
        var pos = start
        while (pos < end) {
            val idRes = readEbmlId(buf, pos, end) ?: break
            pos += idRes.second
            if (pos >= end) break
            val szRes = readEbmlSize(buf, pos, end) ?: break
            pos += szRes.second
            val dataSize = szRes.first
            if (dataSize < 0 || pos + dataSize > end) break
            val len = dataSize.toInt()
            visitor(idRes.first, pos, len)
            pos += len
        }
    }

    internal fun readEbmlId(buf: ByteArray, pos: Int, end: Int): Pair<Long, Int>? {
        if (pos >= end) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 4 && (first and mask) == 0) {
            mask = mask ushr 1
            length++
        }
        if (length > 4 || pos + length > end) return null
        var value = first.toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (buf[pos + i].toInt() and 0xFF).toLong()
        }
        return value to length
    }

    internal fun readEbmlSize(buf: ByteArray, pos: Int, end: Int): Pair<Long, Int>? {
        if (pos >= end) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 8 && (first and mask) == 0) {
            mask = mask ushr 1
            length++
        }
        if (length > 8 || pos + length > end) return null
        var value = (first and (mask - 1)).toLong()
        var allOnes = value == (mask - 1).toLong()
        for (i in 1 until length) {
            val b = buf[pos + i].toInt() and 0xFF
            if (b != 0xFF) allOnes = false
            value = (value shl 8) or b.toLong()
        }
        return (if (allOnes) -1L else value) to length
    }

    internal fun readBigEndianUint(buf: ByteArray, pos: Int, len: Int): Long {
        var v = 0L
        val clamped = len.coerceAtMost(8)
        for (i in 0 until clamped) {
            v = (v shl 8) or (buf[pos + i].toInt() and 0xFF).toLong()
        }
        return v
    }

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun u64be(b: ByteArray, off: Int): Long =
        (u32be(b, off) shl 32) or u32be(b, off + 4)

    private fun MediaByteSource.readFullyAt(offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = readAt(offset + total, dst, dstOffset + total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }
}
