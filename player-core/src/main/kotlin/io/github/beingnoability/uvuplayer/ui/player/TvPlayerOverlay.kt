package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.ui.components.cleanPlayerOverlayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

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
    KeyEvent.KEYCODE_ESCAPE -> if (hasPendingBlindSeek || hasModalOrDrawer || hudVisible) {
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

/**
 * 10-Foot Android TV 一体化底部影院遥控 HUD：
 * - 组件常驻组合（不在外层包 AnimatedVisibility），视觉层内嵌 `AnimatedVisibility(140/180ms)`；
 * - 极简顶栏（大号清洗剧名 + HDR/倍速徽章，无盲猜图标）；
 * - 底部三层遥控栏（5% Overscan）：1. 防抖可聚焦进度条；2. 60dp 圆形主控 + 上/下集 + 大号时间；
 *   3. 短标签胶囊操作栏（严控总宽 ≤ 864dp，低频项收纳进「更多」）。
 */
@Composable
internal fun TvPlayerOverlay(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    positionFlow: StateFlow<Long>,
    rootFocusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    onRegisterScrubCanceler: (((() -> Boolean)?)) -> Unit = {},
) {
    val primaryFocusRequester = remember { FocusRequester() }
    val prevEpisodeFocusRequester = remember { FocusRequester() }
    val nextEpisodeFocusRequester = remember { FocusRequester() }
    val scrubberFocusRequester = remember { FocusRequester() }
    val firstCapsuleFocusRequester = remember { FocusRequester() }
    val subtitleCapsuleFocusRequester = remember { FocusRequester() }
    val audioCapsuleFocusRequester = remember { FocusRequester() }
    val settingsCapsuleFocusRequester = remember { FocusRequester() }
    val moreCapsuleFocusRequester = remember { FocusRequester() }
    val extCapsuleFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    var lastFocusedRequester by remember { mutableStateOf<FocusRequester?>(null) }
    var modalReturnFocusTarget by remember { mutableStateOf<FocusRequester?>(null) }
    var prevShowControls by remember { mutableStateOf(false) }
    var prevHasModal by remember { mutableStateOf(uiModel.hasAnyModal) }
    var scrubPreviewMs by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(uiModel.showControls, uiModel.hasAnyModal) {
        val hudJustOpened = uiModel.showControls && !prevShowControls
        val modalJustOpened = uiModel.hasAnyModal && !prevHasModal
        val modalJustClosed = !uiModel.hasAnyModal && prevHasModal
        prevShowControls = uiModel.showControls
        prevHasModal = uiModel.hasAnyModal
        if (modalJustOpened) {
            // 抽屉/弹窗打开瞬间快照当前焦点，防止关闭时首帧默认聚焦进度条覆写 lastFocusedRequester
            modalReturnFocusTarget = lastFocusedRequester ?: primaryFocusRequester
        }
        if (!uiModel.hasAnyModal) {
            when {
                !uiModel.showControls -> {
                    modalReturnFocusTarget = null
                    withFrameNanos { }
                    runCatching { rootFocusRequester.requestFocus() }
                }
                // modalJustClosed 优先于 hudJustOpened，保证关闭任意抽屉/弹窗后精准回焦原触发按钮
                modalJustClosed -> {
                    val target = modalReturnFocusTarget ?: lastFocusedRequester ?: primaryFocusRequester
                    modalReturnFocusTarget = null
                    withFrameNanos { }
                    withFrameNanos { }
                    lastFocusedRequester = target
                    if (runCatching { target.requestFocus() }.isFailure) {
                        lastFocusedRequester = primaryFocusRequester
                        runCatching { primaryFocusRequester.requestFocus() }
                    }
                    callbacks.onRenewControlsDeadline(false)
                }
                hudJustOpened -> {
                    // 双帧等待 AnimatedVisibility 完成挂载，稳定落焦至 60dp 圆形主控按钮
                    withFrameNanos { }
                    withFrameNanos { }
                    lastFocusedRequester = primaryFocusRequester
                    runCatching { primaryFocusRequester.requestFocus() }
                }
            }
        }
    }

    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val overlay = UvUDesignTokens.overlay
    val canHudFocus = uiModel.showControls && !uiModel.hasAnyModal
    val playingFallback = stringResource(R.string.player_playing_fallback_title)
    val cleanTitle = remember(uiModel.playTitle, uiModel.mediaInfo?.title, playingFallback) {
        cleanPlayerOverlayTitle(uiModel.playTitle.ifBlank { uiModel.mediaInfo?.title ?: playingFallback })
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 极简顶栏：大号清洗剧名 + 右侧紧凑状态徽章（HDR / 倍速）
        AnimatedVisibility(
            visible = uiModel.showControls,
            enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xC2000000), Color(0x45000000), Color.Transparent),
                        ),
                    )
                    .padding(horizontal = spacing.tvOverscanHorizontal, vertical = spacing.tvOverscanVertical),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = cleanTitle,
                    color = overlay.primaryContent,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.weight(1f).basicMarquee(),
                )
                uiModel.mediaInfo?.hdrInfo?.let { hdr ->
                    TvStatusBadge(label = hdr.compactBadgeLabel, accent = true)
                }
                formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)?.let { badge ->
                    TvStatusBadge(label = stringResource(R.string.player_sleep_timer_chip, badge), accent = false)
                }
                if (abs(uiModel.state.rate - 1f) > 0.01f) {
                    TvStatusBadge(label = formatSpeedLabel(uiModel.state.rate), accent = false)
                }
            }
        }

        // 底部三层 10-Foot 一体化遥控栏（5% Overscan：48dp H / 27dp V）
        AnimatedVisibility(
            visible = uiModel.showControls,
            enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0x60000000), Color(0xDD000000)),
                        ),
                    )
                    .padding(horizontal = spacing.tvOverscanHorizontal, vertical = spacing.tvOverscanVertical)
                    .focusProperties { canFocus = canHudFocus },
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 第 1 层：防抖可聚焦进度条（Focus Scrubber + 章节刻度与章节预览）
                TvFocusScrubber(
                    positionFlow = positionFlow,
                    durationMs = uiModel.state.durationMs,
                    chapters = uiModel.chapters,
                    canHudFocus = canHudFocus,
                    scrubPreviewMs = scrubPreviewMs,
                    onScrubPreviewChange = { scrubPreviewMs = it },
                    onCommitSeek = { targetMs ->
                        callbacks.onSeek(targetMs)
                        callbacks.onRenewControlsDeadline(true)
                    },
                    onScrubbingStateChange = callbacks.onSliderDraggingChange,
                    onRenewDeadline = { callbacks.onRenewControlsDeadline(true) },
                    onRegisterScrubCanceler = onRegisterScrubCanceler,
                    modifier = Modifier
                        .focusRequester(scrubberFocusRequester)
                        .focusProperties {
                            canFocus = canHudFocus
                            up = FocusRequester.Cancel
                            down = primaryFocusRequester
                        }
                        .onFocusChanged {
                            if (it.isFocused) {
                                lastFocusedRequester = scrubberFocusRequester
                                callbacks.onRenewControlsDeadline(false)
                            }
                        },
                )

                // 第 2 层：[上一集 48dp] [播放/暂停 60dp(默认首焦)] [下一集 48dp] + 右侧大号清晰时间（边界保留占位防丢焦）
                val showEpisodeNav = uiModel.hasEpisodeQueue &&
                    callbacks.onPreviousEpisode != null &&
                    callbacks.onNextEpisode != null
                Row(
                    modifier = Modifier.fillMaxWidth().focusGroup(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (showEpisodeNav) {
                        IconButton(
                            onClick = {
                                callbacks.onPreviousEpisode()
                                callbacks.onRenewControlsDeadline(true)
                            },
                            enabled = true,
                            modifier = Modifier
                                .size(48.dp)
                                .focusRequester(prevEpisodeFocusRequester)
                                .focusProperties {
                                    canFocus = canHudFocus
                                    up = scrubberFocusRequester
                                    down = firstCapsuleFocusRequester
                                    left = FocusRequester.Cancel
                                    right = primaryFocusRequester
                                }
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedRequester = prevEpisodeFocusRequester
                                        callbacks.onRenewControlsDeadline(false)
                                    }
                                }
                                .tvFocusHighlight(shape = CircleShape),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipPrevious,
                                contentDescription = stringResource(R.string.player_cd_prev_episode),
                                tint = if (uiModel.hasPreviousEpisode) {
                                    overlay.primaryContent
                                } else {
                                    overlay.secondaryContent.copy(alpha = 0.42f)
                                },
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }

                    FilledTonalIconButton(
                        onClick = {
                            callbacks.onPlayPause()
                            callbacks.onRenewControlsDeadline(true)
                        },
                        // 缓冲期保持可点击（允许随时暂停/恢复且杜绝起播丢焦）
                        enabled = true,
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier
                            .size(60.dp)
                            .focusRequester(primaryFocusRequester)
                            .focusProperties {
                                canFocus = canHudFocus
                                up = scrubberFocusRequester
                                down = firstCapsuleFocusRequester
                                left = if (showEpisodeNav) prevEpisodeFocusRequester else FocusRequester.Cancel
                                right = if (showEpisodeNav) nextEpisodeFocusRequester else FocusRequester.Cancel
                            }
                            .onFocusChanged {
                                if (it.isFocused) {
                                    lastFocusedRequester = primaryFocusRequester
                                    callbacks.onRenewControlsDeadline(false)
                                }
                            }
                            .tvFocusHighlight(shape = CircleShape),
                    ) {
                        if (uiModel.state.buffering && !uiModel.state.paused) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(26.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        } else {
                            Icon(
                                imageVector = if (uiModel.state.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                contentDescription = stringResource(
                                    if (uiModel.state.paused) R.string.player_cd_play else R.string.player_cd_pause,
                                ),
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }

                    if (showEpisodeNav) {
                        IconButton(
                            onClick = {
                                callbacks.onNextEpisode()
                                callbacks.onRenewControlsDeadline(true)
                            },
                            enabled = true,
                            modifier = Modifier
                                .size(48.dp)
                                .focusRequester(nextEpisodeFocusRequester)
                                .focusProperties {
                                    canFocus = canHudFocus
                                    up = scrubberFocusRequester
                                    down = firstCapsuleFocusRequester
                                    left = primaryFocusRequester
                                    right = FocusRequester.Cancel
                                }
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedRequester = nextEpisodeFocusRequester
                                        callbacks.onRenewControlsDeadline(false)
                                    }
                                }
                                .tvFocusHighlight(shape = CircleShape),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = stringResource(R.string.player_cd_next_episode),
                                tint = if (uiModel.hasNextEpisode) {
                                    overlay.primaryContent
                                } else {
                                    overlay.secondaryContent.copy(alpha = 0.42f)
                                },
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    TvTimeReadout(
                        positionFlow = positionFlow,
                        scrubPreviewMs = scrubPreviewMs,
                        durationMs = uiModel.state.durationMs,
                    )
                }

                // 第 3 层：紧凑短标签胶囊操作栏（严控总宽 ≤ 864dp，全焦点续命 + 首尾防逃逸 + 新版右侧「更多操作」抽屉）
                TvCapsuleActionBar(
                    uiModel = uiModel,
                    callbacks = callbacks,
                    canHudFocus = canHudFocus,
                    firstCapsuleFocusRequester = firstCapsuleFocusRequester,
                    subtitleCapsuleFocusRequester = subtitleCapsuleFocusRequester,
                    audioCapsuleFocusRequester = audioCapsuleFocusRequester,
                    settingsCapsuleFocusRequester = settingsCapsuleFocusRequester,
                    moreCapsuleFocusRequester = moreCapsuleFocusRequester,
                    extCapsuleFocusRequesters = extCapsuleFocusRequesters,
                    primaryFocusRequester = primaryFocusRequester,
                    onCapsuleFocused = { req ->
                        lastFocusedRequester = req
                        callbacks.onRenewControlsDeadline(false)
                    },
                )
            }
        }
    }
}

