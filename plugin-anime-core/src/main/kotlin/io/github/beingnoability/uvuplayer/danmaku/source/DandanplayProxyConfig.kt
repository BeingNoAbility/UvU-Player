package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.core.security.GATEWAY_CLIENT_MASK
import io.github.beingnoability.uvuplayer.core.security.OBFUSCATED_GATEWAY_API_KEY_HEX
import io.github.beingnoability.uvuplayer.core.security.decodeGatewayUserAgent
import io.github.beingnoability.uvuplayer.core.security.decodeObfuscatedClientValue

/**
 * 获授权内置弹弹play 代理配置（源自提交 `dcb9329`，XOR-0x37 混淆存储）。
 */
object DandanplayProxyConfig {
    private const val OBFUSCATED_URL_HEX =
        "5f434347440d18184259425056435240564e1907000506070705194f4e4d18535659535659"

    fun proxyUrl(): String = decodeObfuscatedClientValue(OBFUSCATED_URL_HEX, GATEWAY_CLIENT_MASK)

    fun apiKey(): String = decodeObfuscatedClientValue(OBFUSCATED_GATEWAY_API_KEY_HEX, GATEWAY_CLIENT_MASK)

    fun userAgent(): String = decodeGatewayUserAgent()
}
