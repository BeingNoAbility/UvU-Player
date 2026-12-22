package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.ktor.client.HttpClient

/**
 * 创建 WebDAV 专用 HTTP 客户端：
 * - 默认严格系统 CA，仅当显式声明单连接自签时启用 `(host, port)` 源级放行；
 * - 关闭底层自动重定向，由 [WebDavClient] 逐跳受控跟随（放行 HTTP->HTTPS 升级、禁 HTTPS->HTTP 降级、
 *   跨源 302 严格剥离 Authorization 与全部 Keystore 加密自定义请求头）。
 */
fun createHttpClient(
    baseUrl: String? = null,
    allowInsecureTls: Boolean = false,
): HttpClient {
    if (!allowInsecureTls || baseUrl.isNullOrBlank()) {
        return AppHttpTlsRuntime.createStrictClient(followRedirects = false)
    }
    return AppHttpTlsRuntime.createOriginScopedTlsClient(
        insecureOriginUrls = setOf(baseUrl),
        followRedirects = false,
    )
}
