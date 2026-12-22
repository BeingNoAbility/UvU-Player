package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.parseHttpsBaseUrl
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.danmaku.source.parseDanmakuMatchOrder
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.github.beingnoability.uvuplayer.plugin.AnimePluginSettings
import io.github.beingnoability.uvuplayer.plugin.AnimePluginSettingsStore
import io.github.beingnoability.uvuplayer.plugin.BangumiPluginSourceSettings
import io.github.beingnoability.uvuplayer.plugin.anime.R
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
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.coroutines.launch

private const val DEFAULT_TMDB_REGEX = "tmdb(id)?[=-](\\d+)"
private const val MAX_HTTPS_BASE_URL_LENGTH = 512

@Composable
internal fun AnimePluginSettingsSection(
    settingsStore: AnimePluginSettingsStore,
    isTv: Boolean = false,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val state by settingsStore.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current

    var cardExpanded by rememberSaveable { mutableStateOf(false) }
    var danmakuStyleExpanded by rememberSaveable { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showDandanDialog by remember { mutableStateOf(false) }
    var showTmdbDialog by remember { mutableStateOf(false) }
    var showBangumiPicker by remember { mutableStateOf(false) }
    var showCustomBangumiDialog by remember { mutableStateOf(false) }
    var showNetworkProxyDialog by remember { mutableStateOf(false) }
    var showBlockedKeywordsDialog by remember { mutableStateOf(false) }

    val summaryText = if (!state.anyFeatureEnabled) {
        stringResource(R.string.anime_settings_summary_disabled)
    } else {
        val dmPart = when {
            !state.danmakuFeatureEnabled -> stringResource(R.string.anime_settings_summary_dm_off)
            state.danmakuEnabled -> stringResource(R.string.anime_settings_summary_dm_on)
            else -> stringResource(R.string.anime_settings_summary_dm_hidden)
        }
        val bgmPart = when {
            !state.bangumiCommentsFeatureEnabled -> stringResource(R.string.anime_settings_summary_bgm_off)
            !isTv && state.portraitCommentsDefaultExpanded -> stringResource(R.string.anime_settings_summary_bgm_portrait_expanded)
            !isTv -> stringResource(R.string.anime_settings_summary_bgm_portrait_collapsed)
            else -> stringResource(R.string.anime_settings_summary_bgm_enabled)
        }
        "$dmPart · $bgmPart"
    }

    val bodyContent: @Composable () -> Unit = {
        UvUSettingGroupHeader(
            title = stringResource(R.string.anime_settings_group_features),
            showTopDivider = false,
        )
        UvUSwitchRow(
            title = stringResource(R.string.anime_settings_enable_danmaku_title),
            subtitle = stringResource(R.string.anime_settings_enable_danmaku_subtitle),
            checked = state.danmakuFeatureEnabled,
            onCheckedChange = { checked ->
                scope.launch { settingsStore.update { it.copy(danmakuFeatureEnabled = checked) } }
            },
            modifier = if (isTv && firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
        )
        UvUSettingDivider()
        UvUSwitchRow(
            title = stringResource(R.string.anime_settings_enable_bangumi_title),
            subtitle = stringResource(R.string.anime_settings_enable_bangumi_subtitle),
            checked = state.bangumiCommentsFeatureEnabled,
            onCheckedChange = { checked ->
                scope.launch { settingsStore.update { it.copy(bangumiCommentsFeatureEnabled = checked) } }
            },
        )

        if (state.danmakuFeatureEnabled) {
            UvUSettingGroupHeader(title = stringResource(R.string.anime_settings_group_danmaku))
            UvUSwitchRow(
                title = stringResource(R.string.anime_settings_default_show_danmaku),
                checked = state.danmakuEnabled,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuEnabled = v) } } },
            )
            UvUSettingDivider()
            UvUSwitchRow(
                title = stringResource(R.string.anime_settings_auto_manual_match),
                checked = state.danmakuAutoManualMatch,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuAutoManualMatch = v) } } },
            )
            UvUSettingDivider()
            UvUSwitchRow(
                title = stringResource(R.string.anime_settings_show_match_toast),
                checked = state.danmakuShowMatchToast,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuShowMatchToast = v) } } },
            )
            UvUAdvancedFoldout(
                title = stringResource(R.string.anime_settings_danmaku_style_title),
                summary = stringResource(R.string.anime_settings_danmaku_style_summary),
                expanded = danmakuStyleExpanded,
                onToggle = { danmakuStyleExpanded = !danmakuStyleExpanded },
            ) {
                UvUAdaptiveSliderRow(
                    title = stringResource(R.string.anime_settings_default_opacity),
                    valueLabel = "%.0f%%".format(state.danmakuOpacity * 100),
                    value = state.danmakuOpacity,
                    valueRange = 0.2f..1f,
                    onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuOpacity = v) } } },
                    isTv = isTv,
                )
                UvUSettingDivider()
                UvUSwitchRow(
                    title = stringResource(R.string.anime_settings_merge_duplicates_title),
                    subtitle = stringResource(R.string.anime_settings_merge_duplicates_subtitle),
                    checked = state.danmakuMergeDuplicates,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuMergeDuplicates = v) } } },
                )
                UvUSettingDivider()
                val effectiveBold = state.danmakuBold ?: isTv
                UvUSwitchRow(
                    title = stringResource(R.string.anime_settings_bold_title),
                    subtitle = if (state.danmakuBold == null) {
                        stringResource(R.string.anime_settings_bold_follow_device)
                    } else {
                        stringResource(R.string.anime_settings_bold_manual)
                    },
                    checked = effectiveBold,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuBold = v) } } },
                )
                UvUSettingDivider()
                UvUActionRow(
                    title = stringResource(R.string.anime_settings_blocked_keywords_title),
                    subtitle = if (state.danmakuBlockedKeywords.isEmpty()) {
                        stringResource(R.string.anime_settings_blocked_keywords_empty)
                    } else {
                        state.danmakuBlockedKeywords.joinToString(" · ")
                    },
                    trailingText = if (state.danmakuBlockedKeywords.isEmpty()) {
                        stringResource(R.string.anime_settings_set_action)
                    } else {
                        stringResource(R.string.anime_settings_blocked_keywords_count, state.danmakuBlockedKeywords.size)
                    },
                    onClick = { showBlockedKeywordsDialog = true },
                )
                UvUSettingDivider()
                UvUAdaptiveSliderRow(
                    title = stringResource(R.string.anime_settings_stroke_width_title),
                    valueLabel = if (state.danmakuStrokeWidth <= 0f) {
                        stringResource(R.string.anime_settings_stroke_none)
                    } else {
                        "%.1fpx".format(state.danmakuStrokeWidth)
                    },
                    value = state.danmakuStrokeWidth,
                    valueRange = 0f..6f,
                    onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuStrokeWidth = v) } } },
                    isTv = isTv,
                )
                UvUSettingDivider()
                UvUAdaptiveSliderRow(
                    title = stringResource(R.string.anime_settings_max_on_screen_title),
                    valueLabel = if (state.danmakuMaxOnScreen <= 0) {
                        stringResource(R.string.anime_auto)
                    } else {
                        stringResource(R.string.anime_settings_max_on_screen_count, state.danmakuMaxOnScreen)
                    },
                    value = state.danmakuMaxOnScreen.toFloat().coerceIn(0f, 300f),
                    valueRange = 0f..300f,
                    onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuMaxOnScreen = v.toInt()) } } },
                    isTv = isTv,
                )
            }
        }

        if (state.bangumiCommentsFeatureEnabled && !isTv) {
            UvUSettingGroupHeader(title = stringResource(R.string.anime_settings_group_comments))
            UvUSwitchRow(
                title = stringResource(R.string.anime_settings_portrait_comments_expanded_title),
                subtitle = stringResource(R.string.anime_settings_portrait_comments_expanded_subtitle),
                checked = state.portraitCommentsDefaultExpanded,
                onCheckedChange = { v ->
                    scope.launch { settingsStore.update { it.copy(portraitCommentsDefaultExpanded = v) } }
                },
            )
        }

        if (state.anyFeatureEnabled) {
            UvUAdvancedFoldout(
                title = stringResource(R.string.anime_settings_advanced_title),
                summary = stringResource(R.string.anime_settings_advanced_summary),
                expanded = advancedExpanded,
                onToggle = { advancedExpanded = !advancedExpanded },
            ) {
                if (state.danmakuFeatureEnabled) {
                    UvUSwitchRow(
                        title = stringResource(R.string.anime_settings_dandan_proxy_title),
                        subtitle = stringResource(R.string.anime_settings_dandan_proxy_subtitle),
                        checked = state.dandanplayUseProxy,
                        onCheckedChange = { checked ->
                            scope.launch { settingsStore.update { it.copy(dandanplayUseProxy = checked) } }
                        },
                    )
                    UvUSettingDivider()
                    UvUActionRow(
                        title = stringResource(R.string.anime_settings_dandan_account_title),
                        subtitle = when {
                            state.dandanplayUseProxy -> stringResource(R.string.anime_settings_dandan_account_using_proxy)
                            state.dandanplayAppId.isBlank() -> stringResource(R.string.anime_settings_dandan_account_empty)
                            else -> stringResource(R.string.anime_dandan_appid_summary, state.dandanplayAppId)
                        },
                        trailingText = when {
                            state.dandanplayUseProxy -> stringResource(R.string.anime_settings_dandan_status_proxy)
                            state.dandanplayAppId.isBlank() -> stringResource(R.string.anime_settings_dandan_status_unconfigured)
                            else -> stringResource(R.string.anime_settings_dandan_status_configured)
                        },
                        onClick = { showDandanDialog = true },
                    )
                    UvUSettingDivider()
                    Text(
                        text = stringResource(R.string.anime_settings_match_priority_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    DanmakuMatchOrderList(
                        current = parseDanmakuMatchOrder(state.danmakuMatchPriority),
                        onChange = { next ->
                            scope.launch {
                                settingsStore.update { it.copy(danmakuMatchPriority = next.map { m -> m.name }) }
                            }
                        },
                        isTv = isTv,
                    )
                    UvUSettingDivider()
                    UvUActionRow(
                        title = stringResource(R.string.anime_settings_tmdb_regex_title),
                        subtitle = state.tmdbIdMatchPattern,
                        trailingText = stringResource(R.string.anime_edit),
                        onClick = { showTmdbDialog = true },
                    )
                }
                if (state.bangumiCommentsFeatureEnabled) {
                    if (state.danmakuFeatureEnabled) {
                        UvUSettingDivider()
                    }
                    val bangumiLabel = when (state.bangumiDataSource.preset) {
                        BangumiSourcePreset.GATEWAY -> stringResource(R.string.anime_bangumi_source_gateway)
                        BangumiSourcePreset.OFFICIAL -> stringResource(R.string.anime_bangumi_source_official)
                        BangumiSourcePreset.CUSTOM -> stringResource(R.string.anime_bangumi_source_custom)
                    }
                    val bangumiSubtitle = when (state.bangumiDataSource.preset) {
                        BangumiSourcePreset.GATEWAY -> stringResource(R.string.anime_bangumi_source_gateway_subtitle)
                        BangumiSourcePreset.OFFICIAL -> OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl
                        BangumiSourcePreset.CUSTOM -> state.bangumiDataSource.customApiBaseUrl
                    }
                    UvUPickerRow(
                        title = stringResource(R.string.anime_settings_bangumi_source_title),
                        subtitle = bangumiSubtitle,
                        valueLabel = bangumiLabel,
                        onClick = { showBangumiPicker = true },
                    )
                    if (state.bangumiDataSource.preset == BangumiSourcePreset.CUSTOM) {
                        UvUSettingDivider()
                        UvUActionRow(
                            title = stringResource(R.string.anime_settings_bangumi_custom_edit_title),
                            trailingText = stringResource(R.string.anime_modify),
                            onClick = { showCustomBangumiDialog = true },
                        )
                    }
                }
                UvUSettingDivider()
                UvUActionRow(
                    title = stringResource(R.string.anime_settings_proxy_title),
                    subtitle = state.networkProxyUrl.ifBlank {
                        stringResource(R.string.anime_settings_proxy_direct_subtitle)
                    },
                    trailingText = if (state.networkProxyUrl.isBlank()) {
                        stringResource(R.string.anime_settings_proxy_status_direct)
                    } else {
                        stringResource(R.string.anime_settings_proxy_status_enabled)
                    },
                    onClick = { showNetworkProxyDialog = true },
                )
            }
        }
    }

    if (isTv) {
        UvUSettingCard {
            bodyContent()
        }
    } else {
        UvUCollapsibleCard(
            title = stringResource(R.string.anime_extension_short_display_name),
            summary = summaryText,
            icon = Icons.Rounded.Extension,
            expanded = cardExpanded,
            onToggle = { cardExpanded = !cardExpanded },
            headerTrailing = {
                Switch(
                    checked = state.anyFeatureEnabled,
                    onCheckedChange = { checked ->
                        scope.launch {
                            settingsStore.update {
                                it.copy(
                                    danmakuFeatureEnabled = checked,
                                    bangumiCommentsFeatureEnabled = checked,
                                )
                            }
                        }
                    },
                )
            },
        ) {
            bodyContent()
        }
    }

    if (showDandanDialog) {
        DandanplayCredentialsDialog(
            initialUseProxy = state.dandanplayUseProxy,
            initialAppId = state.dandanplayAppId,
            initialAppSecret = state.dandanplayAppSecret,
            initialBaseUrl = state.dandanplayBaseUrl,
            initialAllowInsecureTls = state.dandanplayAllowInsecureTls,
            onSave = { useProxy, appId, appSecret, baseUrl, allowInsecureTls ->
                scope.launch {
                    settingsStore.update {
                        it.copy(
                            dandanplayUseProxy = useProxy,
                            dandanplayAppId = appId,
                            dandanplayAppSecret = appSecret,
                            dandanplayBaseUrl = baseUrl,
                            dandanplayAllowInsecureTls = allowInsecureTls,
                        )
                    }
                    showMessage(
                        context.localizedStringOrFallback(
                            R.string.anime_msg_dandan_saved,
                            "Saved Dandanplay credentials and API settings",
                        ),
                    )
                }
                showDandanDialog = false
            },
            onDismiss = { showDandanDialog = false },
        )
    }

    if (showTmdbDialog) {
        UvUTextEditDialog(
            title = stringResource(R.string.anime_settings_tmdb_regex_title),
            initialValue = state.tmdbIdMatchPattern,
            label = stringResource(R.string.anime_settings_tmdb_regex_label),
            placeholder = DEFAULT_TMDB_REGEX,
            helperText = stringResource(R.string.anime_settings_tmdb_regex_helper),
            defaultValue = DEFAULT_TMDB_REGEX,
            onSave = { pattern ->
                scope.launch {
                    settingsStore.update { it.copy(tmdbIdMatchPattern = pattern.ifBlank { DEFAULT_TMDB_REGEX }) }
                    showMessage(
                        context.localizedStringOrFallback(
                            R.string.anime_msg_tmdb_regex_updated,
                            "Updated TMDB path regex",
                        ),
                    )
                }
            },
            onDismiss = { showTmdbDialog = false },
        )
    }

    if (showBangumiPicker) {
        UvUOptionPickerSheetOrDialog(
            title = stringResource(R.string.anime_settings_bangumi_source_title),
            options = listOf(
                UvUPickerOption(
                    value = BangumiSourcePreset.GATEWAY,
                    label = stringResource(R.string.anime_bangumi_picker_gateway_label),
                    subtitle = stringResource(R.string.anime_bangumi_picker_gateway_subtitle),
                ),
                UvUPickerOption(
                    value = BangumiSourcePreset.OFFICIAL,
                    label = stringResource(R.string.anime_bangumi_picker_official_label),
                    subtitle = stringResource(
                        R.string.anime_bangumi_picker_official_subtitle,
                        OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl,
                    ),
                ),
                UvUPickerOption(
                    value = BangumiSourcePreset.CUSTOM,
                    label = stringResource(R.string.anime_bangumi_picker_custom_label),
                    subtitle = state.bangumiDataSource.customApiBaseUrl.ifBlank {
                        stringResource(R.string.anime_bangumi_picker_custom_subtitle)
                    },
                ),
            ),
            selectedValue = state.bangumiDataSource.preset,
            onSelect = { preset ->
                when (preset) {
                    BangumiSourcePreset.GATEWAY, BangumiSourcePreset.OFFICIAL -> {
                        scope.launch {
                            settingsStore.update {
                                it.copy(bangumiDataSource = it.bangumiDataSource.copy(preset = preset))
                            }
                        }
                    }
                    BangumiSourcePreset.CUSTOM -> {
                        showCustomBangumiDialog = true
                    }
                }
            },
            onDismiss = { showBangumiPicker = false },
            isTv = isTv,
        )
    }

    if (showNetworkProxyDialog) {
        PluginNetworkProxyDialog(
            initialProxyUrl = state.networkProxyUrl,
            onSave = { normalizedProxy ->
                showNetworkProxyDialog = false
                scope.launch {
                    settingsStore.update { it.copy(networkProxyUrl = normalizedProxy) }
                    showMessage(
                        if (normalizedProxy.isEmpty()) {
                            context.localizedStringOrFallback(
                                R.string.anime_msg_proxy_cleared,
                                "Plugin proxy cleared; restored direct connection",
                            )
                        } else {
                            context.localizedStringOrFallback(
                                R.string.anime_msg_proxy_enabled,
                                "Plugin proxy enabled: $normalizedProxy",
                                normalizedProxy,
                            )
                        },
                    )
                }
            },
            onDismiss = { showNetworkProxyDialog = false },
        )
    }

    if (showCustomBangumiDialog) {
        CustomBangumiEndpointDialog(
            initial = state.bangumiDataSource,
            onConfirm = { updated ->
                showCustomBangumiDialog = false
                scope.launch {
                    settingsStore.update { it.copy(bangumiDataSource = updated) }
                    showMessage(
                        context.localizedStringOrFallback(
                            R.string.anime_msg_custom_bangumi_enabled,
                            "Custom Bangumi mirror enabled",
                        ),
                    )
                }
            },
            onDismiss = { showCustomBangumiDialog = false },
        )
    }

    if (showBlockedKeywordsDialog) {
        UvUTextEditDialog(
            title = stringResource(R.string.anime_settings_blocked_keywords_dialog_title),
            initialValue = state.danmakuBlockedKeywords.joinToString(", "),
            label = stringResource(R.string.anime_settings_blocked_keywords_dialog_label),
            placeholder = stringResource(R.string.anime_settings_blocked_keywords_dialog_placeholder),
            helperText = stringResource(R.string.anime_settings_blocked_keywords_dialog_helper),
            defaultValue = "",
            onSave = { raw ->
                val parsed = raw.split(',', '，', '\n', ';', '；')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(64)
                scope.launch {
                    settingsStore.update { it.copy(danmakuBlockedKeywords = parsed) }
                    showMessage(
                        if (parsed.isEmpty()) {
                            context.localizedStringOrFallback(
                                R.string.anime_msg_blocked_keywords_cleared,
                                "Cleared blocked danmaku keywords",
                            )
                        } else {
                            context.localizedStringOrFallback(
                                R.string.anime_msg_blocked_keywords_saved,
                                "Saved ${parsed.size} blocked keywords",
                                parsed.size,
                            )
                        },
                    )
                }
            },
            onDismiss = { showBlockedKeywordsDialog = false },
        )
    }
}

