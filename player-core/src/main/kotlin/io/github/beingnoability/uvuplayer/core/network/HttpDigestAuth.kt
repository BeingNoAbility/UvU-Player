package io.github.beingnoability.uvuplayer.core.network

import io.github.beingnoability.uvuplayer.webdav.webDavUrlsHaveSameOrigin
import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * HTTP 摘要认证凭据（RFC 7616）；`toString()` 严格脱敏，绝不输出密码。
 */
data class HttpDigestCredentials(
    val username: String,
    val password: String,
) {
    override fun toString(): String = "HttpDigestCredentials(username=$username, password=<redacted>)"
}

/**
 * 解析后的 `WWW-Authenticate: Digest ...` 质询参数。
 */
data class HttpDigestChallenge(
    val realm: String,
    val nonce: String,
    val qop: List<String> = emptyList(),
    val algorithm: String = "MD5",
    val opaque: String? = null,
    val stale: Boolean = false,
)

/**
 * 标准 HTTP Digest 认证会话（RFC 7616）：
 * - 支持 `MD5` / `MD5-sess` / `SHA-256` / `SHA-256-sess` 与 `qop=auth`（以及 RFC 2069 无 `qop` 回退）；
 * - 线程安全缓存服务端 `nonce` 并单调递增 `nc` 计数器，避免后续 PROPFIND / Range 重复 401 往返；
 * - 严格按 [webDavUrlsHaveSameOrigin] 同源校验，绝不将摘要凭据发送给 302 跳转后的第三方 CDN。
 */
