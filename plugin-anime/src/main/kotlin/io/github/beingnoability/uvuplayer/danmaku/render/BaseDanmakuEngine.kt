package io.github.beingnoability.uvuplayer.danmaku.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import kotlin.math.ceil

abstract class BaseDanmakuEngine(
    protected val isTv: Boolean = false,
) : DanmakuEngine {

    private data class LayoutMetricsKey(
        val fontSp: Float,
        val fontScalePx: Float,
        val density: Float,
        val strokeWidth: Float,
        val bold: Boolean,
        val displayArea: Float,
    )

    private var disposed = false

    protected var entries: List<DanmakuEntry> = emptyList()
    protected val active = ArrayList<ActiveDanmaku>()
    protected var cursor = 0

    protected var configValue = DanmakuConfig()
    protected val config: DanmakuConfig get() = configValue
    protected var pxPerSpValue = 1f
    protected val fontScalePx: Float get() = pxPerSpValue
    protected var densityValue = 1f
    protected val density: Float get() = densityValue
    protected var overlayBrightnessValue = 1.0f
    protected val overlayBrightness: Float get() = overlayBrightnessValue
    protected var forceRedraw = true

    protected var scrollAllocator = ScrollLaneAllocator(0)
    protected var topAllocator = FixedLaneAllocator(0)
    protected var bottomAllocator = FixedLaneAllocator(0)

    protected var laneHeight = 0f
    protected var laneCount = 0
    protected var lastScreenW = 0f
        private set
    protected var lastScreenH = 0f
        private set
    private var lastMetricsKey: LayoutMetricsKey? = null
    private var lastPosSec = Double.NaN
    private var paused = false
    private var activationDeferred = false
    protected var playbackRate = 1f
    internal var lastActivationCandidateCount = 0
        private set
    internal val activeDanmakuCount: Int get() = active.size

    override fun load(entries: List<DanmakuEntry>) {
        this.entries = entries
        clearActive()
        cursor = binarySearchCursor(lastPosSec)
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
        lastPosSec = Double.NaN
        onEntriesReplaced()
        forceRedraw = true
    }

    override fun clear() {
        entries = emptyList()
        clearActive()
        cursor = 0
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
        onEntriesReplaced()
    }

    final override fun dispose() {
        if (disposed) return
        disposed = true
        try {
            clear()
        } finally {
            onDispose()
        }
    }

    override fun setConfig(config: DanmakuConfig) {
        val old = configValue
        if (old == config) return
        configValue = config
        if (old.opacity != config.opacity) {
            forceRedraw = true
        }
        val atlasResetNeeded = old.fontSize != config.fontSize ||
            old.strokeWidth != config.strokeWidth ||
            old.bold != config.bold
        if (!needsActiveRebuild(old, config)) return
        clearActive()
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
        if (atlasResetNeeded) {
            onFontScaleChanged()
        }
        if (lastScreenH > 0f) recomputeLanes(lastScreenH)
        val cursorBase = if (old.timeOffsetSec != config.timeOffsetSec && !lastPosSec.isNaN()) {
            lastPosSec + old.timeOffsetSec - config.timeOffsetSec
        } else {
            lastPosSec
        }
        cursor = binarySearchCursor(cursorBase)
        lastPosSec = Double.NaN
        forceRedraw = true
    }

    private fun needsActiveRebuild(old: DanmakuConfig, new: DanmakuConfig): Boolean =
        old.fontSize != new.fontSize ||
            old.displayArea != new.displayArea ||
            old.speedMultiplier != new.speedMultiplier ||
            old.strokeWidth != new.strokeWidth ||
            old.bold != new.bold ||
            old.hideScroll != new.hideScroll ||
            old.hideTop != new.hideTop ||
            old.hideBottom != new.hideBottom ||
            old.hideColored != new.hideColored ||
            old.timeOffsetSec != new.timeOffsetSec ||
            old.engineType != new.engineType

    override fun setPaused(paused: Boolean) {
        if (this.paused != paused) {
            this.paused = paused
            forceRedraw = true
        }
    }

    override fun setRate(rate: Float) {
        this.playbackRate = rate.coerceAtLeast(0.1f)
    }

    override fun setFontScalePx(px: Float) {
        if (px > 0f && px != pxPerSpValue) {
            pxPerSpValue = px
            clearActive()
            scrollAllocator.reset()
            topAllocator.reset()
            bottomAllocator.reset()
            onFontScaleChanged()
            lastPosSec = Double.NaN
            forceRedraw = true
        }
    }

    override fun setDisplayMetrics(density: Float, fontScalePx: Float) {
        val nextDensity = if (density > 0f) density else densityValue
        val nextFontScale = if (fontScalePx > 0f) fontScalePx else pxPerSpValue
        if (nextDensity != densityValue || nextFontScale != pxPerSpValue) {
            densityValue = nextDensity
            pxPerSpValue = nextFontScale
            clearActive()
            scrollAllocator.reset()
            topAllocator.reset()
            bottomAllocator.reset()
            onFontScaleChanged()
            lastPosSec = Double.NaN
            forceRedraw = true
        }
    }

    override fun setOverlayBrightness(brightness: Float) {
        val clamped = brightness.coerceIn(0.4f, 1.0f)
        if (clamped != overlayBrightnessValue) {
            overlayBrightnessValue = clamped
            forceRedraw = true
        }
    }

    override fun onSeek(positionMs: Long) {
        clearActive()
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
        lastPosSec = positionMs / 1000.0 - config.timeOffsetSec
        cursor = binarySearchCursor(lastPosSec)
        forceRedraw = true
    }

    override fun onFrame(positionMs: Long, screenW: Float, screenH: Float, deltaSec: Float): Boolean {
        if (screenW <= 0 || screenH <= 0) return false
        activationDeferred = false
        lastActivationCandidateCount = 0
        onFrameStarted()
        val posSec = positionMs / 1000.0 - config.timeOffsetSec

        val metricsKey = layoutMetricsKey(screenW, screenH)
        if (screenW != lastScreenW || screenH != lastScreenH || metricsKey != lastMetricsKey) {
            val prevMetrics = lastMetricsKey
            val glyphStyleChanged = prevMetrics != null && (
                prevMetrics.fontSp != metricsKey.fontSp ||
                    prevMetrics.strokeWidth != metricsKey.strokeWidth ||
                    prevMetrics.bold != metricsKey.bold
                )
            lastScreenW = screenW
            lastScreenH = screenH
            lastMetricsKey = metricsKey
            clearActive()
            if (glyphStyleChanged) {
                onFontScaleChanged()
            }
            recomputeLanes(screenH)
            cursor = binarySearchCursor(posSec)
            forceRedraw = true
        }

        val rawDelta = if (lastPosSec.isNaN()) 0.0 else posSec - lastPosSec
        lastPosSec = posSec
        val seekDetected = rawDelta > SEEK_THRESHOLD || rawDelta < -SEEK_THRESHOLD
        if (seekDetected) {
            clearActive()
            scrollAllocator.reset()
            topAllocator.reset()
            bottomAllocator.reset()
            cursor = binarySearchCursor(posSec)
            forceRedraw = true
        }

        val wallDelta = if (paused || seekDetected) 0f else deltaSec.coerceIn(0f, MAX_WALL_DELTA)
        val baseSpeed = scrollSpeed(screenW)
        val scrollDur = BASE_SCROLL_DURATION / config.speedMultiplier.coerceAtLeast(0.01f)
        var activated = false

        val candidateBudget = activationCandidateBudgetPerFrame().coerceAtLeast(1)
        while (cursor < entries.size) {
            val e = entries[cursor]
            if (e.timeSec > posSec) break
            if (lastActivationCandidateCount >= candidateBudget) {
                activationDeferred = true
                break
            }
            lastActivationCandidateCount++
            val age = posSec - e.timeSec
            val dur = if (e.mode == DanmakuMode.SCROLL) scrollDur else FIXED_DURATION
            if (age >= dur) {
                cursor++
                continue
            }
            if (isHidden(e.mode)) {
                cursor++
                continue
            }
            if (config.hideColored && (e.color and 0xFFFFFF) != 0xFFFFFF) {
                cursor++
                continue
            }
            if (active.size >= effectiveMaxOnScreen()) {
                cursor++
                continue
            }
            if (shouldDeferActivation(e)) {
                activationDeferred = true
                break
            }
            if (activate(e, posSec, screenW, baseSpeed)) activated = true
            cursor++
        }

        // 确定性平滑坐标：由单调平滑时钟 posSec 直接求值，彻底消除掉帧累计漂移与回弹
        val it = active.iterator()
        while (it.hasNext()) {
            val d = it.next()
            when (d.entry.mode) {
                DanmakuMode.SCROLL -> {
                    d.x = (screenW - (posSec - d.entry.timeSec) * baseSpeed).toFloat()
                    if (d.x < -d.width) {
                        it.remove()
                        onActiveRemoved(d)
                    }
                }
                DanmakuMode.TOP, DanmakuMode.BOTTOM -> {
                    if (posSec > d.entry.timeSec + FIXED_DURATION) {
                        it.remove()
                        onActiveRemoved(d)
                    }
                }
                else -> {
                    it.remove()
                    onActiveRemoved(d)
                }
            }
        }

        val dirty = forceRedraw || activated || (!paused && (wallDelta > 0f || rawDelta != 0.0) && active.isNotEmpty())
        forceRedraw = false
        return dirty
    }

    override fun frameSchedule(): DanmakuFrameSchedule {
        if (activationDeferred) return DanmakuFrameSchedule.Continuous
        if (active.isNotEmpty()) return DanmakuFrameSchedule.Continuous
        val nextEntry = entries.getOrNull(cursor)
        val wakePositionMs = nextEntry?.let {
            ceil((it.timeSec + config.timeOffsetSec) * 1_000.0).toLong().coerceAtLeast(0L)
        }
        return DanmakuFrameSchedule.Suspend(wakePositionMs)
    }

    protected abstract fun activate(e: DanmakuEntry, posSec: Double, screenW: Float, baseSpeed: Float): Boolean
    protected abstract fun engineName(): String
    protected open fun onEntriesReplaced() {}
    protected open fun onFontScaleChanged() {}
    protected open fun onDispose() {}
    protected open fun onActiveRemoved(item: ActiveDanmaku) = Unit
    protected open fun onFrameStarted() = Unit
    protected open fun shouldDeferActivation(entry: DanmakuEntry): Boolean = false
    protected open fun activationCandidateBudgetPerFrame(): Int = Int.MAX_VALUE

    protected fun resetActiveForMemoryTrim() {
        clearActive()
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
        cursor = if (lastPosSec.isNaN()) 0 else binarySearchCursor(lastPosSec)
        forceRedraw = true
    }

    private fun clearActive() {
        active.forEach(::onActiveRemoved)
        active.clear()
    }

    protected fun effectiveFontSp(
        screenW: Float = lastScreenW,
        screenH: Float = lastScreenH,
    ): Float {
        if (config.fontSize > 0f) return config.fontSize
        if (isTv) return TV_DEFAULT_FONT_SP
        if (screenH <= 0f || density <= 0f) return DEFAULT_FONT_SP
        val screenHDp = screenH / density
        return if (screenHDp < 360f) {
            // 手机竖屏 16:9 视口按原始 screenH 自适应，下限 12sp
            (screenHDp / 16f).coerceIn(MOBILE_PORTRAIT_MIN_FONT_SP, DEFAULT_FONT_SP)
        } else {
            // 手机横屏 16–18sp
            (screenHDp / 22f).coerceIn(DEFAULT_FONT_SP, MOBILE_LANDSCAPE_MAX_FONT_SP)
        }
    }

    /** 密度缩放且封顶于字号 25% 的物理像素描边宽度，防止 4K / 高 DPI 描边过细或过粗糊字。 */
    protected fun effectiveStrokePx(fontPx: Float): Float =
        (config.strokeWidth * density).coerceIn(0f, (fontPx * 0.25f).coerceAtLeast(0f))

    protected fun scrollGapPx(fontPx: Float): Float = (fontPx * SCROLL_GAP_FACTOR).coerceAtLeast(0f)

    protected fun effectiveMaxOnScreen(): Int =
        if (config.maxOnScreen <= 0) MAX_ON_SCREEN_HARD_LIMIT
        else config.maxOnScreen.coerceAtMost(MAX_ON_SCREEN_HARD_LIMIT)

    protected fun scrollSpeed(screenW: Float): Float =
        (screenW * config.speedMultiplier.coerceAtLeast(0.01f) / BASE_SCROLL_DURATION).toFloat()

    protected fun recomputeLanes(screenH: Float) {
        laneHeight = effectiveFontSp(lastScreenW, screenH) * fontScalePx * LINE_HEIGHT_FACTOR
        val safeArea = config.displayArea.coerceIn(0.25f, 1.0f)
        val usable = screenH * safeArea
        laneCount = ((usable / laneHeight).toInt()).coerceAtLeast(1)
        val bottomLanes = (laneCount / 2).coerceAtLeast(1)
        scrollAllocator = ScrollLaneAllocator(laneCount)
        topAllocator = FixedLaneAllocator(laneCount)
        bottomAllocator = FixedLaneAllocator(bottomLanes)
    }

    protected fun isHidden(mode: DanmakuMode): Boolean = when (mode) {
        DanmakuMode.SCROLL -> config.hideScroll
        DanmakuMode.TOP -> config.hideTop
        DanmakuMode.BOTTOM -> config.hideBottom
        else -> true
    }

    protected fun laneY(mode: DanmakuMode, lane: Int, screenH: Float): Float = when (mode) {
        DanmakuMode.BOTTOM -> {
            val safeBottomY = screenH * config.displayArea.coerceIn(0.25f, 1.0f)
            (safeBottomY - (lane + 1) * laneHeight).coerceAtLeast(0f)
        }
        else -> lane * laneHeight
    }

    protected fun rgbToColor(rgb: Int): Color {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return Color(r / 255f, g / 255f, b / 255f)
    }

    private fun layoutMetricsKey(screenW: Float, screenH: Float): LayoutMetricsKey = LayoutMetricsKey(
        fontSp = effectiveFontSp(screenW, screenH),
        fontScalePx = fontScalePx,
        density = density,
        strokeWidth = config.strokeWidth,
        bold = config.bold,
        displayArea = config.displayArea.coerceIn(0.25f, 1.0f),
    )

    private fun binarySearchCursor(posSec: Double): Int {
        val speed = config.speedMultiplier.coerceAtLeast(0.01f)
        val lookBackDuration = maxOf(BASE_SCROLL_DURATION / speed, FIXED_DURATION)
        val target = posSec - lookBackDuration
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (entries[mid].timeSec < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        const val BASE_SCROLL_DURATION = 8.0
        const val FIXED_DURATION = 5.0
        const val DEFAULT_FONT_SP = 16f
        const val MOBILE_PORTRAIT_MIN_FONT_SP = 12f
        const val MOBILE_LANDSCAPE_MAX_FONT_SP = 18f
        const val TV_DEFAULT_FONT_SP = 22f
        const val LINE_HEIGHT_FACTOR = 1.5f
        const val SCROLL_GAP_FACTOR = 1.5f
        const val MAX_ON_SCREEN_HARD_LIMIT = 5_000
        const val SEEK_THRESHOLD = 1.0
        const val MAX_WALL_DELTA = 0.1f
    }
}