@Composable
private fun PluginNetworkProxyDialog(
    initialProxyUrl: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var raw by remember(initialProxyUrl) { mutableStateOf(initialProxyUrl) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.anime_settings_proxy_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.anime_proxy_dialog_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TvFriendlyOutlinedTextField(
                    value = raw,
                    onValueChange = {
                        raw = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.anime_proxy_dialog_label)) },
                    placeholder = { Text(stringResource(R.string.anime_proxy_dialog_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val normalized = normalizePluginNetworkProxyUrl(raw)
                    if (normalized == null) {
                        error = context.localizedStringOrFallback(
                            R.string.anime_proxy_dialog_invalid,
                            "Invalid format: only credential-free http://host:port or socks5://host:port is supported",
                        )
                    } else {
                        onSave(normalized)
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text(stringResource(R.string.anime_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.anime_cancel))
            }
        },
    )
}

@Composable
internal fun DandanplayCredentialsDialog(
    initialUseProxy: Boolean = false,
    initialAppId: String,
    initialAppSecret: String,
    initialBaseUrl: String,
    initialAllowInsecureTls: Boolean,
    onSave: (useProxy: Boolean, appId: String, appSecret: String, baseUrl: String, allowInsecureTls: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var useProxy by remember(initialUseProxy) { mutableStateOf(initialUseProxy) }
    var appId by remember(initialAppId) { mutableStateOf(initialAppId) }
    var appSecret by remember(initialAppSecret) { mutableStateOf(initialAppSecret) }
    var secretVisible by remember { mutableStateOf(false) }
    var baseUrl by remember(initialBaseUrl) { mutableStateOf(initialBaseUrl) }
    var allowInsecureTls by remember(initialAllowInsecureTls) { mutableStateOf(initialAllowInsecureTls) }
    var error by remember { mutableStateOf<String?>(null) }

    val isCustomHttpsEndpoint = remember(baseUrl) {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return@remember false
        val parsed = parseHttpsBaseUrl(trimmed)
        parsed.isValid && parsed.normalizedUrl != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.anime_dandan_dialog_title)) },
        text = {
            val focusManager = LocalFocusManager.current
            val moveNext = {
                focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
            }
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.anime_dandan_dialog_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .tvFocusHighlight()
                        .toggleable(
                            value = useProxy,
                            role = Role.Switch,
                            onValueChange = { useProxy = it },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.anime_dandan_dialog_use_proxy),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = useProxy, onCheckedChange = null)
                }
                TvFriendlyOutlinedTextField(
                    value = appId,
                    onValueChange = { appId = it },
                    label = { Text(stringResource(R.string.anime_dandan_appid_label)) },
                    placeholder = { Text(stringResource(R.string.anime_dandan_dialog_appid_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = appSecret,
                    onValueChange = { appSecret = it },
                    label = { Text(stringResource(R.string.anime_dandan_secret_label)) },
                    placeholder = { Text(stringResource(R.string.anime_dandan_dialog_secret_placeholder)) },
                    singleLine = true,
                    visualTransformation = if (secretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(
                            onClick = { secretVisible = !secretVisible },
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = if (secretVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (secretVisible) {
                                    stringResource(R.string.anime_dandan_dialog_hide_secret)
                                } else {
                                    stringResource(R.string.anime_dandan_dialog_show_secret)
                                },
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = baseUrl,
                    onValueChange = {
                        baseUrl = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.anime_dandan_dialog_base_url_label)) },
                    placeholder = { Text(AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isCustomHttpsEndpoint) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusGroup()
                            .tvFocusHighlight()
                            .toggleable(
                                value = allowInsecureTls,
                                role = Role.Switch,
                                onValueChange = { allowInsecureTls = it },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.anime_allow_self_signed_tls),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = allowInsecureTls, onCheckedChange = null)
                    }
                    Text(
                        stringResource(R.string.anime_dandan_dialog_tls_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmedUrl = baseUrl.trim()
                    val resolvedUrl = if (trimmedUrl.isEmpty()) {
                        AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
                    } else {
                        val validation = parseHttpsBaseUrl(trimmedUrl)
                        if (!validation.isValid) {
                            val reason = localizedHttpsBaseUrlError(context, trimmedUrl)
                                ?: context.localizedStringOrFallback(R.string.anime_url_error_must_https, "Must use https://")
                            error = context.localizedStringOrFallback(
                                R.string.anime_dandan_dialog_invalid_url,
                                "Invalid API URL: $reason",
                                reason,
                            )
                            return@TextButton
                        }
                        validation.normalizedUrl!!
                    }
                    val effectiveAllowInsecure =
                        allowInsecureTls && resolvedUrl != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
                    onSave(useProxy, appId.trim(), appSecret.trim(), resolvedUrl, effectiveAllowInsecure)
                },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.anime_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.anime_cancel))
            }
        },
    )
}

