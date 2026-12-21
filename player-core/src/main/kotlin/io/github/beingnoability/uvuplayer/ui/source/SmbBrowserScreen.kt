package io.github.beingnoability.uvuplayer.ui.source

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.browser.BrowserCrumb
import io.github.beingnoability.uvuplayer.ui.browser.MediaBrowserAdapter
import io.github.beingnoability.uvuplayer.ui.browser.UnifiedMediaBrowserScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun filterAndSortSmbEntries(raw: List<MediaEntry>): List<MediaEntry> =
    NaturalMediaNameComparator.sortEntriesDirectoriesFirst(
        raw.filter { it.isDirectory || isVideoFile(it.name) },
    )

@Composable
fun SmbBrowserScreen(
    onPlay: (PlayableMedia) -> Unit,
    connection: SmbConnection,
    playbackRepository: PlaybackRecordRepository? = null,
    onExit: () -> Unit,
) {
    val source = remember(connection) { SmbSource(connection) }
    val adapter = remember(connection) {
        object : MediaBrowserAdapter {
            override val saveKey: String = "smb:${connection.id}"
            override val initialStack: List<BrowserCrumb> = listOf(BrowserCrumb("/", connection.name))
            override val credentialUnavailable: Boolean get() = connection.credentialUnavailable
            override val credentialUnavailableMessage: String = "SMB 凭据不可用，请重新输入密码"
            override val emptyTitle: String = "该目录没有视频或子目录"
            override val playErrorMessage: String = "SMB 媒体打开失败"

            override fun mediaKeyFor(entry: MediaEntry): String = MediaKeys.smb(connection.id, entry.path)

            override fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
                BrowserCrumb(joinSmbPath(parentPath, entry.name), entry.name)

            override suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
                filterAndSortSmbEntries(withContext(Dispatchers.IO) { source.listFolderAll(path) })

            override fun formatLoadError(error: Throwable): String =
                "SMB 目录读取失败，请检查网络连接或共享配置"
        }
    }

    UnifiedMediaBrowserScreen(
        source = source,
        adapter = adapter,
        playbackRepository = playbackRepository,
        onPlay = onPlay,
        onExit = onExit,
    )
}

internal fun joinSmbPath(parent: String, child: String): String =
    "/" + listOf(parent.trim('/', '\\'), child.trim('/', '\\')).filter { it.isNotEmpty() }.joinToString("/") + "/"
