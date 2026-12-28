package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import kotlinx.coroutines.CoroutineScope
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

internal data class PlayerGestureConfig(
    val isTv: Boolean,
    val showControls: Boolean,
    val showInfoPanel: Boolean,
    val activeSideDrawerExtId: String?,
    val isPortraitOrientation: Boolean,
    val presentation: PlayerPresentation,
    val longPressSpeed: Float,
    val doubleTapSeekSeconds: Int = SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS,
    val playbackState: PlayerState,
    val chapters: List<ChapterInfo> = emptyList(),
    val isScreenLocked: Boolean = false,
    val isInPipMode: Boolean = false,
)

internal data class PlayerGestureCallbacks(
    val onToggleControls: (Boolean) -> Unit,
    val onDismissInfoPanel: () -> Unit,
    val onRenewControlsDeadline: () -> Unit,
    val onLockedTap: () -> Unit = {},
)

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

private class TapGestureTracker {
    var lastTapTimeMs: Long = 0L
    var lastTapZone: DoubleTapZone? = null
    var doubleTapSeekState: DoubleTapSeekState = DoubleTapSeekState()
    var pendingSingleTap: Job? = null
    var doubleTapHintJob: Job? = null

    fun cancelPendingSingleTap() {
        pendingSingleTap?.cancel()
        pendingSingleTap = null
    }

    fun dispose() {
        cancelPendingSingleTap()
        doubleTapHintJob?.cancel()
        doubleTapHintJob = null
    }
}

private class GestureDispatchHost(
    val gestureState: PlayerGestureState,
    val viewModel: PlayerSessionViewModel,
    val activity: Activity?,
    val audioManager: AudioManager?,
    val maxVolume: Int,
    val scope: CoroutineScope,
    val haptic: HapticFeedback,
    val configProvider: () -> PlayerGestureConfig,
    val callbacksProvider: () -> PlayerGestureCallbacks,
)

private class ActiveDragSession(
    val pressTime: Long,
    val startX: Float,
    val downY: Float,
    val isLeftSide: Boolean,
    val downInVerticalDeadZone: Boolean,
    val baseBrightness: Float,
    val baseVolume: Float,
    var dragged: Boolean = false,
    var longPressFired: Boolean = false,
    var consumedByChild: Boolean = false,
    var gestureOwner: PlayerGestureOwner = PlayerGestureOwner.SINGLE,
    var prevRate: Float = 1f,
    var prevX: Float = startX,
    var dragAxis: Int = 0,
)

/**
 * 播放器手势识别容器（单击显隐 HUD、三区双击快进退/播停、水平拖动跳转、左右垂直拖动亮度/音量、长按倍速、双指节流缩放、防误触锁屏拦截）。
 * 对全部易变状态使用 [rememberUpdatedState]，确保 `pointerInput(config.isTv, viewModel)` 不因 HUD 切换或状态更新中途重启。
 */
@Composable
internal fun PlayerGestureContainer(
    gestureState: PlayerGestureState,
    config: PlayerGestureConfig,
    callbacks: PlayerGestureCallbacks,
    viewModel: PlayerSessionViewModel,
    activity: Activity?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    if (config.isTv || config.isInPipMode) {
        Box(modifier = modifier, content = content)
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val maxVolume = remember(audioManager) { audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15 }
    val tapTracker = remember { TapGestureTracker() }

    DisposableEffect(tapTracker) {
        onDispose { tapTracker.dispose() }
    }

    val latestConfig by rememberUpdatedState(config)
    val latestCallbacks by rememberUpdatedState(callbacks)
    val host = remember(gestureState, viewModel, activity, audioManager, maxVolume, scope, haptic) {
        GestureDispatchHost(
            gestureState = gestureState,
            viewModel = viewModel,
            activity = activity,
            audioManager = audioManager,
            maxVolume = maxVolume,
            scope = scope,
            haptic = haptic,
            configProvider = { latestConfig },
            callbacksProvider = { latestCallbacks },
        )
    }

    val gestureModifier = Modifier.pointerInput(config.isTv, viewModel) {
        val touchSlop = viewConfiguration.touchSlop
        val topDeadZonePx = 28.dp.toPx()
        val bottomDeadZonePx = 28.dp.toPx()

        awaitPointerEventScope {
            while (true) {
                val down = awaitPointerEvent().changes.firstOrNull { it.pressed } ?: continue
                val currentConfig = host.configProvider()
                if (down.isConsumed || currentConfig.activeSideDrawerExtId != null) continue
                if (currentConfig.isScreenLocked) {
                    handleLockedPointerGesture(down, touchSlop) { host.callbacksProvider().onLockedTap() }
                    continue
                }
                handleActivePointerGesture(
                    down = down,
                    host = host,
                    tapTracker = tapTracker,
                    topDeadZonePx = topDeadZonePx,
                    bottomDeadZonePx = bottomDeadZonePx,
                )
            }
        }
    }
    Box(modifier = modifier.then(gestureModifier), content = content)
}

private suspend fun AwaitPointerEventScope.handleLockedPointerGesture(
    down: PointerInputChange,
    touchSlop: Float,
    onLockedTap: () -> Unit,
) {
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
            if (!movedWhileLocked) onLockedTap()
            break
        }
    }
}

