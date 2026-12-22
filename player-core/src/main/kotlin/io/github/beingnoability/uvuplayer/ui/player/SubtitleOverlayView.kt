package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.ActiveSubtitleMode
import io.github.beingnoability.uvuplayer.core.subtitle.BitmapSubtitleFrame
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * 精确视频内容显示矩形（相对于播放容器像素坐标，支持非方像素 SAR、90/270° 旋转、裁剪填充与缩放）：
 * 用于将 `libass` 边距/裁切与 PGS/VobSub 位图字幕 1:1 精准锚定到视频实际画面。
 */
internal data class VideoContentRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(1f)
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

internal fun computeVideoContentRect(
    containerWidth: Int,
    containerHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    pixelWidthHeightRatio: Float = 1.0f,
    rotationDegrees: Int = 0,
    aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    zoomFactor: Float = 1.0f,
): VideoContentRect {
    val cw = containerWidth.coerceAtLeast(1).toFloat()
    val ch = containerHeight.coerceAtLeast(1).toFloat()
    val zoom = zoomFactor.coerceIn(0.5f, 3.0f)

    val rotated = (rotationDegrees % 180) != 0
    val rawW = if (videoWidth > 0) videoWidth.toFloat() else cw
    val rawH = if (videoHeight > 0) videoHeight.toFloat() else ch
    val sar = if (pixelWidthHeightRatio > 0.01f) pixelWidthHeightRatio else 1.0f

    val displayW = if (rotated) rawH else rawW * sar
    val displayH = if (rotated) rawW * sar else rawH
    val naturalAspect = (displayW / displayH.coerceAtLeast(1f)).coerceIn(0.1f, 10f)

    val targetAspect = when (aspectMode) {
        VideoAspectMode.FIT, VideoAspectMode.FILL -> naturalAspect
        VideoAspectMode.STRETCH -> cw / ch
        VideoAspectMode.RATIO_16_9 -> 16f / 9f
        VideoAspectMode.RATIO_4_3 -> 4f / 3f
    }

    val containerAspect = cw / ch
    val baseW: Float
    val baseH: Float
    when (aspectMode) {
        VideoAspectMode.STRETCH -> {
            baseW = cw
            baseH = ch
        }
        VideoAspectMode.FILL -> {
            if (containerAspect > targetAspect) {
                baseW = cw
                baseH = cw / targetAspect
            } else {
                baseH = ch
                baseW = ch * targetAspect
            }
        }
        else -> {
            if (containerAspect > targetAspect) {
                baseH = ch
                baseW = ch * targetAspect
            } else {
                baseW = cw
                baseH = cw / targetAspect
            }
        }
    }

    val finalW = baseW * zoom
    val finalH = baseH * zoom
    val left = (cw - finalW) * 0.5f
    val top = (ch - finalH) * 0.5f
    return VideoContentRect(left = left, top = top, right = left + finalW, bottom = top + finalH)
}

/**
 * 方向自适应 `libass` 栅格化分辨率上限（横屏 1920x1080 / 1280x720，竖屏自动交换为 1080x1920 / 720x1280），
 * 彻底杜绝竖屏容器被横屏高度上限压成 273p 模糊字幕；`syncGeometryIfNeeded` 与 Bitmap 回退路径统一复用。
 */
internal fun computeAssRenderSize(
    containerW: Int,
    containerH: Int,
    isConstrainedMemory: Boolean,
): Pair<Int, Int> {
    val cw = containerW.coerceAtLeast(1)
    val ch = containerH.coerceAtLeast(1)
    val longLimit = if (isConstrainedMemory) 1280 else 1920
    val shortLimit = if (isConstrainedMemory) 720 else 1080
    val maxRenderW = if (cw >= ch) longLimit else shortLimit
    val maxRenderH = if (cw >= ch) shortLimit else longLimit
    val scale = minOf(1.0f, maxRenderW.toFloat() / cw.toFloat(), maxRenderH.toFloat() / ch.toFloat())
    val frameW = (cw * scale).roundToInt().coerceAtLeast(64)
    val frameH = (ch * scale).roundToInt().coerceAtLeast(64)
    return frameW to frameH
}

