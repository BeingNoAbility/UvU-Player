package io.github.beingnoability.uvuplayer.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerWidthDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 纯净播放器封闭首页 3 标签页。 */
enum class HomeTab(
    @param:StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    MEDIA_SOURCE(R.string.ui_tab_media_source, Icons.Filled.Movie),
    RECENT(R.string.ui_tab_recent, Icons.Filled.History),
    SETTINGS(R.string.ui_tab_settings, Icons.Filled.Settings),
}

internal const val TV_RAIL_FOCUS_DEBOUNCE_MS = 90L

/** TV 首页左侧 NavigationRail 按 RIGHT / OK 进入右侧内容区的统一首焦锚点。 */
internal val LocalTvHomeContentFocusRequester = staticCompositionLocalOf<FocusRequester?> { null }

internal fun resolveTvRailTargetTab(
    selectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
): HomeTab? = when {
    selectedTab in visibleTabs -> selectedTab
    else -> visibleTabs.firstOrNull()
}

internal fun resolveTvFocusedTabCommit(
    focusedTab: HomeTab?,
    selectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
): HomeTab? {
    if (focusedTab == null) return null
    val candidate = when {
        focusedTab in visibleTabs -> focusedTab
        selectedTab !in visibleTabs -> visibleTabs.firstOrNull()
        else -> null
    }
    return candidate?.takeIf { it != selectedTab }
}

internal fun shouldTriggerTvRightContentEntry(
    tab: HomeTab,
    currentSelectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
): Boolean = currentSelectedTab == tab && tab in visibleTabs

internal class TvRailFocusCoordinator(
    private val scope: CoroutineScope,
    private val delayDebounce: suspend () -> Unit = { delay(TV_RAIL_FOCUS_DEBOUNCE_MS) },
    private val waitTwoFrames: suspend () -> Unit = {
        withFrameNanos { }
        withFrameNanos { }
    },
    private val readSelectedTab: () -> HomeTab,
    private val readVisibleTabs: () -> List<HomeTab>,
    private val onSelectTab: (HomeTab) -> Unit,
    private val onRequestContentFocus: () -> Unit,
) {
    private var focusedTab: HomeTab? = null
    private var railHasFocus: Boolean = false
    private var debounceJob: Job? = null
    private var pendingEntryJob: Job? = null

    fun onRailHasFocusChanged(hasFocus: Boolean) {
        railHasFocus = hasFocus
        if (!hasFocus) {
            debounceJob?.cancel()
            debounceJob = null
        }
    }

    fun onRailItemFocused(tab: HomeTab) {
        if (focusedTab != tab) {
            pendingEntryJob?.cancel()
            pendingEntryJob = null
        }
        focusedTab = tab
        railHasFocus = true
        debounceJob?.cancel()
        val target = resolveTvFocusedTabCommit(tab, readSelectedTab(), readVisibleTabs())
        if (target == null) {
            debounceJob = null
            return
        }
        debounceJob = scope.launch {
            delayDebounce()
            if (railHasFocus && focusedTab == tab) {
                val resolved = resolveTvFocusedTabCommit(tab, readSelectedTab(), readVisibleTabs())
                if (resolved != null) {
                    onSelectTab(resolved)
                }
            }
        }
    }

    fun commitAndEnterContent(tab: HomeTab) {
        debounceJob?.cancel()
        debounceJob = null
        pendingEntryJob?.cancel()
        focusedTab = tab
        val visible = readVisibleTabs()
        if (readSelectedTab() != tab && tab in visible) {
            onSelectTab(tab)
        }
        pendingEntryJob = scope.launch {
            waitTwoFrames()
            if (shouldTriggerTvRightContentEntry(tab, readSelectedTab(), readVisibleTabs())) {
                onRequestContentFocus()
            }
        }
    }

    fun cancelAll() {
        debounceJob?.cancel()
        debounceJob = null
        pendingEntryJob?.cancel()
        pendingEntryJob = null
    }
}