private suspend fun AwaitPointerEventScope.handleActivePointerGesture(
    down: PointerInputChange,
    host: GestureDispatchHost,
    tapTracker: TapGestureTracker,
    topDeadZonePx: Float,
    bottomDeadZonePx: Float,
) {
    val touchSlop = viewConfiguration.touchSlop
    val longPressTimeout = viewConfiguration.longPressTimeoutMillis
    val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
    val initialConfig = host.configProvider()
    val startX = down.position.x
    val downY = down.position.y
    val isLeftSide = startX < size.width / 2f
    val session = ActiveDragSession(
        pressTime = System.currentTimeMillis(),
        startX = startX,
        downY = downY,
        isLeftSide = isLeftSide,
        downInVerticalDeadZone = shouldBlockPlayerGesture(
            presentation = initialConfig.presentation,
            intent = PlayerGestureIntent.VERTICAL_DRAG,
            isPortraitOrientation = initialConfig.isPortraitOrientation,
            downY = downY,
            height = size.height.toFloat(),
            topDeadZone = topDeadZonePx,
            bottomDeadZone = bottomDeadZonePx,
        ),
        baseBrightness = if (isLeftSide) host.gestureState.brightnessVal else 0f,
        baseVolume = if (!isLeftSide) host.gestureState.volumeVal else 0f,
    )
    host.gestureState.seekBaseMs = host.viewModel.engine.position.value

    while (true) {
        val cfg = host.configProvider()
        val canLongPress = !cfg.showControls && !cfg.showInfoPanel &&
            !session.dragged && !session.longPressFired && !session.consumedByChild
        val event = if (canLongPress) {
            val remaining = longPressTimeout - (System.currentTimeMillis() - session.pressTime)
            if (remaining <= 0) null else withTimeoutOrNull(remaining) { awaitPointerEvent() }
        } else {
            awaitPointerEvent()
        }
        if (event == null) {
            activateLongPressSpeed(host, session, cfg)
            continue
        }
        if (event.changes.any { it.isConsumed }) {
            if (handleChildConsumedEvent(host, session, tapTracker, event.changes.none { it.pressed })) break
            continue
        }
        val pressedCount = event.changes.count { it.pressed }
        val nextOwner = resolvePlayerGestureOwner(session.gestureOwner, pressedCount)
        if (session.gestureOwner == PlayerGestureOwner.SINGLE && nextOwner == PlayerGestureOwner.TRANSFORM) {
            transitionToTransformOwner(host, session, tapTracker, nextOwner)
        }
        if (session.gestureOwner == PlayerGestureOwner.TRANSFORM) {
            val zoom = event.calculateZoom()
            if (zoom != 1f) host.viewModel.applyPinchZoomFactor(zoom)
            event.changes.forEach { it.consume() }
            if (pressedCount == 0) {
                host.viewModel.finishPinchZoom()
                host.callbacksProvider().onRenewControlsDeadline()
                break
            }
            continue
        }
        val change = event.changes.firstOrNull() ?: continue
        if (!change.pressed) {
            handlePointerRelease(
                host = host,
                session = session,
                tapTracker = tapTracker,
                widthPx = size.width.toFloat(),
                doubleTapTimeout = doubleTapTimeout,
            )
            break
        }
        handleSingleFingerMove(
            host = host,
            session = session,
            change = change,
            touchSlop = touchSlop,
            widthPx = size.width.toFloat(),
            heightPx = size.height.toFloat(),
        )
    }
}

private fun activateLongPressSpeed(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    cfg: PlayerGestureConfig,
) {
    session.prevRate = cfg.playbackState.rate
    host.viewModel.selectSpeed(cfg.longPressSpeed)
    host.haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    host.gestureState.longPressActive = true
    session.longPressFired = true
    host.gestureState.showBrightness = false
    host.gestureState.showVolume = false
}

