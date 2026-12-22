package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuPreprocessOptions
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuPreprocessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToLong

@Composable
fun DanmakuCanvas(
    engine: DanmakuEngine,
    entries: List<DanmakuItem>,
    config: DanmakuConfig,
    positionFlow: StateFlow<Long>,
    frozen: Boolean,
    seekPositionMs: Long,
    seekGeneration: Long,
    modifier: Modifier = Modifier,
    playbackRate: Float = 1.0f,
    overlayBrightness: Float = 1.0f,
) {
    val localDensity = LocalDensity.current
    val densityValue = localDensity.density
    val fontScalePx = localDensity.density * localDensity.fontScale
    val tick = remember { mutableLongStateOf(0L) }
    val applied = remember(engine) { AppliedDanmakuInputs() }
    val idleGate = remember(engine) { DanmakuIdleGate() }
    val wakeGeneration = remember { MutableStateFlow(0L) }
    val preparedState = remember { mutableStateOf(PreparedDanmakuInput.Empty) }
    val preprocessKey = remember(
        config.hideScroll,
        config.hideTop,
        config.hideBottom,
        config.hideColored,
        config.mergeDuplicates,
        config.blockedKeywords,
    ) {
        DanmakuPreprocessKey(
            hideScroll = config.hideScroll,
            hideTop = config.hideTop,
            hideBottom = config.hideBottom,
            hideColored = config.hideColored,
            mergeDuplicates = config.mergeDuplicates,
            blockedKeywords = config.blockedKeywords,
        )
    }

    LaunchedEffect(ReferentialKey(entries), preprocessKey) {
        val options = preprocessKey.toOptions()
        val prepared = withContext(Dispatchers.Default) {
            DanmakuPreprocessor.preprocess(entries, options)
        }
        preparedState.value = PreparedDanmakuInput(entries, preprocessKey, prepared)
        wakeGeneration.update { it + 1 }
    }
    val preparedInput = preparedState.value
    val preparedEntries = if (preparedInput.source === entries) {
        preparedInput.entries
    } else {
        emptyList()
    }

    LaunchedEffect(entries, seekGeneration, config, overlayBrightness) {
        wakeGeneration.update { it + 1 }
    }

    LaunchedEffect(engine, positionFlow, frozen) {
        idleGate.reset()
        if (frozen) {
            withFrameNanos { tick.longValue = it }
            return@LaunchedEffect
        }
        while (true) {
            withFrameNanos { tick.longValue = it }
            val suspendRequest = idleGate.request
            if (suspendRequest != null) {
                val suspendedAt = wakeGeneration.value
                if (idleGate.request != null) {
                    withTimeoutOrNull(IDLE_WAKE_FALLBACK_MS) {
                        val wakePositionMs = suspendRequest.wakePositionMs
                        if (wakePositionMs == null) {
                            wakeGeneration.first { it > suspendedAt }
                        } else {
                            merge(
                                wakeGeneration.filter { it > suspendedAt },
                                positionFlow.filter { it >= wakePositionMs },
                            ).first()
                        }
                    }
                }
            }
        }
    }

    val alpha = config.opacity.coerceIn(0f, 1f)
    // Atlas 引擎在 API 26+ 全程通过 0-saveLayer 顶点色/LightingColorFilter + drawPaint.alpha 合成；
    // 仅非默认 ComposeDanmakuEngine 直绘在半透明时保留 graphicsLayer 避免内描边透色。
    val canvasModifier = if (engine is ComposeDanmakuEngine && alpha < 1f) {
        modifier.graphicsLayer { this.alpha = alpha }
    } else {
        modifier
    }

    Canvas(canvasModifier) {
        val frameNanos = tick.longValue
        if (frameNanos <= 0L) return@Canvas

        if (applied.entries !== preparedEntries) {
            engine.load(preparedEntries)
            applied.entries = preparedEntries
        }
        if (applied.config != config) {
            engine.setConfig(config)
            applied.config = config
        }
        if (applied.density != densityValue || applied.fontScalePx != fontScalePx) {
            engine.setDisplayMetrics(densityValue, fontScalePx)
            applied.density = densityValue
            applied.fontScalePx = fontScalePx
        }
        if (applied.overlayBrightness != overlayBrightness) {
            engine.setOverlayBrightness(overlayBrightness)
            applied.overlayBrightness = overlayBrightness
        }
        if (applied.frozen != frozen) {
            engine.setPaused(frozen)
            applied.frozen = frozen
            applied.frameClock.reset()
            applied.smoothClock.onPausedChanged(frozen)
        }
        val rawReportedMs = positionFlow.value
        if (rawReportedMs == 0L && frozen && applied.seekGeneration == Long.MIN_VALUE) {
            return@Canvas
        }
        val sampledPositionMs = if (applied.seekGeneration != seekGeneration) {
            val isFirstInit = applied.seekGeneration == Long.MIN_VALUE
            val seekTarget = if (isFirstInit) rawReportedMs else seekPositionMs
            engine.onSeek(seekTarget)
            applied.seekGeneration = seekGeneration
            applied.frameClock.reset()
            applied.smoothClock.onSeek(seekTarget, frameNanos, expectPositionConvergence = !isFirstInit)
            seekTarget
        } else {
            applied.smoothClock.sample(
                reportedPosMs = rawReportedMs,
                frameNanos = frameNanos,
                playbackRate = playbackRate,
                frozen = frozen,
            )
        }

        val deltaSec = applied.frameClock.deltaSeconds(frameNanos)
        engine.renderFrame(
            positionMs = sampledPositionMs,
            screenW = size.width,
            screenH = size.height,
            deltaSec = deltaSec,
            scope = this,
        )
        val wasSuspended = idleGate.request != null
        idleGate.onDrawnFrame(engine.frameSchedule())
        if (wasSuspended && idleGate.request == null) {
            wakeGeneration.update { it + 1 }
        }
    }
}

