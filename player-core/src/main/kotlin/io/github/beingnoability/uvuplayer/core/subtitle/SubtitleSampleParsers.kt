package io.github.beingnoability.uvuplayer.core.subtitle

import android.content.Context
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
import io.github.beingnoability.uvuplayer.core.nativebridge.AssStyleOverrideSpec
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import java.io.File
import java.nio.charset.StandardCharsets

internal data class ParsedMatroskaAssSample(
    val startMs: Long,
    val durationMs: Long,
    val chunkBytes: ByteArray,
)

internal data class ParsedMatroskaSrtSample(
    val durationMs: Long,
    val cueText: String,
)

internal data class ExternalSubtitleTrackEntry(
    val trackId: Int,
    val source: ExternalSubtitleSource,
    val ext: String,
    val displayTitle: String = source.displayName,
    val vobsubTrackIndex: Int? = null,
    val vobsubLang: String? = null,
)

internal data class PreparedLibAssScript(
    val scriptUtf8: ByteArray,
    val isPlainText: Boolean,
    val fontConfigPath: String?,
)

internal sealed interface PreparedExternalSubtitlePayload {
    data class Sup(val byteSource: MediaByteSource) : PreparedExternalSubtitlePayload
    data class Vobsub(
        val idxText: String,
        val subSource: MediaByteSource,
        val trackIndex: Int?,
    ) : PreparedExternalSubtitlePayload
    data class LibAss(val script: PreparedLibAssScript) : PreparedExternalSubtitlePayload
}

internal data class EncodedEmbeddedAssChunk(
    val chunkBytes: ByteArray,
    val startMs: Long,
    val durationMs: Long,
)

/** 动态裁剪窗口：大额正字幕偏移下防止未展示字幕被 `ass_configure_prune` 提前裁切。 */
internal fun computeAssPruneDelayMs(subtitleDelayMs: Long): Long =
    maxOf(60_000L, maxOf(0L, subtitleDelayMs) + 15_000L)

/** 将 `mpv` 语义 `sub-pos` (`100`=贴底, `0`=贴顶) 反转映射为 `libass` `ass_set_line_position` (`0`=贴底, `100`=贴顶)。 */
internal fun subPosToLibAssLinePosition(subPos: Int): Double =
    (100.0 - subPos.coerceIn(0, 100)).coerceIn(0.0, 100.0)

/** 解析 MP4 `tx3g` 原始样本（2 字节大端长度前缀 + UTF-8/UTF-16BE 正文，空样本返回 null）。 */
internal fun parseTx3gSample(data: ByteArray, length: Int): String? {
    if (length < 2 || data.size < 2) return null
    val textLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
    if (textLen <= 0) return null
    val available = minOf(textLen, length - 2, data.size - 2)
    if (available <= 0) return null
    val payload = data.copyOfRange(2, 2 + available)
    val decoded = SrtToAssConverter.decodeTextBytes(payload)
        .trimEnd('\u0000', '\r', '\n')
        .trim()
    return decoded.takeIf { it.isNotEmpty() }
}

internal fun resolveSourceExtension(source: ExternalSubtitleSource): String =
    SubtitleFormatSniffer.normalizeSafeExtension(source.formatExtension, requireKnownSubtitle = true)
        ?: SubtitleFormatSniffer.extractKnownSubtitleExtension(source.localPath)
        ?: SubtitleFormatSniffer.extractKnownSubtitleExtension(source.displayName)
        ?: source.localPath?.substringAfterLast('.', "")?.lowercase().orEmpty().ifEmpty {
            source.displayName.substringAfterLast('.', "").lowercase()
        }

/**
 * 解析 Media3 `MatroskaExtractor` 在 `FLAG_EMIT_RAW_SUBTITLE_DATA` 下输出的 SSA/ASS 样本：
 * 格式为 `"Dialogue: <H:MM:SS.cc>,<H:MM:SS.cc>,<ReadOrder>,<Layer>,<Style>,..."`（或无 Dialogue 前缀的纯 Matroska chunk）。
 * 剥离前两段时间戳后将 `<ReadOrder>,...` 送入 `ass_process_chunk(track, chunk, startMs, durationMs)`。
 */
