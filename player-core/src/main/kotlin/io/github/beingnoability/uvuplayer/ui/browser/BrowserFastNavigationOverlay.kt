package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 统一适配 `LazyListState` 与 `LazyGridState` 的快速索引/滚动轨道控制器。 */
internal interface BrowserScrollController {
    val firstVisibleItemIndex: Int
    val visibleItemCount: Int
    val isScrollInProgress: Boolean
    suspend fun scrollToItem(index: Int)
}

internal class LazyListBrowserScrollController(
    private val state: LazyListState,
) : BrowserScrollController {
    override val firstVisibleItemIndex: Int get() = state.firstVisibleItemIndex
    override val visibleItemCount: Int get() = state.layoutInfo.visibleItemsInfo.size
    override val isScrollInProgress: Boolean get() = state.isScrollInProgress
    override suspend fun scrollToItem(index: Int) = state.scrollToItem(index)
}

internal class LazyGridBrowserScrollController(
    private val state: LazyGridState,
) : BrowserScrollController {
    override val firstVisibleItemIndex: Int get() = state.firstVisibleItemIndex
    override val visibleItemCount: Int get() = state.layoutInfo.visibleItemsInfo.size
    override val isScrollInProgress: Boolean get() = state.isScrollInProgress
    override suspend fun scrollToItem(index: Int) = state.scrollToItem(index)
}

/**
 * 手机端右侧自适应快速导航条：
 * - 当目录按名称排序且有效系统语言索引桶 >= 4 个时，展示 `# A..Z` / 系统语言字母索引条（点击/拖拽秒跳 + 气泡 + 触觉反馈）；
 * - 当按时间/大小排序或有效桶 < 4 个（如 200 集同前缀剧集）时，自动退化为可拖拽比例滚动轴 + 当前序号气泡。
 */
@Composable
internal fun BoxScope.PhoneBrowserFastNavigator(
    scrollController: BrowserScrollController,
    fastIndex: BrowserFastIndex,
) {
    if (!fastIndex.showFastNavigation) return
    if (fastIndex.useAlphabeticIndex) {
        PhoneAlphabeticIndexRail(scrollController = scrollController, fastIndex = fastIndex)
    } else {
        PhoneProportionalFastScrollbar(scrollController = scrollController, totalCount = fastIndex.totalCount)
    }
}