private data class DanmakuPreprocessKey(
    val hideScroll: Boolean,
    val hideTop: Boolean,
    val hideBottom: Boolean,
    val hideColored: Boolean,
    val mergeDuplicates: Boolean,
    val blockedKeywords: List<String>,
) {
    fun toOptions(): DanmakuPreprocessOptions = DanmakuPreprocessOptions(
        hideScroll = hideScroll,
        hideTop = hideTop,
        hideBottom = hideBottom,
        hideColored = hideColored,
        mergeDuplicates = mergeDuplicates,
        blockedKeywords = blockedKeywords,
    )
}

private class DanmakuIdleGate {
    @Volatile
    var request: DanmakuSuspendRequest? = null
        private set

    private var idleStreak: Int = 0

    fun onDrawnFrame(schedule: DanmakuFrameSchedule) {
        if (schedule is DanmakuFrameSchedule.Suspend) {
            idleStreak++
            request = if (idleStreak >= IDLE_SUSPEND_FRAMES) {
                DanmakuSuspendRequest(schedule.wakePositionMs)
            } else {
                null
            }
        } else {
            idleStreak = 0
            request = null
        }
    }

    fun reset() {
        idleStreak = 0
        request = null
    }
}

private const val IDLE_SUSPEND_FRAMES = 15
private const val IDLE_WAKE_FALLBACK_MS = 2_500L

private data class DanmakuSuspendRequest(val wakePositionMs: Long?)

private class ReferentialKey(private val value: Any) {
    override fun equals(other: Any?): Boolean = other is ReferentialKey && value === other.value
    override fun hashCode(): Int = 0
}

private class PreparedDanmakuInput(
    val source: List<DanmakuItem>,
    val key: DanmakuPreprocessKey?,
    val entries: List<DanmakuItem>,
) {
    companion object {
        val Empty = PreparedDanmakuInput(emptyList(), null, emptyList())
    }
}

private class AppliedDanmakuInputs {
    var entries: List<DanmakuItem>? = null
    var config: DanmakuConfig? = null
    var density = Float.NaN
    var fontScalePx = Float.NaN
    var overlayBrightness = Float.NaN
    var frozen: Boolean? = null
    var seekGeneration = Long.MIN_VALUE
    val frameClock = DanmakuFrameClock()
    val smoothClock = DanmakuSmoothClock()
}

/**
 * 确定性弹幕平滑时钟锚点，严格满足三不变量：
 * 1. 前向推演上限 <= 250ms（播放卡顿/心跳停更绝不漂移过头）；
 * 2. < 120ms 心跳抖动平滑追随绝不回弹（消除倒退抖动）；
 * 3. seekGeneration 变更后保持 seekTarget 直至 positionFlow 收敛，杜绝二次误清屏。
 */
internal class DanmakuSmoothClock {
    private var lastReportedPosMs: Long = Long.MIN_VALUE
    private var reportedAtNanos: Long = 0L
    private var smoothPosMs: Double = Double.NaN
    private var lastFrameNanos: Long = 0L
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekSetNanos: Long = 0L

    fun onPausedChanged(frozen: Boolean) {
        lastFrameNanos = 0L
        if (frozen && !smoothPosMs.isNaN()) {
            reportedAtNanos = 0L
        }
    }

    fun onSeek(targetMs: Long, frameNanos: Long, expectPositionConvergence: Boolean = true) {
        val safeTarget = targetMs.coerceAtLeast(0L)
        pendingSeekTargetMs = if (expectPositionConvergence) safeTarget else null
        pendingSeekSetNanos = frameNanos
        smoothPosMs = safeTarget.toDouble()
        lastReportedPosMs = safeTarget
        reportedAtNanos = frameNanos
        lastFrameNanos = frameNanos
    }

