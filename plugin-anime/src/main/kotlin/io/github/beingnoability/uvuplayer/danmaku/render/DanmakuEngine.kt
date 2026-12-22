package io.github.beingnoability.uvuplayer.danmaku.render

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry

interface DanmakuEngine {
    fun load(entries: List<DanmakuEntry>)
    fun clear()
    fun dispose()
    fun setConfig(config: DanmakuConfig)
    fun setRate(rate: Float) {}
    fun setPaused(paused: Boolean) {}
    fun setFontScalePx(px: Float) {}
    fun setDisplayMetrics(density: Float, fontScalePx: Float) {
        setFontScalePx(fontScalePx)
    }
    fun setOverlayBrightness(brightness: Float) {}
    fun onSeek(positionMs: Long)
    fun onFrame(positionMs: Long, screenW: Float, screenH: Float, deltaSec: Float): Boolean
    fun frameSchedule(): DanmakuFrameSchedule = DanmakuFrameSchedule.Continuous
    fun draw(scope: DrawScope)

    fun renderFrame(
        positionMs: Long,
        screenW: Float,
        screenH: Float,
        deltaSec: Float,
        scope: DrawScope,
    ): Boolean {
        val dirty = onFrame(positionMs, screenW, screenH, deltaSec)
        draw(scope)
        return dirty
    }
}

sealed interface DanmakuFrameSchedule {
    data object Continuous : DanmakuFrameSchedule
    data class Suspend(val wakePositionMs: Long?) : DanmakuFrameSchedule
}

internal fun prepareDanmakuEntries(entries: List<DanmakuEntry>): List<DanmakuEntry> {
    for (index in 1 until entries.size) {
        if (entries[index - 1].timeSec > entries[index].timeSec) {
            return entries.sortedBy { it.timeSec }
        }
    }
    return entries
}
