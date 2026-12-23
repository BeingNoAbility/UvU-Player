package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.domain.ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import androidx.compose.ui.res.stringResource
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.platform.findActivity
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.domain.formatBrowserSearchDepthLabel
import io.github.beingnoability.uvuplayer.domain.snapBrowserSearchDepthLimit
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdaptiveSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingGroupHeader
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.components.UvUTextEditDialog
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class ApplianceSettingsCategory(
    @param:StringRes val titleRes: Int,
    val icon: ImageVector,
) {
    GENERAL_APPEARANCE(R.string.ui_settings_cat_appearance, Icons.Rounded.Palette),
    PLAYBACK_AUDIO(R.string.ui_settings_cat_playback, Icons.Rounded.PlayCircle),
    SUBTITLES(R.string.ui_settings_cat_subtitles, Icons.Rounded.Subtitles),
    EXTENSIONS(R.string.ui_settings_cat_extensions, Icons.Rounded.Extension),
    STORAGE_DIAGNOSTICS(R.string.ui_settings_cat_storage_tv, Icons.Rounded.Storage),
}

internal fun resolveTvExtensionCategoryLabel(
    context: Context,
    extensions: List<PlayerExtension>,
): String = when (extensions.size) {
    1 -> extensions.single().let { ext ->
        ext.resolveShortDisplayName(context).ifBlank { ext.resolveDisplayName(context) }
    }
    else -> context.localizedStringOrFallback(R.string.ui_settings_cat_extensions, "Extensions")
}

internal data class AudioTrackPreset(
    val id: String,
    @param:StringRes val labelRes: Int,
    val pattern: String,
)

internal val AUDIO_TRACK_PRESETS = listOf(
    AudioTrackPreset("ja", R.string.ui_settings_audio_preset_ja, DEFAULT_AUDIO_TRACK_PATTERN),
    AudioTrackPreset("zh", R.string.ui_settings_audio_preset_zh, "zh-Hans|zh-Hant|Chinese|中文|国语|普通话|粤语|\\bzh\\b|\\bchi\\b|\\bzho\\b"),
    AudioTrackPreset("en", R.string.ui_settings_audio_preset_en, "English|英语|英文|\\ben\\b|\\beng\\b"),
    AudioTrackPreset("default", R.string.ui_settings_audio_preset_default, ""),
)

@StringRes
internal fun resolveAudioTrackPresetLabelRes(pattern: String): Int =
    AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == pattern }?.labelRes
        ?: R.string.ui_settings_audio_preset_custom

private val LONG_PRESS_SPEED_CHOICES = listOf(1.5f, 2.0f, 2.5f, 3.0f, 4.0f)

