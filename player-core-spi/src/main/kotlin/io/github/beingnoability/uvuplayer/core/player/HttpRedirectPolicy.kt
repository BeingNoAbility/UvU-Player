package io.github.beingnoability.uvuplayer.core.player

public enum class HttpRedirectPolicy {
    FOLLOW,
    /**
     * 限制重定向跳数并在跨源 30x 跳转时剥离全部自定义请求头与凭据、禁止 HTTPS 降级至 HTTP
     * （由双核共享的 OkHttp 网络拦截器强制执行，用于 WebDAV 签名直链及携带外部自定义头的目标）。
     */
    FOLLOW_LIMITED,
    DENY,
}
