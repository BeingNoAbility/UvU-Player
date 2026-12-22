package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleLoader
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

private val simpleEpisodeRegex = Regex("(?:S\\d{1,2}E(\\d{1,4})|(?:^|[\\s.\\-_\\[\\(第])E?(\\d{1,4})(?:[集话\\]\\)\\s.\\-_]|$))", RegexOption.IGNORE_CASE)

internal fun extractSimpleEpisodeToken(name: String): Int? {
    val match = simpleEpisodeRegex.find(name) ?: return null
    val group = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
    return group.toIntOrNull()
}

@Composable
internal fun SiblingSubtitleDialog(
    candidates: List<SiblingSubtitleLoader.Candidate>,
    playTitle: String,
    onSelect: (SiblingSubtitleLoader.Candidate) -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.player_sibling_sub_title),
    emptyMessage: String = stringResource(R.string.player_sibling_sub_empty),
    onPickLocalFile: (() -> Unit)? = null,
) {
    val currentEpisode = remember(playTitle) { extractSimpleEpisodeToken(playTitle) }
    val ordered = remember(candidates, currentEpisode) {
        if (currentEpisode != null) {
            candidates.sortedByDescending { extractSimpleEpisodeToken(it.displayName) == currentEpisode }
        } else {
            candidates
        }
    }
    val initialFocusRequester = remember { FocusRequester() }
    LaunchedEffect(ordered.isEmpty()) {
        withFrameNanos { }
        withFrameNanos { }
        runCatching { initialFocusRequester.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (ordered.isEmpty()) {
                Text(
                    text = emptyMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                ) {
                    itemsIndexed(ordered, key = { _, item -> item.displayName }) { index, candidate ->
                        val ep = extractSimpleEpisodeToken(candidate.displayName)
                        val isMatch = currentEpisode != null && ep == currentEpisode
                        TextButton(
                            onClick = { onSelect(candidate) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (index == 0) Modifier.focusRequester(initialFocusRequester) else Modifier)
                                .tvFocusHighlight(),
                        ) {
                            Text(
                                text = if (isMatch) "▶ ${candidate.displayName}" else candidate.displayName,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (onPickLocalFile != null) {
                TextButton(
                    onClick = {
                        onDismiss()
                        onPickLocalFile()
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(stringResource(R.string.player_sibling_sub_pick_local))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .then(if (ordered.isEmpty()) Modifier.focusRequester(initialFocusRequester) else Modifier)
                    .tvFocusHighlight(),
            ) {
                Text(stringResource(R.string.player_btn_cancel))
            }
        },
    )
}