internal fun parseMatroskaAssSample(rawBytes: ByteArray, fallbackStartMs: Long): ParsedMatroskaAssSample? {
    if (rawBytes.isEmpty()) return null
    val text = String(rawBytes, StandardCharsets.UTF_8).trimEnd('\u0000', '\r', '\n')
    if (text.isEmpty()) return null

    val prefix = "Dialogue:"
    if (!text.startsWith(prefix, ignoreCase = true)) {
        return ParsedMatroskaAssSample(
            startMs = fallbackStartMs.coerceAtLeast(0L),
            durationMs = 3_000L,
            chunkBytes = text.toByteArray(StandardCharsets.UTF_8),
        )
    }
    val afterPrefix = text.substring(prefix.length).trimStart()
    val c1 = afterPrefix.indexOf(',')
    if (c1 <= 0) return null
    val c2 = afterPrefix.indexOf(',', c1 + 1)
    if (c2 <= c1) return null

    val startStr = afterPrefix.substring(0, c1).trim()
    val endStr = afterPrefix.substring(c1 + 1, c2).trim()
    val startMs = parseAssTimestampMs(startStr) ?: fallbackStartMs.coerceAtLeast(0L)
    val endMs = parseAssTimestampMs(endStr) ?: (startMs + 3_000L)
    val durationMs = (endMs - startMs).coerceAtLeast(1L)
    val chunk = afterPrefix.substring(c2 + 1)
    if (chunk.isEmpty()) return null

    return ParsedMatroskaAssSample(
        startMs = startMs,
        durationMs = durationMs,
        chunkBytes = chunk.toByteArray(StandardCharsets.UTF_8),
    )
}

internal fun parseAssTimestampMs(ts: String): Long? {
    val parts = ts.split(':')
    if (parts.size != 3) return null
    val h = parts[0].trim().toLongOrNull() ?: return null
    val m = parts[1].trim().toLongOrNull() ?: return null
    val secParts = parts[2].trim().split('.', ',')
    val s = secParts[0].toLongOrNull() ?: return null
    val frac = secParts.getOrNull(1).orEmpty()
    val ms = when (frac.length) {
        0 -> 0L
        1 -> (frac.toLongOrNull() ?: 0L) * 100L
        2 -> (frac.toLongOrNull() ?: 0L) * 10L
        else -> frac.take(3).toLongOrNull() ?: 0L
    }
    return ((h * 3600L + m * 60L + s) * 1000L) + ms
}

/**
 * 解析 Media3 `MatroskaExtractor` 在 `FLAG_EMIT_RAW_SUBTITLE_DATA` 下输出的 SRT/VTT 样本：
 * Media3 会将单条 `S_TEXT/UTF8` 包装为标准 SRT 块（序号行 + `00:00:00,000 --> 00:00:01,500` + 正文），
 * 此处剥离序号与时间轴头并提取精准持续时长；若已是纯正文则保留并给默认时长。
 */
internal fun parseMatroskaSrtSample(rawText: String): ParsedMatroskaSrtSample? {
    val cleaned = rawText.trim('\uFEFF', '\u0000', '\r', '\n')
    if (cleaned.isEmpty()) return null
    val lines = cleaned.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val arrowIdx = lines.indexOfFirst { "-->" in it }
    if (arrowIdx >= 0) {
        val timeLine = lines[arrowIdx]
        val arrowPos = timeLine.indexOf("-->")
        val startStr = timeLine.substring(0, arrowPos).trim()
        val endToken = timeLine.substring(arrowPos + 3).trim().substringBefore(' ').substringBefore('\t')
        val startMs = parseSrtOrVttTimestampMs(startStr)
        val endMs = parseSrtOrVttTimestampMs(endToken)
        val durationMs = if (startMs != null && endMs != null && endMs > startMs) {
            (endMs - startMs).coerceIn(100L, 60_000L)
        } else {
            4_000L
        }
        val body = lines.drop(arrowIdx + 1).joinToString("\n").trim()
        if (body.isEmpty()) return null
        return ParsedMatroskaSrtSample(durationMs = durationMs, cueText = body)
    }
    return ParsedMatroskaSrtSample(durationMs = 4_000L, cueText = cleaned)
}

private fun parseSrtOrVttTimestampMs(ts: String): Long? {
    val parts = ts.trim().split(':')
    return when (parts.size) {
        3 -> parseAssTimestampMs(ts)
        2 -> {
            val m = parts[0].trim().toLongOrNull() ?: return null
            val secParts = parts[1].trim().split('.', ',')
            val s = secParts[0].toLongOrNull() ?: return null
            val frac = secParts.getOrNull(1).orEmpty()
            val ms = when (frac.length) {
                0 -> 0L
                1 -> (frac.toLongOrNull() ?: 0L) * 100L
                2 -> (frac.toLongOrNull() ?: 0L) * 10L
                else -> frac.take(3).toLongOrNull() ?: 0L
            }
            ((m * 60L + s) * 1000L) + ms
        }
        else -> null
    }
}

