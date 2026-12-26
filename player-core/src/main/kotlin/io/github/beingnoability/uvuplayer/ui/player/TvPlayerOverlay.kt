package io.github.beingnoability.uvuplayer.ui.player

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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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

@Stable
private class TvHudFocusRequesters {
    val primary = FocusRequester()
    val prevEpisode = FocusRequester()
    val nextEpisode = FocusRequester()
    val scrubber = FocusRequester()
    val firstCapsule = FocusRequester()
    val subtitleCapsule = FocusRequester()
    val audioCapsule = FocusRequester()
    val settingsCapsule = FocusRequester()
    val moreCapsule = FocusRequester()
    val extCapsules = mutableMapOf<String, FocusRequester>()
}

/**
 * 10-Foot Android TV 一体化底部影院遥控 HUD：
 * - 组件常驻组合，视觉层内嵌 `AnimatedVisibility(140/180ms)`；
 * - 极简顶栏 + 底部三层遥控栏（防抖可聚焦进度条 / 60dp 圆形主控 / 短标签胶囊操作栏）。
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
    val focusRequesters = remember { TvHudFocusRequesters() }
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
        if (modalJustOpened) modalReturnFocusTarget = lastFocusedRequester ?: focusRequesters.primary
        if (!uiModel.hasAnyModal) {
            when {
                !uiModel.showControls -> {
                    modalReturnFocusTarget = null
                    withFrameNanos { }
                    runCatching { rootFocusRequester.requestFocus() }
                }
                modalJustClosed -> {
                    val target = modalReturnFocusTarget ?: lastFocusedRequester ?: focusRequesters.primary
                    modalReturnFocusTarget = null
                    withFrameNanos { }
                    withFrameNanos { }
                    lastFocusedRequester = target
                    if (runCatching { target.requestFocus() }.isFailure) {
                        lastFocusedRequester = focusRequesters.primary
                        runCatching { focusRequesters.primary.requestFocus() }
                    }
                    callbacks.onRenewControlsDeadline(false)
                }
                hudJustOpened -> {
                    withFrameNanos { }
                    withFrameNanos { }
                    lastFocusedRequester = focusRequesters.primary
                    runCatching { focusRequesters.primary.requestFocus() }
                }
            }
        }
    }

    val canHudFocus = uiModel.showControls && !uiModel.hasAnyModal
    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = uiModel.showControls,
            enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) { TvTopStatusRow(uiModel = uiModel) }

        AnimatedVisibility(
            visible = uiModel.showControls,
            enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) {
            TvBottomHudBar(
                uiModel = uiModel,
                callbacks = callbacks,
                positionFlow = positionFlow,
                canHudFocus = canHudFocus,
                focusRequesters = focusRequesters,
                scrubPreviewMs = scrubPreviewMs,
                onScrubPreviewChange = { scrubPreviewMs = it },
                onFocusedRequesterChange = { req ->
                    lastFocusedRequester = req
                    callbacks.onRenewControlsDeadline(false)
                },
                onRegisterScrubCanceler = onRegisterScrubCanceler,
            )
        }
    }
}

@Composable
private fun TvTopStatusRow(uiModel: PlayerControlsUiModel) {
    val context = LocalContext.current
    val spacing = UvUDesignTokens.spacing
    val overlay = UvUDesignTokens.overlay
    val playingFallback = stringResource(R.string.player_playing_fallback_title)
    val cleanTitle = remember(uiModel.playTitle, uiModel.mediaInfo?.title, playingFallback) {
        cleanPlayerOverlayTitle(uiModel.playTitle.ifBlank { uiModel.mediaInfo?.title ?: playingFallback })
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xC2000000), Color(0x45000000), Color.Transparent)))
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
        uiModel.mediaInfo?.hdrInfo?.let { hdr -> TvStatusBadge(label = hdr.compactBadgeLabel, accent = true) }
        formatAbLoopBadgeLabel(context, uiModel.abLoopState)?.let { badge ->
            TvStatusBadge(label = badge, accent = true)
        }
        formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)?.let { badge ->
            TvStatusBadge(label = stringResource(R.string.player_sleep_timer_chip, badge), accent = false)
        }
        if (abs(uiModel.state.rate - 1f) > 0.01f) TvStatusBadge(label = formatSpeed(uiModel.state.rate), accent = false)
    }
}

@Composable
private fun TvBottomHudBar(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    positionFlow: StateFlow<Long>,
    canHudFocus: Boolean,
    focusRequesters: TvHudFocusRequesters,
    scrubPreviewMs: Long?,
    onScrubPreviewChange: (Long?) -> Unit,
    onFocusedRequesterChange: (FocusRequester) -> Unit,
    onRegisterScrubCanceler: (((() -> Boolean)?)) -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x60000000), Color(0xDD000000))))
            .padding(horizontal = spacing.tvOverscanHorizontal, vertical = spacing.tvOverscanVertical)
            .focusProperties { canFocus = canHudFocus },
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TvFocusScrubber(
            positionFlow = positionFlow,
            durationMs = uiModel.state.durationMs,
            chapters = uiModel.chapters,
            timelineDensityCurve = uiModel.timelineDensityCurve,
            canHudFocus = canHudFocus,
            scrubPreviewMs = scrubPreviewMs,
            onScrubPreviewChange = onScrubPreviewChange,
            onCommitSeek = { targetMs ->
                callbacks.onSeek(targetMs)
                callbacks.onRenewControlsDeadline(true)
            },
            onScrubbingStateChange = callbacks.onSliderDraggingChange,
            onRenewDeadline = { callbacks.onRenewControlsDeadline(true) },
            onRegisterScrubCanceler = onRegisterScrubCanceler,
            modifier = Modifier
                .focusRequester(focusRequesters.scrubber)
                .focusProperties {
                    canFocus = canHudFocus
                    up = FocusRequester.Cancel
                    down = focusRequesters.primary
                }
                .onFocusChanged { if (it.isFocused) onFocusedRequesterChange(focusRequesters.scrubber) },
        )
        TvTransportRow(uiModel, callbacks, positionFlow, scrubPreviewMs, canHudFocus, focusRequesters, onFocusedRequesterChange)
        TvCapsuleActionBar(uiModel, callbacks, canHudFocus, focusRequesters, onFocusedRequesterChange)
    }
}

@Composable
private fun TvTransportRow(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    positionFlow: StateFlow<Long>,
    scrubPreviewMs: Long?,
    canHudFocus: Boolean,
    focusRequesters: TvHudFocusRequesters,
    onFocusedRequesterChange: (FocusRequester) -> Unit,
) {
    val overlay = UvUDesignTokens.overlay
    val showEpisodeNav = uiModel.hasEpisodeQueue && callbacks.onPreviousEpisode != null && callbacks.onNextEpisode != null
    Row(modifier = Modifier.fillMaxWidth().focusGroup(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (showEpisodeNav) {
            IconButton(
                onClick = {
                    callbacks.onPreviousEpisode()
                    callbacks.onRenewControlsDeadline(true)
                },
                enabled = true,
                modifier = Modifier
                    .size(48.dp)
                    .focusRequester(focusRequesters.prevEpisode)
                    .focusProperties {
                        canFocus = canHudFocus
                        up = focusRequesters.scrubber
                        down = focusRequesters.firstCapsule
                        left = FocusRequester.Cancel
                        right = focusRequesters.primary
                    }
                    .onFocusChanged { if (it.isFocused) onFocusedRequesterChange(focusRequesters.prevEpisode) }
                    .tvFocusHighlight(shape = CircleShape),
            ) {
                Icon(
                    Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.player_cd_prev_episode),
                    tint = if (uiModel.hasPreviousEpisode) overlay.primaryContent else overlay.secondaryContent.copy(alpha = 0.42f),
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        FilledTonalIconButton(
            onClick = {
                callbacks.onPlayPause()
                callbacks.onRenewControlsDeadline(true)
            },
            enabled = true,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            modifier = Modifier
                .size(60.dp)
                .focusRequester(focusRequesters.primary)
                .focusProperties {
                    canFocus = canHudFocus
                    up = focusRequesters.scrubber
                    down = focusRequesters.firstCapsule
                    left = if (showEpisodeNav) focusRequesters.prevEpisode else FocusRequester.Cancel
                    right = if (showEpisodeNav) focusRequesters.nextEpisode else FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onFocusedRequesterChange(focusRequesters.primary) }
                .tvFocusHighlight(shape = CircleShape),
        ) {
            if (uiModel.state.buffering && !uiModel.state.paused) {
                CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.5.dp, color = MaterialTheme.colorScheme.onPrimaryContainer)
            } else {
                Icon(
                    imageVector = if (uiModel.state.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = stringResource(if (uiModel.state.paused) R.string.player_cd_play else R.string.player_cd_pause),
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
                    .focusRequester(focusRequesters.nextEpisode)
                    .focusProperties {
                        canFocus = canHudFocus
                        up = focusRequesters.scrubber
                        down = focusRequesters.firstCapsule
                        left = focusRequesters.primary
                        right = FocusRequester.Cancel
                    }
                    .onFocusChanged { if (it.isFocused) onFocusedRequesterChange(focusRequesters.nextEpisode) }
                    .tvFocusHighlight(shape = CircleShape),
            ) {
                Icon(
                    Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.player_cd_next_episode),
                    tint = if (uiModel.hasNextEpisode) overlay.primaryContent else overlay.secondaryContent.copy(alpha = 0.42f),
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Spacer(Modifier.weight(1f))
        TvTimeReadout(positionFlow = positionFlow, scrubPreviewMs = scrubPreviewMs, durationMs = uiModel.state.durationMs)
    }
}

@Composable
private fun TvStatusBadge(label: String, accent: Boolean) {
    Surface(
        color = if (accent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f) else UvUDesignTokens.overlay.chipSurface,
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
    timelineDensityCurve: TimelineDensityCurve,
    canHudFocus: Boolean,
    scrubPreviewMs: Long?,
    onScrubPreviewChange: (Long?) -> Unit,
    onCommitSeek: (Long) -> Unit,
    onScrubbingStateChange: (Boolean) -> Unit,
    onRenewDeadline: () -> Unit,
    onRegisterScrubCanceler: (((() -> Boolean)?)) -> Unit,
    modifier: Modifier = Modifier,
) {
    val positionMs by positionFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var isFocused by remember { mutableStateOf(false) }
    var hadKeyRepeat by remember { mutableStateOf(false) }
    var debounceJob by remember { mutableStateOf<Job?>(null) }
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
                        val next = ((prev ?: latestPositionMs) + act.deltaMs).coerceIn(0L, duration)
                        livePreviewMsRef[0] = next
                        if (prev == null) latestOnScrubbingStateChange(true)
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
        TvFocusScrubberContent(progress, durationMs, chapters, timelineDensityCurve, isFocused, scrubPreviewMs)
    }
}

@Composable
private fun TvFocusScrubberContent(
    progress: Float,
    durationMs: Long,
    chapters: List<ChapterInfo>,
    timelineDensityCurve: TimelineDensityCurve,
    isFocused: Boolean,
    scrubPreviewMs: Long?,
) {
    val overlay = UvUDesignTokens.overlay
    if (scrubPreviewMs != null) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
            Text(
                text = stringResource(R.string.player_seek_to_label, formatSeekPreviewLabel(targetMs = scrubPreviewMs, chapters = chapters)),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            )
        }
    }
    if (!timelineDensityCurve.isEmpty) {
        TimelineDensityCurveCanvas(
            curve = timelineDensityCurve,
            modifier = Modifier.fillMaxWidth().height(18.dp),
        )
    }
    val trackHeight = if (isFocused || scrubPreviewMs != null) 8.dp else 5.dp
    Box(modifier = Modifier.fillMaxWidth().height(trackHeight), contentAlignment = Alignment.Center) {
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(trackHeight).clip(RoundedCornerShape(4.dp)),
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
                    drawCircle(color = tickColor, radius = radius, center = Offset(size.width * frac, size.height / 2f))
                }
            }
        }
    }
}

@Composable
private fun TvTimeReadout(positionFlow: StateFlow<Long>, scrubPreviewMs: Long?, durationMs: Long) {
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
        Text(text = "/ ${formatTimeMs(durationMs)}", style = MaterialTheme.typography.titleMedium, color = overlay.secondaryContent)
    }
}

@Composable
private fun TvCapsuleActionBar(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    canHudFocus: Boolean,
    focusRequesters: TvHudFocusRequesters,
    onCapsuleFocused: (FocusRequester) -> Unit,
) {
    val density = LocalDensity.current
    val containerWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp().value }
    val hasQueue = callbacks.onOpenEpisodeQueue != null
    val maxExtCapsules = computeTvDirectExtensionCapsuleCount(containerWidthDp, hasQueue)
    val tvPartition = remember(uiModel.visibleExtensionActions, maxExtCapsules) {
        partitionTvExtensionActions(uiModel.visibleExtensionActions, maxExtCapsules)
    }
    val directExt = tvPartition.visibleActions
    val overflowExtCount = tvPartition.overflowActions.size

    Row(modifier = Modifier.fillMaxWidth().focusGroup(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        callbacks.onOpenEpisodeQueue?.let { openQueue ->
            TvHudCapsule(
                label = stringResource(R.string.player_btn_episodes),
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                onClick = openQueue,
                modifier = Modifier
                    .focusRequester(focusRequesters.firstCapsule)
                    .focusProperties {
                        canFocus = canHudFocus
                        up = focusRequesters.primary
                        down = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                    }
                    .onFocusChanged { if (it.isFocused) onCapsuleFocused(focusRequesters.firstCapsule) },
            )
        }
        val subRequester = if (!hasQueue) focusRequesters.firstCapsule else focusRequesters.subtitleCapsule
        TvHudCapsule(
            label = stringResource(R.string.player_btn_subtitles),
            icon = Icons.Filled.Subtitles,
            onClick = { callbacks.onOpenSettingsPane(PlayerSettingsPane.SUBTITLE) },
            modifier = Modifier
                .focusRequester(subRequester)
                .focusProperties {
                    canFocus = canHudFocus
                    up = focusRequesters.primary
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
                .focusRequester(focusRequesters.audioCapsule)
                .focusProperties {
                    canFocus = canHudFocus
                    up = focusRequesters.primary
                    down = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(focusRequesters.audioCapsule) },
        )
        directExt.forEach { slot ->
            val action = slot.action
            val extKey = "${slot.extensionId}:${action.actionId}"
            key(extKey) {
                val extRequester = remember(extKey, focusRequesters) { focusRequesters.extCapsules.getOrPut(extKey) { FocusRequester() } }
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
                            up = focusRequesters.primary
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
                .focusRequester(focusRequesters.settingsCapsule)
                .focusProperties {
                    canFocus = canHudFocus
                    up = focusRequesters.primary
                    down = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(focusRequesters.settingsCapsule) },
        )
        TvHudCapsule(
            label = if (overflowExtCount > 0) stringResource(R.string.player_btn_more_overflow, overflowExtCount) else stringResource(R.string.player_btn_more),
            icon = Icons.Filled.MoreHoriz,
            highlighted = uiModel.showInfoPanel || overflowExtCount > 0,
            onClick = callbacks.onOpenMoreActions,
            modifier = Modifier
                .focusRequester(focusRequesters.moreCapsule)
                .focusProperties {
                    canFocus = canHudFocus
                    up = focusRequesters.primary
                    down = FocusRequester.Cancel
                    right = FocusRequester.Cancel
                }
                .onFocusChanged { if (it.isFocused) onCapsuleFocused(focusRequesters.moreCapsule) },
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
        modifier = modifier.height(40.dp).tvFocusHighlight(shape = shape).clip(shape).clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(modifier = Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(text = label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}
