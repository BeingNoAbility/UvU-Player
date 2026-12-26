package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.util.formatTimeMs

/**
 * 嵌入「更多操作」抽屉的片头/片尾智能跳过与纯时钟 A-B 片段循环控制区。
 */
@Composable
internal fun MoreDrawerSkipAndLoopSection(
    uiModel: PlayerControlsUiModel,
    callbacks: PlayerControlCallbacks,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val folderPrefs = uiModel.folderPrefs
    val introSec = folderPrefs?.introSkipSec
    val outroSec = folderPrefs?.outroSkipSec
    val hasFolderSkip = introSec != null || outroSec != null
    val abBadge = formatAbLoopBadgeLabel(context, uiModel.abLoopState)

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Text(
            text = stringResource(R.string.player_more_skip_section),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        UvUSwitchRow(
            title = stringResource(R.string.player_more_auto_skip_intro),
            checked = uiModel.autoSkipIntro,
            onCheckedChange = callbacks.onAutoSkipIntroChange,
            horizontalPadding = 0.dp,
            verticalPadding = 2.dp,
        )
        UvUSwitchRow(
            title = stringResource(R.string.player_more_auto_skip_outro),
            checked = uiModel.autoSkipOutro,
            onCheckedChange = callbacks.onAutoSkipOutroChange,
            horizontalPadding = 0.dp,
            verticalPadding = 2.dp,
        )
        if (hasFolderSkip) {
            val summary = when {
                introSec != null && outroSec != null -> stringResource(
                    R.string.player_more_folder_skip_summary_both,
                    formatTimeMs(introSec.toLong() * 1_000L),
                    formatTimeMs(outroSec.toLong() * 1_000L),
                )
                introSec != null -> stringResource(
                    R.string.player_more_folder_skip_summary_intro,
                    formatTimeMs(introSec.toLong() * 1_000L),
                )
                else -> stringResource(
                    R.string.player_more_folder_skip_summary_outro,
                    formatTimeMs((outroSec ?: 0).toLong() * 1_000L),
                )
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactDrawerChipButton(
                label = stringResource(R.string.player_more_mark_intro_end),
                enabled = uiModel.canPersistFolderPrefs,
                selected = introSec != null,
                onClick = callbacks.onMarkFolderIntroEnd,
                modifier = Modifier.weight(1f),
            )
            CompactDrawerChipButton(
                label = stringResource(R.string.player_more_mark_outro_start),
                enabled = uiModel.canPersistFolderPrefs,
                selected = outroSec != null,
                onClick = callbacks.onMarkFolderOutroStart,
                modifier = Modifier.weight(1f),
            )
            if (hasFolderSkip) {
                CompactDrawerChipButton(
                    label = stringResource(R.string.player_more_clear_folder_skip),
                    enabled = uiModel.canPersistFolderPrefs,
                    selected = false,
                    onClick = callbacks.onClearFolderSkipPrefs,
                    modifier = Modifier.weight(0.75f),
                )
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.player_more_ab_loop_section),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (abBadge != null) {
                Text(
                    text = abBadge,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        val hasPointA = uiModel.abLoopState !is AbLoopState.Off
        Row(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactDrawerChipButton(
                label = stringResource(R.string.player_more_ab_loop_set_a),
                enabled = true,
                selected = uiModel.abLoopState is AbLoopState.PointA,
                onClick = callbacks.onSetAbLoopPointA,
                modifier = Modifier.weight(1f),
            )
            CompactDrawerChipButton(
                label = stringResource(R.string.player_more_ab_loop_set_b),
                enabled = hasPointA,
                selected = uiModel.abLoopState is AbLoopState.Active,
                onClick = callbacks.onSetAbLoopPointB,
                modifier = Modifier.weight(1f),
            )
            CompactDrawerChipButton(
                label = stringResource(R.string.player_more_ab_loop_clear),
                enabled = hasPointA,
                selected = false,
                onClick = callbacks.onClearAbLoop,
                modifier = Modifier.weight(0.85f),
            )
        }
    }
}

@Composable
private fun CompactDrawerChipButton(
    label: String,
    enabled: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val textColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        color = bgColor,
        shape = UvUShapes.small,
        border = if (selected && enabled) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier
            .height(38.dp)
            .tvFocusHighlight(shape = UvUShapes.small)
            .clip(UvUShapes.small)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text(
                text = label,
                color = textColor,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
