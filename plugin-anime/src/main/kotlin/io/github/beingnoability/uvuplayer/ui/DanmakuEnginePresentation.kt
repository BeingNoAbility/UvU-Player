package io.github.beingnoability.uvuplayer.ui

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType

internal data class DanmakuEnginePresentation(
    val type: DanmakuEngineType,
    val label: String,
)

internal val danmakuEnginePresentations = listOf(
    DanmakuEnginePresentation(DanmakuEngineType.ATLAS, "Atlas 批渲染（推荐）"),
    DanmakuEnginePresentation(DanmakuEngineType.COMPOSE, "Canvas 原生（兼容）"),
)

internal const val danmakuEngineBriefSummary =
    "默认 Atlas 图集批渲染流畅省电；如个别设备字形异常可切换 Canvas 原生绘制。"

internal val danmakuEngineDetailsText = danmakuEngineBriefSummary
