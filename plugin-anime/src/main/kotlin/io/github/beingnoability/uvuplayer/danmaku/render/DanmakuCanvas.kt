package io.github.beingnoability.uvuplayer.danmaku.render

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
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun DanmakuCanvas(
    engine: DanmakuEngine,
    entries: List<DanmakuEntry>,
    config: DanmakuConfig,
    positionFlow: StateFlow<Long>,
    frozen: Boolean,
    seekPositionMs: Long,
    seekGeneration: Long,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val fontScalePx = density.density * density.fontScale
    val tick = remember { mutableLongStateOf(0L) }
    val applied = remember(engine) { AppliedDanmakuInputs() }
    val idleGate = remember(engine) { DanmakuIdleGate() }
    val wakeGeneration = remember { MutableStateFlow(0L) }
    val preparedState = remember { mutableStateOf(PreparedDanmakuInput.Empty) }

    LaunchedEffect(ReferentialKey(entries)) {
        val prepared = withContext(Dispatchers.Default) { prepareDanmakuEntries(entries) }
        preparedState.value = PreparedDanmakuInput(entries, prepared)
        wakeGeneration.update { it + 1 }
    }
    val preparedInput = preparedState.value
    val preparedEntries = if (preparedInput.source === entries) preparedInput.entries else emptyList()

    LaunchedEffect(entries, seekGeneration, config) {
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
    val canvasModifier = if (alpha < 1f) modifier.graphicsLayer { this.alpha = alpha } else modifier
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
        if (applied.fontScalePx != fontScalePx) {
            engine.setFontScalePx(fontScalePx)
            applied.fontScalePx = fontScalePx
        }
        if (applied.frozen != frozen) {
            engine.setPaused(frozen)
            applied.frozen = frozen
            applied.frameClock.reset()
        }
        var sampledPositionMs = positionFlow.value
        if (sampledPositionMs == 0L && frozen && applied.seekGeneration == Long.MIN_VALUE) {
            return@Canvas
        }
        if (applied.seekGeneration != seekGeneration) {
            val isFirstInit = applied.seekGeneration == Long.MIN_VALUE
            val seekTarget = if (isFirstInit) sampledPositionMs else seekPositionMs
            engine.onSeek(seekTarget)
            applied.seekGeneration = seekGeneration
            sampledPositionMs = seekTarget
            applied.frameClock.reset()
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
    val source: List<DanmakuEntry>,
    val entries: List<DanmakuEntry>,
) {
    companion object {
        val Empty = PreparedDanmakuInput(emptyList(), emptyList())
    }
}

private class AppliedDanmakuInputs {
    var entries: List<DanmakuEntry>? = null
    var config: DanmakuConfig? = null
    var fontScalePx = Float.NaN
    var frozen: Boolean? = null
    var seekGeneration = Long.MIN_VALUE
    val frameClock = DanmakuFrameClock()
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
