package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.focus.FocusRequester
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia

@Immutable
data class BrowserCrumb(val path: String, val name: String)

@Immutable
data class PinFolderTarget(
    val providerId: String,
    val sourceId: String,
    val folderPath: String,
    val displayName: String,
)

internal val BrowserCrumbListSaver = listSaver<List<BrowserCrumb>, String>(
    save = { it.flatMap { c -> listOf(c.path, c.name) } },
    restore = { it.chunked(2).map { c -> BrowserCrumb(c[0], c[1]) } },
)

class BrowserNavigator internal constructor(
    private val getStack: () -> List<BrowserCrumb>,
    private val updateStack: (List<BrowserCrumb>, Boolean) -> Unit,
    private val onExitRoot: () -> Unit,
) {
    val currentPath: String get() = getStack().last().path

    fun push(crumb: BrowserCrumb) {
        updateStack(getStack() + crumb, true)
    }

    fun popOrExit() {
        val stack = getStack()
        if (stack.size > 1) {
            updateStack(stack.dropLast(1), false)
        } else {
            onExitRoot()
        }
    }

    fun navigateToIndex(index: Int) {
        val stack = getStack()
        if (index in stack.indices && index < stack.lastIndex) {
            updateStack(stack.subList(0, index + 1).toList(), false)
        }
    }

    fun replaceStack(newStack: List<BrowserCrumb>, isForward: Boolean) {
        if (newStack.isNotEmpty()) {
            updateStack(newStack, isForward)
        }
    }
}

interface MediaBrowserAdapter {
    val saveKey: String
    val loadKey: Any get() = Unit
    /** 仅触发本地后台重排的键（如排序预设），变化时不重发网络请求也不触发自动进季。 */
    val sortKey: Any get() = Unit
    /** 当前排序形态，驱动大目录系统语言快速索引 / 比例滚动轴自适应切换。 */
    val indexOrder: BrowserIndexOrder get() = BrowserIndexOrder.DIRS_FIRST_NAME_ASC
    val initialStack: List<BrowserCrumb>
    val credentialUnavailable: Boolean get() = false
    val credentialUnavailableMessage: String get() = ""
    val emptyTitle: String get() = ""
    val playErrorMessage: String get() = ""
    val searchOverlayActive: Boolean get() = false
    val openedViaPinnedFolder: Boolean get() = false

    fun pinTargetFor(stack: List<BrowserCrumb>): PinFolderTarget? = null

    fun mediaKeyFor(entry: MediaEntry): String

    fun buildChildCrumb(parentPath: String, entry: MediaEntry): BrowserCrumb =
        BrowserCrumb(entry.path, entry.name)

    suspend fun loadEntries(source: MediaSource, path: String): List<MediaEntry> =
        source.listFolder(path)

    /** 对当前已加载原始条目执行后台就地排序/变换（零网络请求）。 */
    suspend fun transformEntries(rawEntries: List<MediaEntry>): List<MediaEntry> = rawEntries

    fun formatLoadError(error: Throwable): String =
        error.message ?: error.toString()

    fun onEntriesLoaded(
        stack: List<BrowserCrumb>,
        entries: List<MediaEntry>,
        isForwardNavigation: Boolean,
        navigator: BrowserNavigator,
    ) = Unit

    fun onSearchBack() = Unit

    @Composable
    fun TopBarTitleInSearch(
        currentPath: String,
        inputFocusRequester: FocusRequester,
        downFocusRequester: FocusRequester,
    ) = Unit

    @Composable
    fun TopBarActions(currentPath: String) = Unit

    @Composable
    fun SearchOverlayBody(
        source: MediaSource,
        currentPath: String,
        navigator: BrowserNavigator,
        firstActionFocusRequester: FocusRequester,
        onPlay: (PlayableMedia) -> Unit,
    ) = Unit

    @Composable
    fun HeaderBanner(onRefresh: () -> Unit) = Unit
}