@Composable
private fun BoxScope.PhoneAlphabeticIndexRail(
    scrollController: BrowserScrollController,
    fastIndex: BrowserFastIndex,
) {
    val sections = fastIndex.sections
    if (sections.isEmpty()) return
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current

    var isInteracting by remember { mutableStateOf(false) }
    var draggedSectionIdx by remember { mutableIntStateOf(-1) }
    var railHeightPx by remember { mutableFloatStateOf(1f) }

    val activeFromList by remember(scrollController, fastIndex) {
        derivedStateOf { fastIndex.activeSectionIndexFor(scrollController.firstVisibleItemIndex) }
    }
    val highlightedIdx = if (isInteracting && draggedSectionIdx in sections.indices) {
        draggedSectionIdx
    } else {
        activeFromList
    }

    val bubbleLabel = sections.getOrNull(draggedSectionIdx)?.label
    var showBubble by remember { mutableStateOf(false) }
    LaunchedEffect(isInteracting, draggedSectionIdx) {
        if (isInteracting && draggedSectionIdx in sections.indices) {
            showBubble = true
        } else if (showBubble) {
            delay(260L)
            showBubble = false
        }
    }

    // 拖拽/点按时在轨道左侧弹出清晰大字号当前索引气泡
    AnimatedVisibility(
        visible = showBubble && !bubbleLabel.isNullOrEmpty(),
        enter = fadeIn(tween(80)),
        exit = fadeOut(tween(180)),
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(end = 44.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = CircleShape,
            shadowElevation = 6.dp,
            modifier = Modifier.size(56.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = bubbleLabel.orEmpty(),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
    }

    val railAlpha by animateFloatAsState(
        targetValue = if (isInteracting || scrollController.isScrollInProgress) 0.96f else 0.72f,
        animationSpec = tween(160),
        label = "alphaRailFade",
    )

    Surface(
        color = if (isInteracting) {
            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.42f)
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(end = 3.dp, top = 8.dp, bottom = 12.dp)
            .width(24.dp)
            .heightIn(max = (sections.size * 22 + 12).dp)
            .fillMaxHeight()
            .alpha(railAlpha)
            .onSizeChanged { sz -> if (sz.height > 0) railHeightPx = sz.height.toFloat() }
            .pointerInput(sections, scrollController) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    isInteracting = true
                    var lastTriggeredIdx = -1
                    fun selectAtY(y: Float) {
                        val frac = (y / railHeightPx).coerceIn(0f, 0.9999f)
                        val idx = (frac * sections.size).toInt().coerceIn(0, sections.lastIndex)
                        if (idx != lastTriggeredIdx) {
                            lastTriggeredIdx = idx
                            draggedSectionIdx = idx
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            scope.launch { scrollController.scrollToItem(sections[idx].targetIndex) }
                        }
                    }
                    try {
                        selectAtY(down.position.y)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            selectAtY(change.position.y)
                            change.consume()
                        }
                    } finally {
                        isInteracting = false
                    }
                }
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly,
        ) {
            val baseFontSize = if (sections.size > 24) 9.5.sp else 11.sp
            sections.forEachIndexed { idx, section ->
                val active = idx == highlightedIdx
                val itemFontSize = if (section.label.length > 1) 8.sp else baseFontSize
                Text(
                    text = section.label,
                    fontSize = itemFontSize,
                    lineHeight = baseFontSize,
                    fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Medium,
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                    softWrap = false,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun BoxScope.PhoneProportionalFastScrollbar(
    scrollController: BrowserScrollController,
    totalCount: Int,
) {
    if (totalCount <= 1) return
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var trackHeightPx by remember { mutableFloatStateOf(1f) }
    var showChrome by remember { mutableStateOf(false) }

    val scrollFraction by remember(scrollController, totalCount) {
        derivedStateOf {
            val visibleCount = scrollController.visibleItemCount.coerceAtLeast(1)
            val maxFirst = (totalCount - visibleCount).coerceAtLeast(1)
            (scrollController.firstVisibleItemIndex.toFloat() / maxFirst).coerceIn(0f, 1f)
        }
    }
    val effectiveFraction = if (isDragging) dragFraction else scrollFraction
    val dragDisplayIndex = (dragFraction * (totalCount - 1)).roundToInt().coerceIn(0, totalCount - 1)

    LaunchedEffect(isDragging, scrollController.isScrollInProgress) {
        if (isDragging || scrollController.isScrollInProgress) {
            showChrome = true
        } else {
            delay(1_400L)
            showChrome = false
        }
    }

    val thumbHeightDp = 44.dp
    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
    val thumbWidthDp by animateDpAsState(
        targetValue = if (isDragging) 7.dp else 4.dp,
        animationSpec = tween(120),
        label = "thumbWidth",
    )
    val thumbAlpha by animateFloatAsState(
        targetValue = when {
            isDragging -> 1f
            showChrome -> 0.85f
            else -> 0.30f
        },
        animationSpec = tween(180),
        label = "thumbAlpha",
    )
    val travelPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
    val thumbOffsetY = (effectiveFraction * travelPx).roundToInt()

    // 拖拽时的当前序号气泡（如 "128 / 200"）
    AnimatedVisibility(
        visible = isDragging,
        enter = fadeIn(tween(80)),
        exit = fadeOut(tween(180)),
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 12.dp, end = 34.dp)
            .offset { IntOffset(0, (thumbOffsetY - 4).coerceAtLeast(0)) },
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(16.dp),
            shadowElevation = 4.dp,
        ) {
            Text(
                text = "${dragDisplayIndex + 1} / $totalCount",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }

    Box(
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(end = 2.dp, top = 12.dp, bottom = 12.dp)
            .width(24.dp)
            .fillMaxHeight()
            .onSizeChanged { sz -> if (sz.height > 0) trackHeightPx = sz.height.toFloat() }
            .pointerInput(totalCount, scrollController) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    isDragging = true
                    var lastTarget = -1
                    fun jumpToY(y: Float) {
                        val usable = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
                        val frac = ((y - thumbHeightPx / 2f) / usable).coerceIn(0f, 1f)
                        dragFraction = frac
                        val target = (frac * (totalCount - 1)).roundToInt().coerceIn(0, totalCount - 1)
                        if (target != lastTarget) {
                            lastTarget = target
                            scope.launch { scrollController.scrollToItem(target) }
                        }
                    }
                    try {
                        jumpToY(down.position.y)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            jumpToY(change.position.y)
                            change.consume()
                        }
                    } finally {
                        isDragging = false
                    }
                }
            },
        contentAlignment = Alignment.TopEnd,
    ) {
        Box(
            modifier = Modifier
                .padding(end = 4.dp)
                .offset { IntOffset(0, thumbOffsetY) }
                .width(thumbWidthDp)
                .height(thumbHeightDp)
                .alpha(thumbAlpha)
                .clip(RoundedCornerShape(4.dp))
                .background(
                    if (isDragging) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                ),
        )
    }
}

/** TV 端非聚焦极细右侧位置滚动条（提供千级目录空间感，绝不抢 D-Pad 焦点）。 */
@Composable
internal fun BoxScope.TvBrowserPositionTrack(
    scrollController: BrowserScrollController,
    totalCount: Int,
) {
    if (totalCount < BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV) return
    val spacing = UvUDesignTokens.spacing
    val fraction by remember(scrollController, totalCount) {
        derivedStateOf {
            val visibleCount = scrollController.visibleItemCount.coerceAtLeast(1)
            val maxFirst = (totalCount - visibleCount).coerceAtLeast(1)
            (scrollController.firstVisibleItemIndex.toFloat() / maxFirst).coerceIn(0f, 1f)
        }
    }
    BoxWithConstraints(
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(
                end = (spacing.tvOverscanHorizontal - 20.dp).coerceAtLeast(12.dp),
                top = 8.dp,
                bottom = spacing.tvOverscanVertical,
            )
            .width(4.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.16f)),
    ) {
        val thumbFraction = (12f / totalCount.coerceAtLeast(12)).coerceIn(0.08f, 0.35f)
        val thumbHeight = maxHeight * thumbFraction
        val maxOffset = (maxHeight - thumbHeight).coerceAtLeast(0.dp)
        val density = LocalDensity.current
        Box(
            modifier = Modifier
                .offset { IntOffset(0, with(density) { (maxOffset * fraction).roundToPx() }) }
                .fillMaxWidth()
                .height(thumbHeight)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.78f)),
        )
    }
}

