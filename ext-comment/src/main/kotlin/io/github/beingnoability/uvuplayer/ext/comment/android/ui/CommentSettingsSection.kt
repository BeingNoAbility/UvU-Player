package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Forum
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
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentExtensionSettingsStore
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentSourceRegistry
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import androidx.compose.ui.focus.focusRequester
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch

@Composable
internal fun CommentSettingsSection(
    settingsStore: CommentExtensionSettingsStore,
    sourceRegistry: CommentSourceRegistry,
    isTv: Boolean,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by settingsStore.state.collectAsStateWithLifecycle()
    val isChinese = (LocalConfiguration.current.locales[0]?.language ?: "").equals("zh", ignoreCase = true)
    val allSources = remember { sourceRegistry.allSourcesOrdered() }
    val defaultSource = remember(settings) { sourceRegistry.resolveDefaultSource(settings) }
    val enabledCount = allSources.count { it.sourceId !in settings.disabledSourceIds }

    var showProxyDialog by remember { mutableStateOf(false) }
    var editingSource by remember { mutableStateOf<CommentSource?>(null) }
    var cardExpanded by remember { mutableStateOf(false) }
    var sourcesExpanded by remember { mutableStateOf(false) }
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current

    val summary = when {
        !settings.featureEnabled -> stringResource(R.string.cm_settings_summary_disabled)
        isTv -> stringResource(R.string.cm_settings_summary_tv, enabledCount)
        settings.portraitCommentsDefaultExpanded -> stringResource(R.string.cm_settings_summary_expanded, enabledCount)
        else -> stringResource(R.string.cm_settings_summary_collapsed, enabledCount)
    }

    UvUCollapsibleCard(
        title = stringResource(R.string.cm_ext_display_name),
        summary = summary,
        icon = Icons.Rounded.Forum,
        expanded = cardExpanded,
        onToggle = { cardExpanded = !cardExpanded },
        modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
    ) {
        UvUSwitchRow(
            title = stringResource(R.string.cm_settings_enable_title),
            subtitle = stringResource(R.string.cm_settings_enable_subtitle),
            checked = settings.featureEnabled,
            onCheckedChange = { enabled ->
                scope.launch { settingsStore.update { it.copy(featureEnabled = enabled) } }
            },
        )
        if (settings.featureEnabled) {
            if (!isTv) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                UvUSwitchRow(
                    title = stringResource(R.string.cm_settings_portrait_expanded_title),
                    subtitle = stringResource(R.string.cm_settings_portrait_expanded_subtitle),
                    checked = settings.portraitCommentsDefaultExpanded,
                    onCheckedChange = { expanded ->
                        scope.launch { settingsStore.update { it.copy(portraitCommentsDefaultExpanded = expanded) } }
                    },
                )
            }

            // 评论源与声明式 Schema 配置
            UvUAdvancedFoldout(
                expanded = sourcesExpanded,
                onToggle = { sourcesExpanded = !sourcesExpanded },
                title = stringResource(R.string.cm_settings_sources_title),
                summary = stringResource(R.string.cm_settings_sources_summary),
            ) {
                allSources.forEachIndexed { idx, source ->
                    val enabled = source.sourceId !in settings.disabledSourceIds
                    val isDefault = defaultSource?.sourceId == source.sourceId
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = source.displayName.resolve(isChinese),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            if (isDefault && enabled) {
                                Text(
                                    text = stringResource(R.string.cm_settings_default_badge),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        if (enabled && !isDefault && allSources.size > 1) {
                            TextButton(
                                onClick = {
                                    scope.launch { settingsStore.update { it.copy(defaultSourceId = source.sourceId) } }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.cm_settings_set_default))
                            }
                        }
                        if (!source.settingsSchema.isEmpty()) {
                            TextButton(
                                onClick = { editingSource = source },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(stringResource(R.string.cm_edit))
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
                    if (idx < allSources.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                UvUActionRow(
                    title = stringResource(R.string.cm_settings_proxy_title),
                    subtitle = settings.normalizedProxyUrl() ?: stringResource(R.string.cm_settings_proxy_direct_subtitle),
                    trailingText = if (settings.normalizedProxyUrl() == null) {
                        stringResource(R.string.cm_settings_proxy_direct)
                    } else {
                        stringResource(R.string.cm_settings_proxy_enabled)
                    },
                    onClick = { showProxyDialog = true },
                )
            }
        }
    }

    if (showProxyDialog) {
        var input by remember { mutableStateOf(settings.networkProxyUrl) }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text(stringResource(R.string.cm_settings_proxy_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.cm_settings_proxy_dialog_desc), style = MaterialTheme.typography.bodySmall)
                    TvFriendlyOutlinedTextField(
                        value = input,
                        onValueChange = { input = it; err = null },
                        label = { Text(stringResource(R.string.cm_settings_proxy_dialog_label)) },
                        placeholder = { Text(stringResource(R.string.cm_settings_proxy_dialog_placeholder)) },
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
                            err = context.localizedStringOrFallback(R.string.cm_settings_proxy_invalid, "Invalid proxy URL")
                            return@TextButton
                        }
                        scope.launch {
                            settingsStore.update { it.copy(networkProxyUrl = normalized) }
                            showMessage(
                                if (normalized.isEmpty()) context.localizedStringOrFallback(R.string.cm_settings_proxy_cleared, "Comment proxy cleared")
                                else context.localizedStringOrFallback(R.string.cm_settings_proxy_saved, "Comment proxy enabled: $normalized", normalized),
                            )
                        }
                        showProxyDialog = false
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.cm_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.cm_cancel))
                }
            },
        )
    }

    editingSource?.let { src ->
        DeclarativeCommentSourceSettingsDialog(
            source = src,
            sourceRegistry = sourceRegistry,
            isChinese = isChinese,
            onSaved = {
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.cm_settings_source_saved,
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
private fun DeclarativeCommentSourceSettingsDialog(
    source: CommentSource,
    sourceRegistry: CommentSourceRegistry,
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
                                        Text(if (show) stringResource(R.string.cm_secret_hide) else stringResource(R.string.cm_secret_show))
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
                                        ) { Icon(Icons.Rounded.ArrowUpward, contentDescription = null) }
                                        IconButton(
                                            enabled = idx < currentOrder.lastIndex,
                                            onClick = {
                                                val next = currentOrder.toMutableList()
                                                val t = next[idx + 1]; next[idx + 1] = next[idx]; next[idx] = t
                                                values[field.key] = next.joinToString(",")
                                            },
                                            modifier = Modifier.tvFocusHighlight(),
                                        ) { Icon(Icons.Rounded.ArrowDownward, contentDescription = null) }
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
            ) { Text(stringResource(R.string.cm_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.cm_cancel))
            }
        },
    )
}
