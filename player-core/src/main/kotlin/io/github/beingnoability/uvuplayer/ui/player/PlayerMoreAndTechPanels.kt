package io.github.beingnoability.uvuplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.player.LivePlaybackStats
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.ui.components.cleanPlayerOverlayTitle
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.delay

@Composable
internal fun TechInfoPanel(
    mediaInfo: MediaInfo,
    state: PlayerState,
    systemVolumePct: Int,
    engine: PlaybackEngine,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    drawerPanelModifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    val context = LocalContext.current
    val overlay = UvUDesignTokens.overlay
    var liveStats by remember { mutableStateOf(LivePlaybackStats()) }
    val closeFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { closeFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(engine) {
        while (true) {
            liveStats = runSuspendCatching { engine.readLiveStats() }.getOrDefault(liveStats)
            delay(1000)
        }
    }
    PlayerRightDrawerHost(
        isTv = isTv,
        onClose = onClose,
        phoneWidthDp = 300.dp,
        tvWidthDp = 400.dp,
        modifier = modifier,
        drawerPanelModifier = drawerPanelModifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(if (isTv) 18.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.player_tech_info_title),
                    color = overlay.primaryContent,
                    style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Box(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.focusRequester(closeFocusRequester).tvFocusHighlight(),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.player_cd_close), tint = overlay.primaryContent)
                }
            }
            InfoGroup(stringResource(R.string.player_tech_group_video), isTv) {
                InfoRow(stringResource(R.string.player_tech_engine), mediaInfo.engineKind.displayName, isTv)
                InfoRow(stringResource(R.string.player_tech_codec), mediaInfo.videoCodec, isTv)
                InfoRow(stringResource(R.string.player_tech_resolution), "${mediaInfo.width}x${mediaInfo.height}", isTv)
                val fpsVal = liveStats.fps ?: mediaInfo.fps
                if (fpsVal > 0.0) InfoRow(stringResource(R.string.player_tech_fps), "%.2f".format(fpsVal), isTv)
                if (mediaInfo.videoBitrate > 0) InfoRow(stringResource(R.string.player_tech_bitrate), "${mediaInfo.videoBitrate / 1000} kbps", isTv)
                liveStats.droppedFrames?.let { if (it > 0) InfoRow(stringResource(R.string.player_tech_dropped_frames), "$it", isTv) }
                if (mediaInfo.rotation != 0) InfoRow(stringResource(R.string.player_tech_rotation), "${mediaInfo.rotation}°", isTv)
                mediaInfo.hdrInfo?.let { InfoRow("HDR", it.resolveDisplayBadgeLabel(context), isTv) }
            }
            InfoGroup(stringResource(R.string.player_tech_group_audio), isTv) {
                InfoRow(stringResource(R.string.player_tech_codec), mediaInfo.audioCodec, isTv)
                if (mediaInfo.audioSampleRate > 0) InfoRow(stringResource(R.string.player_tech_sample_rate), "${mediaInfo.audioSampleRate} Hz", isTv)
                if (mediaInfo.audioChannels > 0) InfoRow(stringResource(R.string.player_tech_channels), "${mediaInfo.audioChannels}", isTv)
                if (mediaInfo.audioBitrate > 0) InfoRow(stringResource(R.string.player_tech_bitrate), "${mediaInfo.audioBitrate / 1000} kbps", isTv)
                InfoRow(
                    stringResource(R.string.player_tech_passthrough),
                    stringResource(if (mediaInfo.audioPassthroughActive) R.string.player_tech_passthrough_hdmi else R.string.player_tech_passthrough_pcm),
                    isTv,
                )
            }
            InfoGroup(stringResource(R.string.player_tech_group_decode), isTv) {
                InfoRow(stringResource(R.string.player_tech_decoder), mediaInfo.decoderName ?: mediaInfo.hwdecCurrent ?: "—", isTv)
                InfoRow(
                    stringResource(R.string.player_tech_decode_mode),
                    stringResource(if (mediaInfo.isHardwareDecoded) R.string.player_tech_decode_hw else R.string.player_tech_decode_sw),
                    isTv,
                )
            }
            InfoGroup(stringResource(R.string.player_tech_group_render), isTv) {
                InfoRow(stringResource(R.string.player_tech_renderer), mediaInfo.vo ?: "—", isTv)
                InfoRow(stringResource(R.string.player_tech_gpu_api), mediaInfo.gpuApi ?: "—", isTv)
                liveStats.cacheSeconds?.let { InfoRow(stringResource(R.string.player_tech_buffer), "%.1f s".format(it), isTv) }
            }
            InfoGroup(stringResource(R.string.player_tech_group_status), isTv) {
                InfoRow(stringResource(R.string.player_tech_speed), "${state.rate}x", isTv)
                InfoRow(stringResource(R.string.player_tech_volume), "$systemVolumePct%", isTv)
                liveStats.avSyncMs?.let { InfoRow(stringResource(R.string.player_tech_av_sync), "%+.0f ms".format(it), isTv) }
            }
        }
    }
}

