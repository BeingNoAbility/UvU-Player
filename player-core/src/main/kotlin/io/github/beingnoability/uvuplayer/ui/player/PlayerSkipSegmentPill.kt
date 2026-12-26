package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.SkipSegment
import io.github.beingnoability.uvuplayer.core.player.SkipSegmentKind
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.delay

private const val SKIP_PILL_AUTO_FADE_MS = 10_000L

internal fun formatAbLoopBadgeLabel(context: Context, state: AbLoopState): String? = when (state) {
    AbLoopState.Off -> null
    is AbLoopState.PointA -> {
        val aLabel = formatTimeMs(state.aMs)
        context.localizedStringOrFallback(R.string.player_ab_loop_badge_a, "A $aLabel", aLabel)
    }
    is AbLoopState.Active -> {
        val aLabel = formatTimeMs(state.aMs)
        val bLabel = formatTimeMs(state.bMs)
        context.localizedStringOrFallback(
            R.string.player_ab_loop_badge_active,
            "A-B $aLabel–$bLabel",
            aLabel,
            bLabel,
        )
    }
}

/**
 * 双端片头/片尾/前情/预告跳过悬浮胶囊：
 * - 手机端支持直接点击跳过与右侧关闭按钮；
 * - Android TV 仅在 HUD 隐藏、无模态弹窗且该片段首次浮现时轻获焦（OK 跳过、Back 关闭归还焦点、左右/播放暂停失焦透传）；
 * - 10 秒后自动淡出，避免遮挡正片。
 */
@Composable
internal fun BoxScope.PlayerSkipSegmentPillOverlay(
    segment: SkipSegment?,
    episodeGeneration: Long,
    willJumpNextEpisode: Boolean,
    isTv: Boolean,
    hudVisible: Boolean,
    hasAnyModal: Boolean,
    isPortraitCompanion: Boolean,
    rootFocusRequester: FocusRequester,
    onTriggerSkip: (SkipSegment) -> Unit,
    onDismiss: () -> Unit,
    onTvPillFocusChanged: (Boolean) -> Unit,
) {
    val visible = segment != null && !hasAnyModal
    val pillFocusRequester = remember { FocusRequester() }
    var lastAutoFocusedSegmentId by remember(episodeGeneration) { mutableStateOf<String?>(null) }

    LaunchedEffect(episodeGeneration, segment?.id, visible) {
        if (visible) {
            delay(SKIP_PILL_AUTO_FADE_MS)
            onDismiss()
        }
    }

    LaunchedEffect(episodeGeneration, segment?.id, isTv, hudVisible, hasAnyModal) {
        if (!isTv || segment == null || hudVisible || hasAnyModal) {
            if (!visible) onTvPillFocusChanged(false)
            return@LaunchedEffect
        }
        if (lastAutoFocusedSegmentId != segment.id) {
            lastAutoFocusedSegmentId = segment.id
            withFrameNanos { }
            withFrameNanos { }
            runCatching { pillFocusRequester.requestFocus() }
        }
    }

    DisposableEffect(Unit) {
        onDispose { onTvPillFocusChanged(false) }
    }

    val spacing = UvUDesignTokens.spacing
    val bottomPadding = when {
        isTv && hudVisible -> spacing.tvOverscanVertical + 188.dp
        isTv -> spacing.tvOverscanVertical + 24.dp
        isPortraitCompanion && hudVisible -> 88.dp
        isPortraitCompanion -> 14.dp
        hudVisible -> 96.dp
        else -> 24.dp
    }
    val endPadding = if (isTv) spacing.tvOverscanHorizontal else 18.dp
    val insetsModifier = if (isTv || isPortraitCompanion) {
        Modifier
    } else {
        Modifier.windowInsetsPadding(
            WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.End),
        )
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(UvUMotion.HUD_ENTER_MS, easing = FastOutSlowInEasing)),
        exit = fadeOut(tween(UvUMotion.HUD_EXIT_MS, easing = FastOutSlowInEasing)),
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .then(insetsModifier)
            .padding(end = endPadding, bottom = bottomPadding),
    ) {
        val activeSegment = segment ?: return@AnimatedVisibility
        val labelRes = when (activeSegment.kind) {
            SkipSegmentKind.INTRO -> R.string.player_skip_intro
            SkipSegmentKind.OUTRO -> if (willJumpNextEpisode) R.string.player_skip_outro_next else R.string.player_skip_outro
            SkipSegmentKind.RECAP -> R.string.player_skip_recap
            SkipSegmentKind.PREVIEW -> R.string.player_skip_preview
        }
        val overlay = UvUDesignTokens.overlay
        val shape = RoundedCornerShape(24.dp)

        Surface(
            color = overlay.panelSurface,
            contentColor = overlay.primaryContent,
            shape = shape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier
                        .then(if (isTv) Modifier.focusRequester(pillFocusRequester) else Modifier)
                        .onFocusChanged { focusState ->
                            if (isTv) onTvPillFocusChanged(focusState.isFocused)
                        }
                        .tvFocusHighlight(shape = shape)
                        .clip(shape)
                        .clickable {
                            onTvPillFocusChanged(false)
                            if (isTv && !hudVisible) runCatching { rootFocusRequester.requestFocus() }
                            onTriggerSkip(activeSegment)
                        }
                        .padding(
                            start = if (isTv) 16.dp else 14.dp,
                            end = if (isTv) 16.dp else 8.dp,
                            top = if (isTv) 11.dp else 9.dp,
                            bottom = if (isTv) 11.dp else 9.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(if (isTv) 22.dp else 18.dp),
                    )
                    Text(
                        text = stringResource(labelRes),
                        style = if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = overlay.primaryContent,
                    )
                }
                if (!isTv) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(34.dp).padding(end = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.player_cd_dismiss_skip_pill),
                            tint = overlay.secondaryContent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}
