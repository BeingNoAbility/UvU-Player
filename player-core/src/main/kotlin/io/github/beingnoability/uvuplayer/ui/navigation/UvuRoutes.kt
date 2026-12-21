package io.github.beingnoability.uvuplayer.ui.navigation

import kotlinx.serialization.Serializable
import java.util.Base64

private const val ENCODED_ARG_PREFIX = "u_"

/**
 * 将任意路由参数（含 SAF `content://.../tree/primary%3A...`、斜杠、冒号、查询符、空串或 `"null"`）
 * 编码为仅含 `[A-Za-z0-9_-]` 的无填充 Base64URL 载荷，避免 `navigation-compose` URL 路径解析与
 * 百分号二次解码导致的参数失真或路由匹配失败。
 */
internal fun encodeNavRouteArg(raw: String): String {
    val encoded = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.toByteArray(Charsets.UTF_8))
    return ENCODED_ARG_PREFIX + encoded
}

/** 还原由 [encodeNavRouteArg] 编码的原始参数；兼容未加前缀的直接构造值。 */
internal fun decodeNavRouteArg(value: String): String {
    if (!value.startsWith(ENCODED_ARG_PREFIX)) return value
    val payload = value.removePrefix(ENCODED_ARG_PREFIX)
    return runCatching {
        String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
    }.getOrDefault(value)
}

@Serializable
data object HomeRoute

@Serializable
data class MediaBrowserRoute(
    val providerId: String,
    val itemId: String,
) {
    fun decodeProviderId(): String = decodeNavRouteArg(providerId)

    fun decodeItemId(): String = decodeNavRouteArg(itemId)

    companion object {
        fun create(providerId: String, itemId: String): MediaBrowserRoute =
            MediaBrowserRoute(
                providerId = encodeNavRouteArg(providerId),
                itemId = encodeNavRouteArg(itemId),
            )
    }
}

@Serializable
data object AboutRoute
