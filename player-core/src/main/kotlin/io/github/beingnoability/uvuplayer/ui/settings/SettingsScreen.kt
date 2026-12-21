package io.github.beingnoability.uvuplayer.ui.settings

import android.os.Build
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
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
import io.github.beingnoability.uvuplayer.domain.DEFAULT_AUDIO_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.DEFAULT_SUBTITLE_TRACK_PATTERN
import io.github.beingnoability.uvuplayer.domain.FileFormatUtil
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.PlaybackOptionDescriptors
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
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
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.components.UvUTextEditDialog
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class ApplianceSettingsCategory(
    val title: String,
    val icon: ImageVector,
) {
    APPEARANCE_GENERAL("外观与通用", Icons.Rounded.Palette),
    PLAYBACK_SUBTITLE("播放与字幕", Icons.Rounded.PlayCircle),
    EXTENSIONS("弹幕与评论", Icons.Rounded.Subtitles),
    BROWSE_NETWORK("浏览与网络", Icons.Rounded.Language),
    STORAGE_DIAGNOSTICS("存储与诊断", Icons.Rounded.Storage),
}

internal data class AudioTrackPreset(
    val id: String,
    val label: String,
    val pattern: String,
)

internal val AUDIO_TRACK_PRESETS = listOf(
    AudioTrackPreset("ja", "日语优先", DEFAULT_AUDIO_TRACK_PATTERN),
    AudioTrackPreset("zh", "中文优先", "zh-Hans|zh-Hant|Chinese|中文|国语|普通话|粤语|\\bzh\\b|\\bchi\\b|\\bzho\\b"),
    AudioTrackPreset("en", "英语优先", "English|英语|英文|\\ben\\b|\\beng\\b"),
    AudioTrackPreset("default", "跟随文件默认", ""),
)

