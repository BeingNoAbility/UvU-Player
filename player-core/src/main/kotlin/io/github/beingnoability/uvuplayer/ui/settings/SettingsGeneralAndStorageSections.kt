package io.github.beingnoability.uvuplayer.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.platform.findActivity
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.domain.formatBrowserSearchDepthLabel
import io.github.beingnoability.uvuplayer.domain.snapBrowserSearchDepthLimit
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingGroupHeader
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GeneralAppearanceContent(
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

    AppearanceAndLanguageGroup(
        state = state,
        repository = repository,
        isTv = isTv,
        firstFocusRequester = firstFocusRequester,
    )

    val homeOptions = StartupHome.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val searchDepthOptions = remember(localContext) {
        ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS.map { depth ->
            UvUSegmentedOption(depth, formatBrowserSearchDepthLabel(localContext, depth))
        }
    }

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
                        runSuspendCatching {
                            PlaybackProgressWriter.default.flush()
                            PlaybackRecordRepositoryImpl.get(appContext).listAll().isNotEmpty() ||
                                FolderPlaybackPrefsRepositoryImpl.get(appContext).listAll().isNotEmpty()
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
        DisableHistoryConfirmDialog(
            onDismiss = { showDisableHistoryDialog = false },
            onKeepRecordsAndDisable = {
                showDisableHistoryDialog = false
                scope.launch {
                    repository.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
                }
            },
            onClearRecordsAndDisable = {
                showDisableHistoryDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runSuspendCatching {
                            PlaybackProgressWriter.default.runBarrier {
                                PlaybackRecordRepositoryImpl.get(appContext).deleteAll()
                            }
                            FolderPlaybackPrefsRepositoryImpl.get(appContext).deleteAll()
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

@Composable
private fun AppearanceAndLanguageGroup(
    state: SettingsState,
    repository: SettingsRepository,
    isTv: Boolean,
    firstFocusRequester: FocusRequester?,
) {
    val scope = rememberCoroutineScope()
    val localContext = LocalContext.current
    val appearance = state.appearance
    val themeOptions = ThemeMode.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }
    val languageOptions = AppLanguage.entries.map { UvUSegmentedOption(it, stringResource(it.labelRes)) }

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
}

@Composable
private fun DisableHistoryConfirmDialog(
    onDismiss: () -> Unit,
    onKeepRecordsAndDisable: () -> Unit,
    onClearRecordsAndDisable: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_settings_disable_history_dialog_title)) },
        text = { Text(stringResource(R.string.ui_settings_disable_history_dialog_message)) },
        confirmButton = {
            TextButton(onClick = onClearRecordsAndDisable, modifier = Modifier.tvFocusHighlight()) {
                Text(
                    stringResource(R.string.ui_settings_disable_history_clear_btn),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_cancel))
                }
                TextButton(onClick = onKeepRecordsAndDisable, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_settings_disable_history_keep_btn))
                }
            }
        },
    )
}

@Composable
internal fun BrowseNetworkContent(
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
internal fun StorageDiagnosticsAboutContent(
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
internal fun ExtensionSharedProxyRow(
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
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.ui_settings_ext_proxy_dialog_label)) },
                        placeholder = { Text(stringResource(R.string.ui_settings_ext_proxy_dialog_placeholder)) },
                        config = TvTextFieldConfig(isError = proxyInvalid),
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