/**
 * 统一 5 组家电级设置屏（零 SPI 破坏）：
 * - Phone：单页 5 张折叠圆角卡片（95% 日常操作 0 跳转），仅「关于与开源致谢」进独立 `AboutRoute`；
 * - Android TV：10-Foot 双栏常驻 Master-Detail（左 200dp + 20dp + 右 <= 540dp），
 *   显式三列焦点桥接与 `Back` 回落当前分类项，0 整页跳转。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    repository: SettingsRepository,
    appLogger: AppLogger? = null,
    isTv: Boolean = rememberIsTvDevice(),
    buildInfo: AppBuildInfo = AppBuildInfo(),
    onOpenAbout: () -> Unit,
) {
    val context = LocalContext.current
    val state by repository.state.collectAsStateWithLifecycle()
    val extensions by PlayerExtensionHost.extensions.collectAsStateWithLifecycle()
    val allSourceProviders by MediaSourceRegistry.providers.collectAsStateWithLifecycle()
    val sourceProvidersWithSettings = remember(allSourceProviders, context) {
        allSourceProviders.filter { !it.resolveSettingsCategoryTitle(context).isNullOrBlank() }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = remember(scope, snackbarHostState) {
        { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
    }

    if (isTv) {
        TvMasterDetailSettings(
            state = state,
            repository = repository,
            extensions = extensions,
            sourceProvidersWithSettings = sourceProvidersWithSettings,
            appLogger = appLogger,
            buildInfo = buildInfo,
            snackbarHostState = snackbarHostState,
            showMessage = showMessage,
            onOpenAbout = onOpenAbout,
        )
    } else {
        PhoneCollapsibleSettings(
            state = state,
            repository = repository,
            extensions = extensions,
            sourceProvidersWithSettings = sourceProvidersWithSettings,
            appLogger = appLogger,
            buildInfo = buildInfo,
            snackbarHostState = snackbarHostState,
            showMessage = showMessage,
            onOpenAbout = onOpenAbout,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneCollapsibleSettings(
    state: SettingsState,
    repository: SettingsRepository,
    extensions: List<PlayerExtension>,
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    appLogger: AppLogger?,
    buildInfo: AppBuildInfo,
    snackbarHostState: SnackbarHostState,
    showMessage: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    var generalExpanded by rememberSaveable { mutableStateOf(false) }
    var playbackExpanded by rememberSaveable { mutableStateOf(false) }
    var subtitlesExpanded by rememberSaveable { mutableStateOf(false) }
    var storageExpanded by rememberSaveable { mutableStateOf(false) }
    var storageTotalBytes by remember { mutableLongStateOf(-1L) }

    val appearance = state.appearance
    val playback = state.playback
    val subtitle = state.subtitle
    val logging = state.logging

    val themeLabel = stringResource(appearance.themeMode.labelRes)
    val languageLabel = when (appearance.appLanguage) {
        AppLanguage.SYSTEM -> {
            val activeLang = AppLocaleStore.resolveEffectiveLocale(AppLanguage.SYSTEM).language
            stringResource(if (activeLang.startsWith("zh", ignoreCase = true)) AppLanguage.ZH_CN.labelRes else AppLanguage.EN.labelRes)
        }
        else -> stringResource(appearance.appLanguage.labelRes)
    }
    val homeLabel = stringResource(
        if (appearance.recordPlaybackHistory) appearance.startupHome.labelRes else StartupHome.MEDIA_SOURCE.labelRes,
    )
    val generalSummary = stringResource(
        R.string.ui_settings_summary_appearance,
        themeLabel,
        languageLabel,
        homeLabel,
    )

    val engineLabel = stringResource(
        when (playback.enginePreference) {
            EnginePreference.AUTO -> R.string.ui_settings_engine_auto_short
            EnginePreference.MEDIA3 -> R.string.ui_settings_engine_media3_short
            EnginePreference.MPV -> R.string.ui_settings_engine_mpv_short
        },
    )
    val endBehaviorLabel = stringResource(playback.playbackEndBehavior.labelRes)
    val audioPresetLabel = stringResource(resolveAudioTrackPresetLabelRes(playback.defaultAudioTrackPattern))
    val playbackSummary = stringResource(
        R.string.ui_settings_summary_playback,
        engineLabel,
        endBehaviorLabel,
        audioPresetLabel,
    )

    val scalePct = "%.0f%%".format(subtitle.scale * 100)
    val fontLabel = subtitle.font.ifBlank {
        stringResource(R.string.ui_settings_subtitle_font_system_default_long)
    }
    val subAutoLabel = if (!subtitle.autoLoadSiblingSubtitle) {
        stringResource(R.string.ui_settings_summary_sub_auto_off)
    } else {
        stringResource(
            when (subtitle.languagePreference) {
                "tc" -> R.string.ui_settings_sub_lang_tc
                "none" -> R.string.ui_settings_sub_lang_none
                else -> R.string.ui_settings_sub_lang_sc
            },
        )
    }
    val subtitlesSummary = stringResource(
        R.string.ui_settings_summary_subtitles,
        scalePct,
        fontLabel,
        subAutoLabel,
    )

    val sizePart = if (storageTotalBytes >= 0L) {
        stringResource(R.string.ui_settings_summary_cache_size, FileFormatUtil.formatSize(storageTotalBytes))
    } else {
        stringResource(R.string.ui_settings_summary_cache_cleanup)
    }
    val logPart = stringResource(
        if (logging.enableLogs) R.string.ui_settings_summary_logs_on else R.string.ui_settings_summary_diag_about,
    )
    val storageSummary = "$sizePart · $logPart"

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ui_tab_settings)) },
                windowInsets = TopAppBarDefaults.windowInsets,
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "cat_general") {
                    UvUCollapsibleCard(
                        title = stringResource(R.string.ui_settings_cat_appearance),
                        summary = generalSummary,
                        icon = Icons.Rounded.Palette,
                        expanded = generalExpanded,
                        onToggle = { generalExpanded = !generalExpanded },
                    ) {
                        GeneralAppearanceContent(
                            state = state,
                            repository = repository,
                            sourceProvidersWithSettings = sourceProvidersWithSettings,
                            isTv = false,
                            showMessage = showMessage,
                        )
                    }
                }

                item(key = "cat_playback") {
                    UvUCollapsibleCard(
                        title = stringResource(R.string.ui_settings_cat_playback),
                        summary = playbackSummary,
                        icon = Icons.Rounded.PlayCircle,
                        expanded = playbackExpanded,
                        onToggle = { playbackExpanded = !playbackExpanded },
                    ) {
                        PlaybackAudioContent(
                            state = state,
                            repository = repository,
                            isTv = false,
                        )
                    }
                }

                item(key = "cat_subtitles") {
                    UvUCollapsibleCard(
                        title = stringResource(R.string.ui_settings_cat_subtitles),
                        summary = subtitlesSummary,
                        icon = Icons.Rounded.Subtitles,
                        expanded = subtitlesExpanded,
                        onToggle = { subtitlesExpanded = !subtitlesExpanded },
                    ) {
                        SubtitlesContent(
                            state = state,
                            repository = repository,
                            isTv = false,
                            hasExtensions = extensions.isNotEmpty(),
                        )
                    }
                }

                // 全局扩展网络代理 + 扩展插件卡片：pureRelease（extensions 为空）自动零痕迹隐藏
                if (extensions.isNotEmpty()) {
                    item(key = "cat_ext_proxy") {
                        UvUSettingCard {
                            ExtensionSharedProxyRow(
                                state = state,
                                repository = repository,
                                showMessage = showMessage,
                            )
                        }
                    }
                }
                extensions.forEach { ext ->
                    item(key = "cat_ext_${ext.id}") {
                        ext.SettingsSectionContent(isTv = false, showMessage = showMessage)
                    }
                }

                item(key = "cat_storage") {
                    UvUCollapsibleCard(
                        title = stringResource(R.string.ui_settings_cat_storage_phone),
                        summary = storageSummary,
                        icon = Icons.Rounded.Storage,
                        expanded = storageExpanded,
                        onToggle = { storageExpanded = !storageExpanded },
                    ) {
                        StorageDiagnosticsAboutContent(
                            state = state,
                            repository = repository,
                            appLogger = appLogger,
                            buildInfo = buildInfo,
                            isTv = false,
                            showMessage = showMessage,
                            onTotalSizeChanged = { storageTotalBytes = it },
                            onOpenAbout = onOpenAbout,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvMasterDetailSettings(
    state: SettingsState,
    repository: SettingsRepository,
    extensions: List<PlayerExtension>,
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    appLogger: AppLogger?,
    buildInfo: AppBuildInfo,
    snackbarHostState: SnackbarHostState,
    showMessage: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    val context = LocalContext.current
    val categories = remember(extensions.isNotEmpty()) {
        buildList {
            add(ApplianceSettingsCategory.GENERAL_APPEARANCE)
            add(ApplianceSettingsCategory.PLAYBACK_AUDIO)
            add(ApplianceSettingsCategory.SUBTITLES)
            if (extensions.isNotEmpty()) add(ApplianceSettingsCategory.EXTENSIONS)
            add(ApplianceSettingsCategory.STORAGE_DIAGNOSTICS)
        }
    }
    var selectedName by rememberSaveable { mutableStateOf(ApplianceSettingsCategory.GENERAL_APPEARANCE.name) }
    val selectedCategory = categories.firstOrNull { it.name == selectedName } ?: categories.first()

    val categoryRequesters = remember(categories) { categories.associateWith { FocusRequester() } }
    val rightPaneFirstRequester = remember { FocusRequester() }
    var rightPaneHasFocus by remember { mutableStateOf(false) }

    // 严禁使用保留双树的 Crossfade/AnimatedContent：即时替换 + 单向 100ms 轻柔淡入
    val paneAlpha = remember { Animatable(1f) }
    LaunchedEffect(selectedCategory) {
        paneAlpha.snapTo(0.35f)
        paneAlpha.animateTo(1f, tween(durationMillis = UvUMotion.TV_PANE_FADE_MS))
    }

    // 在右栏（含步进条）按 Back 立即回落左栏当前分类项，同步解决滑块逃生
    AppBackHandler(enabled = rightPaneHasFocus) {
        runCatching { categoryRequesters[selectedCategory]?.requestFocus() }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { scaffoldPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(scaffoldPadding),
        ) {
            Text(
                text = stringResource(R.string.ui_tab_settings),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                // 左分类栏：200dp + 显式向右桥接至右栏首控件
                Column(
                    modifier = Modifier
                        .width(200.dp)
                        .fillMaxHeight()
                        .focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    categories.forEach { category ->
                        val isSelected = category == selectedCategory
                        val label = when (category) {
                            ApplianceSettingsCategory.EXTENSIONS -> resolveTvExtensionCategoryLabel(context, extensions)
                            else -> stringResource(category.titleRes)
                        }
                        Surface(
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            shape = UvUShapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(categoryRequesters.getValue(category))
                                .focusProperties { right = rightPaneFirstRequester }
                                .onFocusChanged { focusState ->
                                    if (focusState.isFocused && selectedName != category.name) {
                                        selectedName = category.name
                                    }
                                }
                                .tvFocusHighlight(shape = UvUShapes.medium)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Tab,
                                ) {
                                    selectedName = category.name
                                    runCatching { rightPaneFirstRequester.requestFocus() }
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    imageVector = category.icon,
                                    contentDescription = null,
                                    tint = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // 右卡片区：<= 540dp（配合 136dp Rail + 20dp + 200dp + 20dp + 48dp = 960dp 零溢出）
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .widthIn(max = 540.dp)
                        .fillMaxHeight()
                        .onFocusChanged { rightPaneHasFocus = it.hasFocus }
                        .focusProperties {
                            left = categoryRequesters[selectedCategory] ?: FocusRequester.Default
                        }
                        .graphicsLayer { alpha = paneAlpha.value },
                ) {
                    key(selectedCategory) {
                        CompositionLocalProvider(LocalTvSettingsFirstFocusRequester provides rightPaneFirstRequester) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize().focusGroup(),
                                contentPadding = PaddingValues(bottom = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                when (selectedCategory) {
                                    ApplianceSettingsCategory.GENERAL_APPEARANCE -> item(key = "tv_general") {
                                        UvUSettingCard {
                                            GeneralAppearanceContent(
                                                state = state,
                                                repository = repository,
                                                sourceProvidersWithSettings = sourceProvidersWithSettings,
                                                isTv = true,
                                                showMessage = showMessage,
                                                firstFocusRequester = rightPaneFirstRequester,
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.PLAYBACK_AUDIO -> item(key = "tv_playback") {
                                        UvUSettingCard {
                                            PlaybackAudioContent(
                                                state = state,
                                                repository = repository,
                                                isTv = true,
                                                firstFocusRequester = rightPaneFirstRequester,
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.SUBTITLES -> item(key = "tv_subtitles") {
                                        UvUSettingCard {
                                            SubtitlesContent(
                                                state = state,
                                                repository = repository,
                                                isTv = true,
                                                hasExtensions = extensions.isNotEmpty(),
                                                firstFocusRequester = rightPaneFirstRequester,
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.EXTENSIONS -> {
                                        item(key = "tv_ext_proxy") {
                                            UvUSettingCard {
                                                ExtensionSharedProxyRow(
                                                    state = state,
                                                    repository = repository,
                                                    showMessage = showMessage,
                                                    firstFocusRequester = rightPaneFirstRequester,
                                                )
                                            }
                                        }
                                        extensions.forEach { ext ->
                                            item(key = "tv_ext_${ext.id}") {
                                                // 顶栏扩展代理已持有 TV 右栏首焦点，清零 CompositionLocal 避免下方扩展卡片争抢
                                                CompositionLocalProvider(LocalTvSettingsFirstFocusRequester provides null) {
                                                    ext.SettingsSectionContent(isTv = true, showMessage = showMessage)
                                                }
                                            }
                                        }
                                    }
                                    ApplianceSettingsCategory.STORAGE_DIAGNOSTICS -> item(key = "tv_storage") {
                                        UvUSettingCard {
                                            StorageDiagnosticsAboutContent(
                                                state = state,
                                                repository = repository,
                                                appLogger = appLogger,
                                                buildInfo = buildInfo,
                                                isTv = true,
                                                showMessage = showMessage,
                                                firstFocusRequester = rightPaneFirstRequester,
                                                onOpenAbout = onOpenAbout,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GeneralAppearanceContent(
    state: SettingsState,
    repository: SettingsRepository,
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    isTv: Boolean,
    showMessage: (String) -> Unit,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val localContext = LocalContext.current
    val appContext = localContext.applicationContext
    val appearance = state.appearance
    val browser = state.browser
    var showDisableHistoryDialog by remember { mutableStateOf(false) }
    val themeOptions = ThemeMode.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val languageOptions = AppLanguage.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val homeOptions = StartupHome.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val searchDepthOptions = remember(localContext) {
        ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS.map { depth ->
            UvUSegmentedOption(depth, formatBrowserSearchDepthLabel(localContext, depth))
        }
    }

    UvUSettingGroupHeader(
        title = stringResource(R.string.ui_settings_group_appearance_lang),
        showTopDivider = false,
    )
    UvUSegmentedRow(
        title = stringResource(R.string.ui_settings_theme_mode),
        options = themeOptions,
        selectedValue = appearance.themeMode,
        onSelect = { mode ->
            scope.launch { repository.update { it.copy(appearance = it.appearance.copy(themeMode = mode)) } }
        },
        isTv = isTv,
        firstOptionFocusRequester = firstFocusRequester,
    )

    if (!isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        UvUSettingDivider()
        UvUSwitchRow(
            title = stringResource(R.string.ui_settings_dynamic_color_title),
            subtitle = stringResource(R.string.ui_settings_dynamic_color_subtitle),
            checked = appearance.dynamicColor,
            onCheckedChange = { v ->
                scope.launch { repository.update { it.copy(appearance = it.appearance.copy(dynamicColor = v)) } }
            },
        )
    }

    UvUSettingDivider()
    UvUSegmentedRow(
        title = stringResource(R.string.ui_settings_language),
        options = languageOptions,
        selectedValue = appearance.appLanguage,
        onSelect = { lang ->
            if (lang != appearance.appLanguage) {
                scope.launch {
                    AppLocaleStore.set(localContext, lang)
                    repository.update { it.copy(appearance = it.appearance.copy(appLanguage = lang)) }
                    localContext.findActivity()?.recreate()
                }
            }
        },
        isTv = isTv,
    )

    UvUSettingGroupHeader(title = stringResource(R.string.ui_settings_group_startup_browse))
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_record_history_title),
        subtitle = stringResource(R.string.ui_settings_record_history_subtitle),
        checked = appearance.recordPlaybackHistory,
        onCheckedChange = { enabled ->
            if (enabled) {
                scope.launch {
                    repository.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = true)) }
                }
            } else {
                scope.launch {
                    val hasExisting = withContext(Dispatchers.IO) {
                        runCatching {
                            PlaybackProgressWriter.default.flush()
                            PlaybackRecordRepositoryImpl.get(appContext).listAll().isNotEmpty()
                        }.getOrDefault(false)
                    }
                    if (hasExisting) {
                        showDisableHistoryDialog = true
                    } else {
                        repository.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
                    }
                }
            }
        },
    )
    if (appearance.recordPlaybackHistory) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_startup_home),
            options = homeOptions,
            selectedValue = appearance.startupHome,
            onSelect = { home ->
                scope.launch { repository.update { it.copy(appearance = it.appearance.copy(startupHome = home)) } }
            },
            isTv = isTv,
        )
    }
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.player_settings_auto_season_title),
        subtitle = stringResource(R.string.player_settings_auto_season_subtitle),
        checked = browser.autoEnterSeasonFolder,
        onCheckedChange = { enabled ->
            scope.launch {
                repository.update { it.copy(browser = it.browser.copy(autoEnterSeasonFolder = enabled)) }
            }
        },
    )
    UvUSettingDivider()
    UvUSegmentedRow(
        title = stringResource(R.string.player_settings_search_depth_title),
        subtitle = stringResource(R.string.player_settings_search_depth_subtitle),
        options = searchDepthOptions,
        selectedValue = snapBrowserSearchDepthLimit(browser.searchDepthLimit),
        onSelect = { depth ->
            scope.launch {
                repository.update { it.copy(browser = it.browser.copy(searchDepthLimit = depth)) }
            }
        },
        isTv = isTv,
    )

    if (showDisableHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showDisableHistoryDialog = false },
            title = { Text(stringResource(R.string.ui_settings_disable_history_dialog_title)) },
            text = { Text(stringResource(R.string.ui_settings_disable_history_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDisableHistoryDialog = false
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    PlaybackProgressWriter.default.runBarrier {
                                        PlaybackRecordRepositoryImpl.get(appContext).deleteAll()
                                    }
                                    PlaybackThumbnailStoreProvider.get(appContext).deleteAll()
                                    PlayerExtensionHost.notifyMediaHistoryCleared()
                                }
                            }
                            repository.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
                            showMessage(
                                localContext.localizedStringOrFallback(
                                    R.string.ui_settings_disable_history_cleared_toast,
                                    "Watch history disabled and existing records cleared",
                                ),
                            )
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(
                        stringResource(R.string.ui_settings_disable_history_clear_btn),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { showDisableHistoryDialog = false },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_action_cancel))
                    }
                    TextButton(
                        onClick = {
                            showDisableHistoryDialog = false
                            scope.launch {
                                repository.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
                            }
                        },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_settings_disable_history_keep_btn))
                    }
                }
            },
        )
    }

    if (sourceProvidersWithSettings.isNotEmpty()) {
        UvUSettingDivider()
        // ThemeMode 已持有 TV 右栏首焦点，此处清零 CompositionLocal 防止下方媒体源设置项抢占首焦
        CompositionLocalProvider(LocalTvSettingsFirstFocusRequester provides null) {
            BrowseNetworkContent(
                sourceProvidersWithSettings = sourceProvidersWithSettings,
                isTv = isTv,
                showMessage = showMessage,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaybackAudioContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val localContext = LocalContext.current
    val playback = state.playback
    val isConstrainedMemory = remember(localContext) { AndroidPlatformInfo(localContext).isConstrainedMemoryDevice }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showAudioPresetPicker by remember { mutableStateOf(false) }
    var showHwdecPicker by remember { mutableStateOf(false) }
    var showAudioOutPicker by remember { mutableStateOf(false) }
    var showAudioRegexDialog by remember { mutableStateOf(false) }

    val endOptions = PlaybackEndBehavior.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val passthroughOptions = listOf(
        UvUSegmentedOption(AudioPassthroughMode.AUTO, stringResource(R.string.ui_settings_passthrough_auto_short)),
        UvUSegmentedOption(AudioPassthroughMode.FORCE, stringResource(R.string.ui_settings_passthrough_force_short)),
        UvUSegmentedOption(AudioPassthroughMode.OFF, stringResource(R.string.ui_settings_passthrough_off_short)),
    )

    UvUSettingGroupHeader(
        title = stringResource(
            if (isTv) R.string.ui_settings_group_playback_behavior_tv else R.string.ui_settings_group_playback_behavior,
        ),
        showTopDivider = false,
    )
    UvUSegmentedRow(
        title = stringResource(R.string.ui_settings_end_behavior),
        options = endOptions,
        selectedValue = playback.playbackEndBehavior,
        onSelect = { behavior ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(playbackEndBehavior = behavior)) } }
        },
        isTv = isTv,
        firstOptionFocusRequester = firstFocusRequester,
    )

    if (!isTv) {
        UvUSettingDivider()
        UvUSwitchRow(
            title = stringResource(R.string.ui_settings_auto_landscape_title),
            subtitle = stringResource(R.string.ui_settings_auto_landscape_subtitle),
            checked = playback.autoLandscapeForWideVideo,
            onCheckedChange = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(autoLandscapeForWideVideo = v)) } }
            },
        )
        UvUSettingDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Text(text = stringResource(R.string.ui_settings_long_press_speed), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LONG_PRESS_SPEED_CHOICES.forEach { speed ->
                    val label = if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${"%.1f".format(speed)}x"
                    FilterChip(
                        selected = kotlin.math.abs(playback.longPressSpeed - speed) < 0.05f,
                        onClick = {
                            scope.launch { repository.update { it.copy(playback = it.playback.copy(longPressSpeed = speed)) } }
                        },
                        label = { Text(label) },
                    )
                }
            }
        }
    }

    UvUSettingGroupHeader(title = stringResource(R.string.ui_settings_group_engine_audio))
    UvUSegmentedRow(
        title = stringResource(R.string.ui_settings_engine),
        options = listOf(
            UvUSegmentedOption(EnginePreference.AUTO, stringResource(R.string.ui_settings_engine_auto_short)),
            UvUSegmentedOption(EnginePreference.MEDIA3, stringResource(R.string.ui_settings_engine_media3_short)),
            UvUSegmentedOption(EnginePreference.MPV, stringResource(R.string.ui_settings_engine_mpv_short)),
        ),
        selectedValue = playback.enginePreference,
        onSelect = { pref ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(enginePreference = pref)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUPickerRow(
        title = stringResource(R.string.ui_settings_preferred_audio_lang),
        valueLabel = stringResource(resolveAudioTrackPresetLabelRes(playback.defaultAudioTrackPattern)),
        onClick = { showAudioPresetPicker = true },
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.player_audio_volume_boost),
        valueLabel = "${playback.audioVolumeBoostPercent}%",
        value = playback.audioVolumeBoostPercent.toFloat().coerceIn(
            SettingBounds.VOLUME_BOOST_MIN_PERCENT.toFloat(),
            SettingBounds.VOLUME_BOOST_MAX_PERCENT.toFloat(),
        ),
        valueRange = SettingBounds.VOLUME_BOOST_MIN_PERCENT.toFloat()..SettingBounds.VOLUME_BOOST_MAX_PERCENT.toFloat(),
        steps = 9,
        onValueChange = { v ->
            val snapped = ((v.roundToInt() + 5) / 10 * 10)
                .coerceIn(SettingBounds.VOLUME_BOOST_MIN_PERCENT, SettingBounds.VOLUME_BOOST_MAX_PERCENT)
            scope.launch {
                repository.update { it.copy(playback = it.playback.copy(audioVolumeBoostPercent = snapped)) }
            }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.player_audio_night_drc),
        subtitle = stringResource(R.string.player_audio_night_drc_subtitle),
        checked = playback.nightAudioDrc,
        onCheckedChange = { enabled ->
            scope.launch { repository.update { it.copy(playback = it.playback.copy(nightAudioDrc = enabled)) } }
        },
    )
    // TV 客厅高频直通与刷新率留主区；手机端 HDMI 直通下沉至高级区瘦身主卡片
    if (isTv) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_tv_refresh_rate),
            options = listOf(
                UvUSegmentedOption(TvRefreshRateMode.SEAMLESS_ONLY, stringResource(R.string.ui_settings_refresh_seamless_short)),
                UvUSegmentedOption(TvRefreshRateMode.ALWAYS, stringResource(R.string.ui_settings_refresh_always_short)),
                UvUSegmentedOption(TvRefreshRateMode.OFF, stringResource(R.string.ui_settings_refresh_off_short)),
            ),
            selectedValue = playback.tvRefreshRateMode,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(tvRefreshRateMode = mode)) } }
            },
            isTv = true,
        )
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_hdmi_passthrough),
            options = passthroughOptions,
            selectedValue = playback.audioPassthroughMode,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(audioPassthroughMode = mode)) } }
            },
            isTv = true,
        )
    }

    val hwdecLabel = PlaybackOptionDescriptors.hwdecOptions
        .firstOrNull { it.value == playback.hwdec }
        ?.let { stringResource(it.labelRes) }
        ?: playback.hwdec
    val audioOutLabel = PlaybackOptionDescriptors.audioOutputOptions
        .firstOrNull { it.value == playback.audioOutput }
        ?.let { stringResource(it.labelRes) }
        ?: playback.audioOutput
    val clampedCacheSize = playback.cacheSize.coerceIn(
        SettingBounds.CACHE_SIZE_MIN_MIB,
        SettingBounds.CACHE_SIZE_MAX_MIB,
    )
    val cacheSizeLabel = if (isConstrainedMemory && clampedCacheSize > SettingBounds.CONSTRAINED_MEMORY_CACHE_MAX_MIB) {
        stringResource(R.string.ui_settings_cache_size_constrained_label, clampedCacheSize)
    } else {
        "$clampedCacheSize MiB"
    }

    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_settings_advanced_decode_title),
        summary = stringResource(
            if (isTv) R.string.ui_settings_advanced_decode_summary_tv else R.string.ui_settings_advanced_decode_summary_phone,
        ),
        expanded = advancedExpanded,
        onToggle = { advancedExpanded = !advancedExpanded },
    ) {
        if (!isTv) {
            UvUSegmentedRow(
                title = stringResource(R.string.ui_settings_hdmi_passthrough),
                options = passthroughOptions,
                selectedValue = playback.audioPassthroughMode,
                onSelect = { mode ->
                    scope.launch { repository.update { it.copy(playback = it.playback.copy(audioPassthroughMode = mode)) } }
                },
                isTv = false,
            )
            UvUSettingDivider()
        }
        UvUPickerRow(
            title = stringResource(R.string.ui_settings_hwdec),
            valueLabel = hwdecLabel,
            onClick = { showHwdecPicker = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = stringResource(R.string.ui_settings_audio_output),
            valueLabel = audioOutLabel,
            onClick = { showAudioOutPicker = true },
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = stringResource(R.string.ui_settings_cache_size),
            valueLabel = cacheSizeLabel,
            value = clampedCacheSize.toFloat(),
            valueRange = SettingBounds.CACHE_SIZE_MIN_MIB.toFloat()..SettingBounds.CACHE_SIZE_MAX_MIB.toFloat(),
            steps = 14,
            onValueChange = { v ->
                val next = v.roundToInt().coerceIn(SettingBounds.CACHE_SIZE_MIN_MIB, SettingBounds.CACHE_SIZE_MAX_MIB)
                scope.launch { repository.update { it.copy(playback = it.playback.copy(cacheSize = next)) } }
            },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.ui_settings_audio_regex_title),
            subtitle = playback.defaultAudioTrackPattern.ifBlank {
                stringResource(R.string.ui_settings_audio_preset_default)
            },
            trailingText = stringResource(R.string.ui_action_edit),
            onClick = { showAudioRegexDialog = true },
        )
    }

    if (showAudioPresetPicker) {
        val currentPresetId = AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == playback.defaultAudioTrackPattern }?.id ?: ""
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_preferred_audio_lang),
            options = AUDIO_TRACK_PRESETS.map { UvUPickerOption(it.id, stringResource(it.labelRes)) },
            selectedValue = currentPresetId,
            onSelect = { id ->
                AUDIO_TRACK_PRESETS.firstOrNull { it.id == id }?.let { preset ->
                    scope.launch {
                        repository.update { it.copy(playback = it.playback.copy(defaultAudioTrackPattern = preset.pattern)) }
                    }
                }
            },
            onDismiss = { showAudioPresetPicker = false },
            isTv = isTv,
        )
    }

    if (showHwdecPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_hwdec),
            options = PlaybackOptionDescriptors.hwdecOptions.map {
                UvUPickerOption(it.value, stringResource(it.labelRes))
            },
            selectedValue = playback.hwdec,
            onSelect = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(hwdec = v)) } }
            },
            onDismiss = { showHwdecPicker = false },
            isTv = isTv,
        )
    }

    if (showAudioOutPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.ui_settings_audio_output),
            options = PlaybackOptionDescriptors.audioOutputOptions.map {
                UvUPickerOption(it.value, stringResource(it.labelRes))
            },
            selectedValue = playback.audioOutput,
            onSelect = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(audioOutput = v)) } }
            },
            onDismiss = { showAudioOutPicker = false },
            isTv = isTv,
        )
    }

    if (showAudioRegexDialog) {
        UvUTextEditDialog(
            title = stringResource(R.string.ui_settings_audio_regex_title),
            initialValue = playback.defaultAudioTrackPattern,
            label = stringResource(R.string.ui_settings_regex_label),
            defaultValue = DEFAULT_AUDIO_TRACK_PATTERN,
            helperText = stringResource(R.string.ui_settings_audio_regex_helper),
            onSave = { v ->
                scope.launch { repository.update { it.copy(playback = it.playback.copy(defaultAudioTrackPattern = v)) } }
            },
            onDismiss = { showAudioRegexDialog = false },
        )
    }
}

@Composable
private fun SubtitlesContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    hasExtensions: Boolean = false,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val subtitle = state.subtitle
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showSubRegexDialog by remember { mutableStateOf(false) }

    val assStyleOptions = PlaybackOptionDescriptors.subtitleStyleOverrideOptions.map {
        UvUSegmentedOption(it.value, stringResource(it.labelRes))
    }

    UvUSettingGroupHeader(
        title = stringResource(R.string.ui_settings_group_sub_loading),
        showTopDivider = false,
    )
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_auto_sibling_sub_title),
        subtitle = stringResource(R.string.ui_settings_auto_sibling_sub_subtitle),
        checked = subtitle.autoLoadSiblingSubtitle,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(autoLoadSiblingSubtitle = v)) } }
        },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    )

    if (subtitle.autoLoadSiblingSubtitle) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_sub_lang_pref),
            options = listOf(
                UvUSegmentedOption("sc", stringResource(R.string.ui_settings_sub_lang_sc)),
                UvUSegmentedOption("tc", stringResource(R.string.ui_settings_sub_lang_tc)),
                UvUSegmentedOption("none", stringResource(R.string.ui_settings_sub_lang_none)),
            ),
            selectedValue = subtitle.languagePreference,
            onSelect = { pref ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(languagePreference = pref)) } }
            },
            isTv = isTv,
        )
    }

    UvUSettingGroupHeader(title = stringResource(R.string.ui_settings_group_sub_style))
    SubtitlePreviewStrip(
        scale = subtitle.scale,
        colorHex = subtitle.color,
        borderSize = subtitle.borderSize,
        bold = subtitle.bold,
        backgroundBox = subtitle.backgroundBox,
    )
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_size),
        valueLabel = "${"%.0f%%".format(subtitle.scale * 100)}",
        value = subtitle.scale,
        valueRange = SettingBounds.SUBTITLE_SCALE_MIN..SettingBounds.SUBTITLE_SCALE_MAX,
        onValueChange = { v ->
            val clamped = v.coerceIn(SettingBounds.SUBTITLE_SCALE_MIN, SettingBounds.SUBTITLE_SCALE_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(scale = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_position),
        valueLabel = when (subtitle.position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)) {
            100 -> stringResource(R.string.ui_settings_subtitle_pos_bottom)
            0 -> stringResource(R.string.ui_settings_subtitle_pos_top)
            else -> "${subtitle.position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)}%"
        },
        value = subtitle.position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX).toFloat(),
        valueRange = SettingBounds.SUBTITLE_POSITION_MIN.toFloat()..SettingBounds.SUBTITLE_POSITION_MAX.toFloat(),
        steps = 19,
        onValueChange = { v ->
            val clamped = v.roundToInt().coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(position = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    io.github.beingnoability.uvuplayer.ui.player.SubtitleColorSwatchRow(
        selectedHex = subtitle.color,
        onSelectHex = { hex ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(color = hex)) } }
        },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_subtitle_bg_title),
        subtitle = stringResource(R.string.ui_settings_subtitle_bg_subtitle),
        checked = subtitle.backgroundBox,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(backgroundBox = v)) } }
        },
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = stringResource(R.string.ui_settings_subtitle_border),
        valueLabel = "${"%.1f".format(subtitle.borderSize)}",
        value = subtitle.borderSize,
        valueRange = SettingBounds.SUBTITLE_BORDER_MIN..SettingBounds.SUBTITLE_BORDER_MAX,
        onValueChange = { v ->
            val clamped = v.coerceIn(SettingBounds.SUBTITLE_BORDER_MIN, SettingBounds.SUBTITLE_BORDER_MAX)
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(borderSize = clamped)) } }
        },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = stringResource(R.string.ui_settings_subtitle_bold),
        checked = subtitle.bold,
        onCheckedChange = { v ->
            scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(bold = v)) } }
        },
    )
    UvUSettingDivider()
    SubtitleFontsSlot(repository = repository, isTv = isTv)

    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_settings_sub_advanced_title),
        summary = stringResource(
            if (hasExtensions) R.string.ui_settings_sub_advanced_summary_ext else R.string.ui_settings_sub_advanced_summary,
        ),
        expanded = advancedExpanded,
        onToggle = { advancedExpanded = !advancedExpanded },
    ) {
        UvUSegmentedRow(
            title = stringResource(R.string.ui_settings_ass_style_override),
            options = assStyleOptions,
            selectedValue = subtitle.styleOverride,
            onSelect = { mode ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(styleOverride = mode)) } }
            },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = stringResource(
                if (hasExtensions) R.string.ui_settings_hdr_brightness_with_ext else R.string.ui_settings_hdr_brightness,
            ),
            valueLabel = "${"%.0f%%".format(subtitle.hdrOverlayBrightness * 100)}",
            value = subtitle.hdrOverlayBrightness,
            valueRange = SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN..SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX,
            onValueChange = { v ->
                val clamped = v.coerceIn(SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN, SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX)
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(hdrOverlayBrightness = clamped)) } }
            },
            isTv = isTv,
        )
        if (hasExtensions) {
            Text(
                text = stringResource(R.string.ui_settings_hdr_brightness_mpv_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
            )
            UvUSettingDivider()
            UvUSwitchRow(
                title = stringResource(R.string.ui_settings_ext_above_sub_title),
                subtitle = stringResource(R.string.ui_settings_ext_above_sub_subtitle),
                checked = subtitle.extensionOverlayAboveSubtitles,
                onCheckedChange = { v ->
                    scope.launch {
                        repository.update { it.copy(subtitle = it.subtitle.copy(extensionOverlayAboveSubtitles = v)) }
                    }
                },
            )
        }
        UvUSettingDivider()
        UvUActionRow(
            title = stringResource(R.string.ui_settings_sub_regex_title),
            subtitle = subtitle.defaultTrackPattern.ifBlank { stringResource(R.string.ui_settings_unset) },
            trailingText = stringResource(R.string.ui_action_edit),
            onClick = { showSubRegexDialog = true },
        )
    }

    if (showSubRegexDialog) {
        UvUTextEditDialog(
            title = stringResource(R.string.ui_settings_sub_regex_title),
            initialValue = subtitle.defaultTrackPattern,
            label = stringResource(R.string.ui_settings_regex_label),
            defaultValue = DEFAULT_SUBTITLE_TRACK_PATTERN,
            helperText = stringResource(R.string.ui_settings_sub_regex_helper),
            onSave = { v ->
                scope.launch { repository.update { it.copy(subtitle = it.subtitle.copy(defaultTrackPattern = v)) } }
            },
            onDismiss = { showSubRegexDialog = false },
        )
    }
}

@Composable
private fun SubtitlePreviewStrip(
    scale: Float,
    colorHex: String,
    borderSize: Float,
    bold: Boolean,
    backgroundBox: Boolean,
) {
    val textColor = remember(colorHex) {
        io.github.beingnoability.uvuplayer.ui.player.SUBTITLE_COLOR_PRESETS
            .firstOrNull { it.hex.equals(colorHex, ignoreCase = true) }
            ?.previewColor
            ?: Color.White
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(UvUShapes.medium)
            .background(Color(0xFF14161D))
            .padding(horizontal = 14.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        val previewFontSp = (14f * scale.coerceIn(0.6f, 1.8f)).sp
        Box(
            modifier = if (backgroundBox) {
                Modifier
                    .clip(UvUShapes.small)
                    .background(Color(0x99000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            } else {
                Modifier
            },
        ) {
            Text(
                text = stringResource(R.string.ui_settings_subtitle_preview_sample),
                color = textColor,
                fontSize = previewFontSp,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(
                    shadow = if (!backgroundBox && borderSize > 0.1f) {
                        Shadow(
                            color = Color.Black,
                            offset = Offset(0f, 1f),
                            blurRadius = (borderSize * 2.5f).coerceIn(1f, 12f),
                        )
                    } else {
                        null
                    },
                ),
            )
        }
    }
}

@Composable
private fun BrowseNetworkContent(
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    isTv: Boolean,
    showMessage: (String) -> Unit,
) {
    sourceProvidersWithSettings.forEachIndexed { index, provider ->
        if (index > 0) UvUSettingDivider()
        if (index == 0) {
            provider.SettingsSectionContent(isTv = isTv, showMessage = showMessage)
        } else {
            // 避免多个带设置项的媒体源同时绑定同一个 TV 右栏首焦点 FocusRequester
            CompositionLocalProvider(LocalTvSettingsFirstFocusRequester provides null) {
                provider.SettingsSectionContent(isTv = isTv, showMessage = showMessage)
            }
        }
    }
}

@Composable
private fun StorageDiagnosticsAboutContent(
    state: SettingsState,
    repository: SettingsRepository,
    appLogger: AppLogger?,
    buildInfo: AppBuildInfo,
    isTv: Boolean,
    showMessage: (String) -> Unit,
    onTotalSizeChanged: ((Long) -> Unit)? = null,
    firstFocusRequester: FocusRequester? = null,
    onOpenAbout: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var devExpanded by rememberSaveable { mutableStateOf(false) }

    StorageSectionSlot(
        appLogger = appLogger,
        isTv = isTv,
        showMessage = showMessage,
        onTotalSizeChanged = onTotalSizeChanged,
        firstActionFocusRequester = firstFocusRequester,
    )

    UvUSettingGroupHeader(
        title = stringResource(
            if (isTv) R.string.ui_settings_group_storage_backup_tv else R.string.ui_settings_group_storage_backup_phone,
        ),
    )
    BackupAndDiagnosticsSlot(
        isTv = isTv,
        buildInfo = buildInfo,
        showMessage = showMessage,
    )

    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_settings_dev_diag_title),
        summary = stringResource(R.string.ui_settings_dev_diag_summary),
        expanded = devExpanded,
        onToggle = { devExpanded = !devExpanded },
    ) {
        DatabaseLocationPickerRow(isTv = isTv)
        UvUSettingDivider()
        UvUSwitchRow(
            title = stringResource(R.string.ui_settings_perf_overlay_title),
            subtitle = stringResource(R.string.ui_settings_perf_overlay_subtitle),
            checked = state.logging.perfMonitorOverlay,
            onCheckedChange = { v ->
                scope.launch { repository.update { it.copy(logging = it.logging.copy(perfMonitorOverlay = v)) } }
            },
        )
        UvUSettingDivider()
        LogSettingsSlot(repository = repository, isTv = isTv)
    }

    UvUSettingDivider()
    UvUActionRow(
        title = stringResource(R.string.ui_settings_about_row_title),
        subtitle = stringResource(R.string.ui_settings_about_row_subtitle),
        onClick = onOpenAbout,
    )
}

@Composable
private fun ExtensionSharedProxyRow(
    state: SettingsState,
    repository: SettingsRepository,
    showMessage: (String) -> Unit,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val configuredProxy = state.appearance.normalizedPluginProxyUrl()
    var showProxyDialog by rememberSaveable { mutableStateOf(false) }
    var proxyDraft by rememberSaveable { mutableStateOf("") }
    var proxyInvalid by rememberSaveable { mutableStateOf(false) }

    UvUActionRow(
        title = stringResource(R.string.ui_settings_ext_proxy_title),
        subtitle = configuredProxy ?: stringResource(R.string.ui_settings_ext_proxy_direct_subtitle),
        trailingText = stringResource(
            if (configuredProxy != null) R.string.ui_settings_ext_proxy_enabled else R.string.ui_settings_ext_proxy_direct,
        ),
        onClick = {
            proxyDraft = configuredProxy.orEmpty()
            proxyInvalid = false
            showProxyDialog = true
        },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    )

    if (showProxyDialog) {
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text(stringResource(R.string.ui_settings_ext_proxy_title)) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().imePadding(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ui_settings_ext_proxy_dialog_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TvFriendlyOutlinedTextField(
                        value = proxyDraft,
                        onValueChange = {
                            proxyDraft = it
                            proxyInvalid = false
                        },
                        label = { Text(stringResource(R.string.ui_settings_ext_proxy_dialog_label)) },
                        placeholder = { Text(stringResource(R.string.ui_settings_ext_proxy_dialog_placeholder)) },
                        singleLine = true,
                        isError = proxyInvalid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (proxyInvalid) {
                        Text(
                            text = stringResource(R.string.ui_settings_ext_proxy_invalid),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalized = normalizePluginNetworkProxyUrl(proxyDraft)
                        if (normalized == null) {
                            proxyInvalid = true
                            return@TextButton
                        }
                        showProxyDialog = false
                        scope.launch {
                            repository.update {
                                it.copy(appearance = it.appearance.copy(pluginNetworkProxyUrl = normalized))
                            }
                            showMessage(
                                if (normalized.isEmpty()) {
                                    context.localizedStringOrFallback(
                                        R.string.ui_settings_ext_proxy_cleared,
                                        "Extension proxy cleared",
                                    )
                                } else {
                                    context.localizedStringOrFallback(
                                        R.string.ui_settings_ext_proxy_saved,
                                        "Extension proxy enabled: $normalized",
                                        normalized,
                                    )
                                },
                            )
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(stringResource(io.github.beingnoability.uvuplayer.uikit.R.string.uikit_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showProxyDialog = false },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(stringResource(R.string.ui_action_cancel))
                }
            },
        )
    }
}