    fun sample(
        reportedPosMs: Long,
        frameNanos: Long,
        playbackRate: Float,
        frozen: Boolean,
    ): Long {
        val rate = playbackRate.coerceAtLeast(0.1f).toDouble()
        val seekTarget = pendingSeekTargetMs
        if (seekTarget != null) {
            val converged = abs(reportedPosMs - seekTarget) <= SEEK_CONVERGENCE_WINDOW_MS
            val timedOut = frameNanos > pendingSeekSetNanos &&
                (frameNanos - pendingSeekSetNanos) >= SEEK_HOLD_TIMEOUT_NANOS
            if (!converged && !timedOut) {
                if (!frozen && lastFrameNanos > 0L && frameNanos > lastFrameNanos) {
                    val dtMs = ((frameNanos - lastFrameNanos).coerceAtMost(MAX_FRAME_STEP_NANOS)) / 1_000_000.0
                    val maxSeekExtrap = seekTarget.toDouble() + MAX_FORWARD_EXTRAP_MS * rate
                    smoothPosMs = (smoothPosMs + dtMs * rate).coerceAtMost(maxSeekExtrap)
                } else if (frozen) {
                    smoothPosMs = seekTarget.toDouble()
                }
                lastFrameNanos = frameNanos
                return smoothPosMs.roundToLong().coerceAtLeast(0L)
            }
            pendingSeekTargetMs = null
            lastReportedPosMs = reportedPosMs
            reportedAtNanos = frameNanos
        }

        if (lastReportedPosMs != reportedPosMs || reportedAtNanos == 0L) {
            lastReportedPosMs = reportedPosMs
            reportedAtNanos = frameNanos
        }

        val maxAllowedMs = reportedPosMs.toDouble() + MAX_FORWARD_EXTRAP_MS * rate
        val extrapolatedTargetMs = if (frozen) {
            reportedPosMs.toDouble()
        } else {
            val sinceReportMs = ((frameNanos - reportedAtNanos).coerceAtLeast(0L) / 1_000_000.0)
            reportedPosMs.toDouble() + sinceReportMs.coerceAtMost(MAX_FORWARD_EXTRAP_MS) * rate
        }

        if (smoothPosMs.isNaN()) {
            smoothPosMs = extrapolatedTargetMs
        } else if (frozen) {
            // 暂停/缓冲冻结时保持不回退，避免前向推演的 250ms 在停帧瞬间可见倒跳；仅大幅偏差才硬对齐
            smoothPosMs = if (abs(extrapolatedTargetMs - smoothPosMs) >= HARD_SNAP_THRESHOLD_MS) {
                extrapolatedTargetMs
            } else {
                maxOf(smoothPosMs, extrapolatedTargetMs)
            }
        } else {
            val frameDtMs = if (lastFrameNanos > 0L) {
                ((frameNanos - lastFrameNanos).coerceIn(0L, MAX_FRAME_STEP_NANOS)) / 1_000_000.0
            } else {
                0.0
            }
            val predicted = smoothPosMs + frameDtMs * rate
            val err = extrapolatedTargetMs - predicted
            val next = when {
                abs(err) >= HARD_SNAP_THRESHOLD_MS -> extrapolatedTargetMs
                abs(err) < JITTER_SLEW_THRESHOLD_MS -> {
                    if (err >= 0.0) {
                        predicted + err * 0.25
                    } else {
                        // < 120ms 滞后抖动时仅放缓追随，绝不向后回弹
                        maxOf(smoothPosMs, predicted + err * 0.15)
                    }
                }
                else -> {
                    if (err >= 0.0) {
                        predicted + err * 0.40
                    } else {
                        maxOf(smoothPosMs, predicted + err * 0.25)
                    }
                }
            }
            smoothPosMs = next.coerceAtMost(maxAllowedMs)
        }
        lastFrameNanos = frameNanos
        return smoothPosMs.roundToLong().coerceAtLeast(0L)
    }

    companion object {
        const val MAX_FORWARD_EXTRAP_MS = 250.0
        const val JITTER_SLEW_THRESHOLD_MS = 120.0
        const val HARD_SNAP_THRESHOLD_MS = 1_000.0
        const val SEEK_CONVERGENCE_WINDOW_MS = 450L
        const val SEEK_HOLD_TIMEOUT_NANOS = 1_200_000_000L
        private const val MAX_FRAME_STEP_NANOS = 100_000_000L
    }
}

internal class DanmakuFrameClock {
    private var lastFrameNanos = 0L

    fun reset() {
        lastFrameNanos = 0L
    }

    fun deltaSeconds(frameNanos: Long): Float {
        val delta = if (lastFrameNanos > 0L) {
            ((frameNanos - lastFrameNanos).coerceAtLeast(0L) / 1_000_000_000.0).toFloat()
        } else {
            0f
        }
        lastFrameNanos = frameNanos
        return delta
    }
}
