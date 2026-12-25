package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.subtitle.BitmapSubtitleFrame
import kotlin.math.roundToInt

/**
 * 零额外拷贝脏区 `Canvas` 字幕渲染视图：
 * 承接 PGS / VobSub 位图字幕、纯文本回退字幕（`TEXT_CUES`）以及低版本/受限内存或 GL 异常时的 `libass` 位图回退层。
 */
internal class SubtitleCanvasView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textStrokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val boxBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x99000000.toInt()
    }
    private var assBitmap: Bitmap? = null
    private var bitmapFrame: BitmapSubtitleFrame? = null
    private var bitmapSubPos: Int = 100
    private var textCueLines: List<String> = emptyList()
    private var textHdrDimmer: Float = 1.0f
    private var textStyle: SubtitleStyleConfig = SubtitleStyleConfig()
    private var videoRect = VideoContentRect(0f, 0f, 1f, 1f)
    private val dstRectF = RectF()
    private val boxRectF = RectF()
    private val fullDstRect = Rect()

    val hasContent: Boolean
        get() = assBitmap != null || (bitmapFrame?.items?.isNotEmpty() == true) || textCueLines.isNotEmpty()

    init {
        isClickable = false
        isFocusable = false
    }

    fun updateVideoContentRect(rect: VideoContentRect) {
        videoRect = rect
    }

    fun setAssBitmap(bmp: Bitmap?) {
        if (assBitmap === bmp && bmp == null) return
        assBitmap = bmp
        invalidate()
    }

    fun clearNonAssPrimary() {
        if (bitmapFrame != null || textCueLines.isNotEmpty()) {
            bitmapFrame = null
            textCueLines = emptyList()
            invalidate()
        }
    }

    fun setBitmapSubPos(subPos: Int) {
        val clamped = subPos.coerceIn(0, 100)
        if (bitmapSubPos != clamped) {
            bitmapSubPos = clamped
            if (bitmapFrame != null) invalidate()
        }
    }

    fun setBitmapFrame(frame: BitmapSubtitleFrame?, subPos: Int = 100) {
        textCueLines = emptyList()
        bitmapFrame = frame
        bitmapSubPos = subPos.coerceIn(0, 100)
        invalidate()
    }

    fun setTextCues(
        lines: List<String>,
        hdrDimmer: Float,
        style: SubtitleStyleConfig,
    ) {
        if (bitmapFrame == null &&
            textCueLines == lines &&
            textHdrDimmer == hdrDimmer &&
            textStyle == style
        ) {
            return
        }
        bitmapFrame = null
        textCueLines = lines
        textHdrDimmer = hdrDimmer
        textStyle = style
        invalidate()
    }

    fun clearAll() {
        if (assBitmap != null || bitmapFrame != null || textCueLines.isNotEmpty()) {
            assBitmap = null
            bitmapFrame = null
            textCueLines = emptyList()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        // 1. Primary non-ASS layer (PGS / VobSub / TEXT_CUES) drawn underneath secondary/primary libass
        if (textCueLines.isNotEmpty()) {
            drawTextCues(canvas)
        } else {
            val frame = bitmapFrame
            if (frame != null && frame.items.isNotEmpty() && frame.canvasWidth > 0 && frame.canvasHeight > 0) {
                drawBitmapSubtitleFrame(canvas, frame)
            }
        }

        // 2. libass layer (primary ASS, dual merged ASS, or secondary ASS over PGS/VobSub/TEXT_CUES)
        val ass = assBitmap
        if (ass != null && !ass.isRecycled) {
            fullDstRect.set(0, 0, width, height)
            canvas.drawBitmap(ass, null, fullDstRect, paint)
        }
    }

    private fun drawTextCues(canvas: Canvas) {
        val baseHeight = videoRect.height.takeIf { it > 1f } ?: height.toFloat()
        val baseWidth = videoRect.width.takeIf { it > 1f } ?: width.toFloat()
        val textSizePx = (baseHeight * 0.048f * textStyle.scale.coerceIn(0.5f, 2.5f)).coerceIn(18f, 104f)
        val dim = textHdrDimmer.coerceIn(0.4f, 1.0f)
        val baseColor = parseHexColorArgb(textStyle.color, 0xFFFFFFFF.toInt())
        val r = (android.graphics.Color.red(baseColor) * dim).roundToInt().coerceIn(0, 255)
        val g = (android.graphics.Color.green(baseColor) * dim).roundToInt().coerceIn(0, 255)
        val b = (android.graphics.Color.blue(baseColor) * dim).roundToInt().coerceIn(0, 255)

        textFillPaint.textSize = textSizePx
        textFillPaint.isFakeBoldText = textStyle.bold
        textFillPaint.color = android.graphics.Color.argb(255, r, g, b)

        textStrokePaint.textSize = textSizePx
        textStrokePaint.isFakeBoldText = textStyle.bold
        textStrokePaint.strokeWidth = (textSizePx * 0.06f * textStyle.borderSize.coerceIn(0f, 5f)).coerceIn(0f, 10f)
        textStrokePaint.color = android.graphics.Color.argb(225, 0, 0, 0)

        val joined = textCueLines.joinToString("\n")
        val maxLayoutW = (baseWidth * 0.90f).roundToInt().coerceAtLeast(64)
        val fillLayout = StaticLayout.Builder.obtain(joined, 0, joined.length, textFillPaint, maxLayoutW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.18f)
            .setIncludePad(false)
            .build()

        val marginY = (baseHeight * 0.055f).coerceAtLeast(14f)
        val availableVertical = (baseHeight - marginY * 2f - fillLayout.height).coerceAtLeast(0f)
        val posFraction = (textStyle.position.coerceIn(0, 100) / 100f)
        val topY = videoRect.top + marginY + availableVertical * posFraction
        val leftX = videoRect.left + (baseWidth - maxLayoutW) * 0.5f

        if (textStyle.backgroundBox) {
            var maxLineW = 0f
            for (i in 0 until fillLayout.lineCount) {
                val w = fillLayout.getLineWidth(i)
                if (w > maxLineW) maxLineW = w
            }
            val padH = (textSizePx * 0.42f).coerceIn(8f, 24f)
            val padV = (textSizePx * 0.22f).coerceIn(4f, 14f)
            val boxCenterX = videoRect.left + baseWidth * 0.5f
            boxRectF.set(
                (boxCenterX - maxLineW * 0.5f - padH).coerceAtLeast(videoRect.left),
                (topY - padV).coerceAtLeast(videoRect.top),
                (boxCenterX + maxLineW * 0.5f + padH).coerceAtMost(videoRect.right),
                (topY + fillLayout.height + padV).coerceAtMost(videoRect.bottom),
            )
            val radius = (textSizePx * 0.2f).coerceIn(4f, 12f)
            canvas.drawRoundRect(boxRectF, radius, radius, boxBgPaint)
        }

        canvas.withTranslation(leftX, topY) {
            if (!textStyle.backgroundBox && textStrokePaint.strokeWidth > 0.2f) {
                val strokeLayout = StaticLayout.Builder.obtain(joined, 0, joined.length, textStrokePaint, maxLayoutW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.18f)
                    .setIncludePad(false)
                    .build()
                strokeLayout.draw(this)
            }
            fillLayout.draw(this)
        }
    }

    private fun drawBitmapSubtitleFrame(canvas: Canvas, frame: BitmapSubtitleFrame) {
        val sx = videoRect.width / frame.canvasWidth.toFloat()
        val sy = videoRect.height / frame.canvasHeight.toFloat()
        val shiftFrac = (100 - bitmapSubPos.coerceIn(0, 100)) / 100f
        val yOffsetPx = -shiftFrac * videoRect.height * 0.72f

        for (item in frame.items) {
            if (item.bitmap.isRecycled) continue
            val srcW = item.srcRect?.width() ?: item.bitmap.width
            val srcH = item.srcRect?.height() ?: item.bitmap.height
            val drawW = srcW * sx
            val drawH = srcH * sy
            val dx = videoRect.left + item.destX * sx
            val rawDy = videoRect.top + item.destY * sy
            val dy = if (shiftFrac > 0.001f) {
                (rawDy + yOffsetPx).coerceIn(videoRect.top, (videoRect.bottom - drawH).coerceAtLeast(videoRect.top))
            } else {
                rawDy
            }
            val appliedShiftY = dy - rawDy
            dstRectF.set(dx, dy, dx + drawW, dy + drawH)

            val clip = item.clipRect
            if (clip != null) {
                canvas.withClip(
                    videoRect.left + clip.left * sx,
                    videoRect.top + clip.top * sy + appliedShiftY,
                    videoRect.left + clip.right * sx,
                    videoRect.top + clip.bottom * sy + appliedShiftY,
                ) {
                    drawBitmap(item.bitmap, item.srcRect, dstRectF, paint)
                }
            } else {
                canvas.drawBitmap(item.bitmap, item.srcRect, dstRectF, paint)
            }
        }
    }

    private fun parseHexColorArgb(raw: String, fallback: Int): Int {
        val clean = raw.trim().removePrefix("#")
        return when (clean.length) {
            6 -> (0xFF shl 24) or (clean.toIntOrNull(16) ?: (fallback and 0xFFFFFF))
            8 -> clean.toLongOrNull(16)?.toInt() ?: fallback
            else -> fallback
        }
    }
}
