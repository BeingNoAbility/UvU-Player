package io.github.beingnoability.uvuplayer.danmaku.render

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType

fun createDanmakuEngine(
    type: DanmakuEngineType,
    isTv: Boolean = false,
): DanmakuEngine = when (type) {
    DanmakuEngineType.COMPOSE -> ComposeDanmakuEngine()
    DanmakuEngineType.ATLAS -> if (isTv) {
        AndroidAtlasDanmakuEngine(
            maxPages = 4,
            cacheMax = 2048,
        )
    } else {
        AndroidAtlasDanmakuEngine()
    }
}
