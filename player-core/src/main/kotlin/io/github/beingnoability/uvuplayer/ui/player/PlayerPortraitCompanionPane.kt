package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.extension.ExtensionPortraitCompanionHint
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.ui.components.cleanPlayerOverlayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val PORTRAIT_CURTAIN_FADE_OUT_MS = 120

internal data class PlayerExtensionUiState(
    val portraitCompanionExtIds: List<String>,
    val activePortraitCompanionExtId: String?,
    val anyPortraitCompanion: Boolean,
    val activePortraitCompanionCollapsed: Boolean,
    val anyExtensionModal: Boolean,
    val declarativeExtensionActions: List<ControlBarActionSlotItem>,
    val timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
)

internal data class PreAttachPortraitCompanionState(
    val extIds: List<String>,
    val collapsedByExtId: Map<String, Boolean>,
)

internal data class PortraitLayoutSettlementState(
    val layoutSettled: Boolean,
    val curtainVisible: Boolean,
)

/** 在会话控制器尚未挂载完成（首帧或切集过渡期）时，按已水合扩展的同步提示与保留折叠态推导零跳动初始布局。 */
internal fun resolvePreAttachPortraitCompanionState(
    extensions: List<PlayerExtension>,
    isTv: Boolean,
    preservedCollapsedByExtId: Map<String, Boolean> = emptyMap(),
): PreAttachPortraitCompanionState {
    if (isTv || extensions.isEmpty()) {
        return PreAttachPortraitCompanionState(emptyList(), emptyMap())
    }
    val ids = ArrayList<String>(extensions.size)
    val collapsedMap = LinkedHashMap<String, Boolean>()
    extensions.forEach { ext ->
        when (ext.initialPortraitCompanionHint(isTvDevice = false)) {
            ExtensionPortraitCompanionHint.NONE -> Unit
            ExtensionPortraitCompanionHint.EXPANDED -> {
                ids += ext.id
                collapsedMap[ext.id] = preservedCollapsedByExtId[ext.id] ?: false
            }
            ExtensionPortraitCompanionHint.COLLAPSED -> {
                ids += ext.id
                collapsedMap[ext.id] = preservedCollapsedByExtId[ext.id] ?: true
            }
        }
    }
    return PreAttachPortraitCompanionState(ids, collapsedMap)
}

