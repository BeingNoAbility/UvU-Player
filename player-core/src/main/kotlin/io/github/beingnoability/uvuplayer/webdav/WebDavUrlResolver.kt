package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.ktor.http.URLProtocol
import io.ktor.http.Url

data class WebDavPlaybackRequest(
    val url: String,
    val headers: Map<String, String>,
    val redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.DENY,
    val allowInsecureTls: Boolean = false,
)

private const val MAX_PROPFIND_CANDIDATES = 15

private data class PropfindVariant(
    val depth: String,
    val contentType: String,
    val includeBody: Boolean,
)

private val PROPFIND_VARIANTS = listOf(
    PropfindVariant("1", "text/xml; charset=\"utf-8\"", includeBody = true),
    PropfindVariant("0", "text/xml; charset=\"utf-8\"", includeBody = true),
    PropfindVariant("1", "text/xml; charset=\"utf-8\"", includeBody = false),
    PropfindVariant("1", "application/xml", includeBody = true),
    PropfindVariant("0", "application/xml", includeBody = true),
)

internal data class PropfindRequestCandidate(
    val baseUrl: String,
    val depth: String,
    val contentType: String,
    val includeBody: Boolean,
) {
    val description: String
        get() = "$baseUrl [Depth=$depth, Content-Type=$contentType, body=$includeBody]"
}

/**
 * 生成有限且同源的 PROPFIND 候选链。原地址已有挂载路径时不猜测子路径，避免把
 * 凭据发送到用户未配置的位置；只有纯 origin 才探测 /dav 与 /webdav。
 *
 * /dav 与 /dav/（/webdav 同理）在列目录路径拼接后请求 URL 相同，因此主动去重，
 * 最坏为 3 个地址 x 5 个变体 = 15 次，不会无限重试。
 */
internal fun buildPropfindCandidates(baseUrl: String): List<PropfindRequestCandidate> {
    val normalizedBase = baseUrl.trim().trimEnd('/')
    val parsed = WEB_DAV_BASE_URL.matchEntire(normalizedBase)
    val bases = buildList {
        add(normalizedBase)
        if (parsed != null && parsed.groupValues[3].trim('/').isEmpty()) {
            val origin = "${parsed.groupValues[1]}://${parsed.groupValues[2]}"
            add("$origin/dav")
            add("$origin/webdav")
        }
    }.distinct()

    return bases.flatMap { candidateBase ->
        PROPFIND_VARIANTS.map { variant ->
            PropfindRequestCandidate(
                baseUrl = candidateBase,
                depth = variant.depth,
                contentType = variant.contentType,
                includeBody = variant.includeBody,
            )
        }
    }.take(MAX_PROPFIND_CANDIDATES)
}

private val WEB_DAV_BASE_URL = Regex(
    pattern = "^(https?)://([^/?#]+)(/[^?#]*)?$",
    option = RegexOption.IGNORE_CASE,
)

private val ABSOLUTE_URI_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

internal fun buildWebDavRequestUrl(baseUrl: String, path: String): String {
    val safePath = sanitizeWebDavHref(baseUrl, path)
    // 服务器可能以绝对 URL href 表示子目录(https://host/dav/Anime/, RFC 4918 合法, 部分 NAS/反代常见)。
    // 无此分支会被拼成 base+绝对 URL 的双层路径致 404; 递归搜索对该 404 静默吞错, 用户只见"0 结果"。
    // 与 resolveWebDavUrl 的绝对分支同语义: 先同源校验再原样使用, 拒绝把 Basic 凭据发往异源。
    if (safePath.startsWith("http://", true) || safePath.startsWith("https://", true)) {
        return safePath
    }
    // 其它绝对 URI 前缀(如 ftp://、file://)不可能是服务器路径: 拒绝而非拼接,
    // 既避免双层路径 404, 也防止凭据发往未知 scheme。
    if (ABSOLUTE_URI_SCHEME.containsMatchIn(safePath)) {
        throw WebDavException("WebDAV server returned an unsupported absolute URL, rejected to protect Basic credentials")
    }
    // path 来源两种: 浏览用 name 拼的 mount-relative(如 /anime/); 搜索递归/跳转用
    // PROPFIND href(服务器绝对路径, 含 mount, 如 /webdav/anime/Season 1/)。后者若直接
    // base+path 会双层 mount(/webdav/webdav/...)致 404, 故含 mount 时用 origin+path。
    val base = baseUrl.trimEnd('/')
    val cleanPath = if (safePath.startsWith("/")) safePath else "/$safePath"
    val afterScheme = base.substringAfter("://")
    val host = afterScheme.substringBefore('/')
    val basePath = afterScheme.substringAfter('/', "")
    return if (basePath.isNotEmpty() &&
        (cleanPath == "/$basePath" || cleanPath.startsWith("/$basePath/"))
    ) {
        val origin = "${base.substringBefore("://")}://$host"
        "$origin$cleanPath"
    } else {
        "$base$cleanPath"
    }
}

