package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuEngineType

fun createDanmakuEngine(
    type: DanmakuEngineType,
    isTv: Boolean = false,
    isConstrainedMemory: Boolean = isTv,
): DanmakuEngine = when (type) {
    DanmakuEngineType.COMPOSE -> ComposeDanmakuEngine(isTv = isTv)
    DanmakuEngineType.ATLAS -> if (isTv || isConstrainedMemory) {
        // 32 位 / TV / 低内存设备：1024×4 = 16 MiB 像素预算上限
        AndroidAtlasDanmakuEngine(
            pageSize = 1024,
            maxPages = 4,
            cacheMax = 2048,
            isTv = isTv,
        )
    } else {
        // 64 位非受限内存手机：2048×2 = 32 MiB 封顶（零 128 MiB 回归，且超宽弹幕绝大多数单片容纳）
        AndroidAtlasDanmakuEngine(
            pageSize = 2048,
            maxPages = 2,
            cacheMax = 4096,
            isTv = false,
        )
    }
}