/**
 * Plane 1 应用窗口内字幕叠加视图（独立于视频 `SurfaceView`）：
 * - API 29+ 64 位设备在 `LIBASS` 模式下使用 `TextureView` GLES `ALPHA_8` 字形图集单次绘制；
 * - API 26–28、受限 32 位电视（节省 15–24 MiB EGL 显存）、PGS/VobSub 位图字幕或 GL 异常时自动走零额外拷贝脏区 `Canvas` `View`；
 * - 由 `VideoFrameMetadataListener` 写入的 [FrameClockAnchor] + `Choreographer` VSync 驱动，`detect_change == 0` 或暂停无变更时 0 FPS 零重绘。
 */
@Composable
internal fun SubtitleOverlayView(
    subtitleEngine: SubtitleEngine?,
    mediaInfo: MediaInfo?,
    aspectMode: VideoAspectMode,
    zoomFactor: Float,
    isPlaying: Boolean,
    isConstrainedMemory: Boolean,
    frameClockAnchorProvider: () -> FrameClockAnchor?,
    fallbackPositionMsProvider: () -> Long,
    contentVersion: Long,
    modifier: Modifier = Modifier,
) {
    if (subtitleEngine == null) return
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SubtitleOverlayContainer(
                context = ctx,
                subtitleEngine = subtitleEngine,
                isConstrainedMemory = isConstrainedMemory,
                frameClockAnchorProvider = frameClockAnchorProvider,
                fallbackPositionMsProvider = fallbackPositionMsProvider,
            )
        },
        update = { container ->
            container.updateState(
                mediaInfo = mediaInfo,
                aspectMode = aspectMode,
                zoomFactor = zoomFactor,
                isPlaying = isPlaying,
                contentVersion = contentVersion,
            )
        },
        onRelease = { container ->
            container.release()
        },
    )
}