/**
 * TV 端 10-Foot 紧凑字母/系统语言网格快速跳转浮层：
 * 仅展示当前目录实际存在的索引桶（7 列网格），遥控器 3–4 下方向键即可秒跳任意字母。
 */
@Composable
internal fun TvAlphabeticJumpDialog(
    sections: List<BrowserIndexSection>,
    activeSectionIndex: Int,
    onSelect: (BrowserIndexSection) -> Unit,
    onDismiss: () -> Unit,
) {
    if (sections.isEmpty()) return
    val initialIdx = activeSectionIndex.coerceIn(0, sections.lastIndex)
    val initialFocusRequester = remember { FocusRequester() }
    LaunchedEffect(sections) {
        withFrameNanos { }
        runCatching { initialFocusRequester.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier
                .widthIn(min = 360.dp, max = 520.dp)
                .padding(horizontal = 24.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.ui_browser_quick_jump),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                val columns = 7
                val rows = remember(sections) { sections.chunked(columns) }
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rows.forEachIndexed { rowIdx, rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEachIndexed { colIdx, section ->
                                val flatIdx = rowIdx * columns + colIdx
                                val isCurrent = flatIdx == initialIdx
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHighest
                                    },
                                    contentColor = if (isCurrent) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(46.dp)
                                        .then(if (isCurrent) Modifier.focusRequester(initialFocusRequester) else Modifier)
                                        .tvFocusHighlight(shape = RoundedCornerShape(10.dp))
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onSelect(section) },
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = section.label,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            repeat(columns - rowItems.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_action_close))
                    }
                }
            }
        }
    }
}
