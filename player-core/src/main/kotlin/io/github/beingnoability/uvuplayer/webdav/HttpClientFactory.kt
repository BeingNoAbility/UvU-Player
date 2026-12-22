package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.ktor.client.HttpClient

/** 创建 WebDAV 专用 HTTP 客户端：默认严格系统 CA，仅当显式声明单连接自签时启用 `(host, port)` 源级放行。 */
fun createHttpClient(
    baseUrl: String? = null,
    allowInsecureTls: Boolean = false,
): HttpClient {
    if (!allowInsecureTls || baseUrl.isNullOrBlank()) {
        return AppHttpTlsRuntime.createStrictClient(followRedirects = true)
    }
    return AppHttpTlsRuntime.createOriginScopedTlsClient(
        insecureOriginUrls = setOf(baseUrl),
        followRedirects = true,
    )
}
