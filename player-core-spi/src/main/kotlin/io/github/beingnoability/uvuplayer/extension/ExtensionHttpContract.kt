package io.github.beingnoability.uvuplayer.extension

import io.ktor.client.HttpClient
import java.net.InetAddress

/** 已通过严格格式校验的插件可选代理配置（仅支持无凭据 http://host:port 或 socks5://host:port）。 */
public data class ValidatedPluginProxy(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    public val canonicalUrl: String get() = "$scheme://$host:$port"
}

/**
 * 严格校验插件可选网络代理地址：
 * - 留空返回 null（代表直连）；
 * - 仅允许 `http://host:port` 与 `socks5://host:port`（端口 1..65535）；
 * - 严禁 `user:pass@` 内嵌凭据、路径（除尾斜杠）、查询参数与片段。
 */
public fun parsePluginNetworkProxyUrl(raw: String?): ValidatedPluginProxy? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > 256) return null
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = trimmed.substring(0, schemeEnd).lowercase()
    if (scheme != "http" && scheme != "socks5") return null
    var authority = trimmed.substring(schemeEnd + 3)
    if (authority.endsWith('/')) authority = authority.dropLast(1)
    if (authority.isEmpty() || '@' in authority || '/' in authority || '?' in authority || '#' in authority || ' ' in authority) {
        return null
    }
    val host: String
    val portStr: String
    if (authority.startsWith('[')) {
        val closeBracket = authority.indexOf(']')
        if (closeBracket <= 1 || closeBracket + 2 > authority.length || authority[closeBracket + 1] != ':') return null
        host = authority.substring(1, closeBracket)
        portStr = authority.substring(closeBracket + 2)
    } else {
        val colonIdx = authority.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx == authority.lastIndex) return null
        host = authority.substring(0, colonIdx)
        portStr = authority.substring(colonIdx + 1)
        if (':' in host) return null
    }
    if (host.isBlank() || host.any { it.isWhitespace() }) return null
    val port = portStr.toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    return ValidatedPluginProxy(scheme = scheme, host = host, port = port)
}

/** 规范化插件代理配置字符串：空串返回 ""，合法返回规范 `scheme://host:port`，非法返回 null。 */
public fun normalizePluginNetworkProxyUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    return parsePluginNetworkProxyUrl(trimmed)?.canonicalUrl
}

/** 判断主机名是否为本机回环地址（不触发外部 DNS 查询）。 */
public fun isPluginLoopbackHost(rawHost: String?): Boolean {
    val host = rawHost?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase().orEmpty()
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0:0:0:0:0:0:0:1") {
        return true
    }
    // 仅对纯 IPv4/IPv6 字面量判断回环，严禁对域名触发主线程/网络 DNS 查询
    val isNumericLiteral = host.all { it in '0'..'9' || it == '.' } || ':' in host
    if (!isNumericLiteral) return false
    return runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)
}

/**
 * 扩展插件统一 HTTP 客户端供应契约：
 * - 默认强制 HTTPS（仅本机回环或用户显式授权的自定义镜像源允许明文 HTTP）；
 * - 严格将官方公网域名（Strict 系统 CA + 独立连接池）与用户显式授权的单源自签自定义镜像通道按 `(host, port)` 物理隔离；
 * - 支持插件作用域可选代理（物理隔离宿主 SMB/WebDAV 直连池）。
 */
public interface ExtensionHttpClientProvider {
    public fun createStrictClient(followRedirects: Boolean = false, proxyUrl: String? = null): HttpClient
    public fun createOriginScopedTlsClient(
        insecureOriginUrls: Set<String>,
        followRedirects: Boolean = false,
        proxyUrl: String? = null,
    ): HttpClient
    public fun evictOriginByUrl(url: String?) {}
}