@Composable
private fun InfoGroup(title: String, isTv: Boolean, content: @Composable () -> Unit) {
    val groupModifier = if (isTv) {
        Modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .focusable()
            .padding(horizontal = 8.dp, vertical = 6.dp)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(modifier = groupModifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            title,
            color = MaterialTheme.colorScheme.primary,
            style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelMedium,
        )
        content()
    }
}

@Composable
private fun InfoRow(label: String, value: String?, isTv: Boolean) {
    val overlay = UvUDesignTokens.overlay
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = overlay.secondaryContent, style = if (isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
        Text(value ?: "—", color = overlay.primaryContent, style = if (isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
    }
}

/**
 * 自适应「更多操作」抽屉：
 * - TV 与横屏手机使用右侧抽屉（`PlayerRightDrawerHost`）；
 * - 手机竖屏使用原生 `ModalBottomSheet`（与播放设置/选集保持统一交互）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerMoreActionsDrawer(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    overflowExtensionActions: List<ControlBarActionSlotItem>,
    onDismiss: () -> Unit,
    isTv: Boolean,
    modifier: Modifier = Modifier,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val useRightDrawer = isTv || isLandscape
    val firstFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    val drawerBody: @Composable (Modifier) -> Unit = { contentModifier ->
        PlayerMoreDrawerBody(
            uiModel = uiModel,
            callbacks = callbacks,
            overflowExtensionActions = overflowExtensionActions,
            useRightDrawer = useRightDrawer,
            firstFocusRequester = firstFocusRequester,
            onDismiss = onDismiss,
            modifier = contentModifier,
        )
    }

    if (useRightDrawer) {
        PlayerRightDrawerHost(
            isTv = isTv,
            onClose = onDismiss,
            phoneWidthDp = 320.dp,
            tvWidthDp = 420.dp,
            drawerPanelModifier = modifier,
        ) {
            drawerBody(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp))
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val maxSheetHeight = (rememberWindowContainerHeightDp() * 0.72f).coerceAtLeast(240.dp)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            dragHandle = { BottomSheetDefaults.DragHandle() },
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            drawerBody(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun PlayerMoreDrawerBody(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    overflowExtensionActions: List<ControlBarActionSlotItem>,
    useRightDrawer: Boolean,
    firstFocusRequester: FocusRequester,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(R.string.player_more_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (useRightDrawer) {
                IconButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.player_cd_close))
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = useRightDrawer).focusGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (overflowExtensionActions.isNotEmpty()) {
                item(key = "more-ext-header") {
                    Text(stringResource(R.string.player_more_extensions), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                itemsIndexed(overflowExtensionActions, key = { _, s -> "more-ext-${s.extensionId}-${s.action.actionId}" }) { idx, slot ->
                    val action = slot.action
                    MoreDrawerActionRow(
                        icon = extensionActionIconVector(action.icon),
                        label = action.label,
                        enabled = action.enabled,
                        highlighted = action.highlighted,
                        modifier = if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier,
                        onClick = {
                            onDismiss()
                            callbacks.onTriggerExtensionAction(slot)
                        },
                    )
                }
                item(key = "more-ext-div") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
            }
            item(key = "more-aspect-sleep") {
                MoreDrawerAspectAndSleepSection(
                    uiModel = uiModel,
                    focusFirstAspect = overflowExtensionActions.isEmpty(),
                    firstFocusRequester = firstFocusRequester,
                    onSelectAspectMode = callbacks.onSelectVideoAspectMode,
                    onSelectSleepTimer = callbacks.onSelectSleepTimer,
                )
            }
            item(key = "more-skip-and-loop") {
                MoreDrawerSkipAndLoopSection(
                    uiModel = uiModel,
                    callbacks = callbacks,
                )
            }
            item(key = "more-actions-div") { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
            item(key = "more-screenshot") {
                MoreDrawerActionRow(
                    icon = Icons.Filled.PhotoCamera,
                    label = stringResource(if (uiModel.screenshotInProgress) R.string.player_more_screenshot_busy else R.string.player_more_screenshot),
                    enabled = uiModel.screenshotEnabled && !uiModel.screenshotInProgress,
                    onClick = {
                        onDismiss()
                        callbacks.onCaptureScreenshot()
                    },
                )
            }
            item(key = "more-techinfo") {
                MoreDrawerActionRow(
                    icon = Icons.Filled.Info,
                    label = stringResource(if (uiModel.showInfoPanel) R.string.player_more_hide_info else R.string.player_more_show_info),
                    enabled = uiModel.mediaInfo != null || uiModel.showInfoPanel,
                    highlighted = uiModel.showInfoPanel,
                    onClick = {
                        onDismiss()
                        callbacks.onToggleInfo()
                    },
                )
            }
            if (uiModel.canAuthorizeExternalLocalFolder) {
                item(key = "more-authorize-external-folder") {
                    MoreDrawerActionRow(
                        icon = Icons.Filled.FolderOpen,
                        label = stringResource(R.string.player_more_authorize_folder),
                        onClick = {
                            onDismiss()
                            callbacks.onAuthorizeExternalLocalFolder()
                        },
                    )
                }
            }
            if (uiModel.chapters.isNotEmpty()) {
                item(key = "more-chapters-header") {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text(stringResource(R.string.player_more_chapters, uiModel.chapters.size), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(uiModel.chapters, key = { "chapter-${it.index}" }) { chapter ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(UvUShapes.small)
                            .tvFocusHighlight(shape = UvUShapes.small)
                            .clickable {
                                onDismiss()
                                callbacks.onSeekToChapter(chapter)
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(text = formatTimeMs(chapter.timeMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Text(text = chapter.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MoreDrawerAspectAndSleepSection(
    uiModel: PlayerControlsUiModel,
    focusFirstAspect: Boolean,
    firstFocusRequester: FocusRequester,
    onSelectAspectMode: (VideoAspectMode) -> Unit,
    onSelectSleepTimer: (SleepTimerMode) -> Unit,
) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.player_more_aspect_ratio), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VideoAspectMode.entries.forEachIndexed { idx, mode ->
                val selected = uiModel.videoAspectMode == mode
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = UvUShapes.small,
                    border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = (if (focusFirstAspect && idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                        .weight(1f)
                        .height(40.dp)
                        .tvFocusHighlight(shape = UvUShapes.small)
                        .clip(UvUShapes.small)
                        .clickable { onSelectAspectMode(mode) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(mode.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        val activeSleepBadge = formatSleepTimerBadge(context, uiModel.sleepTimerMode, uiModel.sleepTimerRemainingSec)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.player_more_sleep_timer), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (activeSleepBadge != null) {
                Text(text = activeSleepBadge, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            }
        }
        Row(modifier = Modifier.fillMaxWidth().focusGroup(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            SleepTimerMode.entries.forEach { mode ->
                val selected = uiModel.sleepTimerMode == mode
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = UvUShapes.small,
                    border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .tvFocusHighlight(shape = UvUShapes.small)
                        .clip(UvUShapes.small)
                        .clickable { onSelectSleepTimer(mode) },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 2.dp)) {
                        Text(
                            text = stringResource(mode.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MoreDrawerActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        highlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(UvUShapes.small)
            .tvFocusHighlight(shape = UvUShapes.small)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
        Text(text = label, color = contentColor, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

/** 手机防误触锁屏态悬浮解锁胶囊（支持点击解锁，锁屏期间系统返回仅唤出此胶囊）。 */
@Composable
internal fun BoxScope.ScreenLockOverlay(
    showUnlockPill: Boolean,
    onUnlock: () -> Unit,
) {
    if (!showUnlockPill) return
    Surface(
        color = UvUDesignTokens.overlay.chipSurface,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .align(Alignment.CenterStart)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
            .padding(start = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onUnlock),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val unlockText = stringResource(R.string.player_btn_unlock)
            Icon(imageVector = Icons.Rounded.Lock, contentDescription = unlockText, tint = UvUDesignTokens.overlay.primaryContent, modifier = Modifier.size(20.dp))
            Text(text = unlockText, color = UvUDesignTokens.overlay.primaryContent, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** 5 秒可取消的播完自动连播倒计时胶囊（TV 自动聚焦「立即下一集」，按返回仅取消倒计时）。 */
@Composable
internal fun AutoNextCountdownPill(
    secondsLeft: Int,
    nextTitle: String,
    isTv: Boolean,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = UvUDesignTokens.overlay
    val playNowFocusRequester = remember { FocusRequester() }
    val cleanNextTitle = remember(nextTitle) { cleanPlayerOverlayTitle(nextTitle) }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { playNowFocusRequester.requestFocus() }
        }
    }

    Surface(
        color = overlay.panelSurface,
        contentColor = overlay.primaryContent,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.widthIn(min = 260.dp, max = if (isTv) 420.dp else 360.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.player_auto_next_countdown, secondsLeft),
                style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = overlay.primaryContent,
            )
            if (cleanNextTitle.isNotBlank()) {
                Text(text = cleanNextTitle, style = MaterialTheme.typography.bodySmall, color = overlay.secondaryContent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(
                modifier = Modifier.fillMaxWidth().focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.player_btn_cancel))
                }
                FilledTonalButton(onClick = onPlayNow, modifier = Modifier.focusRequester(playNowFocusRequester).tvFocusHighlight()) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.player_auto_next_play_now))
                }
            }
        }
    }
}

