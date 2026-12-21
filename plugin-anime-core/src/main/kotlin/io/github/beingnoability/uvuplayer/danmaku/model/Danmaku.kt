package io.github.beingnoability.uvuplayer.danmaku.model

enum class DanmakuSource { DANDANPLAY, BILI, LOCAL, CUSTOM }

enum class DanmakuMode(val code: Int) {
    SCROLL(1),
    BOTTOM(4),
    TOP(5),
    REVERSE(6),
    SPECIAL(7);

    companion object {
        fun fromCode(code: Int): DanmakuMode =
            entries.firstOrNull { it.code == code } ?: SCROLL
    }
}

data class DanmakuEntry(
    val timeSec: Double,
    val mode: DanmakuMode,
    val color: Int,
    val text: String,
    val source: DanmakuSource,
    val fontSize: Int? = null,
)
