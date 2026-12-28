package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.LocalTvHomeContentFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingCard
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch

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
    AudioTrackPreset("zh", R.string.ui_settings_audio_preset_zh, PlayerCjkLexicon.AUDIO_TRACK_PRESET_ZH_PATTERN),
    AudioTrackPreset("en", R.string.ui_settings_audio_preset_en, PlayerCjkLexicon.AUDIO_TRACK_PRESET_EN_PATTERN),
    AudioTrackPreset("default", R.string.ui_settings_audio_preset_default, ""),
)

@StringRes
internal fun resolveAudioTrackPresetLabelRes(pattern: String): Int =
    AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == pattern }?.labelRes
        ?: R.string.ui_settings_audio_preset_custom

private data class PhoneSettingsSummaries(
    val general: String,
    val playback: String,
    val subtitles: String,
    val storage: String,
)

/**
 * 统一 5 组家电级设置屏（零 SPI 破坏）：
 * - Phone：单页 5 张折叠圆角卡片（95% 日常操作 0 跳转），仅「关于与开源致谢」进独立 `AboutRoute`；
 * - Android TV：10-Foot 双栏常驻 Master-Detail（左 200dp + 20dp + 右 <= 540dp），
 *   显式三列焦点桥接与 `Back` 回落当前分类项，0 整页跳转。
 */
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

@Composable
private fun rememberPhoneSettingsSummaries(
    state: SettingsState,
    storageTotalBytes: Long,
): PhoneSettingsSummaries {
    val appearance = state.appearance
    val playback = state.playback
    val subtitle = state.subtitle
    val logging = state.logging

    val themeLabel = stringResource(appearance.themeMode.labelRes)
    val languageLabel = when (appearance.appLanguage) {
        AppLanguage.SYSTEM -> {
            val activeLang = AppLocaleStore.resolveEffectiveLocale(AppLanguage.SYSTEM).language
            stringResource(
                if (activeLang.startsWith("zh", ignoreCase = true)) AppLanguage.ZH_CN.labelRes else AppLanguage.EN.labelRes,
            )
        }
        else -> stringResource(appearance.appLanguage.labelRes)
    }
    val homeLabel = stringResource(
        if (appearance.recordPlaybackHistory) appearance.startupHome.labelRes else StartupHome.MEDIA_SOURCE.labelRes,
    )
    val generalSummary = stringResource(R.string.ui_settings_summary_appearance, themeLabel, languageLabel, homeLabel)

    val engineLabel = stringResource(
        when (playback.enginePreference) {
            EnginePreference.AUTO -> R.string.ui_settings_engine_auto_short
            EnginePreference.MEDIA3 -> R.string.ui_settings_engine_media3_short
            EnginePreference.MPV -> R.string.ui_settings_engine_mpv_short
        },
    )
    val playbackSummary = stringResource(
        R.string.ui_settings_summary_playback,
        engineLabel,
        stringResource(playback.playbackEndBehavior.labelRes),
        stringResource(resolveAudioTrackPresetLabelRes(playback.defaultAudioTrackPattern)),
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
    val subtitlesSummary = stringResource(R.string.ui_settings_summary_subtitles, scalePct, fontLabel, subAutoLabel)

    val sizePart = if (storageTotalBytes >= 0L) {
        stringResource(R.string.ui_settings_summary_cache_size, FileFormatUtil.formatSize(storageTotalBytes))
    } else {
        stringResource(R.string.ui_settings_summary_cache_cleanup)
    }
    val logPart = stringResource(
        if (logging.enableLogs) R.string.ui_settings_summary_logs_on else R.string.ui_settings_summary_diag_about,
    )
    return PhoneSettingsSummaries(
        general = generalSummary,
        playback = playbackSummary,
        subtitles = subtitlesSummary,
        storage = "$sizePart · $logPart",
    )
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

    val summaries = rememberPhoneSettingsSummaries(state, storageTotalBytes)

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
                        summary = summaries.general,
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
                        summary = summaries.playback,
                        icon = Icons.Rounded.PlayCircle,
                        expanded = playbackExpanded,
                        onToggle = { playbackExpanded = !playbackExpanded },
                    ) {
                        PlaybackAudioContent(state = state, repository = repository, isTv = false)
                    }
                }
                item(key = "cat_subtitles") {
                    UvUCollapsibleCard(
                        title = stringResource(R.string.ui_settings_cat_subtitles),
                        summary = summaries.subtitles,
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
                            ExtensionSharedProxyRow(state = state, repository = repository, showMessage = showMessage)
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
                        summary = summaries.storage,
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
        Column(modifier = Modifier.fillMaxSize().padding(scaffoldPadding)) {
            Text(
                text = stringResource(R.string.ui_tab_settings),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                TvSettingsCategorySidebar(
                    categories = categories,
                    selectedCategory = selectedCategory,
                    extensions = extensions,
                    categoryRequesters = categoryRequesters,
                    rightPaneFirstRequester = rightPaneFirstRequester,
                    onSelectCategory = { selectedName = it.name },
                )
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
                    TvSettingsDetailPane(
                        selectedCategory = selectedCategory,
                        state = state,
                        repository = repository,
                        extensions = extensions,
                        sourceProvidersWithSettings = sourceProvidersWithSettings,
                        appLogger = appLogger,
                        buildInfo = buildInfo,
                        rightPaneFirstRequester = rightPaneFirstRequester,
                        showMessage = showMessage,
                        onOpenAbout = onOpenAbout,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvSettingsCategorySidebar(
    categories: List<ApplianceSettingsCategory>,
    selectedCategory: ApplianceSettingsCategory,
    extensions: List<PlayerExtension>,
    categoryRequesters: Map<ApplianceSettingsCategory, FocusRequester>,
    rightPaneFirstRequester: FocusRequester,
    onSelectCategory: (ApplianceSettingsCategory) -> Unit,
) {
    val context = LocalContext.current
    val homeContentFocusRequester = LocalTvHomeContentFocusRequester.current
    val latestSelectedCategoryState = rememberUpdatedState(selectedCategory)
    // 左分类栏：200dp + 进入回落当前选中分类 + 显式向右桥接至右栏首控件
    Column(
        modifier = Modifier
            .width(200.dp)
            .fillMaxHeight()
            .focusProperties {
                onEnter = {
                    runCatching { categoryRequesters[latestSelectedCategoryState.value]?.requestFocus() }
                }
            }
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
                    .then(
                        if (isSelected && homeContentFocusRequester != null) {
                            Modifier.focusRequester(homeContentFocusRequester)
                        } else {
                            Modifier
                        },
                    )
                    .focusProperties { right = rightPaneFirstRequester }
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused && selectedCategory != category) {
                            onSelectCategory(category)
                        }
                    }
                    .tvFocusHighlight(shape = UvUShapes.medium)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Tab,
                    ) {
                        onSelectCategory(category)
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
}

@Composable
private fun TvSettingsDetailPane(
    selectedCategory: ApplianceSettingsCategory,
    state: SettingsState,
    repository: SettingsRepository,
    extensions: List<PlayerExtension>,
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    appLogger: AppLogger?,
    buildInfo: AppBuildInfo,
    rightPaneFirstRequester: FocusRequester,
    showMessage: (String) -> Unit,
    onOpenAbout: () -> Unit,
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
