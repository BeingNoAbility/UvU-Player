package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.ktor.client.HttpClient

fun createHttpClient(): HttpClient = AppHttpTlsRuntime.createCustomTlsClient(followRedirects = true)

/**
 * 仅单向同步底层 [AppHttpTlsRuntime] 的自定义 TLS 策略，绝不反向广播 [io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost]，
 * 防止与全局策略分发形成循环通知。
 */
fun setSharedHttpClientTlsInsecure(allow: Boolean) {
    AppHttpTlsRuntime.setAllowInsecure(allow)
}
