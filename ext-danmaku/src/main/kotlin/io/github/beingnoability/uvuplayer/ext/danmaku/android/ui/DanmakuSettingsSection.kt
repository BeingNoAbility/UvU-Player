package io.github.beingnoability.uvuplayer.ext.danmaku.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuExtensionSettingsStore
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuSourceRegistry
import io.github.beingnoability.uvuplayer.ext.danmaku.android.R
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import androidx.compose.ui.focus.focusRequester
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch

@Composable
internal fun DanmakuSettingsSection(
    settingsStore: DanmakuExtensionSettingsStore,
    sourceRegistry: DanmakuSourceRegistry,
    isTv: Boolean,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by settingsStore.state.collectAsStateWithLifecycle()
    val isChinese = (LocalConfiguration.current.locales[0]?.language ?: "").equals("zh", ignoreCase = true)
    val orderedSources = remember(settings.sourceOrder) { sourceRegistry.allSourcesOrdered(settings) }
    val enabledCount = orderedSources.count { it.sourceId !in settings.disabledSourceIds }

    var showKeywordsDialog by remember { mutableStateOf(false) }
    var showProxyDialog by remember { mutableStateOf(false) }
    var editingSource by remember { mutableStateOf<DanmakuSource?>(null) }
    var sourceConfigVersion by remember { mutableStateOf(0) }
    var cardExpanded by remember { mutableStateOf(false) }
    var styleExpanded by remember { mutableStateOf(false) }
    var sourcesExpanded by remember { mutableStateOf(false) }
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current

    val summary = when {
        !settings.featureEnabled -> stringResource(R.string.dm_settings_summary_disabled)
        settings.defaultShow -> stringResource(R.string.dm_settings_summary_on, enabledCount)
        else -> stringResource(R.string.dm_settings_summary_hidden, enabledCount)
    }

    UvUCollapsibleCard(
        title = stringResource(R.string.dm_ext_display_name),
        summary = summary,
        icon = Icons.Rounded.Tune,
        expanded = cardExpanded,
        onToggle = { cardExpanded = !cardExpanded },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    ) {
        UvUSwitchRow(
            title = stringResource(R.string.dm_settings_enable_title),
            subtitle = stringResource(R.string.dm_settings_enable_subtitle),
            checked = settings.featureEnabled,
            onCheckedChange = { enabled ->
                scope.launch { settingsStore.update { it.copy(featureEnabled = enabled) } }
            },
        )
        if (settings.featureEnabled) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            UvUSwitchRow(
                title = stringResource(R.string.dm_settings_default_show),
                checked = settings.defaultShow,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(defaultShow = v) } } },
            )
            if (!isTv) {
                UvUSwitchRow(
                    title = stringResource(R.string.dm_settings_auto_manual),
                    checked = settings.autoManualMatch,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(autoManualMatch = v) } } },
                )
            }
            UvUSwitchRow(
                title = stringResource(R.string.dm_settings_show_toast),
                checked = settings.showMatchToast,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(showMatchToast = v) } } },
            )

            // 外观与屏蔽折叠组
            UvUAdvancedFoldout(
                expanded = styleExpanded,
                onToggle = { styleExpanded = !styleExpanded },
                title = stringResource(R.string.dm_settings_style_title),
                summary = stringResource(R.string.dm_settings_style_summary),
            ) {
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_settings_default_opacity),
                    valueLabel = { "%.0f%%".format(it * 100) },
                    value = settings.opacity,
                    valueRange = 0.2f..1.0f,
                    onCommitValue = { v -> scope.launch { settingsStore.update { it.copy(opacity = v) } } },
                    isTv = isTv,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                UvUSwitchRow(
                    title = stringResource(R.string.dm_settings_merge_title),
                    subtitle = stringResource(R.string.dm_settings_merge_subtitle),
                    checked = settings.mergeDuplicates,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(mergeDuplicates = v) } } },
                )
                val effectiveBold = if (settings.boldExplicit) settings.bold else isTv
                UvUSwitchRow(
                    title = stringResource(R.string.dm_settings_bold_title),
                    subtitle = if (settings.boldExplicit) stringResource(R.string.dm_settings_bold_manual) else stringResource(R.string.dm_settings_bold_follow),
                    checked = effectiveBold,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(bold = v, boldExplicit = true) } } },
                )
                UvUActionRow(
                    title = stringResource(R.string.dm_settings_keywords_title),
                    subtitle = if (settings.blockedKeywords.isEmpty()) {
                        stringResource(R.string.dm_settings_keywords_empty)
                    } else {
                        settings.blockedKeywords.joinToString(", ")
                    },
                    trailingText = if (settings.blockedKeywords.isEmpty()) {
                        stringResource(R.string.dm_set)
                    } else {
                        stringResource(R.string.dm_settings_keywords_count, settings.blockedKeywords.size)
                    },
                    onClick = { showKeywordsDialog = true },
                )
                val noStroke = stringResource(R.string.dm_settings_stroke_none)
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_settings_stroke_title),
                    valueLabel = { if (it <= 0.1f) noStroke else "%.1f".format(it) },
                    value = settings.strokeWidth,
                    valueRange = 0f..5f,
                    onCommitValue = { v -> scope.launch { settingsStore.update { it.copy(strokeWidth = v) } } },
                    isTv = isTv,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                val autoLabel = stringResource(R.string.dm_auto)
                val maxLabel = stringResource(R.string.dm_settings_max_count, settings.maxOnScreen)
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_settings_max_title),
                    valueLabel = { if (it < 1f) autoLabel else maxLabel.replace(settings.maxOnScreen.toString(), it.toInt().toString()) },
                    value = settings.maxOnScreen.toFloat(),
                    valueRange = 0f..120f,
                    onCommitValue = { v -> scope.launch { settingsStore.update { it.copy(maxOnScreen = v.toInt()) } } },
                    isTv = isTv,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            // 弹幕源优先级与声明式 Schema 配置
            UvUAdvancedFoldout(
                expanded = sourcesExpanded,
                onToggle = { sourcesExpanded = !sourcesExpanded },
                title = stringResource(R.string.dm_settings_sources_title),
                summary = stringResource(R.string.dm_settings_sources_summary),
            ) {
                orderedSources.forEachIndexed { idx, source ->
                    val enabled = source.sourceId !in settings.disabledSourceIds
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val configured = remember(sourceConfigVersion, source.sourceId) { source.isConfigured }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = source.displayName.resolve(isChinese),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (configured) {
                                    stringResource(R.string.dm_settings_source_configured)
                                } else {
                                    stringResource(R.string.dm_settings_source_unconfigured)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (configured) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            )
                        }
                        if (orderedSources.size > 1) {
                            IconButton(
                                enabled = idx > 0,
                                onClick = {
                                    val ids = orderedSources.map { it.sourceId }.toMutableList()
                                    val tmp = ids[idx - 1]
                                    ids[idx - 1] = ids[idx]
                                    ids[idx] = tmp
                                    scope.launch { settingsStore.update { it.copy(sourceOrder = ids) } }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.dm_move_up))
                            }
                            IconButton(
                                enabled = idx < orderedSources.lastIndex,
                                onClick = {
                                    val ids = orderedSources.map { it.sourceId }.toMutableList()
                                    val tmp = ids[idx + 1]
                                    ids[idx + 1] = ids[idx]
                                    ids[idx] = tmp
                                    scope.launch { settingsStore.update { it.copy(sourceOrder = ids) } }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(Icons.Rounded.ArrowDownward, contentDescription = stringResource(R.string.dm_move_down))
                            }
                        }
                        if (!source.settingsSchema.isEmpty()) {
                            TextButton(
                                onClick = { editingSource = source },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.dm_edit))
                            }
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    settingsStore.update {
                                        val nextDisabled = if (checked) it.disabledSourceIds - source.sourceId else it.disabledSourceIds + source.sourceId
                                        it.copy(disabledSourceIds = nextDisabled)
                                    }
                                }
                            },
                            modifier = Modifier.tvFocusHighlight(),
                        )
                    }
                    if (idx < orderedSources.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                UvUActionRow(
                    title = stringResource(R.string.dm_settings_proxy_title),
                    subtitle = settings.normalizedProxyUrl() ?: stringResource(R.string.dm_settings_proxy_direct_subtitle),
                    trailingText = if (settings.normalizedProxyUrl() == null) {
                        stringResource(R.string.dm_settings_proxy_direct)
                    } else {
                        stringResource(R.string.dm_settings_proxy_enabled)
                    },
                    onClick = { showProxyDialog = true },
                )
            }
        }
    }

    if (showKeywordsDialog) {
        var text by remember { mutableStateOf(settings.blockedKeywords.joinToString(", ")) }
        AlertDialog(
            onDismissRequest = { showKeywordsDialog = false },
            title = { Text(stringResource(R.string.dm_settings_keywords_dialog_title)) },
            text = {
                TvFriendlyOutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.dm_settings_keywords_dialog_label)) },
                    placeholder = { Text(stringResource(R.string.dm_settings_keywords_dialog_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsed = text.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                        scope.launch {
                            settingsStore.update { it.copy(blockedKeywords = parsed) }
                            showMessage(
                                if (parsed.isEmpty()) context.localizedStringOrFallback(R.string.dm_settings_keywords_cleared, "Cleared blocked keywords")
                                else context.localizedStringOrFallback(R.string.dm_settings_keywords_saved, "Saved ${parsed.size} blocked keywords", parsed.size),
                            )
                        }
                        showKeywordsDialog = false
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.dm_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showKeywordsDialog = false }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.dm_cancel))
                }
            },
        )
    }

    if (showProxyDialog) {
        var input by remember { mutableStateOf(settings.networkProxyUrl) }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text(stringResource(R.string.dm_settings_proxy_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.dm_settings_proxy_dialog_desc), style = MaterialTheme.typography.bodySmall)
                    TvFriendlyOutlinedTextField(
                        value = input,
                        onValueChange = { input = it; err = null },
                        label = { Text(stringResource(R.string.dm_settings_proxy_dialog_label)) },
                        placeholder = { Text(stringResource(R.string.dm_settings_proxy_dialog_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalized = normalizePluginNetworkProxyUrl(input)
                        if (normalized == null) {
                            err = context.localizedStringOrFallback(R.string.dm_settings_proxy_invalid, "Invalid proxy URL")
                            return@TextButton
                        }
                        scope.launch {
                            settingsStore.update { it.copy(networkProxyUrl = normalized) }
                            showMessage(
                                if (normalized.isEmpty()) context.localizedStringOrFallback(R.string.dm_settings_proxy_cleared, "Proxy cleared")
                                else context.localizedStringOrFallback(R.string.dm_settings_proxy_saved, "Proxy enabled: $normalized", normalized),
                            )
                        }
                        showProxyDialog = false
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.dm_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.dm_cancel))
                }
            },
        )
    }

    editingSource?.let { src ->
        DeclarativeSourceSettingsDialog(
            source = src,
            sourceRegistry = sourceRegistry,
            isChinese = isChinese,
            onSaved = {
                sourceConfigVersion++
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.dm_settings_source_saved,
                        "Saved ${src.displayName.resolve(isChinese)} settings",
                        src.displayName.resolve(isChinese),
                    ),
                )
                editingSource = null
            },
            onDismiss = { editingSource = null },
        )
    }
}

