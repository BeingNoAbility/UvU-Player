package io.github.beingnoability.uvuplayer.danmaku.render

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas

private val sharedPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    strokeJoin = Paint.Join.ROUND
    strokeCap = Paint.Cap.ROUND
    typeface = Typeface.DEFAULT
}

private var sharedTextSize = Float.NaN

internal fun DrawScope.drawDanmakuText(
    text: String,
    topLeftX: Float,
    laneTopY: Float,
    laneHeight: Float,
    fontPx: Float,
    colorRgb: Int,
    strokePx: Float,
) {
    if (text.isEmpty() || fontPx <= 0f) return
    drawIntoCanvas { canvas ->
        val p = sharedPaint
        if (sharedTextSize != fontPx) {
            p.textSize = fontPx
            sharedTextSize = fontPx
        }
        val ascent = p.ascent()
        val descent = p.descent()
        val textH = -ascent + descent
        val baseline = laneTopY + (laneHeight - textH) / 2f - ascent
        if (strokePx > 0f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = strokePx
            p.color = Color.BLACK
            canvas.nativeCanvas.drawText(text, topLeftX, baseline, p)
        }
        p.style = Paint.Style.FILL
        p.color = (0xFF shl 24) or (colorRgb and 0xFFFFFF)
        canvas.nativeCanvas.drawText(text, topLeftX, baseline, p)
    }
}

internal fun measureDanmakuTextWidth(text: String, fontPx: Float): Float {
    if (text.isEmpty() || fontPx <= 0f) return 0f
    if (sharedTextSize != fontPx) {
        sharedPaint.textSize = fontPx
        sharedTextSize = fontPx
    }
    return sharedPaint.measureText(text)
}

internal fun clearDanmakuTextLineCache() = Unit
