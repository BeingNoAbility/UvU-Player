package io.github.beingnoability.uvuplayer.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.domain.SettingsLoadState
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.navigation.AboutRoute
import io.github.beingnoability.uvuplayer.ui.navigation.HomeRoute
import io.github.beingnoability.uvuplayer.ui.navigation.MediaBrowserRoute
import io.github.beingnoability.uvuplayer.ui.recent.RecentPlayScreen
import io.github.beingnoability.uvuplayer.ui.recent.RecentPlayViewModel
import io.github.beingnoability.uvuplayer.ui.recent.RecentPlayViewModelFactory
import io.github.beingnoability.uvuplayer.ui.settings.AboutScreen
import io.github.beingnoability.uvuplayer.ui.settings.SettingsScreen
import io.github.beingnoability.uvuplayer.ui.source.MediaSourceScreen
import io.github.beingnoability.uvuplayer.ui.source.MediaSourceViewModel
import io.github.beingnoability.uvuplayer.ui.source.MediaSourceViewModelFactory
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUTheme
import kotlinx.coroutines.launch

import android.os.Build

data class AppBuildInfo(
    val versionName: String = "",
    val versionCode: Int = 0,
    val flavor: String = "full",
    val primaryAbi: String = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
    val androidVersion: String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
)

class AppDependencies(
    val settingsRepository: SettingsRepository,
    val playbackRepository: PlaybackRecordRepository,
    val appLogger: AppLogger? = null,
    val buildInfo: AppBuildInfo = AppBuildInfo(),
)

