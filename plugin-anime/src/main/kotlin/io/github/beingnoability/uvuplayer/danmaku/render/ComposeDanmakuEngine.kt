package io.github.beingnoability.uvuplayer.danmaku.render

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode

class ComposeDanmakuEngine : BaseDanmakuEngine() {

    override fun engineName(): String = "compose"

    override fun onEntriesReplaced() {
        clearDanmakuTextLineCache()
    }

    override fun activate(e: DanmakuEntry, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
        val fontPx = effectiveFontSp() * fontScalePx
        val width = measureDanmakuTextWidth(e.text, fontPx)
        when (e.mode) {
            DanmakuMode.SCROLL -> {
                val lane = scrollAllocator.allocate(e.timeSec, width, baseSpeed)
                if (lane < 0) return false
                val x = (screenW - (posSec - e.timeSec) * baseSpeed).toFloat()
                active.add(ActiveDanmaku(e, lane, width, x))
            }
            DanmakuMode.TOP -> {
                val lane = topAllocator.allocate(e.timeSec, FIXED_DURATION)
                if (lane < 0) return false
                active.add(ActiveDanmaku(e, lane, width, (screenW - width) / 2f))
            }
            DanmakuMode.BOTTOM -> {
                val lane = bottomAllocator.allocate(e.timeSec, FIXED_DURATION)
                if (lane < 0) return false
                active.add(ActiveDanmaku(e, lane, width, (screenW - width) / 2f))
            }
            else -> return false
        }
        return true
    }

    override fun draw(scope: DrawScope) {
        if (active.isEmpty()) return
        val strokePx = config.strokeWidth
        val fontPx = effectiveFontSp() * fontScalePx
        val h = scope.size.height
        active.forEach { d ->
            val y = laneY(d.entry.mode, d.lane, h)
            scope.drawDanmakuText(d.entry.text, d.x, y, laneHeight, fontPx, d.entry.color, strokePx)
        }
    }
}