@Composable
internal fun rememberPlayerExtensionUiState(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    selectedPortraitCompanionExtId: String?,
    isTv: Boolean = false,
    extensionsReady: Boolean = true,
    preservedPortraitCollapsedByExtId: Map<String, Boolean> = emptyMap(),
): PlayerExtensionUiState {
    var portraitCompanionMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasPortraitCompanion.value })
    }
    var portraitCompanionCollapsedMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.isPortraitCompanionCollapsed.value })
    }
    var extensionModalMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasActiveModal.value })
    }
    var extensionActionsMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.controlActions.value })
    }
    var densityBucketsMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.timelineDensityBuckets.value })
    }
    LaunchedEffect(controllers) {
        portraitCompanionMap = controllers.mapValues { it.value.hasPortraitCompanion.value }
        portraitCompanionCollapsedMap = controllers.mapValues { it.value.isPortraitCompanionCollapsed.value }
        extensionModalMap = controllers.mapValues { it.value.hasActiveModal.value }
        extensionActionsMap = controllers.mapValues { it.value.controlActions.value }
        densityBucketsMap = controllers.mapValues { it.value.timelineDensityBuckets.value }
        controllers.forEach { (extId, ctrl) ->
            launch {
                ctrl.hasPortraitCompanion.collect { enabled ->
                    portraitCompanionMap = portraitCompanionMap + (extId to enabled)
                }
            }
            launch {
                ctrl.isPortraitCompanionCollapsed.collect { collapsed ->
                    portraitCompanionCollapsedMap = portraitCompanionCollapsedMap + (extId to collapsed)
                }
            }
            launch {
                ctrl.hasActiveModal.collect { activeModal ->
                    extensionModalMap = extensionModalMap + (extId to activeModal)
                }
            }
            launch {
                ctrl.controlActions.collect { actions ->
                    extensionActionsMap = extensionActionsMap + (extId to actions)
                }
            }
            launch {
                ctrl.timelineDensityBuckets.collect { buckets ->
                    densityBucketsMap = densityBucketsMap + (extId to buckets)
                }
            }
        }
    }

    val preAttach = remember(controllers.isEmpty(), extensions, isTv, extensionsReady, preservedPortraitCollapsedByExtId) {
        if (controllers.isEmpty() && extensionsReady) {
            resolvePreAttachPortraitCompanionState(extensions, isTv, preservedPortraitCollapsedByExtId)
        } else {
            PreAttachPortraitCompanionState(emptyList(), emptyMap())
        }
    }
    val portraitCompanionExtIds = remember(controllers.isEmpty(), extensions, portraitCompanionMap, preAttach) {
        if (controllers.isNotEmpty()) {
            extensions.map { it.id }.filter { portraitCompanionMap[it] == true }
        } else {
            preAttach.extIds
        }
    }
    val activePortraitCompanionExtId = remember(selectedPortraitCompanionExtId, portraitCompanionExtIds) {
        resolveSelectedPortraitCompanionExtId(selectedPortraitCompanionExtId, portraitCompanionExtIds)
    }
    val activePortraitCompanionCollapsed = activePortraitCompanionExtId?.let { extId ->
        if (controllers.isNotEmpty()) {
            portraitCompanionCollapsedMap[extId] == true
        } else {
            preAttach.collapsedByExtId[extId] == true
        }
    } ?: false
    val declarativeExtensionActions = remember(extensions, extensionActionsMap) {
        extensions.flatMap { ext ->
            extensionActionsMap[ext.id].orEmpty().map { action ->
                ControlBarActionSlotItem(extensionId = ext.id, action = action)
            }
        }
    }
    val timelineDensityCurve = remember(extensions, densityBucketsMap) {
        val firstNonEmpty = extensions.firstNotNullOfOrNull { ext ->
            densityBucketsMap[ext.id]?.takeIf { it.isNotEmpty() }
        } ?: densityBucketsMap.values.firstOrNull { it.isNotEmpty() }
        if (firstNonEmpty != null) TimelineDensityCurve(firstNonEmpty) else TimelineDensityCurve.EMPTY
    }
    return PlayerExtensionUiState(
        portraitCompanionExtIds = portraitCompanionExtIds,
        activePortraitCompanionExtId = activePortraitCompanionExtId,
        anyPortraitCompanion = portraitCompanionExtIds.isNotEmpty(),
        activePortraitCompanionCollapsed = activePortraitCompanionCollapsed,
        anyExtensionModal = extensionModalMap.values.any { it },
        declarativeExtensionActions = declarativeExtensionActions,
        timelineDensityCurve = timelineDensityCurve,
    )
}

internal data class PortraitPresentationSettlementParams(
    val viewModel: PlayerSessionViewModel,
    val ui: PlayerScreenUiHolders,
    val sessionState: PlayerSessionUiState,
    val state: io.github.beingnoability.uvuplayer.core.player.PlayerState,
    val mediaInfo: io.github.beingnoability.uvuplayer.core.player.MediaInfo?,
    val tracks: io.github.beingnoability.uvuplayer.core.player.TrackList,
    val extUi: PlayerExtensionUiState,
    val isTv: Boolean,
    val isInPipMode: Boolean,
    val isPortraitOrientation: Boolean,
    val fullscreenRequested: Boolean,
    val autoLandscapeForWideVideo: Boolean,
    val userManuallyToggledOrientation: Boolean,
    val extensionsReady: Boolean,
    val effectiveError: String?,
)

