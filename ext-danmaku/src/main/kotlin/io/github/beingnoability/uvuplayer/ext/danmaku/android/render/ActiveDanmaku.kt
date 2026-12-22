package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem

class ActiveDanmaku(
    val entry: DanmakuItem,
    val lane: Int,
    val width: Float,
    initialX: Float,
    val payload: Any? = null,
) {
    var x: Float = initialX
}
