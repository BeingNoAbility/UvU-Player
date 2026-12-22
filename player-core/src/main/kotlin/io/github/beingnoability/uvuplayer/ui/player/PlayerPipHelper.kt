package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlin.math.abs
import kotlin.math.roundToInt

/** Android `PictureInPictureParams.aspectRatio` 合法区间严格钳位（`[100/239, 239/100]`），防止 2.40:1 / 9:19 视频崩溃。 */
fun clampPipAspectRatio(videoWidth: Int, videoHeight: Int): Pair<Int, Int> {
    if (videoWidth <= 0 || videoHeight <= 0) return 16 to 9
    val ratio = videoWidth.toDouble() / videoHeight.toDouble()
    val minRatio = 100.0 / 239.0
    val maxRatio = 239.0 / 100.0
    return when {
        ratio < minRatio -> 100 to 239
        ratio > maxRatio -> 239 to 100
        else -> {
            // 归一化分母 1000 防止超大整数或非标准像素比产生精度异常，同时严守区间边界
            val scaledW = (ratio * 1000.0).roundToInt().coerceIn(419, 2390)
            scaledW to 1000
        }
    }
}

/** 仅手机端、未结束、且正在播放（非暂停、非出错、非结束）时允许自动进入画中画。 */
fun shouldAutoEnterPip(
    isTv: Boolean,
    isFinishing: Boolean,
    isPlaying: Boolean,
): Boolean = !isTv && !isFinishing && isPlaying

/** 定时关闭（Sleep Timer）模式。 */
enum class SleepTimerMode(@param:StringRes val labelRes: Int, val durationMinutes: Int?) {
    OFF(R.string.player_sleep_off, null),
    END_OF_EPISODE(R.string.player_sleep_end_of_episode, null),
    MINUTES_15(R.string.player_sleep_15m, 15),
    MINUTES_30(R.string.player_sleep_30m, 30),
    MINUTES_60(R.string.player_sleep_60m, 60),
}

internal fun formatSleepTimerBadge(
    context: Context,
    mode: SleepTimerMode,
    remainingSeconds: Int?,
): String? = when (mode) {
    SleepTimerMode.OFF -> null
    SleepTimerMode.END_OF_EPISODE -> context.localizedStringOrFallback(
        R.string.player_sleep_badge_end_of_episode,
        "End of ep",
    )
    SleepTimerMode.MINUTES_15,
    SleepTimerMode.MINUTES_30,
    SleepTimerMode.MINUTES_60,
    -> formatSleepTimerBadge(mode, remainingSeconds)
}

internal fun formatSleepTimerBadge(mode: SleepTimerMode, remainingSeconds: Int?): String? = when (mode) {
    SleepTimerMode.OFF -> null
    SleepTimerMode.END_OF_EPISODE -> "End of ep"
    SleepTimerMode.MINUTES_15,
    SleepTimerMode.MINUTES_30,
    SleepTimerMode.MINUTES_60,
    -> {
        val sec = (remainingSeconds ?: ((mode.durationMinutes ?: 0) * 60)).coerceAtLeast(0)
        val min = sec / 60
        val rem = sec % 60
        "%d:%02d".format(min, rem)
    }
}

/** 返回指定播放时间点所在的当前章节（最后一条 `timeMs <= positionMs` 的章节）。 */
internal fun findChapterAtPosition(chapters: List<ChapterInfo>, positionMs: Long): ChapterInfo? {
    if (chapters.isEmpty() || positionMs < 0L) return null
    var matched: ChapterInfo? = null
    for (ch in chapters) {
        if (ch.timeMs <= positionMs) {
            if (matched == null || ch.timeMs >= matched.timeMs) {
                matched = ch
            }
        }
    }
    return matched
}