internal fun resolveAudioTrackPresetLabel(pattern: String): String =
    AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == pattern }?.label ?: "自定义规则"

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
    onOpenAbout: () -> Unit,
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val extensions by PlayerExtensionHost.extensions.collectAsStateWithLifecycle()
    val allSourceProviders by MediaSourceRegistry.providers.collectAsStateWithLifecycle()
    val sourceProvidersWithSettings = remember(allSourceProviders) {
        allSourceProviders.filter { !it.settingsCategoryTitle.isNullOrBlank() }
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
    snackbarHostState: SnackbarHostState,
    showMessage: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    var appearanceExpanded by rememberSaveable { mutableStateOf(false) }
    var playbackExpanded by rememberSaveable { mutableStateOf(false) }
    var browseExpanded by rememberSaveable { mutableStateOf(false) }
    var storageExpanded by rememberSaveable { mutableStateOf(false) }
    var storageTotalBytes by remember { mutableLongStateOf(-1L) }

    val appearanceSummary = remember(state.themeMode, state.startupHome, state.playbackEndBehavior) {
        val homeLabel = if (state.startupHome == StartupHome.RECENT) "继续观看" else "媒体源"
        "${state.themeMode.label} · 启动进$homeLabel · ${state.playbackEndBehavior.label}"
    }
    val playbackSummary = remember(state.subtitleScale, state.subtitleFont, state.defaultAudioTrackPattern) {
        val scalePct = "%.0f%%".format(state.subtitleScale * 100)
        val font = state.subtitleFont.ifBlank { "系统默认字体" }
        "字幕 $scalePct · $font · ${resolveAudioTrackPresetLabel(state.defaultAudioTrackPattern)}"
    }
    val browseSummary = remember(state.allowTlsInsecure) {
        if (state.allowTlsInsecure) "WebDAV 浏览偏好 · 已允许自签 HTTPS" else "WebDAV 浏览偏好 · 标准 HTTPS 校验"
    }
    val storageSummary = remember(storageTotalBytes, state.enableLogs) {
        val sizePart = if (storageTotalBytes >= 0L) "缓存 ${FileFormatUtil.formatSize(storageTotalBytes)}" else "缓存清理"
        val logPart = if (state.enableLogs) "诊断日志已开启" else "诊断与关于"
        "$sizePart · $logPart"
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                windowInsets = TopAppBarDefaults.windowInsets,
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "cat_appearance") {
                UvUCollapsibleCard(
                    title = "外观与通用",
                    summary = appearanceSummary,
                    icon = Icons.Rounded.Palette,
                    expanded = appearanceExpanded,
                    onToggle = { appearanceExpanded = !appearanceExpanded },
                ) {
                    AppearanceGeneralContent(
                        state = state,
                        repository = repository,
                        isTv = false,
                    )
                }
            }

            item(key = "cat_playback") {
                UvUCollapsibleCard(
                    title = "播放与字幕",
                    summary = playbackSummary,
                    icon = Icons.Rounded.PlayCircle,
                    expanded = playbackExpanded,
                    onToggle = { playbackExpanded = !playbackExpanded },
                ) {
                    PlaybackSubtitleContent(
                        state = state,
                        repository = repository,
                        isTv = false,
                    )
                }
            }

            // 扩展插件（如弹幕与评论）自行渲染整张折叠卡片，pureRelease 自动零痕迹隐藏
            extensions.forEach { ext ->
                item(key = "cat_ext_${ext.id}") {
                    ext.SettingsSectionContent(isTv = false, showMessage = showMessage)
                }
            }

            item(key = "cat_browse") {
                UvUCollapsibleCard(
                    title = "浏览与网络",
                    summary = browseSummary,
                    icon = Icons.Rounded.Language,
                    expanded = browseExpanded,
                    onToggle = { browseExpanded = !browseExpanded },
                ) {
                    BrowseNetworkContent(
                        state = state,
                        repository = repository,
                        sourceProvidersWithSettings = sourceProvidersWithSettings,
                        isTv = false,
                        showMessage = showMessage,
                    )
                }
            }

            item(key = "cat_storage") {
                UvUCollapsibleCard(
                    title = "存储、诊断与关于",
                    summary = storageSummary,
                    icon = Icons.Rounded.Storage,
                    expanded = storageExpanded,
                    onToggle = { storageExpanded = !storageExpanded },
                ) {
                    StorageDiagnosticsAboutContent(
                        state = state,
                        repository = repository,
                        appLogger = appLogger,
                        isTv = false,
                        onTotalSizeChanged = { storageTotalBytes = it },
                        onOpenAbout = onOpenAbout,
                    )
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
    snackbarHostState: SnackbarHostState,
    showMessage: (String) -> Unit,
    onOpenAbout: () -> Unit,
) {
    val categories = remember(extensions.isNotEmpty()) {
        buildList {
            add(ApplianceSettingsCategory.APPEARANCE_GENERAL)
            add(ApplianceSettingsCategory.PLAYBACK_SUBTITLE)
            if (extensions.isNotEmpty()) add(ApplianceSettingsCategory.EXTENSIONS)
            add(ApplianceSettingsCategory.BROWSE_NETWORK)
            add(ApplianceSettingsCategory.STORAGE_DIAGNOSTICS)
        }
    }
    var selectedName by rememberSaveable { mutableStateOf(ApplianceSettingsCategory.APPEARANCE_GENERAL.name) }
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
                text = "设置",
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
                        val label = if (category == ApplianceSettingsCategory.STORAGE_DIAGNOSTICS) {
                            "存储与关于"
                        } else {
                            category.title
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
                                    ApplianceSettingsCategory.APPEARANCE_GENERAL -> item(key = "tv_app") {
                                        UvUSettingCard {
                                            AppearanceGeneralContent(
                                                state = state,
                                                repository = repository,
                                                isTv = true,
                                                firstFocusRequester = rightPaneFirstRequester,
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.PLAYBACK_SUBTITLE -> item(key = "tv_play") {
                                        UvUSettingCard {
                                            PlaybackSubtitleContent(
                                                state = state,
                                                repository = repository,
                                                isTv = true,
                                                firstFocusRequester = rightPaneFirstRequester,
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.EXTENSIONS -> {
                                        extensions.forEach { ext ->
                                            item(key = "tv_ext_${ext.id}") {
                                                ext.SettingsSectionContent(isTv = true, showMessage = showMessage)
                                            }
                                        }
                                    }
                                    ApplianceSettingsCategory.BROWSE_NETWORK -> item(key = "tv_browse") {
                                        UvUSettingCard {
                                            BrowseNetworkContent(
                                                state = state,
                                                repository = repository,
                                                sourceProvidersWithSettings = sourceProvidersWithSettings,
                                                isTv = true,
                                                showMessage = showMessage,
                                                fallbackFirstFocusRequester = if (sourceProvidersWithSettings.isEmpty()) {
                                                    rightPaneFirstRequester
                                                } else {
                                                    null
                                                },
                                            )
                                        }
                                    }
                                    ApplianceSettingsCategory.STORAGE_DIAGNOSTICS -> item(key = "tv_storage") {
                                        UvUSettingCard {
                                            StorageDiagnosticsAboutContent(
                                                state = state,
                                                repository = repository,
                                                appLogger = appLogger,
                                                isTv = true,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceGeneralContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    val themeOptions = remember { ThemeMode.entries.map { UvUSegmentedOption(it, it.label) } }
    val homeOptions = remember {
        listOf(
            UvUSegmentedOption(StartupHome.MEDIA_SOURCE, "媒体源"),
            UvUSegmentedOption(StartupHome.RECENT, "继续观看"),
        )
    }
    val endOptions = remember {
        listOf(
            UvUSegmentedOption(PlaybackEndBehavior.AUTO_NEXT, "自动下一集"),
            UvUSegmentedOption(PlaybackEndBehavior.PAUSE, "播完暂停"),
        )
    }

    UvUSegmentedRow(
        title = "主题模式",
        options = themeOptions,
        selectedValue = state.themeMode,
        onSelect = { mode -> scope.launch { repository.update { it.copy(themeMode = mode) } } },
        isTv = isTv,
        firstOptionFocusRequester = firstFocusRequester,
    )

    if (!isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        UvUSettingDivider()
        UvUSwitchRow(
            title = "系统动态取色",
            subtitle = "跟随系统壁纸主题色（Android 12+）",
            checked = state.dynamicColor,
            onCheckedChange = { v -> scope.launch { repository.update { it.copy(dynamicColor = v) } } },
        )
    }

    UvUSettingDivider()
    UvUSegmentedRow(
        title = "启动首页",
        options = homeOptions,
        selectedValue = state.startupHome,
        onSelect = { home -> scope.launch { repository.update { it.copy(startupHome = home) } } },
        isTv = isTv,
    )

    UvUSettingDivider()
    UvUSegmentedRow(
        title = "播完行为",
        options = endOptions,
        selectedValue = state.playbackEndBehavior,
        onSelect = { behavior -> scope.launch { repository.update { it.copy(playbackEndBehavior = behavior) } } },
        isTv = isTv,
    )

    if (!isTv) {
        UvUSettingDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Text(text = "长按画面临时倍速", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LONG_PRESS_SPEED_CHOICES.forEach { speed ->
                    val label = if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${"%.1f".format(speed)}x"
                    FilterChip(
                        selected = kotlin.math.abs(state.longPressSpeed - speed) < 0.05f,
                        onClick = { scope.launch { repository.update { it.copy(longPressSpeed = speed) } } },
                        label = { Text(label) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackSubtitleContent(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    firstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showAudioPresetPicker by remember { mutableStateOf(false) }
    var showHwdecPicker by remember { mutableStateOf(false) }
    var showAudioOutPicker by remember { mutableStateOf(false) }
    var showHdrPicker by remember { mutableStateOf(false) }
    var showSubRegexDialog by remember { mutableStateOf(false) }
    var showAudioRegexDialog by remember { mutableStateOf(false) }

    UvUSegmentedRow(
        title = "播放引擎",
        options = remember {
            listOf(
                UvUSegmentedOption(EnginePreference.AUTO, "自动推荐"),
                UvUSegmentedOption(EnginePreference.MEDIA3, "Media3"),
                UvUSegmentedOption(EnginePreference.MPV, "兼容内核"),
            )
        },
        selectedValue = state.enginePreference,
        onSelect = { pref -> scope.launch { repository.update { it.copy(enginePreference = pref) } } },
        isTv = isTv,
        firstOptionFocusRequester = firstFocusRequester,
    )
    UvUSettingDivider()
    UvUSegmentedRow(
        title = "HDMI 音频直通",
        options = remember {
            listOf(
                UvUSegmentedOption(AudioPassthroughMode.AUTO, "自动"),
                UvUSegmentedOption(AudioPassthroughMode.FORCE, "强制"),
                UvUSegmentedOption(AudioPassthroughMode.OFF, "关闭"),
            )
        },
        selectedValue = state.audioPassthroughMode,
        onSelect = { mode -> scope.launch { repository.update { it.copy(audioPassthroughMode = mode) } } },
        isTv = isTv,
    )
    if (isTv) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = "TV 刷新率匹配",
            options = remember {
                listOf(
                    UvUSegmentedOption(TvRefreshRateMode.SEAMLESS_ONLY, "仅无黑屏"),
                    UvUSegmentedOption(TvRefreshRateMode.ALWAYS, "强制匹配"),
                    UvUSegmentedOption(TvRefreshRateMode.OFF, "关闭"),
                )
            },
            selectedValue = state.tvRefreshRateMode,
            onSelect = { mode -> scope.launch { repository.update { it.copy(tvRefreshRateMode = mode) } } },
            isTv = true,
        )
    }
    UvUSettingDivider()
    UvUSwitchRow(
        title = "自动加载同目录字幕",
        subtitle = "播放时自动扫描并挂载同目录匹配字幕",
        checked = state.autoLoadSiblingSubtitle,
        onCheckedChange = { v -> scope.launch { repository.update { it.copy(autoLoadSiblingSubtitle = v) } } },
    )

    if (state.autoLoadSiblingSubtitle) {
        UvUSettingDivider()
        UvUSegmentedRow(
            title = "外挂字幕语言偏好",
            options = remember {
                listOf(
                    UvUSegmentedOption("sc", "简中优先"),
                    UvUSegmentedOption("tc", "繁中优先"),
                    UvUSegmentedOption("none", "严格同名"),
                )
            },
            selectedValue = state.subtitleLanguagePreference,
            onSelect = { pref -> scope.launch { repository.update { it.copy(subtitleLanguagePreference = pref) } } },
            isTv = isTv,
        )
    }

    UvUSettingDivider()
    SubtitlePreviewStrip(
        scale = state.subtitleScale,
        borderSize = state.subtitleBorderSize,
        bold = state.subtitleBold,
    )
    UvUAdaptiveSliderRow(
        title = "字幕字号",
        valueLabel = "${"%.0f%%".format(state.subtitleScale * 100)}",
        value = state.subtitleScale,
        valueRange = 0.5f..2.0f,
        onValueChange = { v -> scope.launch { repository.update { it.copy(subtitleScale = v) } } },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = "字幕描边",
        valueLabel = "${"%.1f".format(state.subtitleBorderSize)}",
        value = state.subtitleBorderSize,
        valueRange = 0f..5f,
        onValueChange = { v -> scope.launch { repository.update { it.copy(subtitleBorderSize = v) } } },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = "粗体字幕",
        checked = state.subtitleBold,
        onCheckedChange = { v -> scope.launch { repository.update { it.copy(subtitleBold = v) } } },
    )
    UvUSettingDivider()
    UvUSegmentedRow(
        title = "ASS 特效样式策略",
        options = remember {
            PlaybackOptionDescriptors.subtitleStyleOverrideOptions.map {
                UvUSegmentedOption(it.value, it.label)
            }
        },
        selectedValue = state.subtitleStyleOverride,
        onSelect = { mode -> scope.launch { repository.update { it.copy(subtitleStyleOverride = mode) } } },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUAdaptiveSliderRow(
        title = "HDR 字幕与弹幕亮度",
        valueLabel = "${"%.0f%%".format(state.hdrOverlayBrightness * 100)}",
        value = state.hdrOverlayBrightness,
        valueRange = 0.4f..1.0f,
        onValueChange = { v -> scope.launch { repository.update { it.copy(hdrOverlayBrightness = v.coerceIn(0.4f, 1.0f)) } } },
        isTv = isTv,
    )
    UvUSettingDivider()
    UvUSwitchRow(
        title = "弹幕显示在字幕之上",
        subtitle = "关闭则字幕优先显示在弹幕上方",
        checked = state.danmakuAboveSubtitles,
        onCheckedChange = { v -> scope.launch { repository.update { it.copy(danmakuAboveSubtitles = v) } } },
    )
    UvUSettingDivider()
    SubtitleFontsSlot(repository = repository, isTv = isTv)

    UvUSettingDivider()
    UvUPickerRow(
        title = "优先音轨语言",
        valueLabel = resolveAudioTrackPresetLabel(state.defaultAudioTrackPattern),
        onClick = { showAudioPresetPicker = true },
    )

    val hwdecLabel = PlaybackOptionDescriptors.hwdecOptions.firstOrNull { it.value == state.hwdec }?.label ?: state.hwdec
    val audioOutLabel = PlaybackOptionDescriptors.audioOutputOptions.firstOrNull { it.value == state.audioOutput }?.label ?: state.audioOutput
    val hdrLabel = PlaybackOptionDescriptors.hdrModeOptions.firstOrNull { it.value == state.hdrMode }?.label ?: state.hdrMode.name

    UvUAdvancedFoldout(
        title = "高级解码与选轨规则",
        summary = "硬解 · 音频后端 · HDR · 预读缓冲 · 正则选轨",
        expanded = advancedExpanded,
        onToggle = { advancedExpanded = !advancedExpanded },
    ) {
        UvUPickerRow(
            title = "硬件解码",
            valueLabel = hwdecLabel,
            onClick = { showHwdecPicker = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = "音频输出",
            valueLabel = audioOutLabel,
            onClick = { showAudioOutPicker = true },
        )
        UvUSettingDivider()
        UvUPickerRow(
            title = "HDR 显示",
            valueLabel = hdrLabel,
            onClick = { showHdrPicker = true },
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = "预读缓冲大小",
            valueLabel = "${state.cacheSize} MiB",
            value = state.cacheSize.toFloat().coerceIn(16f, 256f),
            valueRange = 16f..256f,
            steps = 14,
            onValueChange = { v -> scope.launch { repository.update { it.copy(cacheSize = v.roundToInt()) } } },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUActionRow(
            title = "字幕轨自动选轨正则",
            subtitle = state.defaultSubtitleTrackPattern.ifBlank { "未设置" },
            trailingText = "编辑",
            onClick = { showSubRegexDialog = true },
        )
        UvUSettingDivider()
        UvUActionRow(
            title = "音轨自动选轨正则",
            subtitle = state.defaultAudioTrackPattern.ifBlank { "跟随文件默认" },
            trailingText = "编辑",
            onClick = { showAudioRegexDialog = true },
        )
    }

    if (showAudioPresetPicker) {
        val currentPresetId = AUDIO_TRACK_PRESETS.firstOrNull { it.pattern == state.defaultAudioTrackPattern }?.id ?: ""
        UvUOptionPickerSheetOrDialog(
            title = "优先音轨语言",
            options = AUDIO_TRACK_PRESETS.map { UvUPickerOption(it.id, it.label) },
            selectedValue = currentPresetId,
            onSelect = { id ->
                AUDIO_TRACK_PRESETS.firstOrNull { it.id == id }?.let { preset ->
                    scope.launch { repository.update { it.copy(defaultAudioTrackPattern = preset.pattern) } }
                }
            },
            onDismiss = { showAudioPresetPicker = false },
            isTv = isTv,
        )
    }

    if (showHwdecPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "硬件解码",
            options = PlaybackOptionDescriptors.hwdecOptions.map { UvUPickerOption(it.value, it.label) },
            selectedValue = state.hwdec,
            onSelect = { v -> scope.launch { repository.update { it.copy(hwdec = v) } } },
            onDismiss = { showHwdecPicker = false },
            isTv = isTv,
        )
    }

    if (showAudioOutPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "音频输出",
            options = PlaybackOptionDescriptors.audioOutputOptions.map { UvUPickerOption(it.value, it.label) },
            selectedValue = state.audioOutput,
            onSelect = { v -> scope.launch { repository.update { it.copy(audioOutput = v) } } },
            onDismiss = { showAudioOutPicker = false },
            isTv = isTv,
        )
    }

    if (showHdrPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "HDR 显示模式",
            options = PlaybackOptionDescriptors.hdrModeOptions.map { UvUPickerOption(it.value, it.label) },
            selectedValue = state.hdrMode,
            onSelect = { v -> scope.launch { repository.update { it.copy(hdrMode = v) } } },
            onDismiss = { showHdrPicker = false },
            isTv = isTv,
        )
    }

    if (showSubRegexDialog) {
        UvUTextEditDialog(
            title = "字幕轨自动选轨正则",
            initialValue = state.defaultSubtitleTrackPattern,
            label = "正则表达式",
            defaultValue = DEFAULT_SUBTITLE_TRACK_PATTERN,
            helperText = "按字幕轨语言代码或标题匹配首选内封字幕。",
            onSave = { v -> scope.launch { repository.update { it.copy(defaultSubtitleTrackPattern = v) } } },
            onDismiss = { showSubRegexDialog = false },
        )
    }

    if (showAudioRegexDialog) {
        UvUTextEditDialog(
            title = "音轨自动选轨正则",
            initialValue = state.defaultAudioTrackPattern,
            label = "正则表达式",
            defaultValue = DEFAULT_AUDIO_TRACK_PATTERN,
            helperText = "留空则遵循视频文件默认音轨。",
            onSave = { v -> scope.launch { repository.update { it.copy(defaultAudioTrackPattern = v) } } },
            onDismiss = { showAudioRegexDialog = false },
        )
    }
}

@Composable
private fun SubtitlePreviewStrip(
    scale: Float,
    borderSize: Float,
    bold: Boolean,
) {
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
        Text(
            text = "示例字幕 · UvU Player",
            color = Color.White,
            fontSize = previewFontSp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium.copy(
                shadow = if (borderSize > 0.1f) {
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

@Composable
private fun BrowseNetworkContent(
    state: SettingsState,
    repository: SettingsRepository,
    sourceProvidersWithSettings: List<MediaSourceProvider>,
    isTv: Boolean,
    showMessage: (String) -> Unit,
    fallbackFirstFocusRequester: FocusRequester? = null,
) {
    val scope = rememberCoroutineScope()
    var showTlsWarning by remember { mutableStateOf(false) }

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

    if (sourceProvidersWithSettings.isNotEmpty()) {
        UvUSettingDivider()
    }

    UvUSwitchRow(
        title = "允许个人 NAS 自签 HTTPS 证书",
        subtitle = "仅当私有 WebDAV / NAS 使用自签证书时开启；默认严格校验",
        checked = state.allowTlsInsecure,
        onCheckedChange = { v ->
            if (v) showTlsWarning = true
            else scope.launch { repository.update { it.copy(allowTlsInsecure = false) } }
        },
        modifier = if (fallbackFirstFocusRequester != null) {
            Modifier.focusRequester(fallbackFirstFocusRequester)
        } else {
            Modifier
        },
    )

    if (showTlsWarning) {
        AlertDialog(
            onDismissRequest = { showTlsWarning = false },
            title = { Text("安全警告") },
            text = { Text("跳过 HTTPS 证书校验后，网络通信可能暴露于中间人劫持风险。确认仅为个人受信任服务端开启吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showTlsWarning = false
                        scope.launch { repository.update { it.copy(allowTlsInsecure = true) } }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("确认开启") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showTlsWarning = false },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("取消") }
            },
        )
    }
}

@Composable
private fun StorageDiagnosticsAboutContent(
    state: SettingsState,
    repository: SettingsRepository,
    appLogger: AppLogger?,
    isTv: Boolean,
    onTotalSizeChanged: ((Long) -> Unit)? = null,
    firstFocusRequester: FocusRequester? = null,
    onOpenAbout: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var devExpanded by rememberSaveable { mutableStateOf(false) }

    StorageSectionSlot(
        appLogger = appLogger,
        onTotalSizeChanged = onTotalSizeChanged,
        firstActionFocusRequester = firstFocusRequester,
    )

    UvUAdvancedFoldout(
        title = "开发者与诊断",
        summary = "历史存储位置 · 性能浮层 · 诊断日志",
        expanded = devExpanded,
        onToggle = { devExpanded = !devExpanded },
    ) {
        DatabaseLocationPickerRow(isTv = isTv)
        UvUSettingDivider()
        UvUSwitchRow(
            title = "性能监测浮层",
            subtitle = "播放时左上角显示实时 FPS、帧间隔与内存",
            checked = state.perfMonitorOverlay,
            onCheckedChange = { v -> scope.launch { repository.update { it.copy(perfMonitorOverlay = v) } } },
        )
        UvUSettingDivider()
        LogSettingsSlot(repository = repository, isTv = isTv)
    }

    UvUSettingDivider()
    UvUActionRow(
        title = "关于 UvU-Player 与开源致谢",
        subtitle = "GPLv3 开源许可与第三方库声明",
        onClick = onOpenAbout,
    )
}