@Composable
private fun CustomBangumiEndpointDialog(
    initial: BangumiPluginSourceSettings,
    onConfirm: (BangumiPluginSourceSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var site by remember { mutableStateOf(initial.customSiteBaseUrl) }
    var api by remember { mutableStateOf(initial.customApiBaseUrl) }
    var nextApi by remember { mutableStateOf(initial.customNextApiBaseUrl) }
    var image by remember { mutableStateOf(initial.customImageBaseUrl) }
    var allowInsecureTls by remember(initial) { mutableStateOf(initial.allowInsecureTls) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.anime_custom_bangumi_dialog_title)) },
        text = {
            val focusManager = LocalFocusManager.current
            val moveNext = {
                focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
            }
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvFriendlyOutlinedTextField(
                    value = site,
                    onValueChange = { site = it },
                    label = { Text(stringResource(R.string.anime_custom_bangumi_site_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = api,
                    onValueChange = { api = it },
                    label = { Text(stringResource(R.string.anime_custom_bangumi_api_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = nextApi,
                    onValueChange = { nextApi = it },
                    label = { Text(stringResource(R.string.anime_custom_bangumi_next_api_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = image,
                    onValueChange = { image = it },
                    label = { Text(stringResource(R.string.anime_custom_bangumi_image_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .tvFocusHighlight()
                        .toggleable(
                            value = allowInsecureTls,
                            role = Role.Switch,
                            onValueChange = { allowInsecureTls = it },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.anime_allow_self_signed_tls),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = allowInsecureTls, onCheckedChange = null)
                }
                Text(
                    stringResource(R.string.anime_custom_bangumi_disclaimer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.anime_cancel))
                }
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = {
                        val validation = listOf(
                            context.localizedStringOrFallback(R.string.anime_custom_bangumi_site_label, "Site URL") to site,
                            context.localizedStringOrFallback(R.string.anime_custom_bangumi_api_label, "v0 API URL") to api,
                            context.localizedStringOrFallback(R.string.anime_custom_bangumi_next_api_label, "Next API URL") to nextApi,
                            context.localizedStringOrFallback(R.string.anime_custom_bangumi_image_label, "Image URL") to image,
                        ).firstNotNullOfOrNull { (label, value) ->
                            localizedHttpsBaseUrlError(context, value)?.let { reason ->
                                context.localizedStringOrFallback(
                                    R.string.anime_custom_bangumi_field_error,
                                    "$label: $reason",
                                    label,
                                    reason,
                                )
                            }
                        }
                        if (validation != null) {
                            error = validation
                        } else {
                            val provisional = initial.copy(
                                preset = BangumiSourcePreset.CUSTOM,
                                customSiteBaseUrl = site.trim().trimEnd('/'),
                                customApiBaseUrl = api.trim().trimEnd('/'),
                                customNextApiBaseUrl = nextApi.trim().trimEnd('/'),
                                customImageBaseUrl = image.trim().trimEnd('/'),
                                allowInsecureTls = allowInsecureTls,
                            )
                            onConfirm(
                                provisional.copy(
                                    thirdPartyDisclaimerAcceptedFor = provisional.customIdentity(),
                                ),
                            )
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text(stringResource(R.string.anime_confirm_and_enable))
                }
            }
        },
    )
}

private fun localizedHttpsBaseUrlError(context: Context, value: String): String? {
    if (parseHttpsBaseUrl(value).isValid) return null
    val trimmed = value.trim()
    if (trimmed.isEmpty()) {
        return context.localizedStringOrFallback(R.string.anime_url_error_empty, "Cannot be empty")
    }
    if (trimmed.length > MAX_HTTPS_BASE_URL_LENGTH) {
        return context.localizedStringOrFallback(
            R.string.anime_url_error_too_long,
            "Cannot exceed $MAX_HTTPS_BASE_URL_LENGTH characters",
            MAX_HTTPS_BASE_URL_LENGTH,
        )
    }
    val parsed = runCatching { Url(trimmed) }.getOrNull()
        ?: return context.localizedStringOrFallback(R.string.anime_url_error_invalid_format, "Invalid URL format")
    if (parsed.protocolOrNull != URLProtocol.HTTPS) {
        return context.localizedStringOrFallback(R.string.anime_url_error_must_https, "Must use https://")
    }
    if (parsed.host.isBlank()) {
        return context.localizedStringOrFallback(R.string.anime_url_error_missing_host, "Missing hostname")
    }
    if (parsed.user != null || parsed.password != null) {
        return context.localizedStringOrFallback(
            R.string.anime_url_error_no_credentials,
            "Cannot contain user:password@",
        )
    }
    if (parsed.encodedQuery.isNotEmpty() || parsed.trailingQuery || '#' in trimmed) {
        return context.localizedStringOrFallback(
            R.string.anime_url_error_no_query_fragment,
            "Cannot contain query parameters or fragments",
        )
    }
    return context.localizedStringOrFallback(R.string.anime_url_error_invalid_format, "Invalid URL format")
}
