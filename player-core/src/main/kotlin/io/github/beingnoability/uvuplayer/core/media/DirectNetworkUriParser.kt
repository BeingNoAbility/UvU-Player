package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import java.net.IDN
import java.util.Base64

/**
 * 解析外部直接传入的 `smb://`、`webdav(s)://`、`dav(s)://` 及带内嵌 `user:pass@` 的 `http(s)://` 直链。
 * - 使用结构化宽容拆解（兼容真实生态直链中未编码的 `[` `]`、空格、`|`、中文等字符），同时严拒 `\r`/`\n`/`\u0000`/`\`/`%2f`/`%5c`/`%00`/`..`；
 * - 所有解析结果对 `toString()` 严格脱敏，防止凭据进日志；
 * - 已保存源匹配严格执行一次解码、RFC 3986 点段校验、IDNA 小写 host、默认端口补齐与目录边界匹配。
 */
sealed interface ParsedDirectNetworkUri {
    val sanitizedUrl: String
    val fileName: String
    val hasInlineCredentials: Boolean

    data class Smb(
        val host: String,
        val normalizedHost: String,
        val port: Int,
        val share: String,
        val relativePath: String,
        val domain: String,
        val username: String,
        val password: String,
        override val hasInlineCredentials: Boolean,
        override val sanitizedUrl: String,
        override val fileName: String,
    ) : ParsedDirectNetworkUri {
        override fun toString(): String =
            "ParsedDirectNetworkUri.Smb(host=<redacted>, port=$port, share=$share, hasCreds=$hasInlineCredentials)"
    }

    data class WebDavOrHttpAuth(
        val httpScheme: String, // "http" or "https"
        val normalizedHost: String,
        val port: Int,
        val normalizedPath: String,
        val playbackUrl: String, // 已剥离 userInfo 且合法编码的 http(s) URL（保留合法 query 供签名直链播放）
        override val sanitizedUrl: String, // 已剥离 userInfo/query/fragment 的展示与 key 用 URL
        val authorizationHeader: String?, // 仅内存态 Basic Authorization
        val isExplicitWebDavScheme: Boolean,
        override val hasInlineCredentials: Boolean,
        override val fileName: String,
    ) : ParsedDirectNetworkUri {
        override fun toString(): String =
            "ParsedDirectNetworkUri.WebDavOrHttpAuth(scheme=$httpScheme, port=$port, isWebDav=$isExplicitWebDavScheme, hasCreds=$hasInlineCredentials)"
    }
}

object DirectNetworkUriParser {

