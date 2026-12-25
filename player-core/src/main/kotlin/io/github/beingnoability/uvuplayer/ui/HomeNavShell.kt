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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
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

/** 纯净播放器封闭首页 3 标签页。 */
enum class HomeTab(
    @param:StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    MEDIA_SOURCE(R.string.ui_tab_media_source, Icons.Filled.Movie),
    RECENT(R.string.ui_tab_recent, Icons.Filled.History),
    SETTINGS(R.string.ui_tab_settings, Icons.Filled.Settings),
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
    val railFocusRequesters = remember(visibleTabs) { visibleTabs.associateWith { FocusRequester() } }
    var initialRailFocused by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(visibleTabs) {
        if (!initialRailFocused) {
            initialRailFocused = true
            withFrameNanos { }
            val target = railFocusRequesters[selectedTab] ?: railFocusRequesters[visibleTabs.first()]
            runCatching { target?.requestFocus() }
        }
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
                            modifier = Modifier
                                .focusRequester(railFocusRequesters.getValue(tab))
                                .tvFocusHighlight(),
                        )
                    }
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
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
