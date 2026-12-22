package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
import androidx.compose.runtime.Composable
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavMediaSourceProvider
import kotlin.test.Test
import kotlin.test.assertEquals

class MediaSourceQuickConnectTest {

    private class FakeExtraProvider : MediaSourceProvider {
        override val providerId: String = "EXTRA_NAS"
        override val displayName: String = "ExtraNAS"
        override val defaultSourceKind: MediaSourceKind = MediaSourceKind.EXTERNAL
        override val addChoices: List<AddSourceChoice> = listOf(
            AddSourceChoice("add_extra", "扩展媒体库"),
        )
        override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean = false
        override fun isValidLaunchLocator(request: PlaybackPrepareRequest): Boolean = false
        override suspend fun preparePlayback(context: Context, request: PlaybackPrepareRequest): PreparedPlaybackTarget =
            error("unused")
        override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> = emptyList()
        override suspend fun removeItem(context: Context, itemId: String) = Unit
        @Composable
        override fun AddChoiceFlow(
            choiceId: String,
            onItemsUpdated: () -> Unit,
            onDismiss: () -> Unit,
            onError: (String) -> Unit,
        ) = Unit
        @Composable
        override fun BrowserContent(
            itemId: String,
            initialPath: String?,
            onPlay: (PlayableMedia) -> Unit,
            onExit: () -> Unit,
        ) = Unit
    }

    @Test
    fun `buildEmptyQuickConnectChoices picks SAF or direct local fallback and never drops built-in or plugin providers`() {
        val builtIns = listOf(
            WebDavMediaSourceProvider(),
            SmbMediaSourceProvider(),
            LocalMediaSourceProvider(),
        )

        val safChoices = buildEmptyQuickConnectChoices(builtIns, hasSafTreeHandler = true)
        assertEquals(
            listOf("LOCAL", "WEBDAV", "SMB"),
            safChoices.map { it.provider.providerId },
        )
        assertEquals(
            listOf(
                LocalMediaSourceProvider.CHOICE_ADD_SAF,
                WebDavMediaSourceProvider.CHOICE_ADD_WEBDAV,
                SmbMediaSourceProvider.CHOICE_ADD_SMB,
            ),
            safChoices.map { it.choiceId },
        )

        // No-DocumentsUI Android TV box must route local quick-connect directly to manual/USB path flow
        val tvNoSafChoices = buildEmptyQuickConnectChoices(builtIns, hasSafTreeHandler = false)
        assertEquals(
            listOf(
                LocalMediaSourceProvider.CHOICE_ADD_DIRECT,
                WebDavMediaSourceProvider.CHOICE_ADD_WEBDAV,
                SmbMediaSourceProvider.CHOICE_ADD_SMB,
            ),
            tvNoSafChoices.map { it.choiceId },
        )

        // Additional plugin provider (>3) is preserved instead of silently truncated
        val withExtra = buildEmptyQuickConnectChoices(builtIns + FakeExtraProvider(), hasSafTreeHandler = false)
        assertEquals(4, withExtra.size)
        assertEquals("EXTRA_NAS", withExtra.last().provider.providerId)
    }
}
