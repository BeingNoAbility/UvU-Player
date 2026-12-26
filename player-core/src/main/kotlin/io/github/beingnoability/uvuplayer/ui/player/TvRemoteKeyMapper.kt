package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType

internal enum class TvRemoteKeyCommand {
    PLAY_PAUSE,
    PLAY,
    PAUSE,
    STOP_AND_EXIT,
    SEEK_DELTA,
    PREVIOUS_EPISODE,
    NEXT_EPISODE,
    CONSUME,
    TOGGLE_HUD,
    TOGGLE_INFO,
    SHOW_HUD,
    CLOSE_TOP_OVERLAY,
    FORWARD_TO_EXTENSION,
    NONE,
}

internal data class TvRemoteKeyAction(
    val command: TvRemoteKeyCommand,
    val seekDeltaMs: Long = 0L,
)

internal fun tvDpadSeekStepMs(repeatCount: Int): Long = when {
    repeatCount >= 6 -> 30_000L
    repeatCount >= 2 -> 15_000L
    else -> 10_000L
}

internal sealed interface TvScrubberKeyAction {
    data class Step(val deltaMs: Long) : TvScrubberKeyAction
    data object Commit : TvScrubberKeyAction
    data object Cancel : TvScrubberKeyAction
    data object None : TvScrubberKeyAction
}

/**
 * TV 底部可聚焦进度条按键解析（防抖本地预览，绝不 20Hz 高频直发 mpv seek）：
 * - 长按连发（`commitOnKeyUp = true`）在松手 `KeyUp` 时立即提交单次 seek；
 * - 单次点按（`commitOnKeyUp = false`）保留 300ms 防抖窗口，使快速连点右/左键在本地累加进度后仅发一次 seek。
 */
internal fun resolveTvScrubberKeyAction(
    key: Key,
    eventType: KeyEventType,
    isScrubbing: Boolean,
    stepMs: Long = 10_000L,
    commitOnKeyUp: Boolean = true,
): TvScrubberKeyAction = when {
    eventType == KeyEventType.KeyDown && key == Key.DirectionLeft -> TvScrubberKeyAction.Step(-stepMs)
    eventType == KeyEventType.KeyDown && key == Key.DirectionRight -> TvScrubberKeyAction.Step(stepMs)
    eventType == KeyEventType.KeyUp &&
        (key == Key.DirectionLeft || key == Key.DirectionRight) &&
        isScrubbing &&
        commitOnKeyUp -> TvScrubberKeyAction.Commit
    eventType == KeyEventType.KeyDown &&
        (key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter) &&
        isScrubbing -> TvScrubberKeyAction.Commit
    eventType == KeyEventType.KeyDown && (key == Key.Back || key == Key.Escape) && isScrubbing ->
        TvScrubberKeyAction.Cancel
    else -> TvScrubberKeyAction.None
}

/**
 * 在 Activity Window.Callback 层保持 KEYCODE_BACK 的 ACTION_DOWN / ACTION_UP 对称消费：
 * 当 ACTION_DOWN 已被播放器内浮层/HUD 消费时，配对的 ACTION_UP 必须一并吞掉，
 * 避免系统返回分发器再次触发导致双弹栈或直接退出播放器。
 */
class BackKeyEventSymmetryFilter {
    private var consumedBackDown = false

    fun dispatch(
        keyCode: Int,
        action: Int,
        repeatCount: Int = 0,
        onKeyDown: () -> Boolean,
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return when (action) {
                KeyEvent.ACTION_DOWN -> {
                    if (consumedBackDown && repeatCount > 0) {
                        return true
                    }
                    val handled = onKeyDown()
                    consumedBackDown = handled
                    handled
                }
                KeyEvent.ACTION_UP -> {
                    if (consumedBackDown) {
                        consumedBackDown = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
        return action == KeyEvent.ACTION_DOWN && onKeyDown()
    }
}

internal fun resolveTvRemoteKeyDown(
    keyCode: Int,
    repeatCount: Int,
    hudVisible: Boolean,
    hasModalOrDrawer: Boolean,
    infoPanelOnlyOpen: Boolean = false,
    hasPendingBlindSeek: Boolean = false,
    hasSkipSegmentPill: Boolean = false,
): TvRemoteKeyAction = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> TvRemoteKeyAction(TvRemoteKeyCommand.PLAY_PAUSE)

    KeyEvent.KEYCODE_SPACE -> if (hasModalOrDrawer) {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.PLAY_PAUSE)
    }

    KeyEvent.KEYCODE_MEDIA_PLAY -> TvRemoteKeyAction(TvRemoteKeyCommand.PLAY)
    KeyEvent.KEYCODE_MEDIA_PAUSE -> TvRemoteKeyAction(TvRemoteKeyCommand.PAUSE)
    KeyEvent.KEYCODE_MEDIA_STOP -> TvRemoteKeyAction(TvRemoteKeyCommand.STOP_AND_EXIT)

    KeyEvent.KEYCODE_INFO -> if (hasModalOrDrawer && !infoPanelOnlyOpen) {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.TOGGLE_INFO)
    }

