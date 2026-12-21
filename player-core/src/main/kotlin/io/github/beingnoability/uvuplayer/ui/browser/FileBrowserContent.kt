package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.ui.components.UvUMediaEntryRow
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

@Composable
internal fun EntryRow(
    entry: MediaEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    playbackRecord: PlaybackRecord? = null,
) {
    UvUMediaEntryRow(
        entry = entry,
        onClick = onClick,
        modifier = modifier,
        playbackRecord = playbackRecord,
    )
}

@Composable
internal fun Breadcrumb(
    names: List<String>,
    onNavigate: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(names, key = { index, name -> "$index:$name" }) { index, name ->
            if (index > 0) {
                Text(
                    " / ",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                text = name,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .tvFocusHighlight()
                    .clickable { onNavigate(index) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}
