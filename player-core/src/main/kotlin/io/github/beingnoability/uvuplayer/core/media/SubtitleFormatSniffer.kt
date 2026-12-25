package io.github.beingnoability.uvuplayer.core.media

import java.nio.charset.Charset

/**
 * 字幕与旁挂文件首字节魔数嗅探器 + 反软 404 校验器（纯 JVM，零 Android 依赖）：
 * - 忽略不可靠的 HTTP `Content-Type`（例如本地代理将 `.ass` 误报为 `audio/aac`）；
 * - 剥除 UTF-8 / UTF-16 BOM 后检查真实文件头特征，严格拒收 HTML / 非弹幕 JSON 软 404 页面；
 * - 严格约束后缀白名单 `^[a-z0-9]{2,4}$`，防止外部 `subs.name` 含点号（如 `Chs.Eng`）污染临时文件扩展名。
 */
object SubtitleFormatSniffer {

    private val SAFE_EXT_REGEX = Regex("^[a-z0-9]{2,4}$")
    private val KNOWN_SUBTITLE_EXTS = SiblingSubtitleMatcher.extensions.toSet()

    /** 清洗并校验扩展名格式（严拒含路径字符或超长假后缀）；可选限制必须在已知字幕后缀白名单内。 */
    fun normalizeSafeExtension(rawExt: String?, requireKnownSubtitle: Boolean = false): String? {
        val clean = rawExt?.trim()?.trimStart('.')?.lowercase().orEmpty()
        if (!SAFE_EXT_REGEX.matches(clean)) return null
        if (requireKnownSubtitle && clean !in KNOWN_SUBTITLE_EXTS) return null
        return clean
    }

    /** 从文件名提取合法字幕扩展名（例如 `Chs.Eng` 返回 `null`，`movie.ass` 返回 `ass`）。 */
    fun extractKnownSubtitleExtension(fileName: String?): String? {
        val trimmed = fileName?.trim().orEmpty()
        val dot = trimmed.lastIndexOf('.')
        if (dot <= 0 || dot >= trimmed.lastIndex) return null
        return normalizeSafeExtension(trimmed.substring(dot + 1), requireKnownSubtitle = true)
    }

    /**
     * 基于首部字节（建议 ≤ 1 KiB）校验 HTTP 探测到的字幕内容是否为真实字幕（反 HTML/JSON 软 404）。
     */
    fun isValidSubtitlePayload(headBytes: ByteArray, expectedExt: String): Boolean {
        if (headBytes.isEmpty()) return false
        val ext = normalizeSafeExtension(expectedExt, requireKnownSubtitle = true) ?: return false
        if (ext == "sup") {
            // Blu-ray PGS 固定以 2 字节 'PG' (0x50 0x47) 魔数起始
            return headBytes.size >= 2 && headBytes[0] == 0x50.toByte() && headBytes[1] == 0x47.toByte()
        }
        if (ext == "sub") {
            // VobSub 二进制 MPEG-PS Pack Header (00 00 01 BA) 或文本 MicroDVD ({0}{...)
            if (headBytes.size >= 4 &&
                headBytes[0] == 0x00.toByte() &&
                headBytes[1] == 0x00.toByte() &&
                headBytes[2] == 0x01.toByte() &&
                headBytes[3] == 0xBA.toByte()
            ) {
                return true
            }
            val text = decodeHeadText(headBytes)
            if (looksLikeHtmlOrErrorJson(text)) return false
            return text.trimStart().startsWith("{") && text.contains("}{")
        }
        val text = decodeHeadText(headBytes)
        if (text.isBlank() || looksLikeHtmlOrErrorJson(text)) return false
        return when (ext) {
            "ass", "ssa" -> looksLikeAssOrSsa(text)
            "vtt" -> looksLikeVtt(text)
            "srt" -> looksLikeSrt(text)
            "idx" -> looksLikeVobSubIdx(text)
            else -> false
        }
    }

    /**
     * 校验 HTTP 探测到的旁挂文件（如 `.xml` / `.danmaku.xml` / `.danmaku.json`）是否为合法负载而非 HTML 软 404。
     */
    fun isValidSidecarPayload(headBytes: ByteArray, expectedSuffix: String): Boolean {
        if (headBytes.isEmpty()) return false
        val text = decodeHeadText(headBytes).trimStart()
        if (text.isEmpty() || looksLikeHtml(text)) return false
        val lowerSuffix = expectedSuffix.trim().trimStart('.').lowercase()
        val ext = lowerSuffix.substringAfterLast('.', lowerSuffix)
        return when (ext) {
            "xml" -> text.startsWith("<") && !looksLikeHtml(text)
            "json" -> (text.startsWith("[") || (text.startsWith("{") && looksLikeDanmakuJson(text)))
            else -> !looksLikeHtmlOrErrorJson(text)
        }
    }

