package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import io.github.beingnoability.uvuplayer.core.nativebridge.AssFrameGeometry
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.core.subtitle.ActiveSubtitleMode
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import java.nio.ByteBuffer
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

// AUDIT: 仅由 Compose AndroidView 工厂函数动态实例化，绝不经 XML 反射创建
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
            AssFrameGeometry(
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
            ),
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
            bmp = createBitmap(targetW, targetH)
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
