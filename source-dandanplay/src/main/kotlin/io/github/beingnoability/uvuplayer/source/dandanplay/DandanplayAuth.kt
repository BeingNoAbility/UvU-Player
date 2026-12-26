package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto

fun dandanplaySignature(
    appId: String,
    timestamp: Long,
    path: String,
    appSecret: String,
): String = SourceCrypto.sha256Base64(appId + timestamp + path + appSecret)

internal data class DandanBuiltinGatewaySpec(
    val baseUrl: String,
    val apiKey: String,
) {
    val normalizedBaseUrl: String = normalizeDandanBaseUrl(baseUrl)
    val isConfigured: Boolean
        get() = normalizedBaseUrl.isNotEmpty() &&
            apiKey.isNotBlank() &&
            apiKey.toByteArray(Charsets.UTF_8).size <= MAX_GATEWAY_API_KEY_BYTES
}

internal fun defaultDandanBuiltinGatewaySpec(): DandanBuiltinGatewaySpec =
    DandanBuiltinGatewaySpec(
        baseUrl = BuiltinDandanGatewayConfig.baseUrl,
        apiKey = BuiltinDandanGatewayConfig.apiKey,
    )

/**
 * 规范化弹弹play / cfdanban 服务地址：
 * 仅去除首尾空白、尾随 `/` 与误粘尾部 `/api/v2`，绝不自动盲拼 `/dandan`，
 * 以同时兼容单域名路径前缀（`https://api.example.com/dandan`）与独立子域名（`https://dandan.example.com`）。
 */
internal fun normalizeDandanBaseUrl(raw: String): String {
    var s = raw.trim().trimEnd('/')
    if (s.lowercase().endsWith("/api/v2")) {
        s = s.dropLast("/api/v2".length).trimEnd('/')
    }
    return s
}

internal const val MAX_GATEWAY_API_KEY_BYTES: Int = 512
