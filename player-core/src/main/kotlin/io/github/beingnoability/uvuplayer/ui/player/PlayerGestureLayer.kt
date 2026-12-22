package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

@Stable
internal class PlayerGestureState {
    var seeking by mutableStateOf(false)
    var seekTargetMs by mutableLongStateOf(0L)
    var seekBaseMs by mutableLongStateOf(0L)
    var longPressActive by mutableStateOf(false)
    var showBrightness by mutableStateOf(false)
    var brightnessVal by mutableFloatStateOf(0.5f)
    var showVolume by mutableStateOf(false)
    var volumeVal by mutableFloatStateOf(0f)
    var doubleTapHint by mutableStateOf<String?>(null)

    val isGestureActive: Boolean
        get() = seeking || longPressActive

    val systemVolumePct: Int
        get() = (volumeVal * 100).toInt()
}

@Composable
internal fun rememberPlayerGestureState(): PlayerGestureState {
    val context = LocalContext.current
    val gestureState = remember { PlayerGestureState() }
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val maxVolume = remember(audioManager) { audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15 }

    LaunchedEffect(context, audioManager, maxVolume) {
        withContext(Dispatchers.IO) {
            gestureState.brightnessVal = readSystemBrightnessRatio(context)
            gestureState.volumeVal = readSystemVolumeRatio(audioManager, maxVolume)
        }
    }
    return gestureState
}

private fun readSystemVolumeRatio(audioManager: AudioManager?, maxVolume: Int): Float {
    val cur = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
    return if (maxVolume > 0) cur.toFloat() / maxVolume else 0f
}

private fun readSystemBrightnessRatio(context: Context): Float {
    val resolver = context.contentResolver
    val mode = runCatching {
        Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
    }.getOrDefault(0)
    return if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
        0.5f
    } else {
        runCatching {
            (Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128).toFloat() / 255f)
                .coerceIn(0f, 1f)
        }.getOrDefault(0.5f)
    }
}

internal enum class DoubleTapZone {
    LEFT_REWIND,
    CENTER_PLAY_PAUSE,
    RIGHT_FORWARD,
}

internal fun resolveDoubleTapZone(tapX: Float, width: Float): DoubleTapZone {
    if (width <= 0f) return DoubleTapZone.CENTER_PLAY_PAUSE
    val ratio = tapX / width
    return when {
        ratio < 0.30f -> DoubleTapZone.LEFT_REWIND
        ratio > 0.70f -> DoubleTapZone.RIGHT_FORWARD
        else -> DoubleTapZone.CENTER_PLAY_PAUSE
    }
}

private const val DOUBLE_TAP_SEEK_DELTA_MS = 10_000L

/**
 * 播放器手势识别容器（单击显隐 HUD、三区双击快进退/播停、水平拖动跳转、左右垂直拖动亮度/音量、长按倍速、双指节流缩放、防误触锁屏拦截）。
 * 对全部易变状态使用 [rememberUpdatedState]，确保 `pointerInput(isTv)` 不因 HUD 切换或状态更新中途重启。
 */