internal fun parseColorHexToArgb(raw: String, defaultArgb: Int): Int {
    val clean = raw.trim().removePrefix("#")
    return when (clean.length) {
        6 -> (0xFF shl 24) or (clean.toIntOrNull(16) ?: (defaultArgb and 0xFFFFFF))
        8 -> clean.toLongOrNull(16)?.toInt() ?: defaultArgb
        else -> defaultArgb
    }
}

internal fun openByteSource(localPath: String?, factory: (() -> MediaByteSource)?): MediaByteSource? {
    if (factory != null) {
        return runCatching { factory() }.getOrNull()
    }
    val f = localPath?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
    return runCatching { LocalFileByteSource(f) }.getOrNull()
}

internal fun readSmallFileBytes(
    localPath: String?,
    factory: (() -> MediaByteSource)?,
    maxBytes: Int,
): ByteArray? {
    if (localPath != null) {
        val f = File(localPath)
        if (f.isFile && f.canRead() && f.length() in 1L..maxBytes.toLong()) {
            return runCatching { f.readBytes() }.getOrNull()
        }
    }
    val bs = factory?.let { runCatching { it() }.getOrNull() } ?: return null
    return bs.use { source ->
        val len = source.length
        if (len !in 1L..maxBytes.toLong()) return@use null
        val out = ByteArray(len.toInt())
        var off = 0
        while (off < out.size) {
            val r = source.readAt(off.toLong(), out, off, out.size - off)
            if (r <= 0) break
            off += r
        }
        if (off > 0) out.copyOf(off) else null
    }
}

internal fun extraFontDirsFor(config: SubtitleStyleConfig): List<File> =
    config.fontDir?.takeIf { it.isNotBlank() }?.let { listOf(File(it)) } ?: emptyList()

internal fun prewarmFontConfigPath(context: Context, config: SubtitleStyleConfig): String? =
    runCatching { UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(config)).absolutePath }.getOrNull()

internal fun buildExternalSubtitleTrackEntries(
    source: ExternalSubtitleSource,
    ext: String,
    allocateTrackId: () -> Int,
): List<ExternalSubtitleTrackEntry> {
    if (ext != "idx") {
        return listOf(ExternalSubtitleTrackEntry(allocateTrackId(), source, ext))
    }
    val idxBytes = readSmallFileBytes(source.localPath, source.byteSourceFactory, maxBytes = 4 * 1024 * 1024)
    val parsedTracks = idxBytes?.let { raw ->
        VobsubSubtitleRenderer.parseIdx(
            SrtToAssConverter.decodeTextBytes(raw, languageHint = source.displayName),
        ).tracks.filter { it.cues.isNotEmpty() }
    }.orEmpty()
    if (parsedTracks.size > 1) {
        return parsedTracks.map { t ->
            val langSuffix = t.lang?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            ExternalSubtitleTrackEntry(
                trackId = allocateTrackId(),
                source = source,
                ext = ext,
                displayTitle = "${source.displayName} (#${t.index}$langSuffix)",
                vobsubTrackIndex = t.index,
                vobsubLang = t.lang,
            )
        }
    }
    val single = parsedTracks.firstOrNull()
    return listOf(
        ExternalSubtitleTrackEntry(
            trackId = allocateTrackId(),
            source = source,
            ext = ext,
            displayTitle = source.displayName,
            vobsubTrackIndex = single?.index,
            vobsubLang = single?.lang,
        ),
    )
}

internal fun prepareSecondarySubtitleScript(
    source: ExternalSubtitleSource,
    currentStyle: SubtitleStyleConfig,
    context: Context,
    isStillCurrent: () -> Boolean,
): PreparedLibAssScript? {
    val ext = resolveSourceExtension(source)
    if (ext !in setOf("srt", "vtt", "ass", "ssa")) return null
    val raw = readSmallFileBytes(source.localPath, source.byteSourceFactory, maxBytes = 16 * 1024 * 1024)
        ?: return null
    if (!isStillCurrent()) return null
    val decoded = SrtToAssConverter.decodeTextBytes(raw, languageHint = source.displayName)
    val isPlainText = ext == "srt" || ext == "vtt"
    val scriptUtf8 = if (isPlainText) {
        val secStyle = currentStyle.copy(scale = (currentStyle.scale * currentStyle.secondaryScale).coerceIn(0.4f, 2.5f))
        SrtToAssConverter.convertFullScript(decoded, secStyle).toByteArray(StandardCharsets.UTF_8)
    } else {
        decoded.toByteArray(StandardCharsets.UTF_8)
    }
    return PreparedLibAssScript(
        scriptUtf8 = scriptUtf8,
        isPlainText = isPlainText,
        fontConfigPath = prewarmFontConfigPath(context, currentStyle),
    )
}

