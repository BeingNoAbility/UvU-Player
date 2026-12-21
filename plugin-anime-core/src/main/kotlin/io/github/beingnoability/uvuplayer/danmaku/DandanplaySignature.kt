package io.github.beingnoability.uvuplayer.danmaku

import io.github.beingnoability.uvuplayer.plugin.internal.PluginCrypto

fun dandanplaySignature(
    appId: String,
    timestamp: Long,
    path: String,
    appSecret: String,
): String = PluginCrypto.sha256Base64(appId + timestamp + path + appSecret)
