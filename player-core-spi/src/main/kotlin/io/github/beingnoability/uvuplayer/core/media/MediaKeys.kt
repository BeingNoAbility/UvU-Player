package io.github.beingnoability.uvuplayer.core.media

/**
 * 纯净播放记录 media_key 生成 (浏览层与 source 层共用同一公式，保证查/写一致)。
 */
object MediaKeys {
    fun webDav(connId: String, path: String): String = "webdav:$connId:$path"

    fun smb(connId: String, path: String): String = "smb:$connId:$path"

    fun local(contentUri: String): String = "local:$contentUri"

    fun external(urlOrUri: String): String = "ext:$urlOrUri"
}