private fun handleChildConsumedEvent(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    tapTracker: TapGestureTracker,
    allReleased: Boolean,
): Boolean {
    session.consumedByChild = true
    tapTracker.cancelPendingSingleTap()
    tapTracker.lastTapTimeMs = 0L
    if (session.longPressFired) {
        host.viewModel.selectSpeed(session.prevRate)
        host.gestureState.longPressActive = false
        session.longPressFired = false
    }
    host.gestureState.seeking = false
    host.gestureState.showBrightness = false
    host.gestureState.showVolume = false
    if (allReleased) {
        host.callbacksProvider().onRenewControlsDeadline()
        return true
    }
    return false
}

private fun transitionToTransformOwner(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    tapTracker: TapGestureTracker,
    nextOwner: PlayerGestureOwner,
) {
    session.gestureOwner = nextOwner
    tapTracker.cancelPendingSingleTap()
    tapTracker.lastTapTimeMs = 0L
    if (session.longPressFired) {
        host.viewModel.selectSpeed(session.prevRate)
        host.gestureState.longPressActive = false
        session.longPressFired = false
    }
    if (host.gestureState.seeking) {
        host.gestureState.seekTargetMs = host.gestureState.seekBaseMs
        host.gestureState.seeking = false
    }
    if (session.dragAxis == 2 && session.isLeftSide) {
        host.gestureState.brightnessVal = session.baseBrightness
        host.activity?.window?.let { w ->
            w.attributes = w.attributes.apply { screenBrightness = session.baseBrightness }
        }
    } else if (session.dragAxis == 2) {
        host.gestureState.volumeVal = session.baseVolume
        host.audioManager?.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (session.baseVolume * host.maxVolume).toInt().coerceIn(0, host.maxVolume),
            0,
        )
    }
    host.gestureState.showBrightness = false
    host.gestureState.showVolume = false
    session.dragged = true
    host.callbacksProvider().onRenewControlsDeadline()
}

private fun handlePointerRelease(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    tapTracker: TapGestureTracker,
    widthPx: Float,
    doubleTapTimeout: Long,
) {
    val callbacks = host.callbacksProvider()
    if (session.consumedByChild) {
        callbacks.onRenewControlsDeadline()
        return
    }
    if (session.longPressFired) {
        host.viewModel.selectSpeed(session.prevRate)
        host.gestureState.longPressActive = false
    } else if (shouldHandlePlayerSurfaceTap(
            consumedByChild = session.consumedByChild,
            dragged = session.dragged,
            longPressFired = session.longPressFired,
        )
    ) {
        handleSurfaceTap(host, session, tapTracker, widthPx, doubleTapTimeout)
    }
    if (host.gestureState.seeking) {
        host.viewModel.performSeekTo(host.gestureState.seekTargetMs)
        host.gestureState.seeking = false
    }
    host.gestureState.showBrightness = false
    host.gestureState.showVolume = false
    callbacks.onRenewControlsDeadline()
}

private fun handleSurfaceTap(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    tapTracker: TapGestureTracker,
    widthPx: Float,
    doubleTapTimeout: Long,
) {
    val cfg = host.configProvider()
    val callbacks = host.callbacksProvider()
    if (cfg.showInfoPanel) {
        callbacks.onDismissInfoPanel()
        return
    }
    val now = System.currentTimeMillis()
    val zone = resolveDoubleTapZone(session.startX, widthPx)
    val inContinuation = (zone == DoubleTapZone.LEFT_REWIND || zone == DoubleTapZone.RIGHT_FORWARD) &&
        tapTracker.doubleTapSeekState.activeZone == zone &&
        now <= tapTracker.doubleTapSeekState.windowExpiresAtMs
    val isDoubleTap = now - tapTracker.lastTapTimeMs < doubleTapTimeout && tapTracker.lastTapZone == zone
    if (inContinuation || isDoubleTap) {
        tapTracker.cancelPendingSingleTap()
        when (zone) {
            DoubleTapZone.LEFT_REWIND,
            DoubleTapZone.RIGHT_FORWARD,
            -> {
                val stepDeltaMs = SettingBounds.sanitizeDoubleTapSeekSeconds(cfg.doubleTapSeekSeconds) * 1_000L
                val nextSeek = advanceDoubleTapSeek(
                    current = tapTracker.doubleTapSeekState,
                    zone = zone,
                    nowMs = now,
                    currentPositionMs = host.viewModel.engine.position.value,
                    durationMs = cfg.playbackState.durationMs,
                    stepDeltaMs = stepDeltaMs,
                )
                tapTracker.doubleTapSeekState = nextSeek
                host.viewModel.performSeekTo(nextSeek.targetMs)
                host.gestureState.doubleTapHint = formatSeekPreviewLabel(
                    targetMs = nextSeek.targetMs,
                    deltaMs = nextSeek.accumulatedDeltaMs,
                    chapters = cfg.chapters,
                )
                tapTracker.doubleTapHintJob?.cancel()
                tapTracker.doubleTapHintJob = host.scope.launch {
                    delay(750L)
                    host.gestureState.doubleTapHint = null
                }
                tapTracker.lastTapTimeMs = now
                tapTracker.lastTapZone = zone
            }
            DoubleTapZone.CENTER_PLAY_PAUSE -> {
                tapTracker.doubleTapSeekState = DoubleTapSeekState()
                if (cfg.playbackState.paused) host.viewModel.requestPlay() else host.viewModel.requestPause()
                tapTracker.lastTapTimeMs = 0L
                tapTracker.lastTapZone = null
            }
        }
    } else {
        tapTracker.doubleTapSeekState = DoubleTapSeekState()
        tapTracker.lastTapTimeMs = now
        tapTracker.lastTapZone = zone
        tapTracker.cancelPendingSingleTap()
        tapTracker.pendingSingleTap = host.scope.launch {
            delay(doubleTapTimeout)
            host.callbacksProvider().onToggleControls(!host.configProvider().showControls)
            tapTracker.pendingSingleTap = null
        }
    }
}

