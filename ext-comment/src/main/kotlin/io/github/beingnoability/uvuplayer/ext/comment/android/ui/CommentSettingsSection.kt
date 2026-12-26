package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentExtensionSettingsStore
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentSourceRegistry
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUDeclarativeFormDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUFormChoiceOption
import io.github.beingnoability.uvuplayer.ui.components.UvUFormField
import io.github.beingnoability.uvuplayer.ui.components.UvUFormFieldVisibility
import io.github.beingnoability.uvuplayer.ui.components.UvUFormTestResult
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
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

    var editingSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var cardExpanded by rememberSaveable { mutableStateOf(false) }
    var sourcesExpanded by rememberSaveable { mutableStateOf(false) }
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current
    val editingSource = remember(editingSourceId, allSources) {
        editingSourceId?.let { id -> allSources.firstOrNull { it.sourceId == id } }
    }

    val summary = when {
        !settings.featureEnabled -> stringResource(R.string.cm_settings_summary_disabled)
        isTv -> pluralStringResource(R.plurals.cm_settings_summary_tv, enabledCount, enabledCount)
        settings.portraitCommentsDefaultExpanded -> pluralStringResource(R.plurals.cm_settings_summary_expanded, enabledCount, enabledCount)
        else -> pluralStringResource(R.plurals.cm_settings_summary_collapsed, enabledCount, enabledCount)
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
                                onClick = { editingSourceId = source.sourceId },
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
            }
        }
    }

    editingSource?.let { src ->
        CommentSourceConfigDialog(
            source = src,
            sourceRegistry = sourceRegistry,
            isTv = isTv,
            isChinese = isChinese,
            onSaved = {
                val name = src.displayName.resolve(isChinese)
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.cm_settings_source_saved,
                        "Saved $name settings",
                        name,
                    ),
                )
                editingSourceId = null
            },
            onDismiss = { editingSourceId = null },
        )
    }
}

@Composable
private fun CommentSourceConfigDialog(
    source: CommentSource,
    sourceRegistry: CommentSourceRegistry,
    isTv: Boolean,
    isChinese: Boolean,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val uiFields = remember(source.sourceId, isChinese) {
        source.settingsSchema.fields.map { it.toUvUFormField(isChinese) }
    }
    val onTestConnection: (suspend (Map<String, String>, Map<String, String>) -> UvUFormTestResult)? =
        remember(source.sourceId, source.supportsConnectionTest, isChinese) {
            if (!source.supportsConnectionTest) {
                null
            } else {
                { vMap, sMap ->
                    when (val result = source.testConnection(vMap, sMap)) {
                        is SourceConnectionTestResult.Success -> {
                            val baseMsg = result.message.resolve(isChinese)
                            val msg = result.latencyMs?.let { "$baseMsg (${it}ms)" } ?: baseMsg
                            UvUFormTestResult.Success(msg)
                        }
                        is SourceConnectionTestResult.Failure ->
                            UvUFormTestResult.Failure(result.message.resolve(isChinese))
                        null -> UvUFormTestResult.Failure(
                            context.localizedStringOrFallback(
                                R.string.cm_test_connection_unsupported,
                                "Connection test is not supported",
                            ),
                        )
                    }
                }
            }
        }
    UvUDeclarativeFormDialog(
        formId = "cm:${source.sourceId}",
        title = source.displayName.resolve(isChinese),
        fields = uiFields,
        isTv = isTv,
        loadInitial = { sourceRegistry.loadSourceSettings(source.sourceId) },
        validate = { vMap, sMap ->
            source.validateSettings(vMap, sMap).associate { it.fieldKey to it.message.resolve(isChinese) }
        },
        save = { vMap, sMap ->
            sourceRegistry.saveSourceSettings(source.sourceId, vMap, sMap)
        },
        onSaved = onSaved,
        onDismiss = onDismiss,
        onTestConnection = onTestConnection,
    )
}

private fun SourceSettingField.toUvUFormField(isChinese: Boolean): UvUFormField {
    val vis = visibleWhen?.let { UvUFormFieldVisibility(it.fieldKey, it.expectedValues) }
    return when (this) {
        is SourceSettingField.Toggle -> UvUFormField.Toggle(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            defaultValue = defaultValue,
            visibleWhen = vis,
            advanced = advanced,
        )
        is SourceSettingField.Text -> UvUFormField.Text(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            defaultValue = defaultValue,
            placeholder = placeholder?.resolve(isChinese),
            multiline = multiline,
            visibleWhen = vis,
            advanced = advanced,
        )
        is SourceSettingField.Secret -> UvUFormField.Secret(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            placeholder = placeholder?.resolve(isChinese),
            visibleWhen = vis,
            advanced = advanced,
        )
        is SourceSettingField.HttpsEndpoint -> UvUFormField.HttpsEndpoint(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            defaultUrl = defaultUrl,
            placeholder = placeholder?.resolve(isChinese),
            allowSelfSignedToggleKey = allowSelfSignedToggleKey,
            allowSelfSignedLabel = allowSelfSignedLabel?.resolve(isChinese),
            allowSelfSignedDefault = allowSelfSignedDefault,
            visibleWhen = vis,
            advanced = advanced,
        )
        is SourceSettingField.SingleChoice -> UvUFormField.SingleChoice(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            options = options.map { UvUFormChoiceOption(it.value, it.label.resolve(isChinese)) },
            defaultValue = defaultValue,
            visibleWhen = vis,
            advanced = advanced,
        )
        is SourceSettingField.ReorderableSet -> UvUFormField.ReorderableSet(
            key = key,
            label = label.resolve(isChinese),
            description = description?.resolve(isChinese),
            options = options.map { UvUFormChoiceOption(it.value, it.label.resolve(isChinese)) },
            defaultOrder = defaultOrder,
            visibleWhen = vis,
            advanced = advanced,
        )
    }
}