@Composable
private fun TvStatusBadge(
    label: String,
    accent: Boolean,
) {
    Surface(
        color = if (accent) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        } else {
            UvUDesignTokens.overlay.chipSurface
        },
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (accent) MaterialTheme.colorScheme.onPrimaryContainer else UvUDesignTokens.overlay.primaryContent,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TvFocusScrubber(
    positionFlow: StateFlow<Long>,
    durationMs: Long,
    chapters: List<ChapterInfo>,
    canHudFocus: Boolean,
    scrubPreviewMs: Long?,
    onScrubPreviewChange: (Long?) -> Unit,
    onCommitSeek: (Long) -> Unit,
    onScrubbingStateChange: (Boolean) -> Unit,
    onRenewDeadline: () -> Unit,
    onRegisterScrubCanceler: (((() -> Boolean)?)) -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var isFocused by remember { mutableStateOf(false) }
    var hadKeyRepeat by remember { mutableStateOf(false) }
    var debounceJob by remember { mutableStateOf<Job?>(null) }
    // 同步维护本地预览游标，避免同帧连续多次 DPAD_LEFT/RIGHT 在重组前读到旧的 scrubPreviewMs 而丢步
    val livePreviewMsRef = remember { arrayOfNulls<Long>(1) }

    val latestPositionMs by rememberUpdatedState(positionMs)
    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestCanHudFocus by rememberUpdatedState(canHudFocus)
    val latestOnScrubPreviewChange by rememberUpdatedState(onScrubPreviewChange)
    val latestOnCommitSeek by rememberUpdatedState(onCommitSeek)
    val latestOnScrubbingStateChange by rememberUpdatedState(onScrubbingStateChange)

    fun commitPreview() {
        debounceJob?.cancel()
        debounceJob = null
        hadKeyRepeat = false
        val target = livePreviewMsRef[0] ?: return
        livePreviewMsRef[0] = null
        latestOnScrubPreviewChange(null)
        latestOnScrubbingStateChange(false)
        latestOnCommitSeek(target)
    }

    fun cancelPreview(): Boolean {
        debounceJob?.cancel()
        debounceJob = null
        hadKeyRepeat = false
        if (livePreviewMsRef[0] != null) {
            livePreviewMsRef[0] = null
            latestOnScrubPreviewChange(null)
            latestOnScrubbingStateChange(false)
            return true
        }
        return false
    }

    DisposableEffect(Unit) {
        onRegisterScrubCanceler { cancelPreview() }
        onDispose {
            onRegisterScrubCanceler(null)
            debounceJob?.cancel()
            hadKeyRepeat = false
            livePreviewMsRef[0] = null
            latestOnScrubbingStateChange(false)
        }
    }

    val effectivePos = scrubPreviewMs ?: positionMs
    val progress = if (durationMs > 0L) (effectivePos.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    Column(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                val focusedNow = state.isFocused
                if (isFocused && !focusedNow) {
                    if (latestCanHudFocus) commitPreview() else cancelPreview()
                }
                isFocused = focusedNow
            }
            .onPreviewKeyEvent { event ->
                val duration = latestDurationMs
                if (duration <= 0L) return@onPreviewKeyEvent false
                val repeatCount = event.nativeKeyEvent.repeatCount
                when (
                    val act = resolveTvScrubberKeyAction(
                        key = event.key,
                        eventType = event.type,
                        isScrubbing = livePreviewMsRef[0] != null,
                        stepMs = tvDpadSeekStepMs(repeatCount),
                        commitOnKeyUp = hadKeyRepeat,
                    )
                ) {
                    is TvScrubberKeyAction.Step -> {
                        if (repeatCount > 0) hadKeyRepeat = true
                        val prev = livePreviewMsRef[0]
                        val base = prev ?: latestPositionMs
                        val next = (base + act.deltaMs).coerceIn(0L, duration)
                        livePreviewMsRef[0] = next
                        if (prev == null) {
                            latestOnScrubbingStateChange(true)
                        }
                        latestOnScrubPreviewChange(next)
                        onRenewDeadline()
                        debounceJob?.cancel()
                        debounceJob = scope.launch {
                            delay(300L)
                            commitPreview()
                        }
                        true
                    }
                    TvScrubberKeyAction.Commit -> {
                        commitPreview()
                        true
                    }
                    TvScrubberKeyAction.Cancel -> {
                        cancelPreview()
                        true
                    }
                    TvScrubberKeyAction.None -> false
                }
            }
            .tvFocusHighlight(shape = RoundedCornerShape(10.dp), focusedContainerAlpha = 0.06f)
            .focusable()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (scrubPreviewMs != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.player_seek_to_label,
                        formatSeekPreviewLabel(targetMs = scrubPreviewMs, chapters = chapters),
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        val trackHeight = if (isFocused || scrubPreviewMs != null) 8.dp else 5.dp
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(trackHeight),
            contentAlignment = Alignment.Center,
        ) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(RoundedCornerShape(4.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = overlay.primaryContent.copy(alpha = 0.30f),
            )
            if (chapters.isNotEmpty() && durationMs > 0L) {
                val tickColor = overlay.primaryContent.copy(alpha = 0.85f)
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val radius = (size.height * 0.42f).coerceAtLeast(2f)
                    for (chapter in chapters) {
                        if (chapter.timeMs <= 0L || chapter.timeMs >= durationMs) continue
                        val frac = (chapter.timeMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                        drawCircle(
                            color = tickColor,
                            radius = radius,
                            center = Offset(size.width * frac, size.height / 2f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvTimeReadout(
    positionFlow: StateFlow<Long>,
    scrubPreviewMs: Long?,
    durationMs: Long,
) {
    val overlay = UvUDesignTokens.overlay
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val shown = scrubPreviewMs ?: positionMs
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = formatTimeMs(shown),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (scrubPreviewMs != null) MaterialTheme.colorScheme.primary else overlay.primaryContent,
        )
        Text(
            text = "/ ${formatTimeMs(durationMs)}",
            style = MaterialTheme.typography.titleMedium,
            color = overlay.secondaryContent,
        )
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

@Composable
private fun TvCapsuleActionBar(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    canHudFocus: Boolean,
    firstCapsuleFocusRequester: FocusRequester,
    subtitleCapsuleFocusRequester: FocusRequester,
    audioCapsuleFocusRequester: FocusRequester,
    settingsCapsuleFocusRequester: FocusRequester,
    moreCapsuleFocusRequester: FocusRequester,
    extCapsuleFocusRequesters: MutableMap<String, FocusRequester>,
    primaryFocusRequester: FocusRequester,
    onCapsuleFocused: (FocusRequester) -> Unit,
) {
    // 使用窗口容器实宽 + 有效 LocalDensity 计算可用宽（避免 BoxWithConstraints 子组合破坏 D-Pad 与过时 screenWidthDp 告警）
    val density = LocalDensity.current
    val containerWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp().value }
    val hasQueue = callbacks.onOpenEpisodeQueue != null
    val maxExtCapsules = computeTvDirectExtensionCapsuleCount(containerWidthDp, hasQueue)
    val tvPartition = remember(uiModel.visibleExtensionActions, maxExtCapsules) {
        partitionTvExtensionActions(uiModel.visibleExtensionActions, maxExtCapsules)
    }
    val directExt = tvPartition.visibleActions
    val overflowExtCount = tvPartition.overflowActions.size

    Row(
        modifier = Modifier.fillMaxWidth().focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        callbacks.onOpenEpisodeQueue?.let { openQueue ->
            TvHudCapsule(
                label = stringResource(R.string.player_btn_episodes),
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                onClick = openQueue,
                modifier = Modifier
                    .focusRequester(firstCapsuleFocusRequester)
                    .focusProperties {
                        canFocus = canHudFocus
                        up = primaryFocusRequester
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                    }
                    .onFocusChanged { if (it.isFocused) onCapsuleFocused(firstCapsuleFocusRequester) },
            )
        }
        val subRequester = if (!hasQueue) firstCapsuleFocusRequester else subtitleCapsuleFocusRequester
        TvHudCapsule(
            label = stringResource(R.string.player_btn_subtitles),
            icon = Icons.Filled.Subtitles,
            onClick = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SUBTITLE) },
            modifier = Modifier
                .focusRequester(subRequester)
                .focusProperties {
                    canFocus = canHudFocus
                    up = primaryFocusRequester
                    down = FocusRequester.Cancel
                    if (!hasQueue) left = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(subRequester) },
        )
        TvHudCapsule(
            label = stringResource(R.string.player_btn_audio),
            icon = Icons.Rounded.Audiotrack,
            onClick = { callbacks.onOpenSettingsPane(PlayerSettingsPane.AUDIO) },
            modifier = Modifier
                .focusRequester(audioCapsuleFocusRequester)
                .focusProperties {
                    canFocus = canHudFocus
                    up = primaryFocusRequester
                    down = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(audioCapsuleFocusRequester) },
        )
        directExt.forEach { slot ->
            val action = slot.action
            val extKey = "${slot.extensionId}:${action.actionId}"
            key(extKey) {
                val extRequester = remember(extKey, extCapsuleFocusRequesters) {
                    extCapsuleFocusRequesters.getOrPut(extKey) { FocusRequester() }
                }
                TvHudCapsule(
                    label = action.shortLabel,
                    icon = extensionActionIconVector(action.icon),
                    highlighted = action.highlighted,
                    active = action.active,
                    enabled = action.enabled,
                    onClick = { callbacks.onTriggerExtensionAction(slot) },
                    modifier = Modifier
                        .focusRequester(extRequester)
                        .focusProperties {
                            canFocus = canHudFocus && action.enabled
                            up = primaryFocusRequester
                            down = FocusRequester.Cancel
                        }
                        .onFocusChanged { if (it.isFocused) onCapsuleFocused(extRequester) },
                )
            }
        }
        TvHudCapsule(
            label = stringResource(R.string.player_btn_settings),
            icon = Icons.Filled.Settings,
            onClick = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SPEED) },
            modifier = Modifier
                .focusRequester(settingsCapsuleFocusRequester)
                .focusProperties {
                    canFocus = canHudFocus
                    up = primaryFocusRequester
                    down = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(settingsCapsuleFocusRequester) },
        )
        TvHudCapsule(
            label = if (overflowExtCount > 0) {
                stringResource(R.string.player_btn_more_overflow, overflowExtCount)
            } else {
                stringResource(R.string.player_btn_more)
            },
            icon = Icons.Filled.MoreHoriz,
            highlighted = uiModel.showInfoPanel || overflowExtCount > 0,
            onClick = callbacks.onOpenMoreActions,
            modifier = Modifier
                .focusRequester(moreCapsuleFocusRequester)
                .focusProperties {
                    canFocus = canHudFocus
                    up = primaryFocusRequester
                    down = FocusRequester.Cancel
                    right = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(moreCapsuleFocusRequester) },
        )
    }
}

@Composable
private fun TvHudCapsule(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    active: Boolean = true,
    enabled: Boolean = true,
) {
    val overlay = UvUDesignTokens.overlay
    val shape = RoundedCornerShape(20.dp)
    val contentColor = when {
        !enabled -> overlay.secondaryContent.copy(alpha = 0.45f)
        highlighted -> MaterialTheme.colorScheme.tertiary
        active -> overlay.primaryContent
        else -> overlay.secondaryContent.copy(alpha = 0.72f)
    }
    Surface(
        color = overlay.chipSurface,
        contentColor = contentColor,
        shape = shape,
        modifier = modifier
            .height(40.dp)
            .tvFocusHighlight(shape = shape)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatSpeedLabel(speed: Float): String =
    if (speed == 1f) "1x" else "${"%.2f".format(speed).trimEnd('0').trimEnd('.')}x"

/**
 * 右侧扩展抽屉容器：由外层 [PlayerGlobalOverlays] 的单层 `UvUPlayerOverlayTheme` 提供暗色语义主题，
 * 避免重复嵌套主题；背景点击遮罩使用 `pointerInput` 防止 TV 焦点逃逸。
 */
@Composable
internal fun TvExtensionSideDrawerHost(
    isTv: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    val drawerFocusRequester = remember { FocusRequester() }
    val latestOnClose by rememberUpdatedState(onClose)
    LaunchedEffect(Unit) {
        withFrameNanos { }
        withFrameNanos { }
        runCatching { drawerFocusRequester.requestFocus() }
    }
    Box(modifier = modifier.fillMaxSize()) {
        // 全屏非聚焦点击遮罩：使用 pointerInput 而非 clickable，防止 TV D-Pad 焦点逃逸到不可见遮罩。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(overlay.scrim.copy(alpha = 0.45f))
                .pointerInput(Unit) {
                    detectTapGestures { latestOnClose() }
                },
        )
        Surface(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .then(drawerPanelModifier)
                .fillMaxHeight()
                .widthIn(min = if (isTv) 360.dp else 300.dp, max = if (isTv) 480.dp else 380.dp)
                .pointerInput(Unit) {
                    detectTapGestures { /* 拦截抽屉内部空白点击，防止透传到外部遮罩关闭 */ }
                }
                .focusProperties { left = FocusRequester.Cancel }
                .focusRequester(drawerFocusRequester)
                .focusGroup(),
            color = overlay.panelSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.statusBars
                            .union(WindowInsets.navigationBars)
                            .union(WindowInsets.displayCutout),
                    ),
            ) {
                content()
            }
        }
    }
}
