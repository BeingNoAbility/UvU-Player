package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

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
private var sharedBold = false

private fun configureSharedPaint(fontPx: Float, bold: Boolean): TextPaint {
    val p = sharedPaint
    if (sharedTextSize != fontPx) {
        p.textSize = fontPx
        sharedTextSize = fontPx
    }
    if (sharedBold != bold) {
        p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        sharedBold = bold
    }
    return p
}

internal data class DanmakuDrawStyle(
    val fontPx: Float,
    val colorRgb: Int,
    val strokePx: Float,
    val bold: Boolean = false,
)

internal fun DrawScope.drawDanmakuText(
    text: String,
    topLeftX: Float,
    laneTopY: Float,
    laneHeight: Float,
    style: DanmakuDrawStyle,
) {
    if (text.isEmpty() || style.fontPx <= 0f) return
    drawIntoCanvas { canvas ->
        val p = configureSharedPaint(style.fontPx, style.bold)
        val ascent = p.ascent()
        val descent = p.descent()
        val textH = -ascent + descent
        val baseline = laneTopY + (laneHeight - textH) / 2f - ascent
        if (style.strokePx > 0f) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = style.strokePx
            p.color = Color.BLACK
            canvas.nativeCanvas.drawText(text, topLeftX, baseline, p)
        }
        p.style = Paint.Style.FILL
        p.color = (0xFF shl 24) or (style.colorRgb and 0xFFFFFF)
        canvas.nativeCanvas.drawText(text, topLeftX, baseline, p)
    }
}

internal fun measureDanmakuTextWidth(text: String, fontPx: Float, bold: Boolean = false): Float {
    if (text.isEmpty() || fontPx <= 0f) return 0f
    val p = configureSharedPaint(fontPx, bold)
    return p.measureText(text)
}

internal fun clearDanmakuTextLineCache() = Unit
