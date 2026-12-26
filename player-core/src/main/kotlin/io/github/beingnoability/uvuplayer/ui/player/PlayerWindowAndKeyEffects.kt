package io.github.beingnoability.uvuplayer.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.player.shouldKeepScreenOn
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import kotlinx.coroutines.delay
import kotlin.math.abs

@Stable
internal class PortraitOrientationController(
    private val activity: Activity?,
    private val isInPipModeProvider: () -> Boolean = { false },
) {
    var fullscreenRequested by mutableStateOf(false)
        private set
    var awaitingPortraitRelease by mutableStateOf(false)
        private set

    private fun canChangeOrientation(): Boolean =
        !isInPipModeProvider() && activity?.isInMultiWindowMode != true

    fun enterFullscreen() {
        fullscreenRequested = true
        awaitingPortraitRelease = false
        if (canChangeOrientation()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    // AUDIT: 仅响应用户显式点击退出全屏按钮时恢复竖屏，并在旋转稳定后立即释放方向锁
    @android.annotation.SuppressLint("SourceLockedOrientationActivity")
    fun exitFullscreen() {
        fullscreenRequested = false
        awaitingPortraitRelease = true
        if (canChangeOrientation()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    fun releaseOrientationLock() {
        awaitingPortraitRelease = false
        if (canChangeOrientation()) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

@Composable
internal fun rememberPortraitOrientationController(
    activity: Activity?,
    orientation: Int,
    isInPipMode: Boolean = false,
): PortraitOrientationController {
    val latestPipMode = rememberUpdatedState(isInPipMode)
    val controller = remember(activity) { PortraitOrientationController(activity) { latestPipMode.value } }
    LaunchedEffect(orientation, controller.awaitingPortraitRelease, isInPipMode) {
        if (!isInPipMode && controller.awaitingPortraitRelease && orientation == Configuration.ORIENTATION_PORTRAIT) {
            delay(350)
            controller.releaseOrientationLock()
        }
    }
    DisposableEffect(activity) {
        onDispose { controller.releaseOrientationLock() }
    }
    return controller
}

@Composable
internal fun PlayerWindowSideEffects(
    activity: Activity?,
    lifecycleOwner: LifecycleOwner,
    viewModel: PlayerSessionViewModel,
    state: PlayerState,
    mediaInfo: MediaInfo?,
    isTv: Boolean = false,
    tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    activeEngineKind: PlaybackEngineKind = PlaybackEngineKind.MEDIA3,
    videoSurfaceView: SurfaceView? = null,
) {
    DisposableEffect(state.paused, state.status) {
        activity?.window?.let { window ->
            if (state.shouldKeepScreenOn()) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        onDispose {}
    }

    val videoFps = mediaInfo?.fps ?: 0.0
    LaunchedEffect(activity, isTv, tvRefreshRateMode, videoFps) {
        if (!isTv || activity == null) return@LaunchedEffect
        runCatching {
            val window = activity.window
            val lp = window.attributes
            if (tvRefreshRateMode != TvRefreshRateMode.ALWAYS) {
                if (lp.preferredDisplayModeId != 0) {
                    lp.preferredDisplayModeId = 0
                    window.attributes = lp
                }
                return@runCatching
            }
            if (videoFps <= 10.0) return@runCatching
            @Suppress("DEPRECATION")
            val display = if (Build.VERSION.SDK_INT >= 30) activity.display else activity.windowManager.defaultDisplay
            val currentMode = display?.mode
            val supported = display?.supportedModes ?: emptyArray()
            val targetMode = if (currentMode != null) {
                selectBestDisplayModeForFps(
                    videoFps = videoFps,
                    currentWidth = currentMode.physicalWidth,
                    currentHeight = currentMode.physicalHeight,
                    modes = supported.map { it.modeId to Triple(it.physicalWidth, it.physicalHeight, it.refreshRate) },
                )
            } else {
                null
            }
            if (targetMode != null && lp.preferredDisplayModeId != targetMode) {
                lp.preferredDisplayModeId = targetMode
                window.attributes = lp
            }
        }
    }

    LaunchedEffect(isTv, activeEngineKind, tvRefreshRateMode, videoFps, videoSurfaceView) {
        if (!isTv || activeEngineKind != PlaybackEngineKind.MPV || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@LaunchedEffect
        }
        val surface = videoSurfaceView?.holder?.surface?.takeIf { it.isValid } ?: return@LaunchedEffect
        runCatching {
            val wantSeamless = tvRefreshRateMode == TvRefreshRateMode.SEAMLESS_ONLY && videoFps > 10.0
            val rate = if (wantSeamless) videoFps.toFloat() else 0f
            val compat = if (wantSeamless) {
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            } else {
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(rate, compat, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            } else {
                surface.setFrameRate(rate, compat)
            }
        }
    }

    DisposableEffect(activity, isTv) {
        onDispose {
            if (isTv && activity != null) {
                runCatching {
                    val lp = activity.window.attributes
                    if (lp.preferredDisplayModeId != 0) {
                        lp.preferredDisplayModeId = 0
                        activity.window.attributes = lp
                    }
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> viewModel.onLifecycleStop()
                Lifecycle.Event.ON_START -> viewModel.onLifecycleStart()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** 纯函数：在保持当前物理分辨率不变的前提下，为目标视频帧率挑选最佳 Display.Mode（1x 精确匹配优先，其次 2x/3x 倍频）。 */
internal fun selectBestDisplayModeForFps(
    videoFps: Double,
    currentWidth: Int,
    currentHeight: Int,
    modes: List<Pair<Int, Triple<Int, Int, Float>>>,
): Int? {
    if (videoFps <= 10.0) return null
    val sameRes = modes.filter { (_, spec) -> spec.first == currentWidth && spec.second == currentHeight }
    if (sameRes.isEmpty()) return null
    for (multiplier in intArrayOf(1, 2, 3)) {
        val desiredHz = videoFps * multiplier
        val best = sameRes
            .map { (id, spec) -> id to abs(spec.third.toDouble() - desiredHz) }
            .filter { (_, diff) -> diff <= 0.15 }
            .minByOrNull { (_, diff) -> diff }
        if (best != null) return best.first
    }
    return null
}

internal data class OverlayCloseContext(
    val overlayState: PlayerOverlayState,
    val controllers: Map<String, ExtensionSessionController>,
    val onCloseSideDrawer: () -> Unit,
    val onCloseInfoPanel: () -> Unit,
    val onCloseSettings: () -> Unit,
    val onCloseEpisodeQueue: () -> Unit,
    val onCloseSiblingSubs: () -> Unit,
    val onCloseMoreActions: () -> Unit = {},
    val onCloseAutoNextCountdown: () -> Unit = {},
    val onDismissSkipSegmentPill: () -> Unit = {},
    val onClosePlaybackError: () -> Unit,
)

internal fun executeTopOverlayClose(context: OverlayCloseContext): Boolean =
    when (resolveTopOverlayCloseAction(context.overlayState)) {
        TopOverlayCloseAction.CLOSE_EXTENSION_MODAL -> context.controllers.values.any {
            runCatching { it.requestCloseModal() }.getOrDefault(false)
        }
        TopOverlayCloseAction.CLOSE_SIDE_DRAWER -> {
            context.onCloseSideDrawer()
            true
        }
        TopOverlayCloseAction.CLOSE_INFO_PANEL -> {
            context.onCloseInfoPanel()
            true
        }
        TopOverlayCloseAction.CLOSE_SETTINGS -> {
            context.onCloseSettings()
            true
        }
        TopOverlayCloseAction.CLOSE_EPISODE_QUEUE -> {
            context.onCloseEpisodeQueue()
            true
        }
        TopOverlayCloseAction.CLOSE_SIBLING_SUBS -> {
            context.onCloseSiblingSubs()
            true
        }
        TopOverlayCloseAction.CLOSE_MORE_ACTIONS -> {
            context.onCloseMoreActions()
            true
        }
        TopOverlayCloseAction.CLOSE_AUTO_NEXT_COUNTDOWN -> {
            context.onCloseAutoNextCountdown()
            true
        }
        TopOverlayCloseAction.DISMISS_SKIP_SEGMENT_PILL -> {
            context.onDismissSkipSegmentPill()
            true
        }
        TopOverlayCloseAction.CLOSE_PLAYBACK_ERROR -> {
            context.onClosePlaybackError()
            true
        }
        TopOverlayCloseAction.NONE -> false
    }

internal fun executeTopOverlayClose(
    overlayState: PlayerOverlayState,
    controllers: Map<String, ExtensionSessionController>,
    onCloseSideDrawer: () -> Unit,
    onCloseInfoPanel: () -> Unit,
    onCloseSettings: () -> Unit,
    onCloseEpisodeQueue: () -> Unit,
    onCloseSiblingSubs: () -> Unit,
    onClosePlaybackError: () -> Unit,
): Boolean = executeTopOverlayClose(
    OverlayCloseContext(
        overlayState = overlayState,
        controllers = controllers,
        onCloseSideDrawer = onCloseSideDrawer,
        onCloseInfoPanel = onCloseInfoPanel,
        onCloseSettings = onCloseSettings,
        onCloseEpisodeQueue = onCloseEpisodeQueue,
        onCloseSiblingSubs = onCloseSiblingSubs,
        onClosePlaybackError = onClosePlaybackError,
    ),
)

internal data class HardwareKeyDispatchContext(
    val keyEvent: KeyEvent,
    val viewModel: PlayerSessionViewModel,
    val sessionState: PlayerSessionUiState,
    val state: PlayerState,
    val showControls: Boolean,
    val overlayState: PlayerOverlayState,
    val hasPendingBlindSeek: Boolean = false,
    val isSkipPillTvFocused: Boolean = false,
    val onTriggerSkipSegmentPill: () -> Unit = {},
    val onClearSkipPillFocus: () -> Unit = {},
    val onStepBlindSeek: ((Long) -> Unit)? = null,
    val onCancelBlindSeek: () -> Boolean = { false },
    val onStopAndExit: () -> Unit = {},
    val onSetShowControls: (Boolean) -> Unit,
    val onSetShowInfoPanel: (Boolean) -> Unit,
    val onCloseTopOverlay: () -> Boolean,
    val onCancelActiveScrub: () -> Boolean = { false },
    val onRenewControlsDeadline: (Boolean) -> Unit,
)

private fun shouldClearSkipPillFocusFor(command: TvRemoteKeyCommand): Boolean = when (command) {
    TvRemoteKeyCommand.PLAY_PAUSE,
    TvRemoteKeyCommand.PLAY,
    TvRemoteKeyCommand.PAUSE,
    TvRemoteKeyCommand.SEEK_DELTA,
    TvRemoteKeyCommand.SHOW_HUD,
    TvRemoteKeyCommand.TOGGLE_HUD,
    TvRemoteKeyCommand.CLOSE_TOP_OVERLAY,
    -> true
    else -> false
}

internal fun dispatchPlayerHardwareKeyDown(context: HardwareKeyDispatchContext): Boolean {
    if (context.keyEvent.action != KeyEvent.ACTION_DOWN) return false
    if (context.isSkipPillTvFocused &&
        !context.showControls &&
        !context.overlayState.hasAnyModal &&
        (context.keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            context.keyEvent.keyCode == KeyEvent.KEYCODE_ENTER)
    ) {
        context.onClearSkipPillFocus()
        context.onTriggerSkipSegmentPill()
        return true
    }
    val action = resolveTvRemoteKeyDown(
        keyCode = context.keyEvent.keyCode,
        repeatCount = context.keyEvent.repeatCount,
        hudVisible = context.showControls,
        hasModalOrDrawer = context.overlayState.hasAnyModal,
        infoPanelOnlyOpen = context.overlayState.infoPanelOnlyOpen,
        hasPendingBlindSeek = context.hasPendingBlindSeek,
        hasSkipSegmentPill = context.overlayState.hasSkipSegmentPill,
    )
    if (context.isSkipPillTvFocused && shouldClearSkipPillFocusFor(action.command)) {
        context.onClearSkipPillFocus()
    }
    return when (action.command) {
        TvRemoteKeyCommand.PLAY_PAUSE -> {
            if (context.state.paused) context.viewModel.requestPlay() else context.viewModel.requestPause()
            context.onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.PLAY -> {
            context.viewModel.requestPlay()
            context.onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.PAUSE -> {
            context.viewModel.requestPause()
            context.onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.STOP_AND_EXIT -> {
            context.onCancelBlindSeek()
            context.viewModel.prepareForExit()
            context.onStopAndExit()
            true
        }
        TvRemoteKeyCommand.SEEK_DELTA -> {
            val stepBlindSeek = context.onStepBlindSeek
            if (stepBlindSeek != null) {
                stepBlindSeek(action.seekDeltaMs)
            } else {
                val base = context.viewModel.engine.position.value
                val target = (base + action.seekDeltaMs).coerceIn(0L, context.state.durationMs.coerceAtLeast(0L))
                context.viewModel.performSeekTo(target)
                context.viewModel.showSeekToast(target)
            }
            context.onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.PREVIOUS_EPISODE -> {
            context.onCancelBlindSeek()
            context.viewModel.selectPreviousEpisode()
            context.onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.NEXT_EPISODE -> {
            context.onCancelBlindSeek()
            context.viewModel.selectNextEpisode()
            context.onRenewControlsDeadline(false)
            true
        }
        TvRemoteKeyCommand.CONSUME -> true
        TvRemoteKeyCommand.TOGGLE_HUD -> {
            val next = !context.showControls
            context.onSetShowControls(next)
            if (next) context.onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.SHOW_HUD -> {
            context.onRenewControlsDeadline(true)
            true
        }
        TvRemoteKeyCommand.TOGGLE_INFO -> {
            val nextInfo = !context.overlayState.showInfoPanel
            if (nextInfo) context.viewModel.cancelAutoNextCountdown()
            context.onSetShowInfoPanel(nextInfo)
            true
        }
        TvRemoteKeyCommand.CLOSE_TOP_OVERLAY -> {
            when {
                context.onCancelBlindSeek() -> Unit
                context.onCloseTopOverlay() -> Unit
                context.onCancelActiveScrub() -> Unit
                context.showControls -> context.onSetShowControls(false)
            }
            true
        }
        TvRemoteKeyCommand.FORWARD_TO_EXTENSION -> {
            context.sessionState.controllers.values.any { ctrl ->
                runCatching { ctrl.onKeyEvent(context.keyEvent.keyCode) }.getOrDefault(false)
            }
        }
        TvRemoteKeyCommand.NONE -> {
            if (context.showControls && !context.overlayState.hasAnyModal) {
                context.onRenewControlsDeadline(false)
            }
            false
        }
    }
}