internal fun prepareExternalSubtitlePayload(
    entry: ExternalSubtitleTrackEntry,
    styleConfig: SubtitleStyleConfig,
    context: Context,
    isStillCurrent: () -> Boolean,
): PreparedExternalSubtitlePayload? {
    if (!isStillCurrent()) return null
    val src = entry.source
    return when (entry.ext) {
        "sup" -> openByteSource(src.localPath, src.byteSourceFactory)?.let { PreparedExternalSubtitlePayload.Sup(it) }
        "idx" -> {
            val idxBytes = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 4 * 1024 * 1024)
                ?: return null
            if (!isStillCurrent()) return null
            val subPath = src.companionLocalPath ?: src.localPath?.let { p ->
                p.substringBeforeLast('.') + ".sub"
            }?.takeIf { File(it).isFile }
            val subSource = openByteSource(subPath, src.companionByteSourceFactory) ?: return null
            val idxText = SrtToAssConverter.decodeTextBytes(idxBytes, languageHint = src.displayName)
            PreparedExternalSubtitlePayload.Vobsub(idxText, subSource, entry.vobsubTrackIndex)
        }
        "ass", "ssa" -> {
            val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 32 * 1024 * 1024)
                ?: return null
            if (!isStillCurrent()) return null
            val utf8 = SrtToAssConverter.decodeTextBytes(raw, languageHint = src.displayName)
                .toByteArray(StandardCharsets.UTF_8)
            PreparedExternalSubtitlePayload.LibAss(
                PreparedLibAssScript(utf8, isPlainText = false, fontConfigPath = prewarmFontConfigPath(context, styleConfig)),
            )
        }
        "srt", "vtt" -> {
            val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 16 * 1024 * 1024)
                ?: return null
            if (!isStillCurrent()) return null
            val text = SrtToAssConverter.decodeTextBytes(raw, languageHint = src.displayName)
            val assScript = SrtToAssConverter.convertFullScript(text, styleConfig).toByteArray(StandardCharsets.UTF_8)
            PreparedExternalSubtitlePayload.LibAss(
                PreparedLibAssScript(assScript, isPlainText = true, fontConfigPath = prewarmFontConfigPath(context, styleConfig)),
            )
        }
        else -> null
    }
}

internal fun resolveEmbeddedAssCodecPrivate(
    lowerMime: String,
    initData: List<ByteArray>,
    styleConfig: SubtitleStyleConfig,
): Pair<ByteArray, Boolean> {
    val plainText = lowerMime != "text/x-ssa" && lowerMime != "text/x-ass"
    val headerBytes = if (plainText) {
        SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
    } else {
        // MatroskaExtractor 将真实 MKV CodecPrivate 放在 initializationData[1]（[0] 是格式行）
        initData.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: initData.getOrNull(0)
            ?: SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
    }
    return headerBytes to plainText
}

internal fun encodeEmbeddedTextSampleToAssChunk(
    lowerMime: String,
    ptsMs: Long,
    data: ByteArray,
    length: Int,
): EncodedEmbeddedAssChunk? = when (lowerMime) {
    "text/x-ssa", "text/x-ass" -> {
        val slice = if (length == data.size) data else data.copyOf(length)
        val parsed = parseMatroskaAssSample(slice, ptsMs) ?: return null
        EncodedEmbeddedAssChunk(parsed.chunkBytes, parsed.startMs, parsed.durationMs)
    }
    "application/x-subrip", "text/vtt" -> {
        val raw = String(data, 0, length, StandardCharsets.UTF_8).trimEnd('\u0000')
        val parsed = parseMatroskaSrtSample(raw) ?: return null
        val assText = SrtToAssConverter.convertCueTextToAss(parsed.cueText)
        if (assText.isEmpty()) return null
        // 确定性 ReadOrder：配合 ass_set_check_readorder(1) 避免短距离回拖重复堆叠同一字幕行
        val clampedPts = ptsMs.coerceAtLeast(0L)
        val ro = (((clampedPts * 31L) xor assText.hashCode().toLong()).toInt() and 0x7FFFFFFF)
        val chunk = "$ro,0,Default,,0,0,0,,$assText".toByteArray(StandardCharsets.UTF_8)
        EncodedEmbeddedAssChunk(chunk, clampedPts, parsed.durationMs)
    }
    "application/x-quicktime-tx3g" -> {
        val text = parseTx3gSample(data, length) ?: return null
        val assText = SrtToAssConverter.convertCueTextToAss(text)
        if (assText.isEmpty()) return null
        val clampedPts = ptsMs.coerceAtLeast(0L)
        val ro = (((clampedPts * 31L) xor assText.hashCode().toLong()).toInt() and 0x7FFFFFFF)
        val chunk = "$ro,0,Default,,0,0,0,,$assText".toByteArray(StandardCharsets.UTF_8)
        EncodedEmbeddedAssChunk(chunk, clampedPts, 4_000L)
    }
    else -> null
}