/** 格式化拖动/盲操快进预览文案（存在章节时自动附加 `· <章节名>`）。 */
internal fun formatSeekPreviewLabel(
    targetMs: Long,
    deltaMs: Long? = null,
    chapters: List<ChapterInfo> = emptyList(),
): String {
    val timeText = formatTimeMs(targetMs.coerceAtLeast(0L))
    val chapterTitle = findChapterAtPosition(chapters, targetMs)?.title?.takeIf { it.isNotBlank() }
    val deltaPart = deltaMs?.let { d ->
        val sec = d / 1000L
        val arrow = if (sec >= 0L) "⏩" else "⏪"
        val sign = if (sec >= 0L) "+" else "-"
        "$arrow $sign${abs(sec)}s · "
    }.orEmpty()
    return buildString {
        append(deltaPart)
        append(timeText)
        if (chapterTitle != null) {
            append(" · ")
            append(chapterTitle)
        }
    }
}

/**
 * 手机端双击连点快进累加状态机（纯函数）：
 * - 第 2 击进入连点累加窗口（650ms）；
 * - 窗口内第 3/4/… 击在同侧区域持续累加 `+10s -> +20s -> +30s` 而非误切 HUD。
 */
internal data class DoubleTapSeekState(
    val activeZone: DoubleTapZone? = null,
    val accumulatedDeltaMs: Long = 0L,
    val targetMs: Long = 0L,
    val windowExpiresAtMs: Long = 0L,
)

internal fun advanceDoubleTapSeek(
    current: DoubleTapSeekState,
    zone: DoubleTapZone,
    nowMs: Long,
    currentPositionMs: Long,
    durationMs: Long,
    stepDeltaMs: Long = 10_000L,
    continuationWindowMs: Long = 650L,
): DoubleTapSeekState {
    val signedStep = when (zone) {
        DoubleTapZone.LEFT_REWIND -> -abs(stepDeltaMs)
        DoubleTapZone.RIGHT_FORWARD -> abs(stepDeltaMs)
        DoubleTapZone.CENTER_PLAY_PAUSE -> return DoubleTapSeekState()
    }
    val continuing = current.activeZone == zone && nowMs <= current.windowExpiresAtMs
    val basePos = if (continuing) current.targetMs else currentPositionMs
    val rawNext = (basePos + signedStep).coerceAtLeast(0L)
    val clampedNext = if (durationMs > 0L) rawNext.coerceAtMost(durationMs) else rawNext
    val nextAccum = if (continuing) current.accumulatedDeltaMs + signedStep else signedStep
    return DoubleTapSeekState(
        activeZone = zone,
        accumulatedDeltaMs = nextAccum,
        targetMs = clampedNext,
        windowExpiresAtMs = nowMs + continuationWindowMs,
    )
}

/**
 * TV 无 HUD 盲操 300ms 累加防抖状态机：
 * 适配 `BackKeyEventSymmetryFilter` 对非 `BACK` 键仅放行 `ACTION_DOWN` 的分发特性，
 * 连续点按/长按只在本地累加，300ms 后提交单次 Seek，期间按 `BACK`/`ESC` 可无损取消。
 */
internal data class BlindSeekPreviewState(
    val anchorPositionMs: Long,
    val accumulatedDeltaMs: Long,
    val targetPositionMs: Long,
)

internal fun stepBlindSeekPreview(
    current: BlindSeekPreviewState?,
    currentPositionMs: Long,
    durationMs: Long,
    deltaMs: Long,
): BlindSeekPreviewState {
    val anchor = current?.anchorPositionMs ?: currentPositionMs
    val base = current?.targetPositionMs ?: currentPositionMs
    val rawNext = (base + deltaMs).coerceAtLeast(0L)
    val target = if (durationMs > 0L) rawNext.coerceAtMost(durationMs) else rawNext
    val accum = target - anchor
    return BlindSeekPreviewState(
        anchorPositionMs = anchor,
        accumulatedDeltaMs = accum,
        targetPositionMs = target,
    )
}
