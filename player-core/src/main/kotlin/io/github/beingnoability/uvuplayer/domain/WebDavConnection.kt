package io.github.beingnoability.uvuplayer.domain

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import kotlinx.serialization.Serializable

/**
 * WebDAV 连接配置。持久化到统一 SQLDelight 用户数据库。
 * P1-8 连接管理用。
 */
@Serializable
data class WebDavConnection(
    val id: String,            // UUID
    val name: String,          // 用户起的别名
    val baseUrl: String,
    val username: String,
    val password: String,
    /** 平台密钥失效、密文损坏等情况下保留连接元数据，但禁止把它当匿名连接使用。 */
    val credentialUnavailable: Boolean = false,
    /** 单连接 HTTPS 自签证书放行（严格按该连接 `(host, port)` 源级隔离，仅对 https:// 生效）。 */
    val allowInsecureTls: Boolean = false,
    /** 每连接自定义请求头（如 `User-Agent` / `Referer` / 网盘桥接头），持久化加密且全链路脱敏不打日志。 */
    val customHeaders: Map<String, String> = emptyMap(),
) {
    /** data class 默认 toString 会展开密码与自定义请求头；日志、异常和调试器文本输出统一只显示占位符。 */
    override fun toString(): String =
        "WebDavConnection(id=$id, name=$name, baseUrl=${redactSensitiveText(baseUrl)}, username=$username, " +
            "password=<redacted>, credentialUnavailable=$credentialUnavailable, allowInsecureTls=$allowInsecureTls, " +
            "customHeaders=<redacted(${customHeaders.size})>)"
}

/** WebDAV 每连接自定义请求头解析、校验与规范化工具（严防 CRLF 注入与传输层头覆盖）。 */
object WebDavCustomHeaders {
    private const val MAX_HEADERS = 16
    private const val MAX_HEADER_VALUE_LENGTH = 1024
    private val TOKEN_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
    private val FORBIDDEN_HEADERS = setOf(
        "authorization",
        "host",
        "range",
        "content-length",
        "transfer-encoding",
        "connection",
        "depth",
    )

    data class ParseResult(
        val headers: Map<String, String>,
        val errorMessage: String? = null,
    )

    fun sanitize(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val seenLower = LinkedHashMap<String, Pair<String, String>>()
        for ((rawKey, rawValue) in headers) {
            if (seenLower.size >= MAX_HEADERS) break
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (!isValidHeaderName(key) || !isValidHeaderValue(value)) continue
            seenLower[key.lowercase()] = key to value
        }
        val out = LinkedHashMap<String, String>(seenLower.size)
        seenLower.values.forEach { (k, v) -> out[k] = v }
        return out
    }

    /** 将独立 `User-Agent` 与多行 `Header: Value` 文本组合并校验。 */
    fun buildFromForm(userAgent: String, extraHeadersText: String): ParseResult =
        buildFromFormInternal(userAgent, extraHeadersText) { _, fallback, _ -> fallback }

    fun buildFromForm(context: Context, userAgent: String, extraHeadersText: String): ParseResult =
        buildFromFormInternal(userAgent, extraHeadersText) { resId, fallback, args ->
            context.localizedStringOrFallback(resId, fallback, *args)
        }

    private inline fun buildFromFormInternal(
        userAgent: String,
        extraHeadersText: String,
        str: (resId: Int, fallback: String, args: Array<out Any>) -> String,
    ): ParseResult {
        val result = LinkedHashMap<String, Pair<String, String>>()
        val trimmedUa = userAgent.trim()
        if (trimmedUa.isNotEmpty()) {
            if (!isValidHeaderValue(trimmedUa)) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_ua_invalid,
                        "Custom User-Agent contains illegal control characters or is too long",
                        emptyArray(),
                    ),
                )
            }
            result["user-agent"] = "User-Agent" to trimmedUa
        }
        val lines = extraHeadersText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        for ((idx, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val colon = line.indexOf(':')
            if (colon <= 0) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_line_format,
                        "Line ${idx + 1} has invalid format; use \"Header: Value\"",
                        arrayOf(idx + 1),
                    ),
                )
            }
            val key = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (key.lowercase() in FORBIDDEN_HEADERS) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_protected,
                        "Overriding protected header is not allowed: $key",
                        arrayOf(key),
                    ),
                )
            }
            if (!isValidHeaderName(key)) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_name_invalid,
                        "Line ${idx + 1} has an invalid header name: $key",
                        arrayOf<Any>(idx + 1, key),
                    ),
                )
            }
            if (!isValidHeaderValue(value)) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_value_invalid,
                        "Line ${idx + 1} has an invalid or overly long header value",
                        arrayOf(idx + 1),
                    ),
                )
            }
            if (result.size >= MAX_HEADERS && key.lowercase() !in result) {
                return ParseResult(
                    emptyMap(),
                    str(
                        R.string.player_err_webdav_header_too_many,
                        "At most $MAX_HEADERS custom headers are supported",
                        arrayOf(MAX_HEADERS),
                    ),
                )
            }
            result[key.lowercase()] = key to value
        }
        val map = LinkedHashMap<String, String>(result.size)
        result.values.forEach { (k, v) -> map[k] = v }
        return ParseResult(map, errorMessage = null)
    }

    fun extractUserAgent(headers: Map<String, String>): String =
        headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty()

    fun formatExtraHeadersWithoutUserAgent(headers: Map<String, String>): String =
        headers.entries
            .filterNot { it.key.equals("User-Agent", ignoreCase = true) }
            .joinToString("\n") { (k, v) -> "$k: $v" }

    private fun isValidHeaderName(name: String): Boolean =
        name.isNotEmpty() && name.length <= 128 && name.lowercase() !in FORBIDDEN_HEADERS && TOKEN_REGEX.matches(name)

    private fun isValidHeaderValue(value: String): Boolean =
        value.isNotEmpty() &&
            value.length <= MAX_HEADER_VALUE_LENGTH &&
            value.none { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' || (ch.code < 0x20 && ch != '\t') || ch.code == 0x7F }
}