/** 无锁 libass 样式覆盖构造与下发工具（调用方须在持有 `SubtitleEngine` 锁期间传入有效 handle）。 */
internal object SubtitleStyleApplier {

    val LIBASS_EMBEDDED_MIMES = setOf(
        "text/x-ssa",
        "text/x-ass",
        "application/x-subrip",
        "text/vtt",
        "application/x-quicktime-tx3g",
    )

    fun applyPrimary(handle: Long, config: SubtitleStyleConfig, isConvertedPlainText: Boolean) {
        val rawMode = when (config.styleOverride.lowercase()) {
            "force" -> UvuLibAssBridge.OVERRIDE_MODE_FORCE
            "scale" -> UvuLibAssBridge.OVERRIDE_MODE_SCALE
            else -> UvuLibAssBridge.OVERRIDE_MODE_NO
        }
        // 纯文本 SRT/VTT/tx3g 转换轨始终以 FORCE 模式响应用户的实时字号/颜色/底框/描边/粗体/字体滑块
        val mode = if (isConvertedPlainText) UvuLibAssBridge.OVERRIDE_MODE_FORCE else rawMode
        UvuLibAssBridge.setStyleOverride(
            handle = handle,
            style = buildStyleSpec(
                config = config,
                mode = mode,
                fontScale = config.scale.toDouble().coerceIn(0.4, 2.5),
                position = config.position,
            ),
        )
    }

    fun applySecondary(handle: Long, config: SubtitleStyleConfig) {
        UvuLibAssBridge.setSecondaryStyleOverride(
            handle = handle,
            style = buildStyleSpec(
                config = config,
                mode = UvuLibAssBridge.OVERRIDE_MODE_FORCE,
                fontScale = (config.scale * config.secondaryScale).toDouble().coerceIn(0.35, 2.5),
                position = config.secondaryPosition,
            ),
        )
    }

    private fun buildStyleSpec(
        config: SubtitleStyleConfig,
        mode: Int,
        fontScale: Double,
        position: Int,
    ): AssStyleOverrideSpec {
        val primaryArgb = parseColorHexToArgb(config.color, defaultArgb = 0xFFFFFFFF.toInt())
        val useBox = config.backgroundBox
        // ASS v4+ BorderStyle=3 使用 OutlineColour 作为底框背景（绝不可遗留 0xFF000000 纯黑实心条）
        val outlineColorArgb = if (useBox) 0x99000000.toInt() else 0xFF000000.toInt()
        val backColorArgb = 0x99000000.toInt()
        val outlineVal = if (useBox) 3.5 else config.borderSize.toDouble().coerceIn(0.0, 6.0)
        val shadowVal = if (useBox) 0.0 else 0.8
        val borderStyle = if (useBox) 3 else 1
        return AssStyleOverrideSpec(
            mode = mode,
            fontScale = fontScale,
            fontName = config.font.takeIf { it.isNotBlank() },
            fontSize = 20.0,
            primaryColorAssRgba = UvuLibAssBridge.argbToLibAssColor(primaryArgb),
            outlineColorAssRgba = UvuLibAssBridge.argbToLibAssColor(outlineColorArgb),
            backColorAssRgba = UvuLibAssBridge.argbToLibAssColor(backColorArgb),
            bold = config.bold,
            outline = outlineVal,
            shadow = shadowVal,
            borderStyle = borderStyle,
            marginV = 24,
            linePosition = subPosToLibAssLinePosition(position),
        )
    }
}
