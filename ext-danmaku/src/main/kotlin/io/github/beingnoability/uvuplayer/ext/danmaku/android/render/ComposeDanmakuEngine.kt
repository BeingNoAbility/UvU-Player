package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode

class ComposeDanmakuEngine(
    isTv: Boolean = false,
) : BaseDanmakuEngine(isTv = isTv) {

    override fun engineName(): String = "compose"

    override fun onEntriesReplaced() {
        clearDanmakuTextLineCache()
    }

    override fun activate(e: DanmakuItem, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
        val fontPx = effectiveFontSp(screenW, lastScreenH) * fontScalePx
        val width = measureDanmakuTextWidth(e.text, fontPx, bold = config.bold)
        when (e.mode) {
            DanmakuMode.SCROLL -> {
                val lane = scrollAllocator.allocate(e.timeSec, width + scrollGapPx(fontPx), baseSpeed)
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
        val fontPx = effectiveFontSp(scope.size.width, scope.size.height) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        val h = scope.size.height
        val brightness = overlayBrightness
        val bold = config.bold
        active.forEach { d ->
            val y = laneY(d.entry.mode, d.lane, h)
            val dimmedRgb = applyHdrBrightnessToRgb(d.entry.colorRgb, brightness)
            scope.drawDanmakuText(d.entry.text, d.x, y, laneHeight, fontPx, dimmedRgb, strokePx, bold = bold)
        }
    }
}