/** 根 origin 探测到 /dav 或 /webdav 后，按实际请求目录解析服务器返回的相对 href。 */
internal fun normalizeFallbackHref(candidateBaseUrl: String, requestPath: String, href: String): String {
    if (href.startsWith('/') || href.startsWith("http://", true) || href.startsWith("https://", true)) {
        return href
    }
    val requestUrl = buildWebDavRequestUrl(candidateBaseUrl, requestPath)
    val resourceDirectory = requestUrl.substringAfter("://").substringAfter('/', "").trim('/')
    val relativeHref = href.trimStart('/')
    return if (resourceDirectory.isEmpty()) "/$relativeHref" else "/$resourceDirectory/$relativeHref"
}

/**
 * 只过滤与请求目录精确相同的 PROPFIND response。WebDAV 服务器可能不返回 self、
 * 把 self 放在任意位置，或分别使用绝对 URL、带挂载点路径、挂载点相对路径。
 */
internal fun filterWebDavSelfEntry(
    baseUrl: String,
    requestPath: String,
    entries: List<MediaEntry>,
): List<MediaEntry> {
    val requested = canonicalWebDavResourceUrl(resolveWebDavUrl(baseUrl, requestPath))
    return entries.filter { entry ->
        entry.name.isNotEmpty() &&
            canonicalWebDavResourceUrl(resolveWebDavUrl(baseUrl, entry.path)) != requested
    }
}

/**
 * 将 WebDAV 服务器返回的绝对 URL 或带挂载点前缀路径（如 `/openlist/dav/动画/x.mkv`）
 * 归一化为相对于 `baseUrl` 的逻辑浏览路径（`/动画/x.mkv`），保留 `+` 号与原始尾斜杠语义，
 * 避免搜索跳转构造重复 `/openlist/dav` 面包屑或在返回父目录时请求挂载点之外的路径。
 */
internal fun stripWebDavBaseMountPath(baseUrl: String, rawPath: String): String {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) return "/"
    val cleaned = trimmed.substringBefore('#').substringBefore('?')
    val extractedPath = if (cleaned.startsWith("http://", ignoreCase = true) ||
        cleaned.startsWith("https://", ignoreCase = true)
    ) {
        val afterScheme = cleaned.substringAfter("://")
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) "/" else afterScheme.substring(slashIdx)
    } else {
        cleaned
    }
    val hadTrailingSlash = extractedPath.endsWith('/')
    val pathSegments = extractedPath.trim('/').split('/').filter { it.isNotEmpty() }
    if (pathSegments.isEmpty()) return "/"

    val baseTrimmed = baseUrl.trim().substringBefore('#').substringBefore('?').trimEnd('/')
    val basePathRaw = if (baseTrimmed.contains("://")) {
        val afterScheme = baseTrimmed.substringAfter("://")
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) "" else afterScheme.substring(slashIdx)
    } else {
        ""
    }
    val baseDecodedSegments = basePathRaw.trim('/').split('/').filter { it.isNotEmpty() }
        .map { decodeUrlComponentPreservingPlus(it) }

    val remaining = if (baseDecodedSegments.isNotEmpty() && pathSegments.size >= baseDecodedSegments.size) {
        val matchesPrefix = baseDecodedSegments.indices.all { idx ->
            decodeUrlComponentPreservingPlus(pathSegments[idx]) == baseDecodedSegments[idx]
        }
        if (matchesPrefix) pathSegments.drop(baseDecodedSegments.size) else pathSegments
    } else {
        pathSegments
    }
    if (remaining.isEmpty()) return "/"
    val joined = "/" + remaining.joinToString("/")
    return if (hadTrailingSlash) "$joined/" else joined
}

internal fun resolveWebDavUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trimEnd('/')
    val safePath = sanitizeWebDavHref(baseUrl, path)
    return when {
        safePath.startsWith("http://", true) || safePath.startsWith("https://", true) -> {
            // 同源强制: 服务器返回的绝对 href 必须与 base 同源(协议+host+port),
            // 且禁 userinfo(N-3, 与 buildWebDavRequestUrl 共用 requireSafeAbsoluteHref)。
            // 否则后续请求(播放/哈希/下载/删除/上传)会携带 Basic 凭据发往第三方或明文链路。
            // 拒绝直接抛异常, 由调用方现有 catch(Throwable) 分支降级失败——宁可播失败不泄漏凭据。
            safePath
        }
        safePath.startsWith("/") -> {
            val afterScheme = base.substringAfter("://")
            val host = afterScheme.substringBefore('/')
            val basePath = afterScheme.substringAfter('/', "")
            val origin = "${base.substringBefore("://")}://$host"
            val normalized = normalizeWebDavPath(safePath)
            if (basePath.isNotEmpty() && (safePath == "/$basePath" || safePath.startsWith("/$basePath/"))) {
                "$origin$normalized"
            } else {
                "$base$normalized"
            }
        }
        else -> "$base/${normalizeWebDavPath(safePath)}"
    }
}