@Composable
internal fun rememberPlayerPortraitSettlement(
    params: PortraitPresentationSettlementParams,
): PortraitLayoutSettlementState {
    val awaitingAutoLandscapeRotation = params.isPortraitOrientation && (
        params.ui.landscapeEntrySource == LandscapeEntrySource.AUTO_WIDE ||
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = params.isTv,
                    isInPipMode = params.isInPipMode,
                    autoLandscapeForWideVideo = params.autoLandscapeForWideVideo,
                    anyPortraitCompanion = params.extUi.anyPortraitCompanion,
                    userManuallyToggledOrientation = params.userManuallyToggledOrientation,
                    isPortraitOrientation = params.isPortraitOrientation,
                    videoWidth = params.mediaInfo?.effectiveDisplayWidth ?: 0,
                    videoHeight = params.mediaInfo?.effectiveDisplayHeight ?: 0,
                    alreadyAppliedForEpisode = params.ui.autoLandscapeAppliedGen == params.sessionState.episodeGeneration,
                    extensionsReady = params.extensionsReady,
                ),
            )
        )
    return rememberPortraitLayoutSettlementState(
        viewModel = params.viewModel,
        input = PortraitLayoutSettlementInput(
            isTv = params.isTv,
            isInPipMode = params.isInPipMode,
            isPortraitOrientation = params.isPortraitOrientation,
            fullscreenRequested = params.fullscreenRequested,
            effectiveError = params.effectiveError,
            settledForLaunch = params.viewModel.settledPortraitLayoutGen >= params.sessionState.launchSessionGeneration,
            hasPotentialPortraitCompanion = params.extUi.anyPortraitCompanion,
            autoLandscapeForWideVideo = params.autoLandscapeForWideVideo,
            extensionsReady = params.extensionsReady,
            launchSessionGeneration = params.sessionState.launchSessionGeneration,
            videoWidth = params.mediaInfo?.effectiveDisplayWidth ?: 0,
            videoHeight = params.mediaInfo?.effectiveDisplayHeight ?: 0,
            playbackStatus = params.state.status,
            hasVideoTrack = params.tracks.video.isNotEmpty(),
            hasAudioTrack = params.tracks.audio.isNotEmpty(),
            durationMs = params.state.durationMs,
            isPreparing = params.sessionState.isPreparing,
        ),
        awaitingAutoLandscapeRotation = awaitingAutoLandscapeRotation,
        onCurtainDismissed = { params.ui.renewControlsDeadline(show = true) },
    )
}

/**
 * 两阶段竖屏首帧布局稳定门控：
 * - 布局结算阶段（`layoutSettled`）：等待视频宽高/纯音频/错误或 800ms 兜底超时后一次性放行真实 `presentation` 到 `Column`；
 * - 撤幕过渡阶段（`curtainVisible`）：待真实布局生效后在纯黑幕布后等待 2 帧 `withFrameNanos`（让 `SurfaceView` Plane 0 完成几何同步）
 *   或续持 `autoLandscapeForWideVideo` 旋转窗口（上限 350ms），再柔和撤幕。
 */
@Composable
internal fun rememberPortraitLayoutSettlementState(
    viewModel: PlayerSessionViewModel,
    input: PortraitLayoutSettlementInput,
    awaitingAutoLandscapeRotation: Boolean,
    onCurtainDismissed: () -> Unit,
): PortraitLayoutSettlementState {
    val latestOnDismissed by rememberUpdatedState(onCurtainDismissed)
    var settledGen by remember(viewModel) { mutableLongStateOf(viewModel.settledPortraitLayoutGen) }
    val launchGen = input.launchSessionGeneration
    val settledForLaunch = settledGen >= launchGen
    val effectiveInput = if (settledForLaunch == input.settledForLaunch) {
        input
    } else {
        input.copy(settledForLaunch = settledForLaunch)
    }
    val shouldGate = shouldGatePortraitInitialLayout(effectiveInput)
    val layoutSettled = !shouldGate
    val readyToSettle = isPortraitLayoutReadyToSettle(effectiveInput)
    val hasError = effectiveInput.effectiveError != null

    var curtainVisible by remember(viewModel) { mutableStateOf(shouldGate) }

    val effectiveCurtainVisible = !hasError && (shouldGate || curtainVisible)

    LaunchedEffect(launchGen, shouldGate) {
        if (shouldGate) {
            curtainVisible = true
            delay(PORTRAIT_LAYOUT_SETTLEMENT_TIMEOUT_MS)
            viewModel.markPortraitLayoutSettled(launchGen)
            settledGen = viewModel.settledPortraitLayoutGen
        } else if (launchGen > 0L && !settledForLaunch) {
            // TV / PiP / 横屏进入 / Pure 关自动横屏：直接标记本轮已结算，后续旋转回竖屏绝不重盖黑幕
            viewModel.markPortraitLayoutSettled(launchGen)
            settledGen = viewModel.settledPortraitLayoutGen
        }
    }

    LaunchedEffect(launchGen, shouldGate, readyToSettle) {
        if (shouldGate && readyToSettle) {
            viewModel.markPortraitLayoutSettled(launchGen)
            settledGen = viewModel.settledPortraitLayoutGen
        }
    }

    LaunchedEffect(effectiveCurtainVisible, layoutSettled, hasError, awaitingAutoLandscapeRotation, launchGen) {
        if (!effectiveCurtainVisible) {
            if (curtainVisible) curtainVisible = false
            return@LaunchedEffect
        }
        if (!layoutSettled) return@LaunchedEffect
        if (awaitingAutoLandscapeRotation) {
            delay(AUTO_LANDSCAPE_ROTATION_GRACE_MS)
        }
        withFrameNanos { }
        withFrameNanos { }
        curtainVisible = false
        latestOnDismissed()
    }

    return PortraitLayoutSettlementState(
        layoutSettled = layoutSettled,
        curtainVisible = effectiveCurtainVisible,
    )
}

