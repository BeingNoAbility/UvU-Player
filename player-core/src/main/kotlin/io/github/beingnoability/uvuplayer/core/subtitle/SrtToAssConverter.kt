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

    /**
     * 自动解码外部文本字幕字节流：
     * 1. BOM (UTF-8 / UTF-16LE / UTF-16BE) → 2. 严格 UTF-8 →
     * 3. 跨候选集（GB18030 / Big5 / Shift_JIS / EUC-KR / Windows-1251 / Windows-1252）字符集可信度评分 + 文件名语言提示，
     * 彻底解决 GB18030 贪婪吞噬韩语/俄语/日语/繁体 Big5 字幕的问题。
     */
    fun decodeTextBytes(bytes: ByteArray, languageHint: String? = null): String {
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

        // 2. Strict UTF-8 (lossless & unambiguous for ASCII/UTF-8)
        decodeStrictOrNull(bytes, StandardCharsets.UTF_8)?.let { return it }

        // 3. Cross-charset plausibility scoring (sample first 16 KiB for fast, deterministic scoring)
        val sample = if (bytes.size > 16_384) bytes.copyOf(16_384) else bytes
        val hintCharset = inferPreferredCharsetFromHint(languageHint)
        val candidates = listOf(
            "GB18030",
            "Big5",
            "Shift_JIS",
            "EUC-KR",
            "Windows-1251",
            "Windows-1252",
        )
        var bestCharset: Charset? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (name in candidates) {
            val cs = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            val strictSample = decodeStrictOrNull(sample, cs)
            val decodedSample = strictSample ?: decodeLenient(sample, cs)
            val score = scoreDecodedSubtitleText(
                sampleBytes = sample,
                text = decodedSample,
                charsetName = name,
                strictPassed = strictSample != null,
                hintCharset = hintCharset,
            )
            if (score > bestScore) {
                bestScore = score
                bestCharset = cs
            }
        }
        val chosen = bestCharset ?: StandardCharsets.ISO_8859_1
        return decodeStrictOrNull(bytes, chosen) ?: decodeLenient(bytes, chosen)
    }

    private fun decodeLenient(bytes: ByteArray, charset: Charset): String {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }
            .getOrElse { String(bytes, StandardCharsets.ISO_8859_1) }
    }

    internal fun inferPreferredCharsetFromHint(hint: String?): String? {
        if (hint.isNullOrBlank()) return null
        val lower = hint.lowercase()
        val tokenRegex = { pattern: String -> Regex("""(^|[.\-_ \[\(])($pattern)([.\-_ \]\)]|$)""").containsMatchIn(lower) }
        return when {
            tokenRegex("ko|kor|kr|korean|hangul") || "韩" in lower || "韓" in lower -> "EUC-KR"
            tokenRegex("ru|rus|russian|cyr|uk|ukr") || "俄" in lower -> "Windows-1251"
            tokenRegex("ja|jp|jpn|japanese|sjis|shift_jis") || "日文" in lower || "日语" in lower || "日語" in lower -> "Shift_JIS"
            tokenRegex("cht|tc|big5|tw|hk|zh-tw|zh-hk|zh-hant|traditional") || "繁" in lower -> "Big5"
            tokenRegex("chs|sc|gb|gbk|gb18030|zh-cn|zh-hans|simplified") || "简" in lower -> "GB18030"
            else -> null
        }
    }

    /** 简体中文专属高频字（与繁体字形区分明显）。 */
    private val COMMON_SC_ONLY_CHARS = setOf(
        '这', '个', '们', '来', '为', '说', '会', '没', '么', '还', '对', '让', '给', '过', '时', '间',
        '发', '现', '经', '从', '进', '点', '听', '简', '体', '测', '试', '编', '码', '识', '转', '换',
        '验', '证', '国', '学', '电', '视', '开', '关', '无', '与', '后', '里', '机', '动', '画', '样',
        '声', '欢', '迎', '请', '谢', '问', '题', '应', '该', '实', '际', '结', '果', '选', '择', '设',
        '置', '显', '语', '频', '播', '放', '暂', '停', '继', '续', '观', '看', '级', '线', '网', '络',
    )

    /** 繁体中文专属高频字（与简体字形区分明显）。 */
    private val COMMON_TC_ONLY_CHARS = setOf(
        '這', '個', '們', '來', '為', '說', '會', '沒', '麼', '還', '對', '讓', '給', '過', '時', '間',
        '發', '現', '經', '從', '進', '點', '聽', '簡', '體', '測', '試', '編', '碼', '識', '轉', '換',
        '驗', '證', '國', '學', '電', '視', '開', '關', '無', '與', '後', '裡', '機', '動', '畫', '樣',
        '聲', '歡', '迎', '請', '謝', '問', '題', '應', '該', '實', '際', '結', '果', '選', '擇', '設',
        '置', '顯', '語', '頻', '繁', '暫', '停', '繼', '續', '觀', '級', '線', '網', '絡', '點', '別',
    )

    private fun countGb2312Level1Pairs(bytes: ByteArray): Pair<Int, Int> {
        var i = 0
        var totalPairs = 0
        var level1Pairs = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
                continue
            }
            if (i + 1 >= bytes.size) break
            val b1 = bytes[i + 1].toInt() and 0xFF
            totalPairs++
            // GB2312 punctuation (0xA1..0xA9) + Level-1 common Simplified Chinese (0xB0..0xD7) with b1 in 0xA1..0xFE
            if (((b0 in 0xA1..0xA9) || (b0 in 0xB0..0xD7)) && b1 in 0xA1..0xFE) {
                level1Pairs++
            }
            i += 2
        }
        return level1Pairs to totalPairs
    }

    private fun countBig5Level1Pairs(bytes: ByteArray): Pair<Int, Int> {
        var i = 0
        var totalPairs = 0
        var level1Pairs = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
                continue
            }
            if (i + 1 >= bytes.size) break
            val b1 = bytes[i + 1].toInt() and 0xFF
            totalPairs++
            val validSecond = (b1 in 0x40..0x7E) || (b1 in 0xA1..0xFE)
            // Big5 punctuation (0xA1..0xA3) + Level-1 common Traditional Chinese (0xA4..0xC6)
            if (b0 in 0xA1..0xC6 && validSecond) {
                level1Pairs++
            }
            i += 2
        }
        return level1Pairs to totalPairs
    }

    private fun scoreDecodedSubtitleText(
        sampleBytes: ByteArray,
        text: String,
        charsetName: String,
        strictPassed: Boolean,
        hintCharset: String?,
    ): Double {
        if (text.isEmpty()) return Double.NEGATIVE_INFINITY
        var nonAscii = 0
        var replacement = 0
        var control = 0
        var puaOrRare = 0
        var commonCjk = 0
        var cjkExt = 0
        var scHits = 0
        var tcHits = 0
        var kana = 0
        var halfwidthKana = 0
        var hangul = 0
        var cyrillicRussianLower = 0
        var cyrillicRussianUpper = 0
        var cyrillicExtended = 0
        var cyrillicMidWordUpper = 0
        var cyrillicLowerPair = 0
        var latinExt = 0
        var prevWasCyrLower = false
        var prevWasCyrLetter = false

        for (ch in text) {
            val code = ch.code
            if (code < 0x80) {
                if (code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') control++
                prevWasCyrLower = false
                prevWasCyrLetter = false
                continue
            }
            nonAscii++
            when (code) {
                0xFFFD -> {
                    replacement++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x0080..0x009F -> {
                    control++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x00A0..0x024F -> {
                    latinExt++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x0430..0x044F, 0x0451 -> { // Russian lowercase а..я, ё
                    cyrillicRussianLower++
                    if (prevWasCyrLower) cyrillicLowerPair++
                    prevWasCyrLower = true
                    prevWasCyrLetter = true
                }
                in 0x0410..0x042F, 0x0401 -> { // Russian uppercase А..Я, Ё
                    cyrillicRussianUpper++
                    if (prevWasCyrLetter) cyrillicMidWordUpper++
                    prevWasCyrLower = false
                    prevWasCyrLetter = true
                }
                in 0x0400..0x04FF -> { // Non-Russian Cyrillic (Serbian/Macedonian/Ukrainian/etc. rarely pure in CJK byte soup)
                    cyrillicExtended++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x3040..0x30FF -> {
                    kana++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0xFF61..0xFF9F -> {
                    halfwidthKana++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0xAC00..0xD7A3 -> {
                    hangul++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x4E00..0x9FFF -> {
                    commonCjk++
                    if (ch in COMMON_SC_ONLY_CHARS) scHits++
                    if (ch in COMMON_TC_ONLY_CHARS) tcHits++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x3400..0x4DBF -> {
                    cjkExt++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0xE000..0xF8FF -> {
                    puaOrRare++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                in 0x3000..0x303F, in 0xFF00..0xFF5E -> {
                    commonCjk++ // CJK / fullwidth punctuation
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
                else -> {
                    puaOrRare++
                    prevWasCyrLower = false
                    prevWasCyrLetter = false
                }
            }
        }

        if (nonAscii == 0) return if (strictPassed) 10.0 else 0.0
        val denom = nonAscii.toDouble()
        var score = 0.0
        if (strictPassed) score += 20.0 else score -= 35.0
        if (hintCharset != null && hintCharset.equals(charsetName, ignoreCase = true)) {
            score += if (strictPassed) 50.0 else 15.0
        }

        // Heavy penalties for garbage/unmapped/control/PUA/rare glyphs
        score -= (replacement / denom) * 180.0
        score -= (control / denom) * 130.0
        score -= (puaOrRare / denom) * 70.0
        score -= (cjkExt / denom) * 50.0
        score -= (halfwidthKana / denom) * 40.0

        when (charsetName) {
            "EUC-KR" -> {
                val hangulRatio = hangul / denom
                if (hangulRatio >= 0.35) {
                    score += hangulRatio * 110.0
                } else {
                    score += hangulRatio * 20.0 - 15.0
                }
                score += (commonCjk / denom) * 15.0
            }
            "Shift_JIS" -> {
                val kanaRatio = kana / denom
                val cjkRatio = commonCjk / denom
                if (kanaRatio >= 0.15) {
                    score += kanaRatio * 120.0 + cjkRatio * 35.0
                } else {
                    score += kanaRatio * 25.0 + cjkRatio * 10.0 - 20.0
                }
            }
            "Windows-1251" -> {
                val rusTotal = cyrillicRussianLower + cyrillicRussianUpper
                val rusRatio = rusTotal / denom
                val lowerRatio = if (rusTotal > 0) cyrillicRussianLower.toDouble() / rusTotal else 0.0
                val lowerPairRatio = cyrillicLowerPair / denom
                val midUpperRatio = cyrillicMidWordUpper / denom
                val extCyrRatio = cyrillicExtended / denom
                // 真实俄语（Windows-1251）以连续小写西里尔字母为主且几乎无词中大写跳变；
                // CJK 双字节误解为 Windows-1251 会产生大量随机大小写交替与扩展符号/非俄语西里尔字符
                if (rusRatio >= 0.70 && lowerRatio >= 0.65 && midUpperRatio <= 0.06 && extCyrRatio <= 0.05) {
                    score += rusRatio * 70.0 + lowerPairRatio * 55.0
                } else {
                    score -= 65.0 + midUpperRatio * 120.0 + extCyrRatio * 120.0
                }
            }
            "Windows-1252" -> {
                val latinRatio = latinExt / denom
                score += latinRatio * 20.0 - 30.0
            }
            "GB18030" -> {
                val (lvl1, totalPairs) = countGb2312Level1Pairs(sampleBytes)
                val lvl1Ratio = if (totalPairs > 0) lvl1.toDouble() / totalPairs else 0.0
                val cjkRatio = commonCjk / denom
                val scHitRatio = scHits / denom
                val tcHitRatio = tcHits / denom
                score += cjkRatio * 42.0 + lvl1Ratio * 36.0 + scHitRatio * 110.0 - tcHitRatio * 40.0
            }
            "Big5" -> {
                val (lvl1, totalPairs) = countBig5Level1Pairs(sampleBytes)
                val lvl1Ratio = if (totalPairs > 0) lvl1.toDouble() / totalPairs else 0.0
                val cjkRatio = commonCjk / denom
                val tcHitRatio = tcHits / denom
                val scHitRatio = scHits / denom
                score += cjkRatio * 42.0 + lvl1Ratio * 36.0 + tcHitRatio * 115.0 - scHitRatio * 35.0
            }
        }
        return score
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

    /** 生成用于流式内封 SRT/VTT/tx3g 轨道的 ASS `CodecPrivate` 头。 */
    fun buildAssHeader(style: SubtitleStyleConfig = SubtitleStyleConfig()): String {
        val fontName = style.font.takeIf { it.isNotBlank() } ?: "sans-serif"
        val baseFontSize = (56.0 * style.scale.coerceIn(0.4f, 2.5f)).toInt().coerceIn(22, 140)
        val primaryBgr = hexColorToAssStyleColor(style.color, defaultBgr = "&H00FFFFFF")
        val useBox = style.backgroundBox
        val borderStyle = if (useBox) 3 else 1
        // ASS v4+ BorderStyle=3 使用 OutlineColour 作为底框颜色（AA=66 约 60% 不透明半透明黑，避开纯黑实心条）
        val outlineColor = if (useBox) "&H66000000" else "&H00000000"
        val backColor = "&H66000000"
        val outline = if (useBox) 3.5f else (style.borderSize * 1.4f).coerceIn(0f, 8f)
        val shadow = if (useBox) 0.0f else 1.2f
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
                "Style: Default,$fontName,$baseFontSize,$primaryBgr,&H000000FF,$outlineColor,$backColor,$boldVal,0,0,0,100,100,0,0,$borderStyle,${"%.1f".format(java.util.Locale.US, outline)},${"%.1f".format(java.util.Locale.US, shadow)},2,48,48,54,1",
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