/** 使用 Ktor 结构化 URL 比较 origin；[Url.port] 会把省略端口归一为协议默认端口。 */
internal fun webDavUrlsHaveSameOrigin(first: String, second: String): Boolean {
    val firstUrl = runCatching { Url(first) }.getOrNull() ?: return false
    val secondUrl = runCatching { Url(second) }.getOrNull() ?: return false
    val firstProtocol = firstUrl.protocolOrNull
    val secondProtocol = secondUrl.protocolOrNull
    if (firstProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return false
    if (secondProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return false
    return firstProtocol == secondProtocol &&
        firstUrl.host.equals(secondUrl.host, ignoreCase = true) &&
        firstUrl.port == secondUrl.port
}

/** 解析 HTTP Location；去掉 fragment、规范化相对路径中的点段，并拒绝 userInfo/非 HTTP(S)。 */
internal fun resolveWebDavRedirectUrl(currentUrl: String, location: String?): String? {
    val target = location?.trim().orEmpty()
    if (target.isEmpty()) return null
    val base = runCatching { Url(currentUrl) }.getOrNull() ?: return null
    val baseProtocol = base.protocolOrNull
    if (baseProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return null
    val baseScheme = if (baseProtocol == URLProtocol.HTTPS) "https" else "http"

    val currentWithoutFragment = currentUrl.substringBefore('#')
    val schemeSeparator = currentWithoutFragment.indexOf("://")
    if (schemeSeparator < 0) return null
    val authorityEnd = currentWithoutFragment.indexOf('/', schemeSeparator + 3)
    val origin = if (authorityEnd < 0) currentWithoutFragment else currentWithoutFragment.substring(0, authorityEnd)
    val resolved = when {
        target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true) -> target
        target.startsWith("//") -> "$baseScheme:$target"
        target.startsWith('/') -> origin + normalizeRedirectPath(target)
        target.startsWith('?') -> origin + base.encodedPath + target
        target.startsWith('#') -> currentWithoutFragment
        else -> {
            val directory = base.encodedPath.substringBeforeLast('/', missingDelimiterValue = "") + "/"
            origin + normalizeRedirectPath(directory + target)
        }
    }.substringBefore('#')

    val parsed = runCatching { Url(resolved) }.getOrNull() ?: return null
    if (parsed.protocolOrNull !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return null
    if (parsed.user != null || parsed.password != null) return null
    if (baseProtocol == URLProtocol.HTTPS && parsed.protocolOrNull != URLProtocol.HTTPS) return null
    return parsed.toString().substringBefore('#')
}

internal fun canonicalWebDavRedirectUrl(value: String): String = runCatching {
    val parsed = Url(value)
    val protocol = parsed.protocolOrNull?.name?.lowercase().orEmpty()
    "$protocol://${parsed.host.lowercase()}:${parsed.port}${parsed.encodedPath}" +
        parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
}.getOrDefault(value.substringBefore('#'))

private fun normalizeRedirectPath(pathAndSuffix: String): String {
    val suffixIndex = pathAndSuffix.indexOfFirst { it == '?' || it == '#' }
    val rawPath = if (suffixIndex < 0) pathAndSuffix else pathAndSuffix.substring(0, suffixIndex)
    val suffix = if (suffixIndex < 0) "" else pathAndSuffix.substring(suffixIndex)
    val segments = mutableListOf<String>()
    rawPath.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments += segment
        }
    }
    val trailingSlash = rawPath.endsWith('/') && segments.isNotEmpty()
    return "/${segments.joinToString("/")}${if (trailingSlash) "/" else ""}$suffix"
}

/**
 * 绝对 href 安全校验(同源 + 禁 userinfo), 供 [resolveWebDavUrl]/[buildWebDavRequestUrl] 共用。
 * N-3: userinfo 注入(https://injected:token@host/...)在同源判定下会被放行, 注入文本随
 * playUrl 进入 mpv logcat(AAR 直写)/播放记录键; 与 MediaServerUrlPolicy 同款做法一律拒绝。
 * 错误文案不回显服务端 href(其中可能含敏感信息)。
 */
private fun requireSafeAbsoluteHref(path: String, baseUrl: String): String {
    val parsed = runCatching { Url(path) }.getOrNull()
    if (parsed?.user != null || parsed?.password != null) {
        throw WebDavException("WebDAV server returned a URL containing credentials, rejected")
    }
    if (!webDavUrlsHaveSameOrigin(path, baseUrl)) {
        throw WebDavException("WebDAV server returned a cross-origin URL, rejected to protect Basic credentials")
    }
    return path.substringBefore('#').substringBefore('?')
}

/**
 * PROPFIND href 是稳定资源身份，不能携带会话 query/fragment 进入 mediaKey、Intent、记录或同步数据。
 * 文件名中的问号必须以 `%3F` 表示，因此移除字面 query/fragment 不会破坏合法路径段。
 */
internal fun sanitizeWebDavHref(baseUrl: String, href: String): String {
    val trimmed = href.trim()
    val sanitized = when {
        trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) ->
            requireSafeAbsoluteHref(trimmed, baseUrl)
        ABSOLUTE_URI_SCHEME.containsMatchIn(trimmed) ->
            throw WebDavException("WebDAV server returned an unsupported absolute URL, rejected to protect Basic credentials")
        else -> trimmed.substringBefore('#').substringBefore('?')
    }
    if (sanitized.isEmpty()) {
        throw WebDavException("WebDAV server returned an invalid resource path")
    }
    return sanitized
}