/** 根 `Box` 纯黑首帧结算幕：仅保留像素对齐的返回键、标题与居中转圈，遮罩 `SurfaceView` 重排并 120ms 柔和淡出。 */
@Composable
internal fun PortraitLayoutTransitionCurtain(
    visible: Boolean,
    playTitle: String,
    compactTopBar: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    val cleanTitle = remember(playTitle) {
        if (playTitle.isBlank()) "" else cleanPlayerOverlayTitle(playTitle)
    }
    AnimatedVisibility(
        visible = visible,
        enter = EnterTransition.None,
        exit = fadeOut(tween(PORTRAIT_CURTAIN_FADE_OUT_MS, easing = FastOutSlowInEasing)),
        modifier = modifier,
    ) {
        val touchBlockMod = if (visible) {
            Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        } else {
            Modifier
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .then(touchBlockMod),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        WindowInsets.statusBars.union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    )
                    .padding(horizontal = if (compactTopBar) spacing.xs else spacing.sm, vertical = 4.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.ui_action_back),
                        tint = overlay.primaryContent,
                    )
                }
                Text(
                    text = cleanTitle,
                    color = overlay.primaryContent,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = spacing.sm, end = spacing.md),
                )
            }
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center).size(32.dp),
                strokeWidth = 3.dp,
                color = overlay.primaryContent.copy(alpha = 0.85f),
            )
        }
    }
}

/** 竖屏伴生内容槽（如评论/番剧详情区），展开态占满剩余空间，折叠态贴底包裹 48dp 暗色停靠条；挂载前提供等高/等底色占位防跳动。 */
@Composable
internal fun ColumnScope.PlayerPortraitCompanionPane(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    portraitCompanionExtIds: List<String>,
    activeCompanionId: String?,
    onSelectCompanionExtId: (String) -> Unit,
    collapsed: Boolean = false,
) {
    val activeId = activeCompanionId ?: return
    val companionCtrl = controllers[activeId]
    if (collapsed) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        ) {
            PortraitCompanionTabsIfMultiple(extensions, portraitCompanionExtIds, activeId, onSelectCompanionExtId)
            Box(modifier = Modifier.fillMaxWidth().wrapContentHeight()) {
                if (companionCtrl != null) {
                    companionCtrl.PortraitCompanionContent(Modifier.fillMaxWidth())
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(UvUDesignTokens.overlay.panelSurface)
                            .navigationBarsPadding(),
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                        Box(modifier = Modifier.fillMaxWidth().height(48.dp))
                    }
                }
            }
        }
        return
    }
    HorizontalDivider()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        PortraitCompanionTabsIfMultiple(extensions, portraitCompanionExtIds, activeId, onSelectCompanionExtId)
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            companionCtrl?.PortraitCompanionContent(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun PortraitCompanionTabsIfMultiple(
    extensions: List<PlayerExtension>,
    portraitCompanionExtIds: List<String>,
    activeCompanionId: String,
    onSelectCompanionExtId: (String) -> Unit,
) {
    if (portraitCompanionExtIds.size <= 1) return
    val context = LocalContext.current
    val selectedTabIdx = portraitCompanionExtIds.indexOf(activeCompanionId).coerceAtLeast(0)
    SecondaryTabRow(selectedTabIndex = selectedTabIdx) {
        portraitCompanionExtIds.forEach { extId ->
            val title = extensions.firstOrNull { it.id == extId }?.resolveShortDisplayName(context) ?: extId
            Tab(
                selected = extId == activeCompanionId,
                onClick = { onSelectCompanionExtId(extId) },
                text = { Text(title, maxLines = 1) },
            )
        }
    }
}
