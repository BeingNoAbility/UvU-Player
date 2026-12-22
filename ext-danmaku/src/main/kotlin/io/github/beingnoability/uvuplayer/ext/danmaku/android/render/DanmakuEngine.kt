package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem

interface DanmakuEngine {
    fun load(entries: List<DanmakuItem>)
    fun clear()
    fun dispose()
    fun setConfig(config: DanmakuConfig)
    fun setRate(rate: Float) {}
    fun setPaused(paused: Boolean) {}
    fun setDisplayMetrics(density: Float, fontScalePx: Float) {}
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