@Composable
private fun DeclarativeSourceSettingsDialog(
    source: DanmakuSource,
    sourceRegistry: DanmakuSourceRegistry,
    isChinese: Boolean,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val values = remember(source.sourceId) { mutableStateMapOf<String, String>() }
    val secrets = remember(source.sourceId) { mutableStateMapOf<String, String>() }
    val revealedSecrets = remember(source.sourceId) { mutableStateMapOf<String, Boolean>() }
    var errors by remember(source.sourceId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loaded by remember(source.sourceId) { mutableStateOf(false) }

    LaunchedEffect(source.sourceId) {
        val (v, s) = sourceRegistry.loadSourceSettings(source.sourceId)
        values.clear()
        values.putAll(v)
        secrets.clear()
        secrets.putAll(s)
        loaded = true
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(source.displayName.resolve(isChinese)) },
        text = {
            if (!loaded) {
                Spacer(Modifier.size(24.dp))
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    source.settingsSchema.fields.forEach { field ->
                        when (field) {
                            is SourceSettingField.Toggle -> {
                                val checked = values[field.key]?.toBooleanStrictOrNull() ?: field.defaultValue
                                UvUSwitchRow(
                                    title = field.label.resolve(isChinese),
                                    subtitle = field.description?.resolve(isChinese),
                                    checked = checked,
                                    onCheckedChange = { values[field.key] = it.toString() },
                                    horizontalPadding = 0.dp,
                                )
                            }
                            is SourceSettingField.Text -> {
                                TvFriendlyOutlinedTextField(
                                    value = values[field.key] ?: field.defaultValue,
                                    onValueChange = { values[field.key] = it; errors = errors - field.key },
                                    label = { Text(field.label.resolve(isChinese)) },
                                    placeholder = field.placeholder?.let { { Text(it.resolve(isChinese)) } },
                                    singleLine = !field.multiline,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                field.description?.let { Text(it.resolve(isChinese), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                errors[field.key]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            }
                            is SourceSettingField.Secret -> {
                                val show = revealedSecrets[field.key] == true
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TvFriendlyOutlinedTextField(
                                        value = secrets[field.key].orEmpty(),
                                        onValueChange = { secrets[field.key] = it; errors = errors - field.key },
                                        label = { Text(field.label.resolve(isChinese)) },
                                        placeholder = field.placeholder?.let { { Text(it.resolve(isChinese)) } },
                                        singleLine = true,
                                        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { revealedSecrets[field.key] = !show }, modifier = Modifier.tvFocusHighlight()) {
                                        Text(if (show) stringResource(R.string.dm_secret_hide) else stringResource(R.string.dm_secret_show))
                                    }
                                }
                                errors[field.key]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            }
                            is SourceSettingField.HttpsEndpoint -> {
                                TvFriendlyOutlinedTextField(
                                    value = values[field.key] ?: field.defaultUrl,
                                    onValueChange = { values[field.key] = it; errors = errors - field.key },
                                    label = { Text(field.label.resolve(isChinese)) },
                                    placeholder = field.placeholder?.let { { Text(it.resolve(isChinese)) } },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                field.description?.let { Text(it.resolve(isChinese), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                errors[field.key]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                                val toggleKey = field.allowSelfSignedToggleKey
                                if (!toggleKey.isNullOrBlank()) {
                                    val checked = values[toggleKey]?.toBooleanStrictOrNull() ?: field.allowSelfSignedDefault
                                    UvUSwitchRow(
                                        title = field.allowSelfSignedLabel?.resolve(isChinese) ?: toggleKey,
                                        checked = checked,
                                        onCheckedChange = { values[toggleKey] = it.toString() },
                                        horizontalPadding = 0.dp,
                                    )
                                }
                            }
                            is SourceSettingField.SingleChoice -> {
                                val selected = values[field.key] ?: field.defaultValue
                                Text(field.label.resolve(isChinese), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                field.description?.let { Text(it.resolve(isChinese), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    field.options.forEach { opt ->
                                        FilterChip(
                                            selected = selected == opt.value,
                                            onClick = { values[field.key] = opt.value },
                                            label = { Text(opt.label.resolve(isChinese)) },
                                            modifier = Modifier.tvFocusHighlight(),
                                        )
                                    }
                                }
                            }
                            is SourceSettingField.ReorderableSet -> {
                                val currentOrder = (values[field.key] ?: field.defaultOrder.joinToString(","))
                                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { field.defaultOrder }
                                val optionLabels = field.options.associate { it.value to it.label.resolve(isChinese) }
                                Text(field.label.resolve(isChinese), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                currentOrder.forEachIndexed { idx, item ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("${idx + 1}. ${optionLabels[item] ?: item}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        IconButton(
                                            enabled = idx > 0,
                                            onClick = {
                                                val next = currentOrder.toMutableList()
                                                val t = next[idx - 1]; next[idx - 1] = next[idx]; next[idx] = t
                                                values[field.key] = next.joinToString(",")
                                            },
                                            modifier = Modifier.tvFocusHighlight(),
                                        ) { Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.dm_move_up)) }
                                        IconButton(
                                            enabled = idx < currentOrder.lastIndex,
                                            onClick = {
                                                val next = currentOrder.toMutableList()
                                                val t = next[idx + 1]; next[idx + 1] = next[idx]; next[idx] = t
                                                values[field.key] = next.joinToString(",")
                                            },
                                            modifier = Modifier.tvFocusHighlight(),
                                        ) { Icon(Icons.Rounded.ArrowDownward, contentDescription = stringResource(R.string.dm_move_down)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val vMap = values.toMap()
                    val sMap = secrets.toMap()
                    val validation = source.validateSettings(vMap, sMap)
                    if (validation.isNotEmpty()) {
                        errors = validation.associate { it.fieldKey to it.message.resolve(isChinese) }
                        return@TextButton
                    }
                    scope.launch {
                        sourceRegistry.saveSourceSettings(source.sourceId, vMap, sMap)
                        onSaved()
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.dm_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.dm_cancel))
            }
        },
    )
}