    KeyEvent.KEYCODE_MENU -> if (hasModalOrDrawer) {
        TvRemoteKeyAction(TvRemoteKeyCommand.CLOSE_TOP_OVERLAY)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.TOGGLE_HUD)
    }

    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_ESCAPE -> if (hasPendingBlindSeek || hasModalOrDrawer || hudVisible || hasSkipSegmentPill) {
        TvRemoteKeyAction(TvRemoteKeyCommand.CLOSE_TOP_OVERLAY)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER -> if (!hasModalOrDrawer && !hudVisible) {
        TvRemoteKeyAction(TvRemoteKeyCommand.PLAY_PAUSE)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN -> if (!hasModalOrDrawer && !hudVisible) {
        TvRemoteKeyAction(TvRemoteKeyCommand.SHOW_HUD)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
    KeyEvent.KEYCODE_CHANNEL_UP -> when {
        hasModalOrDrawer -> TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
        repeatCount > 0 -> TvRemoteKeyAction(TvRemoteKeyCommand.CONSUME)
        else -> TvRemoteKeyAction(TvRemoteKeyCommand.NEXT_EPISODE)
    }

    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
    KeyEvent.KEYCODE_CHANNEL_DOWN -> when {
        hasModalOrDrawer -> TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
        repeatCount > 0 -> TvRemoteKeyAction(TvRemoteKeyCommand.CONSUME)
        else -> TvRemoteKeyAction(TvRemoteKeyCommand.PREVIOUS_EPISODE)
    }

    // 专用媒体快退/快进键在无弹窗时恒可用（即使 HUD 已展开）
    KeyEvent.KEYCODE_MEDIA_REWIND -> if (!hasModalOrDrawer) {
        TvRemoteKeyAction(TvRemoteKeyCommand.SEEK_DELTA, seekDeltaMs = -tvDpadSeekStepMs(repeatCount))
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (!hasModalOrDrawer) {
        TvRemoteKeyAction(TvRemoteKeyCommand.SEEK_DELTA, seekDeltaMs = tvDpadSeekStepMs(repeatCount))
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_DPAD_LEFT -> if (!hasModalOrDrawer && !hudVisible) {
        TvRemoteKeyAction(TvRemoteKeyCommand.SEEK_DELTA, seekDeltaMs = -tvDpadSeekStepMs(repeatCount))
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    KeyEvent.KEYCODE_DPAD_RIGHT -> if (!hasModalOrDrawer && !hudVisible) {
        TvRemoteKeyAction(TvRemoteKeyCommand.SEEK_DELTA, seekDeltaMs = tvDpadSeekStepMs(repeatCount))
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    }

    else -> if (hasModalOrDrawer) {
        TvRemoteKeyAction(TvRemoteKeyCommand.NONE)
    } else {
        TvRemoteKeyAction(TvRemoteKeyCommand.FORWARD_TO_EXTENSION)
    }
}

internal fun computeTvDirectExtensionCapsuleCount(
    containerWidthDp: Float,
    hasQueue: Boolean,
): Int {
    val availableWidthDp = (containerWidthDp - 96f).coerceAtLeast(320f)
    val builtInCount = if (hasQueue) 5 else 4
    val reservedDp = builtInCount * 96f
    return ((availableWidthDp - reservedDp) / 96f).toInt().coerceIn(0, 4)
}