/** 忽略查询、片段、尾斜杠、host 大小写与等价 percent-encoding，仅用于资源身份比较。 */
internal fun canonicalWebDavResourceUrl(url: String): String {
    val parsed = runCatching { Url(url) }.getOrNull()
    val protocol = parsed?.protocolOrNull
    if (parsed != null && protocol in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) {
        val scheme = if (protocol == URLProtocol.HTTPS) "https" else "http"
        return "$scheme|${parsed.host.lowercase()}|${parsed.port}|${canonicalWebDavPath(parsed.encodedPath)}"
    }
    val withoutFragment = url.substringBefore('#').substringBefore('?')
    val schemeIndex = withoutFragment.indexOf("://")
    if (schemeIndex < 0) return canonicalWebDavPath(withoutFragment)
    val scheme = withoutFragment.substring(0, schemeIndex).lowercase()
    val remainder = withoutFragment.substring(schemeIndex + 3)
    val authority = remainder.substringBefore('/').lowercase()
    val path = remainder.substringAfter('/', "")
    return "$scheme://$authority${canonicalWebDavPath("/$path")}"
}

private fun canonicalWebDavPath(path: String): String {
    val decoded = percentDecodeWebDav(path).replace('\\', '/')
    val normalized = decoded.split('/').fold(mutableListOf<String>()) { parts, segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(segment)
        }
        parts
    }
    return if (normalized.isEmpty()) "/" else "/${normalized.joinToString("/")}"
}

/**
 * 路径规范化：先 percent-decode，再按段重新编码，避免对服务器 href 重复编码。
 */
private fun normalizeWebDavPath(path: String): String =
    percentDecodeWebDav(path).split('/').joinToString("/") { percentEncodeWebDavSegment(it) }

private fun percentDecodeWebDav(value: String): String {
    val out = StringBuilder()
    val bytes = ArrayList<Byte>()
    fun flushBytes() {
        if (bytes.isNotEmpty()) {
            out.append(ByteArray(bytes.size) { bytes[it] }.decodeToString())
            bytes.clear()
        }
    }
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '%' && index + 2 < value.length) {
            val byte = value.substring(index + 1, index + 3).toIntOrNull(16)
            if (byte != null) {
                bytes.add(byte.toByte())
                index += 3
                continue
            }
        }
        flushBytes()
        out.append(char)
        index++
    }
    flushBytes()
    return out.toString()
}

private val WEB_DAV_HEX_CHARS = "0123456789ABCDEF".toCharArray()

private fun percentEncodeWebDavSegment(segment: String): String {
    if (segment.isEmpty()) return ""
    val encoded = StringBuilder()
    for (byte in segment.encodeToByteArray()) {
        val unsigned = byte.toInt() and 0xFF
        val char = unsigned.toChar()
        val unreserved = unsigned in 0x30..0x39 || unsigned in 0x41..0x5A || unsigned in 0x61..0x7A ||
            char == '-' || char == '.' || char == '_' || char == '~'
        if (unreserved) {
            encoded.append(char)
        } else {
            encoded.append('%')
            encoded.append(WEB_DAV_HEX_CHARS[unsigned ushr 4])
            encoded.append(WEB_DAV_HEX_CHARS[unsigned and 0xF])
        }
    }
    return encoded.toString()
}

/**
 * WebDAV 异常。
 *
 * @param statusCode 失败对应的 HTTP 状态码(认证失败/不可重试响应/候选链耗尽时的最后响应码)。
 *   纯连接异常/超时/响应体超限等拿不到服务器响应的场景为 null。调用方应据此字段做分支(T2-m1),
 *   不要匹配 message 子串——失败消息内嵌 URL, 地址含 404/405 等数字时会误判。
 */
class WebDavException(
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null,
) : Exception(message, cause)
