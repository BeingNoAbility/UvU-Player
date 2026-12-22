package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto

fun dandanplaySignature(
    appId: String,
    timestamp: Long,
    path: String,
    appSecret: String,
): String = SourceCrypto.sha256Base64(appId + timestamp + path + appSecret)

/** 获授权内置弹弹play 代理配置（源自授权原仓库基线提交 `dcb9329`，XOR-0x37 混淆存储）。 */
object DandanplayProxyConfig {
    private const val OBFUSCATED_URL_HEX =
        "5f434347440d18184259425056435240564e1907000506070705194f4e4d18535659535659"
    private const val OBFUSCATED_GATEWAY_API_KEY_HEX =
        "455359564d405400420f01547550706f744343706604567b720462070755766f7a5973040558070e75726204727e7b59"
    private const val OBFUSCATED_GATEWAY_USER_AGENT_HEX =
        "6259621a675b564e5245180719051904171f505e435f42551954585a1840525e4e5859504d5259465e186259621a675b564e52451e"

    private val mask: Int get() = (0x3 shl 4) or 0x7

    fun proxyUrl(): String = decodeXorHex(OBFUSCATED_URL_HEX, mask)
    fun apiKey(): String = decodeXorHex(OBFUSCATED_GATEWAY_API_KEY_HEX, mask)
    fun userAgent(): String = decodeXorHex(OBFUSCATED_GATEWAY_USER_AGENT_HEX, mask)

    private fun decodeXorHex(hex: String, mask: Int): String {
        val bytes = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            val hi = Character.digit(hex[i], 16)
            val lo = Character.digit(hex[i + 1], 16)
            bytes[i / 2] = (((hi shl 4) or lo) xor mask).toByte()
            i += 2
        }
        return bytes.decodeToString()
    }
}