    /**
     * 对已读取的外部字幕头字节执行魔数嗅探，返回真实字幕扩展名：
     * - 若内容明确命中魔数（SUP/ASS/VTT/IDX/SRT），即使声明后缀错误也优先纠正为真实格式；
     * - 否则若 [declaredExt] 属于已知合法字幕后缀，保留 [declaredExt]；
     * - 若命中 HTML/错误 JSON 软 404，返回 `null`。
     */
    fun sniffSubtitleExtension(headBytes: ByteArray, declaredExt: String? = null): String? {
        val safeDeclared = normalizeSafeExtension(declaredExt, requireKnownSubtitle = true)
        if (headBytes.isEmpty()) return safeDeclared

        // 1. 二进制魔数优先
        if (headBytes.size >= 2 && headBytes[0] == 0x50.toByte() && headBytes[1] == 0x47.toByte()) {
            return "sup"
        }
        if (headBytes.size >= 4 &&
            headBytes[0] == 0x00.toByte() &&
            headBytes[1] == 0x00.toByte() &&
            headBytes[2] == 0x01.toByte() &&
            headBytes[3] == 0xBA.toByte()
        ) {
            return "sub"
        }

        val text = decodeHeadText(headBytes)
        if (looksLikeHtmlOrErrorJson(text)) return null

        // 2. 文本格式魔数嗅探
        if (looksLikeAssOrSsa(text)) {
            return if (safeDeclared == "ssa") "ssa" else "ass"
        }
        if (looksLikeVtt(text)) return "vtt"
        if (looksLikeVobSubIdx(text)) return "idx"
        if (looksLikeSrt(text)) return "srt"
        return safeDeclared
    }

    internal fun decodeHeadText(headBytes: ByteArray): String {
        val (offset, charset) = when {
            headBytes.size >= 3 &&
                headBytes[0] == 0xEF.toByte() &&
                headBytes[1] == 0xBB.toByte() &&
                headBytes[2] == 0xBF.toByte() -> 3 to Charsets.UTF_8
            headBytes.size >= 2 &&
                headBytes[0] == 0xFF.toByte() &&
                headBytes[1] == 0xFE.toByte() -> 2 to Charsets.UTF_16LE
            headBytes.size >= 2 &&
                headBytes[0] == 0xFE.toByte() &&
                headBytes[1] == 0xFF.toByte() -> 2 to Charsets.UTF_16BE
            else -> 0 to detectUnmarkedCharset(headBytes)
        }
        return runCatching {
            String(headBytes, offset, headBytes.size - offset, charset)
        }.getOrElse {
            String(headBytes, offset, headBytes.size - offset, Charsets.ISO_8859_1)
        }
    }

    private fun detectUnmarkedCharset(bytes: ByteArray): Charset {
        // 简单检测无 BOM UTF-16LE/BE（大量交错 0x00 字节）
        if (bytes.size >= 8) {
            var evenZeros = 0
            var oddZeros = 0
            val sampleLen = minOf(bytes.size, 64)
            for (i in 0 until sampleLen) {
                if (bytes[i] == 0.toByte()) {
                    if (i % 2 == 0) evenZeros++ else oddZeros++
                }
            }
            if (oddZeros >= sampleLen / 4 && evenZeros == 0) return Charsets.UTF_16LE
            if (evenZeros >= sampleLen / 4 && oddZeros == 0) return Charsets.UTF_16BE
        }
        return Charsets.UTF_8
    }

    private fun looksLikeAssOrSsa(text: String): Boolean {
        val lower = text.lowercase()
        return "[script info]" in lower ||
            "[v4+ styles]" in lower ||
            "[v4 styles]" in lower ||
            "[events]" in lower ||
            "dialogue:" in lower
    }

    private fun looksLikeVtt(text: String): Boolean =
        text.trimStart().startsWith("WEBVTT", ignoreCase = true)

    private fun looksLikeSrt(text: String): Boolean =
        "-->" in text

    private fun looksLikeVobSubIdx(text: String): Boolean {
        val lower = text.lowercase()
        return "# vobsub" in lower || ("size:" in lower && ("timestamp:" in lower || "palette:" in lower || "id:" in lower))
    }

    private fun looksLikeHtml(text: String): Boolean {
        val lead = text.trimStart().lowercase()
        return lead.startsWith("<!doctype") ||
            lead.startsWith("<html") ||
            lead.startsWith("<head") ||
            lead.startsWith("<body") ||
            lead.startsWith("<title") ||
            "<html" in lead.take(256)
    }

    private fun looksLikeHtmlOrErrorJson(text: String): Boolean {
        if (looksLikeHtml(text)) return true
        val lead = text.trimStart()
        // JSON 对象且不含 MicroDVD `{frame}{frame}` 特征，视为 API 错误响应
        if (lead.startsWith("{") && !lead.contains("}{")) return true
        return false
    }

    private fun looksLikeDanmakuJson(text: String): Boolean {
        val lower = text.lowercase()
        return "\"comments\"" in lower || "\"danmaku\"" in lower || "\"items\"" in lower || "\"c\":" in lower
    }
}
