package io.github.beingnoability.uvuplayer.core.media

/**
 * 外部调用方 HTTP 请求头严格清洗器：
 * - 白名单放行 `User-Agent` / `Referer` / `Origin` / `Cookie` / `Authorization` / `Accept` / `Accept-Language` / 合规 `X-*`；
 * - 黑名单封禁传输层/代理控制头；
 * - 拒绝含 `\r` / `\n` / `\u0000` / 非法控制字符的键值；
 * - 严格限制 ≤ 32 条且总 UTF-8 字节 ≤ 8 KiB；
 * - 仅驻内存会话，严禁落盘或写日志。
 */
object ExternalHeaderSanitizer {

    const val MAX_HEADERS: Int = 32
    const val MAX_TOTAL_BYTES: Int = 8 * 1024

    private val HEADER_TOKEN_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")

    private val ALLOWED_EXACT_NAMES = setOf(
        "user-agent",
        "referer",
        "origin",
        "cookie",
        "authorization",
        "accept",
        "accept-language",
    )

    private val FORBIDDEN_EXACT_NAMES = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "range",
        "upgrade",
        "te",
        "trailer",
    )

    fun parseAlternatingArray(entries: Array<String>?): Map<String, String> {
        if (entries == null || entries.size < 2) return emptyMap()
        val raw = LinkedHashMap<String, String>(entries.size / 2)
        var i = 0
        while (i + 1 < entries.size) {
            raw[entries[i]] = entries[i + 1]
            i += 2
        }
        return sanitize(raw)
    }

    fun sanitize(rawHeaders: Map<String, String>): Map<String, String> {
        if (rawHeaders.isEmpty()) return emptyMap()
        val deduped = LinkedHashMap<String, Pair<String, String>>()
        var totalBytes = 0

        for ((rawKey, rawValue) in rawHeaders) {
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (!isAllowedHeaderName(key) || !isValidHeaderValue(value)) continue

            val lowerKey = key.lowercase()
            val entryBytes = key.toByteArray(Charsets.UTF_8).size + value.toByteArray(Charsets.UTF_8).size
            val existing = deduped[lowerKey]
            val existingBytes = existing?.let {
                it.first.toByteArray(Charsets.UTF_8).size + it.second.toByteArray(Charsets.UTF_8).size
            } ?: 0
            if (existing == null && deduped.size >= MAX_HEADERS) continue
            if (totalBytes - existingBytes + entryBytes > MAX_TOTAL_BYTES) continue

            totalBytes = totalBytes - existingBytes + entryBytes
            deduped[lowerKey] = key to value
        }

        val out = LinkedHashMap<String, String>(deduped.size)
        deduped.values.forEach { (k, v) -> out[k] = v }
        return out
    }

    fun isAllowedHeaderName(name: String): Boolean {
        if (name.isEmpty() || name.length > 128) return false
        if (!HEADER_TOKEN_REGEX.matches(name)) return false
        val lower = name.lowercase()
        if (lower in FORBIDDEN_EXACT_NAMES || lower.startsWith("proxy-")) return false
        return lower in ALLOWED_EXACT_NAMES || lower.startsWith("x-")
    }

    fun isValidHeaderValue(value: String): Boolean {
        if (value.isEmpty() || value.length > 4096) return false
        return value.none { ch ->
            ch == '\r' || ch == '\n' || ch == '\u0000' || (ch.code < 0x20 && ch != '\t') || ch.code == 0x7F
        }
    }
}