class HttpDigestSession(
    private val credentials: HttpDigestCredentials,
    private val cnonceGenerator: () -> String = ::generateRandomCnonce,
) {
    private val lock = Any()
    @Volatile private var activeChallenge: HttpDigestChallenge? = null
    private val nonceCount = AtomicInteger(0)

    fun hasChallenge(): Boolean = activeChallenge != null

    /** 从响应的 `WWW-Authenticate` 头列表解析并更新 Digest 质询；无 Digest 质询返回 null。 */
    fun updateChallenge(wwwAuthenticateHeaders: List<String>): HttpDigestChallenge? {
        val parsed = wwwAuthenticateHeaders.firstNotNullOfOrNull(::parseDigestChallenge) ?: return null
        synchronized(lock) {
            val prev = activeChallenge
            if (prev == null || prev.nonce != parsed.nonce || prev.realm != parsed.realm || prev.algorithm != parsed.algorithm) {
                nonceCount.set(0)
            }
            activeChallenge = parsed
        }
        return parsed
    }

    /** 基于当前已缓存或显式传入的质询生成 `Authorization: Digest ...` 头；算法或 qop 不支持时返回 null。 */
    fun buildAuthorizationHeader(
        method: String,
        requestTarget: String,
        challenge: HttpDigestChallenge? = activeChallenge,
    ): String? {
        val c = challenge ?: return null
        val algoUpper = c.algorithm.trim().uppercase().ifEmpty { "MD5" }
        val (digestName, isSess) = when (algoUpper) {
            "MD5" -> "MD5" to false
            "MD5-SESS" -> "MD5" to true
            "SHA-256", "SHA256" -> "SHA-256" to false
            "SHA-256-SESS", "SHA256-SESS" -> "SHA-256" to true
            else -> return null
        }

        val useQopAuth = when {
            c.qop.isEmpty() -> false
            c.qop.any { it.equals("auth", ignoreCase = true) } -> true
            else -> return null // 仅支持 auth-int 时无法在流式 Range 上无缓冲摘要
        }

        val target = requestTarget.ifEmpty { "/" }
        val cnonce = if (useQopAuth || isSess) cnonceGenerator() else ""
        val ncHex = if (useQopAuth) {
            val nc = synchronized(lock) {
                if (activeChallenge?.nonce == c.nonce) {
                    nonceCount.incrementAndGet()
                } else {
                    1
                }
            }
            "%08x".format(java.util.Locale.US, nc)
        } else {
            null
        }

        val baseHa1 = hashHex(digestName, "${credentials.username}:${c.realm}:${credentials.password}")
        val ha1 = if (isSess) {
            hashHex(digestName, "$baseHa1:${c.nonce}:$cnonce")
        } else {
            baseHa1
        }
        val ha2 = hashHex(digestName, "${method.uppercase()}:$target")
        val responseHex = if (useQopAuth) {
            hashHex(digestName, "$ha1:${c.nonce}:$ncHex:$cnonce:auth:$ha2")
        } else {
            hashHex(digestName, "$ha1:${c.nonce}:$ha2")
        }

        val normalizedAlgo = when (algoUpper) {
            "SHA256" -> "SHA-256"
            "SHA256-SESS" -> "SHA-256-sess"
            else -> c.algorithm.ifBlank { "MD5" }
        }

        return buildString {
            append("Digest ")
            append("username=\"").append(escapeQuoted(credentials.username)).append("\", ")
            append("realm=\"").append(escapeQuoted(c.realm)).append("\", ")
            append("nonce=\"").append(escapeQuoted(c.nonce)).append("\", ")
            append("uri=\"").append(escapeQuoted(target)).append("\", ")
            append("algorithm=").append(normalizedAlgo).append(", ")
            if (useQopAuth) {
                append("qop=auth, ")
                append("nc=").append(ncHex).append(", ")
                append("cnonce=\"").append(escapeQuoted(cnonce)).append("\", ")
            }
            append("response=\"").append(responseHex).append("\"")
            if (!c.opaque.isNullOrEmpty()) {
                append(", opaque=\"").append(escapeQuoted(c.opaque)).append("\"")
            }
        }
    }

    /**
     * 构造严格同源隔离的 OkHttp [Authenticator]：
     * - 仅在请求与 [initialUrl] 同源时响应 Digest 401；
     * - 同 nonce 已尝试过且非 `stale=true` 时立刻放弃，避免错误密码触发死循环。
     */
    fun createOkHttpAuthenticator(initialUrl: String): Authenticator = Authenticator { _: Route?, response: Response ->
        val req = response.request
        val reqUrl = req.url.toString()
        if (!webDavUrlsHaveSameOrigin(initialUrl, reqUrl)) return@Authenticator null
        if (priorResponseCount(response) >= MAX_AUTH_ATTEMPTS) return@Authenticator null

        val wwwAuthHeaders = response.headers("WWW-Authenticate")
        val challenge = wwwAuthHeaders.firstNotNullOfOrNull(::parseDigestChallenge) ?: return@Authenticator null
        val prevAuth = req.header("Authorization").orEmpty()
        if (prevAuth.startsWith("Digest ", ignoreCase = true) && !challenge.stale) {
            val prevNonce = extractDigestParam(prevAuth, "nonce")
            if (prevNonce == challenge.nonce) return@Authenticator null
        }

        updateChallenge(wwwAuthHeaders)
        val requestTarget = buildOkHttpRequestTarget(req)
        val header = buildAuthorizationHeader(req.method, requestTarget, challenge) ?: return@Authenticator null
        req.newBuilder()
            .header("Authorization", header)
            .build()
    }

    companion object {
        private const val MAX_AUTH_ATTEMPTS = 2
        private val secureRandom = SecureRandom()

        private fun generateRandomCnonce(): String {
            val bytes = ByteArray(12)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(java.util.Locale.US, it) }
        }

        private fun hashHex(algorithm: String, input: String): String {
            val digest = MessageDigest.getInstance(algorithm).digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(java.util.Locale.US, it) }
        }

        private fun escapeQuoted(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun priorResponseCount(response: Response): Int {
            var count = 1
            var cur = response.priorResponse
            while (cur != null) {
                count++
                cur = cur.priorResponse
            }
            return count
        }

        internal fun buildOkHttpRequestTarget(request: Request): String {
            val path = request.url.encodedPath.ifEmpty { "/" }
            val query = request.url.encodedQuery
            return if (query != null) "$path?$query" else path
        }

        internal fun extractRequestTargetFromUrl(url: String): String {
            val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
            val pathStart = afterScheme.indexOf('/')
            val raw = if (pathStart < 0) "/" else afterScheme.substring(pathStart)
            return raw.substringBefore('#').ifEmpty { "/" }
        }

        /** 解析 RFC 7616 `WWW-Authenticate` 中的首个 Digest 质询（兼容单头多 scheme 拼接）。 */
        fun parseDigestChallenge(headerValue: String): HttpDigestChallenge? {
            val trimmed = headerValue.trim()
            if (trimmed.isEmpty()) return null
            val digestIdx = findDigestSchemeOffset(trimmed)
            if (digestIdx < 0) return null

            var i = digestIdx + 6
            val n = trimmed.length
            val params = LinkedHashMap<String, String>()
            while (i < n) {
                while (i < n && (trimmed[i] == ' ' || trimmed[i] == '\t' || trimmed[i] == ',')) i++
                if (i >= n) break

                val keyStart = i
                while (i < n && trimmed[i] != '=' && trimmed[i] != ',' && trimmed[i] != ' ' && trimmed[i] != '\t') i++
                val key = trimmed.substring(keyStart, i).trim().lowercase()
                while (i < n && (trimmed[i] == ' ' || trimmed[i] == '\t')) i++
                if (i >= n || trimmed[i] != '=') {
                    // 遇到另一个无 '=' 的认证 scheme（如 `, Basic realm=...`），结束 Digest 解析
                    break
                }
                i++ // skip '='
                while (i < n && (trimmed[i] == ' ' || trimmed[i] == '\t')) i++
                if (i >= n) break

                val value = if (trimmed[i] == '"') {
                    i++
                    val sb = StringBuilder()
                    while (i < n) {
                        val ch = trimmed[i++]
                        if (ch == '\\' && i < n) {
                            sb.append(trimmed[i++])
                        } else if (ch == '"') {
                            break
                        } else {
                            sb.append(ch)
                        }
                    }
                    sb.toString()
                } else {
                    val valStart = i
                    while (i < n && trimmed[i] != ',' && trimmed[i] != ' ' && trimmed[i] != '\t') i++
                    trimmed.substring(valStart, i)
                }
                if (key.isNotEmpty()) {
                    params[key] = value
                }
            }

            val realm = params["realm"] ?: return null
            val nonce = params["nonce"]?.takeIf { it.isNotEmpty() } ?: return null
            val qopList = params["qop"]
                ?.split(',')
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                .orEmpty()
            val algorithm = params["algorithm"]?.trim()?.takeIf { it.isNotEmpty() } ?: "MD5"
            val opaque = params["opaque"]
            val stale = params["stale"].equals("true", ignoreCase = true)
            return HttpDigestChallenge(
                realm = realm,
                nonce = nonce,
                qop = qopList,
                algorithm = algorithm,
                opaque = opaque,
                stale = stale,
            )
        }

        private fun findDigestSchemeOffset(header: String): Int {
            var inQuotes = false
            var escaped = false
            var i = 0
            while (i + 6 <= header.length) {
                val ch = header[i]
                if (escaped) {
                    escaped = false
                    i++
                    continue
                }
                if (ch == '\\' && inQuotes) {
                    escaped = true
                    i++
                    continue
                }
                if (ch == '"') {
                    inQuotes = !inQuotes
                    i++
                    continue
                }
                if (!inQuotes &&
                    header.regionMatches(i, "Digest", 0, 6, ignoreCase = true) &&
                    (i == 0 || header[i - 1] == ' ' || header[i - 1] == '\t' || header[i - 1] == ',') &&
                    (i + 6 < header.length && (header[i + 6] == ' ' || header[i + 6] == '\t'))
                ) {
                    return i
                }
                i++
            }
            return -1
        }

        private fun extractDigestParam(header: String, name: String): String? {
            val regex = Regex("""(?i)\b${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|([^,\s]+))""")
            val match = regex.find(header) ?: return null
            return match.groupValues[1].ifEmpty { match.groupValues[2] }
        }

        /** 从 `Authorization: Basic ...` 请求头中提取原始用户名与密码，供播放客户端支持 Digest 降级协商。 */
        @OptIn(ExperimentalEncodingApi::class)
        fun extractBasicCredentials(headers: Map<String, String>): HttpDigestCredentials? {
            val auth = headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value?.trim()
                ?: return null
            if (!auth.startsWith("Basic ", ignoreCase = true)) return null
            val encoded = auth.substring(6).trim()
            if (encoded.isEmpty()) return null
            val decoded = runCatching { Base64.decode(encoded).decodeToString() }.getOrNull() ?: return null
            val sep = decoded.indexOf(':')
            if (sep <= 0) return null
            return HttpDigestCredentials(
                username = decoded.substring(0, sep),
                password = decoded.substring(sep + 1),
            )
        }

        /** 判断跨源 302 重定向时必须剥离的敏感请求头（保留 User-Agent / Referer / Accept 等 CDN 必需头）。 */
        fun isCrossOriginSensitiveHeader(headerName: String): Boolean {
            val lower = headerName.trim().lowercase()
            if (lower in EXPLICIT_SENSITIVE_HEADERS) return true
            return "auth" in lower ||
                "token" in lower ||
                "secret" in lower ||
                "cookie" in lower ||
                "session" in lower ||
                "password" in lower ||
                "api-key" in lower ||
                "apikey" in lower
        }

        private val EXPLICIT_SENSITIVE_HEADERS = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "x-emby-token",
            "x-mediabrowser-token",
            "x-api-key",
        )
    }
}
