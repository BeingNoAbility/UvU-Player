package io.github.beingnoability.uvuplayer.core.media

/**
 * 纯净播放记录 media_key 生成 (浏览层与 source 层共用同一公式，保证查/写一致)。
 */
public object MediaKeys {
    public fun webDav(connId: String, path: String): String = "webdav:$connId:$path"

    public fun smb(connId: String, path: String): String = "smb:$connId:$path"

    public fun local(contentUri: String): String = "local:$contentUri"

    public fun external(urlOrUri: String): String = "ext:$urlOrUri"
}
