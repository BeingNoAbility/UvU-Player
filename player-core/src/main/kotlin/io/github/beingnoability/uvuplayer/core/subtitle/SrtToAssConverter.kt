package io.github.beingnoability.uvuplayer.core.subtitle

import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * SRT / WebVTT → ASS 转换器（统一交给 `libass` 渲染，零双套文字排版引擎）：
 * - 编码自动识别：UTF-8 BOM / UTF-16LE / UTF-16BE / 严格 UTF-8 → GB18030 → Big5 → Shift_JIS → ISO-8859-1；
 * - 完整转义 `{`/`}` 并保留 `{\an1..9}` 定位标签；
 * - 转换 `<i>`/`<b>`/`<u>`/`<s>`/`<font color="#RRGGBB">`（严格将 RGB 转为 ASS **BGR `&HBBGGRR&`**）；
 * - 将用户 [SubtitleStyleConfig] 烘焙进 `[V4+ Styles] Default`。
 */
internal object SrtToAssConverter {

    private val ALIGN_TAG_REGEX = Regex("""\{\\an[1-9]\}""")
    private val FONT_COLOR_REGEX = Regex("""<font\b[^>]*\bcolor\s*=\s*["']?(#?[0-9a-fA-F]{6}|[a-zA-Z]+)["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val STRIP_UNKNOWN_HTML_REGEX = Regex("""</?(?:span|c(?:\.[^>\s]+)?|v(?:\s+[^>]*)?|lang(?:\s+[^>]*)?|ruby|rt|font)[^>]*>""", RegexOption.IGNORE_CASE)
    private val TIMESTAMP_LINE_REGEX = Regex(
        """^\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3}).*$""",
    )

    private val NAMED_COLORS_RGB = mapOf(
        "white" to "FFFFFF",
        "black" to "000000",
        "yellow" to "FFFF00",
        "red" to "FF0000",
        "green" to "00FF00",
        "blue" to "0000FF",
        "cyan" to "00FFFF",
        "magenta" to "FF00FF",
        "gray" to "808080",
        "grey" to "808080",
    )

    /** 自动解码外部文本字幕字节流（支持 UTF-8/UTF-16/GB18030/Big5/Shift_JIS）。 */
    fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // 1. BOM check
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }

        // 2. Strict UTF-8
        decodeStrictOrNull(bytes, StandardCharsets.UTF_8)?.let { return it }

        // 3. Fallback CJK encodings in priority order
        val fallbacks = listOf("GB18030", "Big5", "Shift_JIS")
        for (name in fallbacks) {
            val cs = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            decodeStrictOrNull(bytes, cs)?.let { return it }
        }
        return String(bytes, StandardCharsets.ISO_8859_1)
    }

    private fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** 将完整 SRT 或 WebVTT 文本转换为可交给 `ass_read_memory` 的 ASS 脚本文本。 */
    fun convertFullScript(
        rawText: String,
        style: SubtitleStyleConfig = SubtitleStyleConfig(),
    ): String {
        val header = buildAssHeader(style)
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("""\n{2,}"""))
        val out = StringBuilder(header.length + normalized.length + 256)
        out.append(header)

        for (rawBlock in blocks) {
            val lines = rawBlock.split('\n').map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val firstUpper = lines[0].trim().uppercase()
            if (firstUpper.startsWith("WEBVTT") || firstUpper.startsWith("NOTE") ||
                firstUpper.startsWith("STYLE") || firstUpper.startsWith("REGION")
            ) {
                continue
            }

            val tsIdx = lines.indexOfFirst { TIMESTAMP_LINE_REGEX.matches(it) }
            if (tsIdx < 0) continue
            val m = TIMESTAMP_LINE_REGEX.matchEntire(lines[tsIdx]) ?: continue
            val startMs = parseMatchTimeMs(m, 1)
            val endMs = parseMatchTimeMs(m, 5).coerceAtLeast(startMs + 10L)
            val textLines = lines.drop(tsIdx + 1)
            if (textLines.isEmpty()) continue

            val assText = convertCueTextToAss(textLines.joinToString("\n"))
            if (assText.isEmpty()) continue
            out.append("Dialogue: 0,")
                .append(formatAssTimestamp(startMs))
                .append(',')
                .append(formatAssTimestamp(endMs))
                .append(",Default,,0,0,0,,")
                .append(assText)
                .append('\n')
        }
        return out.toString()
    }

    /** 生成用于流式内封 SRT/VTT 轨道的 ASS `CodecPrivate` 头。 */
    fun buildAssHeader(style: SubtitleStyleConfig = SubtitleStyleConfig()): String {
        val fontName = style.font.takeIf { it.isNotBlank() } ?: "sans-serif"
        val baseFontSize = (56.0 * style.scale.coerceIn(0.4f, 2.5f)).toInt().coerceIn(22, 140)
        val primaryBgr = hexColorToAssStyleColor(style.color, defaultBgr = "&H00FFFFFF")
        val outline = (style.borderSize * 1.4f).coerceIn(0f, 8f)
        val boldVal = if (style.bold) -1 else 0
        return buildString {
            appendLine("[Script Info]")
            appendLine("ScriptType: v4.00+")
            appendLine("PlayResX: 1920")
            appendLine("PlayResY: 1080")
            appendLine("ScaledBorderAndShadow: yes")
            appendLine("WrapStyle: 0")
            appendLine()
            appendLine("[V4+ Styles]")
            appendLine("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding")
            appendLine(
                "Style: Default,$fontName,$baseFontSize,$primaryBgr,&H000000FF,&H00000000,&H64000000,$boldVal,0,0,0,100,100,0,0,1,${"%.1f".format(java.util.Locale.US, outline)},1.2,2,48,48,54,1",
            )
            appendLine()
            appendLine("[Events]")
            appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
        }
    }

    /** 将单条 SRT/VTT 字幕正文转为 ASS 文本（转义 `{}` 保留 `{\an1..9}`，RGB→BGR 颜色与粗斜体标签）。 */
    fun convertCueTextToAss(rawCueText: String): String {
        val cleaned = rawCueText.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (cleaned.isEmpty()) return ""

        // 1. Preserve valid {\an1..9} tags via placeholder before escaping arbitrary '{' / '}'
        val preservedTags = mutableListOf<String>()
        var text = ALIGN_TAG_REGEX.replace(cleaned) { m ->
            val idx = preservedTags.size
            preservedTags += m.value
            "\uE000$idx\uE001"
        }

        // Escape literal ASS override braces
        text = text.replace("{", "\\{").replace("}", "\\}")

        // 2. Convert HTML styling tags to ASS override tags (lambda form avoids Regex replacement backslash escaping)
        text = text
            .replace(Regex("""<i>""", RegexOption.IGNORE_CASE)) { "{\\i1}" }
            .replace(Regex("""</i>""", RegexOption.IGNORE_CASE)) { "{\\i0}" }
            .replace(Regex("""<b>""", RegexOption.IGNORE_CASE)) { "{\\b1}" }
            .replace(Regex("""</b>""", RegexOption.IGNORE_CASE)) { "{\\b0}" }
            .replace(Regex("""<u>""", RegexOption.IGNORE_CASE)) { "{\\u1}" }
            .replace(Regex("""</u>""", RegexOption.IGNORE_CASE)) { "{\\u0}" }
            .replace(Regex("""<s>""", RegexOption.IGNORE_CASE)) { "{\\s1}" }
            .replace(Regex("""</s>""", RegexOption.IGNORE_CASE)) { "{\\s0}" }
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)) { "\\N" }

        text = FONT_COLOR_REGEX.replace(text) { m ->
            val rawColor = m.groupValues[1].trim()
            val rgbHex = if (rawColor.startsWith("#")) {
                rawColor.removePrefix("#")
            } else {
                NAMED_COLORS_RGB[rawColor.lowercase()] ?: rawColor
            }
            val assBgr = rgbHexToAssInlineColor(rgbHex)
            if (assBgr != null) "{\\c$assBgr}" else ""
        }
        text = text.replace(Regex("""</font>""", RegexOption.IGNORE_CASE)) { "{\\c}" }
        text = STRIP_UNKNOWN_HTML_REGEX.replace(text, "")

        // 3. Restore {\anN} tags and convert newlines to \N
        for (i in preservedTags.indices) {
            text = text.replace("\uE000$i\uE001", preservedTags[i])
        }
        return text.replace("\n", "\\N")
    }

    /** 将 RGB 十六进制 `RRGGBB` 转为 ASS 内联颜色 `&HBBGGRR&`（注意 ASS 为 BGR 字节序！）。 */
    internal fun rgbHexToAssInlineColor(rgbHex: String): String? {
        val clean = rgbHex.trim().removePrefix("#")
        if (clean.length != 6 || !clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        val rr = clean.substring(0, 2).uppercase()
        val gg = clean.substring(2, 4).uppercase()
        val bb = clean.substring(4, 6).uppercase()
        return "&H$bb$gg$rr&"
    }

    /** 将 `#AARRGGBB` 或 `#RRGGBB` 转为 ASS Style 颜色 `&HAABBGGRR`（AA=00 不透明）。 */
    internal fun hexColorToAssStyleColor(hex: String, defaultBgr: String = "&H00FFFFFF"): String {
        val clean = hex.trim().removePrefix("#")
        return when (clean.length) {
            6 -> {
                val rr = clean.substring(0, 2).uppercase()
                val gg = clean.substring(2, 4).uppercase()
                val bb = clean.substring(4, 6).uppercase()
                "&H00$bb$gg$rr"
            }
            8 -> {
                val aVal = clean.substring(0, 2).toIntOrNull(16) ?: 255
                val invA = "%02X".format(255 - aVal)
                val rr = clean.substring(2, 4).uppercase()
                val gg = clean.substring(4, 6).uppercase()
                val bb = clean.substring(6, 8).uppercase()
                "&H$invA$bb$gg$rr"
            }
            else -> defaultBgr
        }
    }

    private fun parseMatchTimeMs(match: MatchResult, groupOffset: Int): Long {
        val hStr = match.groupValues[groupOffset]
        val mStr = match.groupValues[groupOffset + 1]
        val sStr = match.groupValues[groupOffset + 2]
        val msStr = match.groupValues[groupOffset + 3]
        val hours = if (hStr.isEmpty()) 0L else hStr.toLongOrNull() ?: 0L
        val mins = mStr.toLongOrNull() ?: 0L
        val secs = sStr.toLongOrNull() ?: 0L
        val ms = when (msStr.length) {
            1 -> (msStr.toLongOrNull() ?: 0L) * 100L
            2 -> (msStr.toLongOrNull() ?: 0L) * 10L
            else -> msStr.take(3).toLongOrNull() ?: 0L
        }
        return ((hours * 3600L + mins * 60L + secs) * 1000L) + ms
    }

    internal fun formatAssTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalCs = clamped / 10L
        val cs = totalCs % 100L
        val totalSec = totalCs / 100L
        val sec = totalSec % 60L
        val totalMin = totalSec / 60L
        val min = totalMin % 60L
        val hrs = totalMin / 60L
        return "%d:%02d:%02d.%02d".format(java.util.Locale.US, hrs, min, sec, cs)
    }
}