internal fun resolveStartupHomeTab(
    startupHome: StartupHome,
    recordPlaybackHistory: Boolean = true,
): HomeTab = when {
    !recordPlaybackHistory -> HomeTab.MEDIA_SOURCE
    startupHome == StartupHome.RECENT -> HomeTab.RECENT
    else -> HomeTab.MEDIA_SOURCE
}

/**
 * 首页 3-Tab（关闭历史记录时收敛为 2-Tab）导航壳（单一 Inset / Overscan 归属权）：
 * - Android TV：左侧 NavigationRail 独占左 48dp + 上下 27dp Overscan（总宽 136dp），
 *   无 verticalScroll 真正垂直居中对齐右侧 CTA，并向子页传入单一安全内容区 padding；
 * - Android 手机：外层 Scaffold 设 `contentWindowInsets = WindowInsets(0)`，
 *   由 NavigationBar 独占底部 inset、子页 TopAppBar 独占顶部 statusBars inset，根除双重系统栏塌陷。
 */
@Composable
fun HomeNavShell(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
    isTv: Boolean = rememberIsTvDevice(),
    showRecentTab: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    val visibleTabs = remember(showRecentTab) {
        HomeTab.entries.filter { showRecentTab || it != HomeTab.RECENT }
    }
    LaunchedEffect(showRecentTab, selectedTab) {
        if (!showRecentTab && selectedTab == HomeTab.RECENT) {
            onSelectTab(HomeTab.MEDIA_SOURCE)
        }
    }
    if (isTv) {
        TvHomeNavShell(
            selectedTab = selectedTab,
            visibleTabs = visibleTabs,
            onSelectTab = onSelectTab,
            content = content,
        )
    } else if (rememberWindowContainerWidthDp() >= 600.dp) {
        // 平板 / 折叠屏（>=600dp 非 TV）：紧凑触控侧栏 NavigationRail（无 TV 48dp Overscan）
        TouchRailHomeNavShell(
            selectedTab = selectedTab,
            visibleTabs = visibleTabs,
            onSelectTab = onSelectTab,
            content = content,
        )
    } else {
        PhoneBottomBarHomeNavShell(
            selectedTab = selectedTab,
            visibleTabs = visibleTabs,
            onSelectTab = onSelectTab,
            content = content,
        )
    }
}