    fun parse(rawUrl: String): ParsedDirectNetworkUri? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || hasControlChars(trimmed)) return null
        val parts = splitNetworkUrl(trimmed) ?: return null
        return when (parts.scheme) {
            "smb" -> parseSmb(parts)
            "webdav", "dav" -> parseWebDavOrHttp(parts, httpScheme = "http", explicitWebDav = true)
            "webdavs", "davs" -> parseWebDavOrHttp(parts, httpScheme = "https", explicitWebDav = true)
            "http", "https" -> parseWebDavOrHttp(parts, httpScheme = parts.scheme, explicitWebDav = false)
            else -> null
        }
    }

    private data class SplitUrlParts(
        val scheme: String,
        val rawUserInfo: String?,
        val host: String,
        val explicitPort: Int?,
        val rawPath: String,
        val rawQuery: String?,
    )

    /** 结构化拆解 `scheme://[userInfo@]host[:port][/path][?query][#fragment]`，不因路径含 `[` `]`/空格/Unicode 失败。 */
    private fun splitNetworkUrl(rawUrl: String): SplitUrlParts? {
        val schemeIdx = rawUrl.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = rawUrl.substring(0, schemeIdx).lowercase()
        val afterScheme = rawUrl.substring(schemeIdx + 3)
        val withoutFragment = afterScheme.substringBefore('#')
        val queryIdx = withoutFragment.indexOf('?')
        val authorityAndPath = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
        val rawQuery = if (queryIdx >= 0) withoutFragment.substring(queryIdx + 1) else null

        val pathIdx = authorityAndPath.indexOf('/')
        val rawAuthority = if (pathIdx >= 0) authorityAndPath.substring(0, pathIdx) else authorityAndPath
        val rawPath = if (pathIdx >= 0) authorityAndPath.substring(pathIdx) else ""
        if (rawAuthority.isEmpty()) return null

        val atIdx = rawAuthority.lastIndexOf('@')
        val rawUserInfo = if (atIdx >= 0) rawAuthority.substring(0, atIdx) else null
        val hostPort = if (atIdx >= 0) rawAuthority.substring(atIdx + 1) else rawAuthority
        if (hostPort.isEmpty()) return null

        val (host, explicitPort) = parseHostAndPort(hostPort) ?: return null
        return SplitUrlParts(
            scheme = scheme,
            rawUserInfo = rawUserInfo,
            host = host,
            explicitPort = explicitPort,
            rawPath = rawPath,
            rawQuery = rawQuery,
        )
    }

    private fun parseHostAndPort(hostPort: String): Pair<String, Int?>? {
        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) return null
            val ipv6Host = hostPort.substring(0, closeBracket + 1)
            val rest = hostPort.substring(closeBracket + 1)
            if (rest.isEmpty()) return ipv6Host to null
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return ipv6Host to port
        }
        val colonIdx = hostPort.lastIndexOf(':')
        if (colonIdx > 0 && hostPort.indexOf(':') == colonIdx) {
            val host = hostPort.substring(0, colonIdx).trim()
            val portStr = hostPort.substring(colonIdx + 1)
            if (host.isEmpty() || portStr.isEmpty()) return null
            val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }
        val host = hostPort.trim()
        if (host.isEmpty() || ':' in host || ' ' in host) return null
        return host to null
    }

    /**
     * 校验并规范编码外部附属 HTTP(S) URI（`subs` / `audios` / `danmaku` / `video_list`）：
     * - 兼容路径/query 中未编码的 `[` `]`、空格、Unicode；
     * - 严拒控制字符、`\`、`%2f`/`%5c`/`%00`/`..` 与任何内嵌 `userInfo` 凭据。
     */
    fun sanitizeAuxiliaryHttpUrl(rawUrl: String): Pair<String, String>? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val parsed = parse(trimmed) as? ParsedDirectNetworkUri.WebDavOrHttpAuth ?: return null
        if (parsed.hasInlineCredentials) return null
        return parsed.playbackUrl to parsed.fileName
    }

    /** 使用安全路径段编码构造规范 `smb://` URL（兼容含 `#`/`?`/空格/中文的文件名）。 */
    fun buildSanitizedSmbUrl(host: String, port: Int, share: String, relativePath: String): String {
        val hostPart = formatHostPort(host, port, defaultPort = 445)
        val relSegs = relativePath.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
        val encodedPath = (listOf(share) + relSegs).joinToString("/") { encodePathSegmentSafe(it) }
        return "smb://$hostPart/$encodedPath"
    }

    private fun parseSmb(parts: SplitUrlParts): ParsedDirectNetworkUri.Smb? {
        val normalizedHost = normalizeHost(parts.host) ?: return null
        val port = parts.explicitPort ?: 445

        if (containsUnsafeEncodedPathTokens(parts.rawPath)) return null
        val segments = normalizePathSegments(parts.rawPath) ?: return null
        // smb://host/share/file.mkv 至少需要 share + 文件路径
        if (segments.size < 2) return null

        val share = segments.first()
        val relSegments = segments.drop(1)
        val relativePath = relSegments.joinToString("/")
        val fileName = relSegments.last()

        val (domain, username, password, hasCreds) = parseSmbUserInfo(parts.rawUserInfo)
        val hostPart = formatHostPort(parts.host, port, defaultPort = 445)
        val encodedPath = (listOf(share) + relSegments).joinToString("/") { encodePathSegmentSafe(it) }
        val sanitized = "smb://$hostPart/$encodedPath"

        return ParsedDirectNetworkUri.Smb(
            host = parts.host,
            normalizedHost = normalizedHost,
            port = port,
            share = share,
            relativePath = relativePath,
            domain = domain,
            username = username,
            password = password,
            hasInlineCredentials = hasCreds,
            sanitizedUrl = sanitized,
            fileName = fileName,
        )
    }

    private fun parseWebDavOrHttp(
        parts: SplitUrlParts,
        httpScheme: String,
        explicitWebDav: Boolean,
    ): ParsedDirectNetworkUri.WebDavOrHttpAuth? {
        val normalizedHost = normalizeHost(parts.host) ?: return null
        val defaultPort = if (httpScheme == "https") 443 else 80
        val port = parts.explicitPort ?: defaultPort

        if (containsUnsafeEncodedPathTokens(parts.rawPath)) return null
        val segments = normalizePathSegments(parts.rawPath) ?: return null
        val normalizedPath = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")

        val rawUserInfo = parts.rawUserInfo
        val hasCreds = !rawUserInfo.isNullOrEmpty()
        val authHeader = if (rawUserInfo != null && rawUserInfo.isNotEmpty()) {
            val colonIdx = rawUserInfo.indexOf(':')
            val user = decodeUrlComponentPreservingPlus(
                if (colonIdx >= 0) rawUserInfo.substring(0, colonIdx) else rawUserInfo,
            )
            val pass = if (colonIdx >= 0) {
                decodeUrlComponentPreservingPlus(rawUserInfo.substring(colonIdx + 1))
            } else {
                ""
            }
            if (hasControlChars(user) || hasControlChars(pass)) return null
            val encoded = Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))
            "Basic $encoded"
        } else {
            null
        }

        val authorityHostPort = formatHostPort(parts.host, port, defaultPort)
        val encodedPathPart = sanitizePathForHttpUrl(parts.rawPath.ifEmpty { "/" })
        val querySuffix = parts.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?${sanitizeQueryForHttpUrl(it)}" }.orEmpty()
        val playbackUrl = "$httpScheme://$authorityHostPort$encodedPathPart$querySuffix"
        val sanitizedUrl = "$httpScheme://$authorityHostPort$encodedPathPart"
        val fileName = segments.lastOrNull().orEmpty()

        return ParsedDirectNetworkUri.WebDavOrHttpAuth(
            httpScheme = httpScheme,
            normalizedHost = normalizedHost,
            port = port,
            normalizedPath = normalizedPath,
            playbackUrl = playbackUrl,
            sanitizedUrl = sanitizedUrl,
            authorizationHeader = authHeader,
            isExplicitWebDavScheme = explicitWebDav,
            hasInlineCredentials = hasCreds,
            fileName = fileName,
        )
    }

    /** 精确匹配已保存 SMB 连接：host(IDNA 小写) + port + share(忽略大小写)，且凭据可用。 */
    fun matchSavedSmbConnection(
        parsed: ParsedDirectNetworkUri.Smb,
        connections: List<SmbConnection>,
    ): SmbConnection? {
        if (parsed.hasInlineCredentials) return null
        return connections.firstOrNull { conn ->
            !conn.credentialUnavailable &&
                normalizeHost(conn.host) == parsed.normalizedHost &&
                conn.port == parsed.port &&
                conn.share.equals(parsed.share, ignoreCase = true)
        }
    }

    /**
     * 精确匹配已保存 WebDAV 连接：
     * `(scheme, IDNA lowercase host, port)` 全等 + `basePath` 严格目录边界前缀匹配（防 `/dav` 误命中 `/dav2`），
     * 多条命中时取 `basePath` 最长（最具体）的一条。
     */
    fun matchSavedWebDavConnection(
        parsed: ParsedDirectNetworkUri.WebDavOrHttpAuth,
        connections: List<WebDavConnection>,
    ): WebDavConnection? {
        if (parsed.hasInlineCredentials) return null
        return connections
            .filter { !it.credentialUnavailable }
            .mapNotNull { conn ->
                val base = parseSavedWebDavBase(conn.baseUrl) ?: return@mapNotNull null
                if (base.scheme != parsed.httpScheme || base.host != parsed.normalizedHost || base.port != parsed.port) {
                    return@mapNotNull null
                }
                if (!matchesDirectoryBoundary(parsed.normalizedPath, base.normalizedBasePath)) {
                    return@mapNotNull null
                }
                conn to base.normalizedBasePath.length
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private data class NormalizedWebDavBase(
        val scheme: String,
        val host: String,
        val port: Int,
        val normalizedBasePath: String,
    )

    private fun parseSavedWebDavBase(baseUrl: String): NormalizedWebDavBase? {
        val parts = splitNetworkUrl(baseUrl.trim()) ?: return null
        val scheme = parts.scheme.takeIf { it == "http" || it == "https" } ?: return null
        val host = normalizeHost(parts.host) ?: return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = parts.explicitPort ?: defaultPort
        if (containsUnsafeEncodedPathTokens(parts.rawPath)) return null
        val segments = normalizePathSegments(parts.rawPath) ?: return null
        val normBase = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        return NormalizedWebDavBase(scheme, host, port, normBase)
    }

    internal fun matchesDirectoryBoundary(targetNormalizedPath: String, baseNormalizedPath: String): Boolean {
        val base = baseNormalizedPath.trimEnd('/').ifEmpty { "/" }
        if (base == "/") return targetNormalizedPath.startsWith("/")
        return targetNormalizedPath == base || targetNormalizedPath.startsWith("$base/")
    }

    private data class SmbUserInfoParts(
        val domain: String,
        val username: String,
        val password: String,
        val hasCredentials: Boolean,
    )

    private fun parseSmbUserInfo(rawUserInfo: String?): SmbUserInfoParts {
        if (rawUserInfo.isNullOrEmpty()) return SmbUserInfoParts("", "", "", false)
        val colonIdx = rawUserInfo.indexOf(':')
        val userWithDomainRaw = if (colonIdx >= 0) rawUserInfo.substring(0, colonIdx) else rawUserInfo
        val passRaw = if (colonIdx >= 0) rawUserInfo.substring(colonIdx + 1) else ""
        val decodedUserWithDomain = decodeUrlComponentPreservingPlus(userWithDomainRaw)
        val decodedPass = decodeUrlComponentPreservingPlus(passRaw)
        val semiIdx = decodedUserWithDomain.indexOf(';')
        val domain = if (semiIdx >= 0) decodedUserWithDomain.substring(0, semiIdx) else ""
        val username = if (semiIdx >= 0) decodedUserWithDomain.substring(semiIdx + 1) else decodedUserWithDomain
        return SmbUserInfoParts(
            domain = domain,
            username = username,
            password = decodedPass,
            hasCredentials = username.isNotEmpty() || decodedPass.isNotEmpty(),
        )
    }

    private fun hasControlChars(text: String): Boolean =
        text.any { ch -> ch == '\r' || ch == '\n' || ch == '\u0000' || ch.code < 0x20 || ch.code == 0x7F }

    private fun containsUnsafeEncodedPathTokens(rawPath: String): Boolean {
        val lower = rawPath.lowercase()
        return "%2f" in lower || "%5c" in lower || "%00" in lower || '\\' in rawPath
    }

    /** 一次解码并执行 RFC 3986 点段校验：任何 `..` 越界段一律直接拒绝（防路径穿越伪匹配）。 */
    private fun normalizePathSegments(rawPath: String): List<String>? {
        val out = ArrayList<String>()
        for (rawSeg in rawPath.split('/')) {
            if (rawSeg.isEmpty()) continue
            val decoded = decodeUrlComponentPreservingPlus(rawSeg)
            if ('/' in decoded || '\\' in decoded || '\u0000' in decoded) return null
            when (decoded) {
                "." -> continue
                ".." -> return null
                else -> out.add(decoded)
            }
        }
        return out
    }

    /** 仅对 URL path 中不合法的未编码字符（如空格、`[` `]`、`|`、非 ASCII）做定向百分号编码，保留既有 `%XX` 与 `/`！ */
    private fun sanitizePathForHttpUrl(rawPath: String): String =
        encodeUnsafeUrlChars(rawPath, allowSlash = true, allowQueryChars = false)

    private fun sanitizeQueryForHttpUrl(rawQuery: String): String =
        encodeUnsafeUrlChars(rawQuery, allowSlash = true, allowQueryChars = true)

    private fun encodePathSegmentSafe(segment: String): String {
        val sb = StringBuilder(segment.length)
        for (b in segment.toByteArray(Charsets.UTF_8)) {
            val ch = b.toInt() and 0xFF
            val c = ch.toChar()
            if (c.isLetterOrDigit() || c in "-._~!$&'()*+,;=:@") {
                sb.append(c)
            } else {
                sb.append('%').append(HEX[(ch ushr 4) and 0xF]).append(HEX[ch and 0xF])
            }
        }
        return sb.toString()
    }

    private fun encodeUnsafeUrlChars(raw: String, allowSlash: Boolean, allowQueryChars: Boolean): String {
        val sb = StringBuilder(raw.length + 16)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length && isHexDigit(raw[i + 1]) && isHexDigit(raw[i + 2])) {
                sb.append(raw, i, i + 3)
                i += 3
                continue
            }
            val safe = (c.code in 0x21..0x7E) && (
                c.isLetterOrDigit() ||
                    c in "-._~!$&'()*+,;=:@" ||
                    (allowSlash && c == '/') ||
                    (allowQueryChars && c == '?')
                )
            if (safe) {
                sb.append(c)
            } else {
                for (b in c.toString().toByteArray(Charsets.UTF_8)) {
                    val v = b.toInt() and 0xFF
                    sb.append('%').append(HEX[(v ushr 4) and 0xF]).append(HEX[v and 0xF])
                }
            }
            i += 1
        }
        return sb.toString()
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    internal fun normalizeHost(rawHost: String): String? {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            return trimmed.lowercase()
        }
        return runCatching { IDN.toASCII(trimmed).lowercase() }.getOrNull()
    }

    private fun formatHostPort(rawHost: String, port: Int, defaultPort: Int): String {
        val hostFormatted = if (':' in rawHost && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
        return if (port == defaultPort) hostFormatted else "$hostFormatted:$port"
    }

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
}
