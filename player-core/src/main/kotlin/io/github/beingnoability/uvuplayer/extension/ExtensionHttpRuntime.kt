package io.github.beingnoability.uvuplayer.extension

import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.ktor.client.HttpClient
import okhttp3.ConnectionPool

/**
 * 面向扩展插件的 HTTP/TLS 门面：
 * - 默认强制 HTTPS（仅本机回环或用户显式授权自定义镜像源放行明文 HTTP）；
 * - 严格按 `(host, port)` 源级隔离自签证书与插件代理连接池。
 */
internal object ExtensionHttpTlsRuntime : ExtensionHttpClientProvider {
    override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
        AppHttpTlsRuntime.createPluginStrictClient(followRedirects = followRedirects, proxyUrl = proxyUrl)

    override fun createOriginScopedTlsClient(
        insecureOriginUrls: Set<String>,
        followRedirects: Boolean,
        proxyUrl: String?,
    ): HttpClient = AppHttpTlsRuntime.createPluginOriginScopedTlsClient(
        insecureOriginUrls = insecureOriginUrls,
        followRedirects = followRedirects,
        proxyUrl = proxyUrl,
    )

    override fun evictOriginByUrl(url: String?) {
        AppHttpTlsRuntime.evictOriginByUrl(url)
    }

    internal fun inspectIsolationSnapshot(): Pair<ConnectionPool, ConnectionPool> =
        AppHttpTlsRuntime.inspectIsolationSnapshot()
}