@android.annotation.SuppressLint("ViewConstructor")
private class SubtitleOverlayContainer(
    context: Context,
    private val subtitleEngine: SubtitleEngine,
    private val isConstrainedMemory: Boolean,
    private val frameClockAnchorProvider: () -> FrameClockAnchor?,
    private val fallbackPositionMsProvider: () -> Long,
) : FrameLayout(context) {

    private val useGlForAss: Boolean = Build.VERSION.SDK_INT >= 29 && !isConstrainedMemory
    private var glFailed = false

    private val canvasView = SubtitleCanvasView(context)
    private var glTextureView: AssGlTextureView? = null

    private var mediaInfo: MediaInfo? = null
    private var aspectMode: VideoAspectMode = VideoAspectMode.FIT
    private var zoomFactor: Float = 1.0f
    private var isPlaying: Boolean = false
    private var lastContentVersion: Long = -1L
    private var lastGeometryKey: String = ""

    private var assBitmap: Bitmap? = null
    private val dirtyRectBuf = IntArray(4)
    private val glMetaBuf = IntArray(3)
    private var glQuadsScratch = IntArray(256 * 7)
    private var glAtlasScratch: ByteBuffer? = null
    private var lastPgsPtsMs: Long = Long.MIN_VALUE
    private var lastPgsDimmer: Float = Float.NaN
    private var lastSubDiagKey: String = ""

    private var vsyncRunning = false
    private var released = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (released || !vsyncRunning) return
            renderOneTick(force = false)
            if (isPlaying && !released) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                vsyncRunning = false
            }
        }
    }

    init {
        setWillNotDraw(true)
        isClickable = false
        isFocusable = false
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        if (useGlForAss) {
            val tv = AssGlTextureView(
                context = context,
                onGlReady = {
                    post {
                        if (!released) {
                            lastGeometryKey = ""
                            syncGeometryIfNeeded()
                            switchVisibleLayer(subtitleEngine.currentMode, subtitleEngine.hasSecondaryAss)
                            renderOneTick(force = true)
                        }
                    }
                },
                onGlFailure = {
                    glFailed = true
                    post {
                        if (!released) {
                            lastGeometryKey = ""
                            syncGeometryIfNeeded()
                            switchVisibleLayer(subtitleEngine.currentMode, subtitleEngine.hasSecondaryAss)
                            renderOneTick(force = true)
                        }
                    }
                },
                onGlSizeChanged = {
                    post {
                        if (!released) {
                            lastGeometryKey = ""
                            syncGeometryIfNeeded()
                            subtitleEngine.forceAssRedraw()
                            renderOneTick(force = true)
                        }
                    }
                },
            )
            glTextureView = tv
            tv.visibility = GONE
            addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    fun updateState(
        mediaInfo: MediaInfo?,
        aspectMode: VideoAspectMode,
        zoomFactor: Float,
        isPlaying: Boolean,
        contentVersion: Long,
    ) {
        this.mediaInfo = mediaInfo
        this.aspectMode = aspectMode
        this.zoomFactor = zoomFactor
        val playingChanged = this.isPlaying != isPlaying
        this.isPlaying = isPlaying
        val versionChanged = contentVersion != lastContentVersion
        lastContentVersion = contentVersion

        syncGeometryIfNeeded()
        if (versionChanged || playingChanged) {
            renderOneTick(force = versionChanged)
        }
        if (isPlaying && !vsyncRunning && isAttachedToWindow) {
            startVsync()
        } else if (!isPlaying && vsyncRunning) {
            stopVsync()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastGeometryKey = ""
        syncGeometryIfNeeded()
        renderOneTick(force = true)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isPlaying) startVsync()
    }

    override fun onDetachedFromWindow() {
        stopVsync()
        super.onDetachedFromWindow()
    }

    fun release() {
        released = true
        stopVsync()
        canvasView.clearAll()
        glTextureView?.releaseGl()
        assBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        assBitmap = null
    }

    private fun startVsync() {
        if (vsyncRunning || released) return
        vsyncRunning = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopVsync() {
        if (!vsyncRunning) return
        vsyncRunning = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun estimateCurrentVideoPtsMs(): Long {
        val anchor = frameClockAnchorProvider()
        if (anchor != null && isPlaying) {
            val elapsedNs = (SystemClock.elapsedRealtimeNanos() - anchor.recordedMonoNs)
                .coerceIn(0L, 500_000_000L)
            val deltaUs = (elapsedNs / 1000L) * anchor.speed.toDouble()
            return ((anchor.presentationTimeUs + deltaUs.toLong()) / 1000L).coerceAtLeast(0L)
        }
        return fallbackPositionMsProvider().coerceAtLeast(0L)
    }

    private fun syncGeometryIfNeeded() {
        val cw = width
        val ch = height
        if (cw <= 0 || ch <= 0) return

        val info = mediaInfo
        val vidW = info?.width ?: 0
        val vidH = info?.height ?: 0
        val sar = info?.pixelWidthHeightRatio ?: 1.0f
        val rot = info?.rotation ?: 0

        val contentRect = computeVideoContentRect(
            containerWidth = cw,
            containerHeight = ch,
            videoWidth = vidW,
            videoHeight = vidH,
            pixelWidthHeightRatio = sar,
            rotationDegrees = rot,
            aspectMode = aspectMode,
            zoomFactor = zoomFactor,
        )
        canvasView.updateVideoContentRect(contentRect)

        val (frameW, frameH) = computeAssRenderSize(cw, ch, isConstrainedMemory)
        val scaleX = frameW.toFloat() / cw.toFloat()
        val scaleY = frameH.toFloat() / ch.toFloat()

        val marginL = (contentRect.left * scaleX).roundToInt()
        val marginT = (contentRect.top * scaleY).roundToInt()
        val marginR = ((cw - contentRect.right) * scaleX).roundToInt()
        val marginB = ((ch - contentRect.bottom) * scaleY).roundToInt()

        val key = "$frameW:$frameH:$vidW:$vidH:$marginT:$marginB:$marginL:$marginR:$sar"
        if (key == lastGeometryKey) return
        lastGeometryKey = key

        subtitleEngine.setFrameGeometry(
            frameW = frameW,
            frameH = frameH,
            storageW = vidW,
            storageH = vidH,
            marginT = marginT,
            marginB = marginB,
            marginL = marginL,
            marginR = marginR,
            useMargins = true,
            par = sar.toDouble(),
        )
        glTextureView?.updateFrameSize(frameW, frameH)
    }

    private fun switchVisibleLayer(mode: ActiveSubtitleMode, hasSecondaryAss: Boolean) {
        val anyAss = mode == ActiveSubtitleMode.LIBASS || hasSecondaryAss
        val hasNonAssPrimary = mode == ActiveSubtitleMode.PGS ||
            mode == ActiveSubtitleMode.VOBSUB ||
            mode == ActiveSubtitleMode.TEXT_CUES
        val glTv = glTextureView
        val wantGl = anyAss && useGlForAss && !glFailed && glTv != null
        if (glTv != null) {
            // Keep TextureView VISIBLE while any libass layer (primary or secondary) is active;
            // keep CanvasView visible whenever non-ASS primary (PGS/VobSub/TEXT_CUES) is active OR EGL isn't ready.
            glTv.visibility = if (wantGl) VISIBLE else GONE
        }
        val glActive = wantGl && glTv.isGlReady
        if (glActive) {
            // Clear any fallback first-frame ASS bitmap painted before EGL became ready so it never ghosts underneath live GL subtitles.
            canvasView.setAssBitmap(null)
        }
        canvasView.visibility = if (glActive && !hasNonAssPrimary) GONE else VISIBLE
        if (PlaybackDiagLog.isEnabled()) {
            val surfaceLabel = when {
                !anyAss && !hasNonAssPrimary -> "none"
                glActive && hasNonAssPrimary -> "canvas+gl_dual"
                glActive -> "gl_atlas"
                else -> "canvas_dirty"
            }
            val fonts = subtitleEngine.embeddedFontCount
            val dim = subtitleEngine.currentHdrDimmer
            val diagKey = "$mode|$hasSecondaryAss|$surfaceLabel|$fonts|${(dim * 100).roundToInt()}"
            if (diagKey != lastSubDiagKey) {
                lastSubDiagKey = diagKey
                PlaybackDiagLog.subtitle(
                    mode = if (hasSecondaryAss) "${mode.name.lowercase()}+sec" else mode.name.lowercase(),
                    surface = surfaceLabel,
                    fonts = fonts,
                    hdrDim = dim,
                )
            }
        }
    }

    private fun renderOneTick(force: Boolean) {
        if (released || width <= 0 || height <= 0) return
        val mode = subtitleEngine.currentMode
        val hasSecondaryAss = subtitleEngine.hasSecondaryAss
        val anyAss = mode == ActiveSubtitleMode.LIBASS || hasSecondaryAss
        val hasNonAssPrimary = mode == ActiveSubtitleMode.PGS ||
            mode == ActiveSubtitleMode.VOBSUB ||
            mode == ActiveSubtitleMode.TEXT_CUES

        switchVisibleLayer(mode, hasSecondaryAss)

        if (!anyAss && !hasNonAssPrimary) {
            lastPgsPtsMs = Long.MIN_VALUE
            lastPgsDimmer = Float.NaN
            if (force || canvasView.hasContent) {
                canvasView.clearAll()
                glTextureView?.clearFrame()
            }
            return
        }

        val ptsMs = estimateCurrentVideoPtsMs()
        val style = subtitleEngine.currentStyleConfig
        when (mode) {
            ActiveSubtitleMode.PGS, ActiveSubtitleMode.VOBSUB -> renderBitmapSub(ptsMs, force, style.position)
            ActiveSubtitleMode.TEXT_CUES -> {
                canvasView.setTextCues(
                    lines = subtitleEngine.currentFallbackCueLines(),
                    hdrDimmer = subtitleEngine.currentHdrDimmer,
                    style = style,
                )
            }
            ActiveSubtitleMode.LIBASS, ActiveSubtitleMode.NONE -> {
                canvasView.clearNonAssPrimary()
            }
        }

        if (anyAss) {
            renderLibAss(ptsMs)
        } else {
            canvasView.setAssBitmap(null)
            glTextureView?.clearFrame()
        }
    }

    private fun renderLibAss(ptsMs: Long) {
        val glTv = glTextureView
        if (useGlForAss && !glFailed && glTv != null && glTv.isGlReady) {
            val status = subtitleEngine.renderAssGlAtlasAtomic(ptsMs, glMetaBuf) { quadCount, bytesNeeded ->
                if (glQuadsScratch.size < quadCount * 7) {
                    glQuadsScratch = IntArray(quadCount * 7)
                }
                var atlasBuf = glAtlasScratch
                if (atlasBuf == null || atlasBuf.capacity() < bytesNeeded) {
                    atlasBuf = ByteBuffer.allocateDirect(bytesNeeded)
                    glAtlasScratch = atlasBuf
                }
                atlasBuf.clear()
                glQuadsScratch to atlasBuf
            }
            when (status) {
                SubtitleEngine.RENDER_LOCK_BUSY -> {
                    // 后台字体注入/样本写入短暂持锁：绝不跌落到隐藏的 Bitmap 路径分配 8 MiB 堆；暂停态补一次重绘
                    if (!isPlaying) post { if (!released) renderOneTick(force = true) }
                    return
                }
                UvuLibAssBridge.RENDER_UNCHANGED -> return
                UvuLibAssBridge.RENDER_CLEARED -> {
                    glTv.clearFrame()
                    return
                }
                UvuLibAssBridge.RENDER_RENDERED -> {
                    val quadCount = glMetaBuf[0]
                    val atlasW = glMetaBuf[1]
                    val atlasH = glMetaBuf[2]
                    val atlasBuf = glAtlasScratch
                    if (quadCount > 0 && atlasW > 0 && atlasH > 0 && atlasBuf != null &&
                        glTv.drawAtlasFrame(quadCount, glQuadsScratch, atlasW, atlasH, atlasBuf)
                    ) {
                        return
                    }
                    glFailed = true
                    glTv.releaseGl()
                    switchVisibleLayer(subtitleEngine.currentMode, subtitleEngine.hasSecondaryAss)
                    subtitleEngine.forceAssRedraw()
                }
                else -> {
                    // Pathological atlas overflow -> transparently fall back to Bitmap path for this session
                    glFailed = true
                    glTv.releaseGl()
                    switchVisibleLayer(subtitleEngine.currentMode, subtitleEngine.hasSecondaryAss)
                    subtitleEngine.forceAssRedraw()
                }
            }
        }

        // Dirty-rect premultiplied Bitmap direct C write path（与 syncGeometryIfNeeded 共用方向自适应分辨率计算）
        val (targetW, targetH) = computeAssRenderSize(width, height, isConstrainedMemory)

        var bmp = assBitmap
        if (bmp == null || bmp.isRecycled || bmp.width != targetW || bmp.height != targetH) {
            bmp?.let { if (!it.isRecycled) it.recycle() }
            bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            assBitmap = bmp
            // 新建空白 Bitmap 时确保 libass 不会因 detect_change==0 返回 UNCHANGED 而漏绘首帧
            subtitleEngine.forceAssRedraw()
        }

        val status = subtitleEngine.renderAssToBitmap(ptsMs, bmp, dirtyRectBuf)
        when (status) {
            SubtitleEngine.RENDER_LOCK_BUSY -> {
                if (!isPlaying) post { if (!released) renderOneTick(force = true) }
            }
            UvuLibAssBridge.RENDER_UNCHANGED -> Unit
            UvuLibAssBridge.RENDER_CLEARED -> canvasView.setAssBitmap(null)
            UvuLibAssBridge.RENDER_RENDERED -> canvasView.setAssBitmap(bmp)
        }
    }

    private fun renderBitmapSub(ptsMs: Long, force: Boolean, subPos: Int) {
        val dimmer = subtitleEngine.currentHdrDimmer
        val frame = subtitleEngine.renderBitmapSubtitleFrame(ptsMs)
        val framePts = frame?.ptsMs ?: Long.MIN_VALUE
        if (!force && framePts == lastPgsPtsMs && dimmer == lastPgsDimmer) {
            canvasView.setBitmapSubPos(subPos)
            return
        }
        lastPgsPtsMs = framePts
        lastPgsDimmer = dimmer
        canvasView.setBitmapFrame(frame, subPos)
    }
}

private class SubtitleCanvasView(context: Context) : View(context) {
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
    private var textStyle: io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig =
        io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig()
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
        style: io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig,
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

        canvas.save()
        canvas.translate(leftX, topY)
        if (!textStyle.backgroundBox && textStrokePaint.strokeWidth > 0.2f) {
            val strokeLayout = StaticLayout.Builder.obtain(joined, 0, joined.length, textStrokePaint, maxLayoutW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.18f)
                .setIncludePad(false)
                .build()
            strokeLayout.draw(canvas)
        }
        fillLayout.draw(canvas)
        canvas.restore()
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
                canvas.save()
                canvas.clipRect(
                    videoRect.left + clip.left * sx,
                    videoRect.top + clip.top * sy + appliedShiftY,
                    videoRect.left + clip.right * sx,
                    videoRect.top + clip.bottom * sy + appliedShiftY,
                )
                canvas.drawBitmap(item.bitmap, item.srcRect, dstRectF, paint)
                canvas.restore()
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

/**
 * API 29+ 64 位设备专用 GLES2 `ALPHA_8` 纹理图集 `TextureView`（零软件混合 CPU 开销）；
 * 任意 EGL / Shader 异常时自动通知容器无缝回退至 [SubtitleCanvasView]。
 */
@android.annotation.SuppressLint("ViewConstructor")
private class AssGlTextureView(
    context: Context,
    private val onGlReady: () -> Unit,
    private val onGlFailure: () -> Unit,
    private val onGlSizeChanged: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var aPosLoc = -1
    private var aUvLoc = -1
    private var aColorLoc = -1
    private var uTexLoc = -1

    private var surfaceW = 0
    private var surfaceH = 0
    private var assFrameW = 1920
    private var assFrameH = 1080
    private var vertexBuf: FloatBuffer? = null

    @Volatile var isGlReady = false
        private set

    init {
        isOpaque = false
        isClickable = false
        isFocusable = false
        surfaceTextureListener = this
    }

    fun updateFrameSize(frameW: Int, frameH: Int) {
        assFrameW = frameW.coerceAtLeast(1)
        assFrameH = frameH.coerceAtLeast(1)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceW = width
        surfaceH = height
        if (!initEglAndGl(surface)) {
            releaseGl()
            onGlFailure()
        } else {
            clearFrame()
            onGlReady()
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceW = width
        surfaceH = height
        onGlSizeChanged()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        releaseGl()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    fun clearFrame() {
        if (!isGlReady || eglSurface == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return
        try {
            GLES20.glViewport(0, 0, surfaceW.coerceAtLeast(1), surfaceH.coerceAtLeast(1))
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } finally {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
    }

    fun drawAtlasFrame(
        quadCount: Int,
        quads: IntArray,
        atlasW: Int,
        atlasH: Int,
        atlasBuf: ByteBuffer,
    ): Boolean {
        if (!isGlReady || eglSurface == EGL14.EGL_NO_SURFACE || quadCount <= 0) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

        var glErrorHit = false
        try {
            GLES20.glViewport(0, 0, surfaceW.coerceAtLeast(1), surfaceH.coerceAtLeast(1))
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            atlasBuf.position(0)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_ALPHA,
                atlasW,
                atlasH,
                0,
                GLES20.GL_ALPHA,
                GLES20.GL_UNSIGNED_BYTE,
                atlasBuf,
            )
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                glErrorHit = true
                return false
            }

            // 6 vertices per quad, 8 floats per vertex: (x, y, u, v, r, g, b, a)
            val floatsNeeded = quadCount * 6 * 8
            var vb = vertexBuf
            if (vb == null || vb.capacity() < floatsNeeded) {
                vb = ByteBuffer.allocateDirect(floatsNeeded * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                vertexBuf = vb
            }
            vb.clear()

            val invFw = 2.0f / assFrameW.toFloat()
            val invFh = 2.0f / assFrameH.toFloat()
            val invAw = 1.0f / atlasW.toFloat()
            val invAh = 1.0f / atlasH.toFloat()

            for (i in 0 until quadCount) {
                val base = i * 7
                val x0 = quads[base].toFloat() * invFw - 1.0f
                val y0 = 1.0f - quads[base + 1].toFloat() * invFh
                val x1 = (quads[base] + quads[base + 2]).toFloat() * invFw - 1.0f
                val y1 = 1.0f - (quads[base + 1] + quads[base + 3]).toFloat() * invFh

                val u0 = quads[base + 4].toFloat() * invAw
                val v0 = quads[base + 5].toFloat() * invAh
                val u1 = (quads[base + 4] + quads[base + 2]).toFloat() * invAw
                val v1 = (quads[base + 5] + quads[base + 3]).toFloat() * invAh

                val rgba = quads[base + 6]
                val r = ((rgba ushr 24) and 0xFF) / 255f
                val g = ((rgba ushr 16) and 0xFF) / 255f
                val b = ((rgba ushr 8) and 0xFF) / 255f
                val a = (rgba and 0xFF) / 255f

                // Triangle 1: (x0,y0) (x0,y1) (x1,y0)
                putVertex(vb, x0, y0, u0, v0, r, g, b, a)
                putVertex(vb, x0, y1, u0, v1, r, g, b, a)
                putVertex(vb, x1, y0, u1, v0, r, g, b, a)
                // Triangle 2: (x1,y0) (x0,y1) (x1,y1)
                putVertex(vb, x1, y0, u1, v0, r, g, b, a)
                putVertex(vb, x0, y1, u0, v1, r, g, b, a)
                putVertex(vb, x1, y1, u1, v1, r, g, b, a)
            }
            vb.flip()

            GLES20.glUseProgram(program)
            GLES20.glUniform1i(uTexLoc, 0)
            GLES20.glEnable(GLES20.GL_BLEND)
            // Fragment outputs premultiplied (rgb * effA, effA) -> SRC_OVER blend
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val strideBytes = 8 * 4
            val posBuf = vb.duplicate().apply { position(0) }
            val uvBuf = vb.duplicate().apply { position(2) }
            val colBuf = vb.duplicate().apply { position(4) }

            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, strideBytes, posBuf)

            GLES20.glEnableVertexAttribArray(aUvLoc)
            GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, strideBytes, uvBuf)

            GLES20.glEnableVertexAttribArray(aColorLoc)
            GLES20.glVertexAttribPointer(aColorLoc, 4, GLES20.GL_FLOAT, false, strideBytes, colBuf)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, quadCount * 6)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            return true
        } finally {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (glErrorHit) {
                onGlFailure()
            }
        }
    }

    private fun putVertex(
        vb: FloatBuffer,
        x: Float,
        y: Float,
        u: Float,
        v: Float,
        r: Float,
        g: Float,
        b: Float,
        a: Float,
    ) {
        vb.put(x).put(y).put(u).put(v).put(r).put(g).put(b).put(a)
    }

    private fun initEglAndGl(surface: SurfaceTexture): Boolean {
        return runCatching {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false

            val cfgAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                return false
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false

            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                configs[0],
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (program == 0) return false
            aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
            aUvLoc = GLES20.glGetAttribLocation(program, "aUv")
            aColorLoc = GLES20.glGetAttribLocation(program, "aColor")
            uTexLoc = GLES20.glGetUniformLocation(program, "uTex")

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            textureId = tex[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            isGlReady = true
            true
        }.getOrDefault(false)
    }

    fun releaseGl() {
        isGlReady = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT &&
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            ) {
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                    textureId = 0
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                    program = 0
                }
            } else {
                textureId = 0
                program = 0
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            // NEVER call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): HWUI/Compose shares the default display.
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        if (v == 0 || f == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            attribute vec4 aColor;
            varying vec2 vUv;
            varying vec4 vColor;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
                vColor = aColor;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vUv;
            varying vec4 vColor;
            void main() {
                float mask = texture2D(uTex, vUv).a;
                float effA = vColor.a * mask;
                gl_FragColor = vec4(vColor.rgb * effA, effA);
            }
        """
    }
}