@Composable
internal fun PlayerGestureContainer(
    isTv: Boolean,
    gestureState: PlayerGestureState,
    viewModel: PlayerSessionViewModel,
    activity: Activity?,
    showControls: Boolean,
    showInfoPanel: Boolean,
    activeSideDrawerExtId: String?,
    isPortraitOrientation: Boolean,
    presentation: PlayerPresentation,
    longPressSpeed: Float,
    playbackState: PlayerState,
    chapters: List<io.github.beingnoability.uvuplayer.core.player.ChapterInfo> = emptyList(),
    isScreenLocked: Boolean = false,
    isInPipMode: Boolean = false,
    onLockedTap: () -> Unit = {},
    onToggleControls: (Boolean) -> Unit,
    onDismissInfoPanel: () -> Unit,
    onRenewControlsDeadline: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    if (isTv || isInPipMode) {
        Box(modifier = modifier, content = content)
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val maxVolume = remember(audioManager) { audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15 }

    var lastTapTimeMs by remember { mutableLongStateOf(0L) }
    var lastTapZone by remember { mutableStateOf<DoubleTapZone?>(null) }
    var doubleTapSeekState by remember { mutableStateOf(DoubleTapSeekState()) }
    var pendingSingleTap by remember { mutableStateOf<Job?>(null) }
    var doubleTapHintJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            pendingSingleTap?.cancel()
            pendingSingleTap = null
            doubleTapHintJob?.cancel()
            doubleTapHintJob = null
        }
    }

    val latestShowControls by rememberUpdatedState(showControls)
    val latestShowInfoPanel by rememberUpdatedState(showInfoPanel)
    val latestActiveSideDrawerExtId by rememberUpdatedState(activeSideDrawerExtId)
    val latestIsPortraitOrientation by rememberUpdatedState(isPortraitOrientation)
    val latestPresentation by rememberUpdatedState(presentation)
    val latestLongPressSpeed by rememberUpdatedState(longPressSpeed)
    val latestState by rememberUpdatedState(playbackState)
    val latestChapters by rememberUpdatedState(chapters)
    val latestIsScreenLocked by rememberUpdatedState(isScreenLocked)
    val latestOnLockedTap by rememberUpdatedState(onLockedTap)
    val latestOnToggleControls by rememberUpdatedState(onToggleControls)
    val latestOnDismissInfoPanel by rememberUpdatedState(onDismissInfoPanel)
    val latestOnRenewControlsDeadline by rememberUpdatedState(onRenewControlsDeadline)

    val gestureModifier = Modifier.pointerInput(isTv, viewModel) {
        val touchSlop = viewConfiguration.touchSlop
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis
        val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
        val topDeadZonePx = 28.dp.toPx()
        val bottomDeadZonePx = 28.dp.toPx()

        awaitPointerEventScope {
            while (true) {
                val down = awaitPointerEvent().changes.firstOrNull { it.pressed } ?: continue
                if (down.isConsumed || latestActiveSideDrawerExtId != null) {
                    continue
                }
                if (latestIsScreenLocked) {
                    var movedWhileLocked = false
                    val lockStartX = down.position.x
                    val lockStartY = down.position.y
                    while (true) {
                        val lockEvent = awaitPointerEvent()
                        if (lockEvent.changes.any { it.isConsumed }) {
                            if (lockEvent.changes.none { it.pressed }) break
                            continue
                        }
                        val ch = lockEvent.changes.firstOrNull() ?: continue
                        if (abs(ch.position.x - lockStartX) > touchSlop || abs(ch.position.y - lockStartY) > touchSlop) {
                            movedWhileLocked = true
                        }
                        if (!ch.pressed) {
                            if (!movedWhileLocked) latestOnLockedTap()
                            break
                        }
                    }
                    continue
                }
                val pressTime = System.currentTimeMillis()
                val startX = down.position.x
                val downY = down.position.y
                val isLeftSide = startX < size.width / 2f
                val downInVerticalDeadZone = shouldBlockPlayerGesture(
                    presentation = latestPresentation,
                    intent = PlayerGestureIntent.VERTICAL_DRAG,
                    isPortraitOrientation = latestIsPortraitOrientation,
                    downY = downY,
                    height = size.height.toFloat(),
                    topDeadZone = topDeadZonePx,
                    bottomDeadZone = bottomDeadZonePx,
                )
                var dragged = false
                var longPressFired = false
                var consumedByChild = false
                var gestureOwner = PlayerGestureOwner.SINGLE
                var prevRate = 1f
                val baseBrightness = if (isLeftSide) gestureState.brightnessVal else 0f
                val baseVolume = if (!isLeftSide) gestureState.volumeVal else 0f
                gestureState.seekBaseMs = viewModel.engine.position.value
                var prevX = startX
                var dragAxis = 0

                while (true) {
                    val event = if (!latestShowControls && !latestShowInfoPanel && !dragged && !longPressFired && !consumedByChild) {
                        val remaining = longPressTimeout - (System.currentTimeMillis() - pressTime)
                        if (remaining <= 0) null else withTimeoutOrNull(remaining) { awaitPointerEvent() }
                    } else {
                        awaitPointerEvent()
                    }
                    if (event == null) {
                        prevRate = latestState.rate
                        viewModel.selectSpeed(latestLongPressSpeed)
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        gestureState.longPressActive = true
                        longPressFired = true
                        gestureState.showBrightness = false
                        gestureState.showVolume = false
                        continue
                    }
                    if (event.changes.any { it.isConsumed }) {
                        consumedByChild = true
                        pendingSingleTap?.cancel()
                        pendingSingleTap = null
                        lastTapTimeMs = 0L
                        if (longPressFired) {
                            viewModel.selectSpeed(prevRate)
                            gestureState.longPressActive = false
                            longPressFired = false
                        }
                        gestureState.seeking = false
                        gestureState.showBrightness = false
                        gestureState.showVolume = false
                        if (event.changes.none { it.pressed }) {
                            latestOnRenewControlsDeadline()
                            break
                        }
                        continue
                    }
                    val pressedCount = event.changes.count { it.pressed }
                    val nextOwner = resolvePlayerGestureOwner(gestureOwner, pressedCount)
                    if (gestureOwner == PlayerGestureOwner.SINGLE && nextOwner == PlayerGestureOwner.TRANSFORM) {
                        gestureOwner = nextOwner
                        pendingSingleTap?.cancel()
                        pendingSingleTap = null
                        lastTapTimeMs = 0L
                        if (longPressFired) {
                            viewModel.selectSpeed(prevRate)
                            gestureState.longPressActive = false
                            longPressFired = false
                        }
                        if (gestureState.seeking) {
                            gestureState.seekTargetMs = gestureState.seekBaseMs
                            gestureState.seeking = false
                        }
                        if (dragAxis == 2 && isLeftSide) {
                            gestureState.brightnessVal = baseBrightness
                            activity?.window?.let { w ->
                                w.attributes = w.attributes.apply { screenBrightness = baseBrightness }
                            }
                        } else if (dragAxis == 2) {
                            gestureState.volumeVal = baseVolume
                            audioManager?.setStreamVolume(
                                AudioManager.STREAM_MUSIC,
                                (baseVolume * maxVolume).toInt().coerceIn(0, maxVolume),
                                0,
                            )
                        }
                        gestureState.showBrightness = false
                        gestureState.showVolume = false
                        dragged = true
                        latestOnRenewControlsDeadline()
                    }
                    if (gestureOwner == PlayerGestureOwner.TRANSFORM) {
                        val zoom = event.calculateZoom()
                        if (zoom != 1f) {
                            viewModel.applyPinchZoomFactor(zoom)
                        }
                        event.changes.forEach { it.consume() }
                        if (pressedCount == 0) {
                            viewModel.finishPinchZoom()
                            latestOnRenewControlsDeadline()
                            break
                        }
                        continue
                    }
                    val change = event.changes.firstOrNull() ?: continue
                    if (!change.pressed) {
                        if (consumedByChild) {
                            latestOnRenewControlsDeadline()
                            break
                        }
                        if (longPressFired) {
                            viewModel.selectSpeed(prevRate)
                            gestureState.longPressActive = false
                        } else if (shouldHandlePlayerSurfaceTap(
                                consumedByChild = consumedByChild,
                                dragged = dragged,
                                longPressFired = longPressFired,
                            )
                        ) {
                            if (latestShowInfoPanel) {
                                latestOnDismissInfoPanel()
                            } else {
                                val now = System.currentTimeMillis()
                                val zone = resolveDoubleTapZone(startX, size.width.toFloat())
                                val inContinuation = (zone == DoubleTapZone.LEFT_REWIND || zone == DoubleTapZone.RIGHT_FORWARD) &&
                                    doubleTapSeekState.activeZone == zone &&
                                    now <= doubleTapSeekState.windowExpiresAtMs
                                val isDoubleTap = now - lastTapTimeMs < doubleTapTimeout && lastTapZone == zone
                                if (inContinuation || isDoubleTap) {
                                    pendingSingleTap?.cancel()
                                    pendingSingleTap = null
                                    when (zone) {
                                        DoubleTapZone.LEFT_REWIND,
                                        DoubleTapZone.RIGHT_FORWARD,
                                        -> {
                                            val nextSeek = advanceDoubleTapSeek(
                                                current = doubleTapSeekState,
                                                zone = zone,
                                                nowMs = now,
                                                currentPositionMs = viewModel.engine.position.value,
                                                durationMs = latestState.durationMs,
                                                stepDeltaMs = DOUBLE_TAP_SEEK_DELTA_MS,
                                            )
                                            doubleTapSeekState = nextSeek
                                            viewModel.performSeekTo(nextSeek.targetMs)
                                            gestureState.doubleTapHint = formatSeekPreviewLabel(
                                                targetMs = nextSeek.targetMs,
                                                deltaMs = nextSeek.accumulatedDeltaMs,
                                                chapters = latestChapters,
                                            )
                                            doubleTapHintJob?.cancel()
                                            doubleTapHintJob = scope.launch {
                                                delay(750L)
                                                gestureState.doubleTapHint = null
                                            }
                                            lastTapTimeMs = now
                                            lastTapZone = zone
                                        }
                                        DoubleTapZone.CENTER_PLAY_PAUSE -> {
                                            doubleTapSeekState = DoubleTapSeekState()
                                            if (latestState.paused) viewModel.requestPlay() else viewModel.requestPause()
                                            lastTapTimeMs = 0L
                                            lastTapZone = null
                                        }
                                    }
                                } else {
                                    doubleTapSeekState = DoubleTapSeekState()
                                    lastTapTimeMs = now
                                    lastTapZone = zone
                                    pendingSingleTap?.cancel()
                                    pendingSingleTap = scope.launch {
                                        delay(doubleTapTimeout)
                                        latestOnToggleControls(!latestShowControls)
                                        pendingSingleTap = null
                                    }
                                }
                            }
                        }
                        if (gestureState.seeking) {
                            viewModel.performSeekTo(gestureState.seekTargetMs)
                            gestureState.seeking = false
                        }
                        gestureState.showBrightness = false
                        gestureState.showVolume = false
                        latestOnRenewControlsDeadline()
                        break
                    }
                    val dx = change.position.x - startX
                    val dy = change.position.y - downY
                    val moved = abs(dx) > touchSlop || abs(dy) > touchSlop
                    if (moved && !longPressFired) {
                        val incX = change.position.x - prevX
                        prevX = change.position.x
                        if (!dragged) {
                            dragged = true
                            if (!latestShowInfoPanel) {
                                dragAxis = when {
                                    abs(dx) >= abs(dy) -> 1
                                    downInVerticalDeadZone -> 3
                                    else -> 2
                                }
                                if (dragAxis == 1) {
                                    gestureState.seeking = true
                                    gestureState.seekTargetMs = gestureState.seekBaseMs
                                } else if (dragAxis == 2 && isLeftSide) {
                                    gestureState.brightnessVal = baseBrightness
                                    gestureState.showBrightness = true
                                } else if (dragAxis == 2) {
                                    gestureState.volumeVal = baseVolume
                                    gestureState.showVolume = true
                                }
                                prevX = change.position.x
                            }
                        } else if (!latestShowInfoPanel) {
                            when (dragAxis) {
                                1 -> if (abs(incX) >= 8f) {
                                    val durationMs = latestState.durationMs
                                    val rangeMs = durationMs.coerceAtMost(90_000L)
                                    val delta = (incX / size.width.toFloat() * rangeMs).toLong()
                                    gestureState.seekTargetMs = (gestureState.seekTargetMs + delta).coerceIn(0L, durationMs)
                                }
                                2 -> {
                                    val totalDy = change.position.y - downY
                                    if (isLeftSide) {
                                        val b = (baseBrightness - totalDy / size.height).coerceIn(0f, 1f)
                                        if (abs(b - gestureState.brightnessVal) >= 0.005f) {
                                            gestureState.brightnessVal = b
                                            activity?.window?.let { w ->
                                                w.attributes = w.attributes.apply { screenBrightness = b }
                                            }
                                        }
                                    } else {
                                        val v = (baseVolume - totalDy / size.height).coerceIn(0f, 1f)
                                        if (abs(v - gestureState.volumeVal) >= 0.01f) {
                                            gestureState.volumeVal = v
                                            audioManager?.setStreamVolume(
                                                AudioManager.STREAM_MUSIC,
                                                (v * maxVolume).toInt().coerceIn(0, maxVolume),
                                                0,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    Box(modifier = modifier.then(gestureModifier), content = content)
}

/** 视频视口内拖动/长按提示浮标；竖屏伴生紧凑模式下居中显示避免 `-80.dp` 裁切。 */
@Composable
internal fun BoxScope.PlayerGestureHints(
    gestureState: PlayerGestureState,
    longPressSpeed: Float,
    isPortraitCompanion: Boolean,
    chapters: List<io.github.beingnoability.uvuplayer.core.player.ChapterInfo> = emptyList(),
) {
    val dragHintOffsetY = if (isPortraitCompanion) 0.dp else (-80).dp
    if (gestureState.longPressActive) {
        GestureHint(
            text = "%.1fx".format(longPressSpeed),
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }
    if (gestureState.seeking) {
        val deltaMs = gestureState.seekTargetMs - gestureState.seekBaseMs
        GestureHint(
            text = formatSeekPreviewLabel(
                targetMs = gestureState.seekTargetMs,
                deltaMs = deltaMs,
                chapters = chapters,
            ),
            modifier = Modifier.align(Alignment.Center).offset(y = dragHintOffsetY),
        )
    }
    if (gestureState.showBrightness) {
        GestureHint(
            icon = Icons.Filled.Brightness6,
            text = "${(gestureState.brightnessVal.coerceIn(0f, 1f) * 100).toInt()}%",
            modifier = Modifier.align(Alignment.Center).offset(y = dragHintOffsetY),
        )
    }
    if (gestureState.showVolume) {
        GestureHint(
            icon = Icons.AutoMirrored.Filled.VolumeUp,
            text = "${(gestureState.volumeVal * 100).toInt()}%",
            modifier = Modifier.align(Alignment.Center).offset(y = dragHintOffsetY),
        )
    }
    gestureState.doubleTapHint?.let { hint ->
        GestureHint(
            text = hint,
            modifier = Modifier.align(Alignment.Center).offset(y = dragHintOffsetY),
        )
    }
}

internal fun shouldHandlePlayerSurfaceTap(
    consumedByChild: Boolean,
    dragged: Boolean,
    longPressFired: Boolean,
): Boolean = !consumedByChild && !dragged && !longPressFired

/** 本地缓存双指缩放值并节流（>= 50ms 或变化 >= 0.01f），消除每帧 getPropertyDouble 阻塞与队列拥塞。 */
internal class VideoZoomThrottleState {
    var currentZoom: Float = 0f
        private set
    private var lastDispatchedZoom: Float = 0f
    private var lastDispatchMs: Long = 0L

    fun reset() {
        currentZoom = 0f
        lastDispatchedZoom = 0f
        lastDispatchMs = 0L
    }

    fun onZoomFactor(zoomFactor: Float, nowMs: Long): String? {
        if (zoomFactor == 1f) return null
        val next = (currentZoom + (zoomFactor - 1f)).coerceIn(-1f, 2f)
        currentZoom = next
        if (nowMs - lastDispatchMs >= MIN_DISPATCH_INTERVAL_MS ||
            abs(next - lastDispatchedZoom) >= MIN_DISPATCH_DELTA
        ) {
            lastDispatchMs = nowMs
            lastDispatchedZoom = next
            return String.format(java.util.Locale.US, "%.3f", next)
        }
        return null
    }

    fun flushPending(): String? {
        if (abs(currentZoom - lastDispatchedZoom) <= 0.001f) return null
        lastDispatchedZoom = currentZoom
        return String.format(java.util.Locale.US, "%.3f", currentZoom)
    }

    private companion object {
        const val MIN_DISPATCH_INTERVAL_MS = 50L
        const val MIN_DISPATCH_DELTA = 0.01f
    }
}
