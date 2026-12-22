package io.github.beingnoability.uvuplayer.danmaku.model

enum class DanmakuEngineType { COMPOSE, ATLAS }

fun String?.toSupportedDanmakuEngineType(): DanmakuEngineType = when (this) {
    DanmakuEngineType.COMPOSE.name -> DanmakuEngineType.COMPOSE
    else -> DanmakuEngineType.ATLAS
}

data class DanmakuConfig(
    val enabled: Boolean = true,
    val opacity: Float = 1.0f,
    val fontSize: Float = 0f,
    val displayArea: Float = 0.75f,
    val speedMultiplier: Float = 1.0f,
    val strokeWidth: Float = 2.0f,
    val hideScroll: Boolean = false,
    val hideTop: Boolean = false,
    val hideBottom: Boolean = false,
    val hideColored: Boolean = false,
    val mergeDuplicates: Boolean = true,
    val bold: Boolean = false,
    val blockedKeywords: List<String> = emptyList(),
    val timeOffsetSec: Double = 0.0,
    val engineType: DanmakuEngineType = DanmakuEngineType.ATLAS,
    val maxOnScreen: Int = 0,
)