@Composable
fun App(
    dependencies: AppDependencies,
    onPlay: (PlayableMedia) -> Unit,
    onExitApp: () -> Unit,
) {
    val settings by dependencies.settingsRepository.state.collectAsState()
    val loadState by dependencies.settingsRepository.loadState.collectAsState()
    val scope = rememberCoroutineScope()
    val isTv = rememberIsTvDevice()
    val appContext = LocalContext.current.applicationContext

    UvUTheme(
        isTv = isTv,
        dynamicColor = settings.appearance.dynamicColor,
        themeMode = settings.appearance.themeMode,
    ) {
        when (val currentLoadState = loadState) {
            SettingsLoadState.Loading -> SettingsLoadingScreen()
            is SettingsLoadState.Failed -> SettingsLoadErrorScreen(
                message = currentLoadState.message,
                onRetry = { scope.launch { dependencies.settingsRepository.retryLoad() } },
                onUseDefaults = { scope.launch { dependencies.settingsRepository.useDefaultsAfterLoadFailure() } },
            )
            SettingsLoadState.Loaded -> {
                if (!settings.disclaimerAccepted) {
                    DisclaimerScreen(
                        onAgree = {
                            scope.launch {
                                dependencies.settingsRepository.update { it.copy(disclaimerAccepted = true) }
                            }
                        },
                        onDisagree = onExitApp,
                    )
                } else {
                    val navController = rememberNavController()
                    val popBackToHome: () -> Unit = {
                        navController.popBackStack<HomeRoute>(inclusive = false)
                    }
                    val navigateFromHome: (Any) -> Unit = { destination ->
                        if (navController.currentBackStackEntry?.destination?.hasRoute<HomeRoute>() == true) {
                            navController.navigate(destination) {
                                launchSingleTop = true
                            }
                        }
                    }

                    val density = LocalDensity.current
                    val phoneEnterOffsetPx = remember(density) { with(density) { 28.dp.roundToPx() } }
                    val phoneExitOffsetPx = remember(density) { with(density) { 16.dp.roundToPx() } }

                    // 显式背景底面 + 克制转场：彻底消除 NavHost 默认 700ms 跨淡与暗窗透灰闪屏
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = HomeRoute,
                            modifier = Modifier.fillMaxSize(),
                            enterTransition = {
                                if (isTv) {
                                    fadeIn(tween(UvUMotion.TV_NAV_ENTER_MS))
                                } else {
                                    slideInHorizontally(
                                        animationSpec = tween(UvUMotion.PHONE_NAV_ENTER_MS, easing = FastOutSlowInEasing),
                                        initialOffsetX = { phoneEnterOffsetPx },
                                    ) + fadeIn(tween(UvUMotion.PHONE_NAV_ENTER_MS))
                                }
                            },
                            exitTransition = {
                                if (isTv) {
                                    fadeOut(tween(UvUMotion.TV_NAV_EXIT_MS))
                                } else {
                                    // 旧页保持不透明仅微移，避免透出窗口底色产生灰闪
                                    slideOutHorizontally(
                                        animationSpec = tween(UvUMotion.PHONE_NAV_ENTER_MS, easing = FastOutSlowInEasing),
                                        targetOffsetX = { -phoneExitOffsetPx },
                                    )
                                }
                            },
                            popEnterTransition = {
                                if (isTv) {
                                    fadeIn(tween(UvUMotion.TV_NAV_ENTER_MS))
                                } else {
                                    slideInHorizontally(
                                        animationSpec = tween(UvUMotion.PHONE_NAV_EXIT_MS, easing = FastOutSlowInEasing),
                                        initialOffsetX = { -phoneExitOffsetPx },
                                    )
                                }
                            },
                            popExitTransition = {
                                if (isTv) {
                                    fadeOut(tween(UvUMotion.TV_NAV_EXIT_MS))
                                } else {
                                    slideOutHorizontally(
                                        animationSpec = tween(UvUMotion.PHONE_NAV_EXIT_MS, easing = FastOutSlowInEasing),
                                        targetOffsetX = { phoneEnterOffsetPx },
                                    ) + fadeOut(tween(UvUMotion.PHONE_NAV_EXIT_MS))
                                }
                            },
                        ) {
                        composable<HomeRoute> { homeEntry ->
                            val mediaSourceViewModel: MediaSourceViewModel = viewModel(
                                viewModelStoreOwner = homeEntry,
                                factory = remember(appContext) { MediaSourceViewModelFactory(appContext) },
                            )
                            val recentPlayViewModel: RecentPlayViewModel = viewModel(
                                viewModelStoreOwner = homeEntry,
                                factory = remember(dependencies.playbackRepository, appContext) {
                                    RecentPlayViewModelFactory(
                                        playbackRepo = dependencies.playbackRepository,
                                        thumbnailStore = PlaybackThumbnailStoreProvider.get(appContext),
                                    )
                                },
                            )
                            var selectedTab by rememberSaveable {
                                mutableStateOf(
                                    resolveStartupHomeTab(
                                        settings.appearance.startupHome,
                                        settings.appearance.recordPlaybackHistory,
                                    ),
                                )
                            }
                            LaunchedEffect(settings.appearance.recordPlaybackHistory) {
                                if (!settings.appearance.recordPlaybackHistory && selectedTab == HomeTab.RECENT) {
                                    selectedTab = HomeTab.MEDIA_SOURCE
                                }
                            }
                            val effectiveTab = if (!settings.appearance.recordPlaybackHistory && selectedTab == HomeTab.RECENT) {
                                HomeTab.MEDIA_SOURCE
                            } else {
                                selectedTab
                            }

                            HomeNavShell(
                                selectedTab = effectiveTab,
                                onSelectTab = { selectedTab = it },
                                isTv = isTv,
                                showRecentTab = settings.appearance.recordPlaybackHistory,
                            ) { padding ->
                                val holder = rememberSaveableStateHolder()
                                Box(Modifier.fillMaxSize().padding(padding)) {
                                    holder.SaveableStateProvider(effectiveTab.name) {
                                        when (effectiveTab) {
                                            HomeTab.MEDIA_SOURCE -> MediaSourceScreen(
                                                onOpenBrowser = { providerId, itemId, initialPath ->
                                                    navigateFromHome(
                                                        MediaBrowserRoute.create(providerId, itemId, initialPath),
                                                    )
                                                },
                                                mediaSourceViewModel = mediaSourceViewModel,
                                                buildInfo = dependencies.buildInfo,
                                            )
                                            HomeTab.RECENT -> RecentPlayScreen(
                                                onPlay = onPlay,
                                                playbackRepo = dependencies.playbackRepository,
                                                recentPlayViewModel = recentPlayViewModel,
                                                onNavigateToMediaSource = { selectedTab = HomeTab.MEDIA_SOURCE },
                                            )
                                            HomeTab.SETTINGS -> SettingsScreen(
                                                repository = dependencies.settingsRepository,
                                                appLogger = dependencies.appLogger,
                                                isTv = isTv,
                                                buildInfo = dependencies.buildInfo,
                                                onOpenAbout = {
                                                    navigateFromHome(AboutRoute)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        composable<MediaBrowserRoute> { entry ->
                            val route = entry.toRoute<MediaBrowserRoute>()
                            val providerId = remember(route) { route.decodeProviderId() }
                            val rawItemId = remember(route) { route.decodeItemId() }
                            val initialPath = remember(route) { route.decodeInitialPath() }
                            val provider = MediaSourceRegistry.find(providerId)
                            if (provider == null) {
                                LaunchedEffect(route) { popBackToHome() }
                            } else {
                                provider.BrowserContent(
                                    itemId = rawItemId,
                                    initialPath = initialPath,
                                    onPlay = onPlay,
                                    onExit = popBackToHome,
                                )
                            }
                        }

                        composable<AboutRoute> {
                            AboutScreen(
                                buildInfo = dependencies.buildInfo,
                                isTv = isTv,
                                onBack = popBackToHome,
                            )
                        }
                    }
                    }
                }
            }
        }
        SettingsWriteFailureDialog(dependencies.settingsRepository)
    }
}
