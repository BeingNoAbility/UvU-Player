package io.github.beingnoability.uvuplayer.danmaku.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import kotlin.math.ceil

abstract class BaseDanmakuEngine : DanmakuEngine {

    private var disposed = false

    protected var entries: List<DanmakuEntry> = emptyList()
    protected val active = ArrayList<ActiveDanmaku>()
    protected var cursor = 0

    protected var configValue = DanmakuConfig()
    protected val config: DanmakuConfig get() = configValue
    protected var pxPerSpValue = 1f
    protected val fontScalePx: Float get() = pxPerSpValue
    protected var forceRedraw = true

    protected var scrollAllocator = ScrollLaneAllocator(0)
    protected var topAllocator = FixedLaneAllocator(0)
    protected var bottomAllocator = FixedLaneAllocator(0)

    protected var laneHeight = 0f
    protected var laneCount = 0
    private var lastScreenW = 0f
    private var lastScreenH = 0f
    private var lastFontKey = 0L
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
        if (!needsActiveRebuild(old, config)) return
        clearActive()
        scrollAllocator.reset()
        topAllocator.reset()
        bottomAllocator.reset()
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
            old.hideScroll != new.hideScroll ||
            old.hideTop != new.hideTop ||
            old.hideBottom != new.hideBottom ||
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

        val fontKey = fontKey()
        if (screenW != lastScreenW || screenH != lastScreenH || fontKey != lastFontKey) {
            lastScreenW = screenW
            lastScreenH = screenH
            lastFontKey = fontKey
            clearActive()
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
        val advanceSpeed = baseSpeed * playbackRate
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

        val it = active.iterator()
        while (it.hasNext()) {
            val d = it.next()
            when (d.entry.mode) {
                DanmakuMode.SCROLL -> {
                    d.x -= advanceSpeed * wallDelta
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

        val dirty = forceRedraw || activated || (!paused && wallDelta > 0f && active.isNotEmpty())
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

    protected fun effectiveFontSp(): Float =
        if (config.fontSize > 0f) config.fontSize else DEFAULT_FONT_SP

    protected fun effectiveMaxOnScreen(): Int =
        if (config.maxOnScreen <= 0) MAX_ON_SCREEN_HARD_LIMIT
        else config.maxOnScreen.coerceAtMost(MAX_ON_SCREEN_HARD_LIMIT)

    protected fun scrollSpeed(screenW: Float): Float =
        (screenW * config.speedMultiplier.coerceAtLeast(0.01f) / BASE_SCROLL_DURATION).toFloat()

    protected fun recomputeLanes(screenH: Float) {
        laneHeight = effectiveFontSp() * fontScalePx * LINE_HEIGHT_FACTOR
        val usable = screenH * config.displayArea
        laneCount = ((usable / laneHeight).toInt()).coerceAtLeast(1)
        scrollAllocator = ScrollLaneAllocator(laneCount)
        topAllocator = FixedLaneAllocator(laneCount)
        bottomAllocator = FixedLaneAllocator(laneCount)
    }

    protected fun isHidden(mode: DanmakuMode): Boolean = when (mode) {
        DanmakuMode.SCROLL -> config.hideScroll
        DanmakuMode.TOP -> config.hideTop
        DanmakuMode.BOTTOM -> config.hideBottom
        else -> true
    }

    protected fun laneY(mode: DanmakuMode, lane: Int, screenH: Float): Float = when (mode) {
        DanmakuMode.BOTTOM -> screenH - (lane + 1) * laneHeight
        else -> lane * laneHeight
    }

    protected fun rgbToColor(rgb: Int): Color {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return Color(r / 255f, g / 255f, b / 255f)
    }

    private fun fontKey(): Long =
        (effectiveFontSp().toBits().toLong() shl 32) or fontScalePx.toRawBits().toLong()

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
        const val LINE_HEIGHT_FACTOR = 1.5f
        const val MAX_ON_SCREEN_HARD_LIMIT = 5_000
        const val SEEK_THRESHOLD = 1.0
        const val MAX_WALL_DELTA = 0.1f
    }
}