@Composable
private fun TvHomeNavShell(
    selectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
    onSelectTab: (HomeTab) -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    val focusManager = LocalFocusManager.current
    val railFocusRequesters = remember(visibleTabs) { visibleTabs.associateWith { FocusRequester() } }
    val contentEntryFocusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    val latestSelectedTabState = rememberUpdatedState(selectedTab)
    val latestVisibleTabsState = rememberUpdatedState(visibleTabs)
    val latestOnSelectTabState = rememberUpdatedState(onSelectTab)
    var initialRailFocused by rememberSaveable { mutableStateOf(false) }
    var rightContentHasFocus by remember { mutableStateOf(false) }

    val focusCoordinator = remember(coroutineScope, contentEntryFocusRequester, focusManager) {
        TvRailFocusCoordinator(
            scope = coroutineScope,
            readSelectedTab = { latestSelectedTabState.value },
            readVisibleTabs = { latestVisibleTabsState.value },
            onSelectTab = { latestOnSelectTabState.value(it) },
            onRequestContentFocus = {
                val focused = runCatching { contentEntryFocusRequester.requestFocus() }.getOrDefault(false)
                if (!focused) {
                    runCatching { focusManager.moveFocus(FocusDirection.Right) }
                }
            },
        )
    }

    DisposableEffect(focusCoordinator) {
        onDispose { focusCoordinator.cancelAll() }
    }

    LaunchedEffect(visibleTabs) {
        if (!initialRailFocused) {
            initialRailFocused = true
            withFrameNanos { }
            resolveTvRailTargetTab(latestSelectedTabState.value, visibleTabs)
                ?.let { railFocusRequesters[it] }
                ?.let { runCatching { it.requestFocus() } }
        }
    }

    AppBackHandler(enabled = rightContentHasFocus) {
        resolveTvRailTargetTab(latestSelectedTabState.value, latestVisibleTabsState.value)
            ?.let { railFocusRequesters[it] }
            ?.let { runCatching { it.requestFocus() } }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
    ) { scaffoldPadding ->
        Row(modifier = Modifier.fillMaxSize().padding(scaffoldPadding)) {
            NavigationRail(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(136.dp)
                    .onFocusChanged { focusCoordinator.onRailHasFocusChanged(it.hasFocus) }
                    .focusProperties {
                        onEnter = {
                            resolveTvRailTargetTab(latestSelectedTabState.value, latestVisibleTabsState.value)
                                ?.let { railFocusRequesters[it] }
                                ?.let { runCatching { it.requestFocus() } }
                        }
                    }
                    .focusGroup(),
                containerColor = MaterialTheme.colorScheme.surface,
                windowInsets = WindowInsets(0),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = spacing.tvOverscanHorizontal,
                            end = 4.dp,
                            top = spacing.tvOverscanVertical,
                            bottom = spacing.tvOverscanVertical,
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                ) {
                    visibleTabs.forEach { tab ->
                        val tabLabel = stringResource(tab.labelRes)
                        NavigationRailItem(
                            selected = selectedTab == tab,
                            onClick = { focusCoordinator.commitAndEnterContent(tab) },
                            icon = { Icon(tab.icon, contentDescription = tabLabel) },
                            label = {
                                Text(
                                    tabLabel,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier
                                .focusRequester(railFocusRequesters.getValue(tab))
                                .onFocusChanged { focusState ->
                                    if (focusState.isFocused) {
                                        focusCoordinator.onRailItemFocused(tab)
                                    }
                                }
                                .onPreviewKeyEvent { event ->
                                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                                        if (event.nativeKeyEvent.repeatCount == 0) {
                                            focusCoordinator.commitAndEnterContent(tab)
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                                .tvFocusHighlight(),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onFocusChanged { rightContentHasFocus = it.hasFocus },
            ) {
                CompositionLocalProvider(LocalTvHomeContentFocusRequester provides contentEntryFocusRequester) {
                    // 单一 Overscan 归属权：子 Tab 直接承接此安全边距，严禁再叠加左 48dp
                    content(
                        PaddingValues(
                            start = 20.dp,
                            end = spacing.tvOverscanHorizontal,
                            top = spacing.tvOverscanVertical,
                            bottom = spacing.tvOverscanVertical,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun TouchRailHomeNavShell(
    selectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
    onSelectTab: (HomeTab) -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
    ) { scaffoldPadding ->
        Row(modifier = Modifier.fillMaxSize().padding(scaffoldPadding)) {
            NavigationRail(
                modifier = Modifier.fillMaxHeight().width(80.dp),
                containerColor = MaterialTheme.colorScheme.surface,
                windowInsets = WindowInsets.statusBars
                    .union(WindowInsets.navigationBars)
                    .union(WindowInsets.displayCutout),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    visibleTabs.forEach { tab ->
                        val tabLabel = stringResource(tab.labelRes)
                        NavigationRailItem(
                            selected = selectedTab == tab,
                            onClick = { onSelectTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = tabLabel) },
                            label = {
                                Text(
                                    tabLabel,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }
            VerticalDivider()
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                content(PaddingValues(0.dp))
            }
        }
    }
}

@Composable
private fun PhoneBottomBarHomeNavShell(
    selectedTab: HomeTab,
    visibleTabs: List<HomeTab>,
    onSelectTab: (HomeTab) -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar {
                visibleTabs.forEach { tab ->
                    val tabLabel = stringResource(tab.labelRes)
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { onSelectTab(tab) },
                        icon = { Icon(tab.icon, contentDescription = tabLabel) },
                        label = {
                            Text(
                                tabLabel,
                                maxLines = 2,
                                textAlign = TextAlign.Center,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        },
    ) { padding ->
        content(padding)
    }
}
