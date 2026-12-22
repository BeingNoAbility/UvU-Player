package io.github.beingnoability.uvuplayer.core.player

enum class HttpRedirectPolicy {
    FOLLOW,
    /** 仅用于已经移除认证头的临时地址，显式限制 FFmpeg 最多继续跟随 5 跳。 */
    FOLLOW_LIMITED,
    DENY,
}