@Composable
internal fun PlaybackErrorOverlay(
    error: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    alternateEngineLabel: String? = null,
    onSwitchEngine: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val overlay = UvUDesignTokens.overlay
    val spacing = UvUDesignTokens.spacing
    val (title, hint) = friendlyError(context, error)
    val retryFocusRequester = remember { FocusRequester() }
    LaunchedEffect(error) { runCatching { retryFocusRequester.requestFocus() } }
    Box(modifier = modifier.background(overlay.scrim.copy(alpha = 0.85f)), contentAlignment = Alignment.Center) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(max = 400.dp).padding(spacing.xl),
        ) {
            Column(modifier = Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(56.dp))
                Spacer(Modifier.height(spacing.lg))
                Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                if (hint != null) {
                    Spacer(Modifier.height(spacing.sm))
                    Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(spacing.lg))
                Text(
                    error,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(spacing.xl))
                Row(horizontalArrangement = Arrangement.spacedBy(spacing.md), modifier = Modifier.focusGroup()) {
                    OutlinedButton(onClick = onBack, modifier = Modifier.tvFocusHighlight()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.player_btn_back))
                    }
                    OutlinedButton(onClick = onRetry, modifier = Modifier.focusRequester(retryFocusRequester).tvFocusHighlight()) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.player_btn_retry))
                    }
                }
                if (alternateEngineLabel != null && onSwitchEngine != null) {
                    Spacer(Modifier.height(spacing.sm))
                    FilledTonalButton(onClick = onSwitchEngine, modifier = Modifier.fillMaxWidth().tvFocusHighlight()) {
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.player_err_try_engine, alternateEngineLabel))
                    }
                }
            }
        }
    }
}
