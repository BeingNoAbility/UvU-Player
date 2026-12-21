package io.github.beingnoability.uvuplayer.danmaku.render

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry

class ActiveDanmaku(
    val entry: DanmakuEntry,
    val lane: Int,
    val width: Float,
    initialX: Float,
    val payload: Any? = null,
) {
    var x: Float = initialX
}