private fun handleSingleFingerMove(
    host: GestureDispatchHost,
    session: ActiveDragSession,
    change: PointerInputChange,
    touchSlop: Float,
    widthPx: Float,
    heightPx: Float,
) {
    val dx = change.position.x - session.startX
    val dy = change.position.y - session.downY
    val moved = abs(dx) > touchSlop || abs(dy) > touchSlop
    if (!moved || session.longPressFired) return

    val incX = change.position.x - session.prevX
    session.prevX = change.position.x
    val cfg = host.configProvider()
    if (!session.dragged) {
        session.dragged = true
        if (!cfg.showInfoPanel) {
            session.dragAxis = when {
                abs(dx) >= abs(dy) -> 1
                session.downInVerticalDeadZone -> 3
                else -> 2
            }
            if (session.dragAxis == 1) {
                host.gestureState.seeking = true
                host.gestureState.seekTargetMs = host.gestureState.seekBaseMs
            } else if (session.dragAxis == 2 && session.isLeftSide) {
                host.gestureState.brightnessVal = session.baseBrightness
                host.gestureState.showBrightness = true
            } else if (session.dragAxis == 2) {
                host.gestureState.volumeVal = session.baseVolume
                host.gestureState.showVolume = true
            }
            session.prevX = change.position.x
        }
    } else if (!cfg.showInfoPanel) {
        when (session.dragAxis) {
            1 -> if (abs(incX) >= 8f) {
                val durationMs = cfg.playbackState.durationMs
                val rangeMs = durationMs.coerceAtMost(90_000L)
                val delta = (incX / widthPx * rangeMs).toLong()
                host.gestureState.seekTargetMs = (host.gestureState.seekTargetMs + delta).coerceIn(0L, durationMs)
            }
            2 -> {
                val totalDy = change.position.y - session.downY
                if (session.isLeftSide) {
                    val b = (session.baseBrightness - totalDy / heightPx).coerceIn(0f, 1f)
                    if (abs(b - host.gestureState.brightnessVal) >= 0.005f) {
                        host.gestureState.brightnessVal = b
                        host.activity?.window?.let { w ->
                            w.attributes = w.attributes.apply { screenBrightness = b }
                        }
                    }
                } else {
                    val v = (session.baseVolume - totalDy / heightPx).coerceIn(0f, 1f)
                    if (abs(v - host.gestureState.volumeVal) >= 0.01f) {
                        host.gestureState.volumeVal = v
                        host.audioManager?.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            (v * host.maxVolume).toInt().coerceIn(0, host.maxVolume),
                            0,
                        )
                    }
                }
            }
        }
    }
}

/** 视频视口内拖动/长按提示浮标；竖屏伴生紧凑模式下居中显示避免 `-80.dp` 裁切。 */
@Composable
internal fun BoxScope.PlayerGestureHints(
    gestureState: PlayerGestureState,
    longPressSpeed: Float,
    isPortraitCompanion: Boolean,
    chapters: List<ChapterInfo> = emptyList(),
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

@Composable
internal fun GestureHint(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    Row(
        modifier = modifier
            .padding(top = spacing.xl)
            .background(overlay.chipSurface, shape = RoundedCornerShape(12.dp))
            .padding(horizontal = spacing.lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = overlay.primaryContent, modifier = Modifier.padding(end = spacing.sm))
        }
        Text(text, color = overlay.primaryContent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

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
