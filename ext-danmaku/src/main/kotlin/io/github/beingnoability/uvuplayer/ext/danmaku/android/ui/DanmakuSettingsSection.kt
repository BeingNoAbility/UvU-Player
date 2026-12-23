package io.github.beingnoability.uvuplayer.ext.danmaku.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuBoldMode
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuExtensionSettingsStore
import io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuSourceRegistry
import io.github.beingnoability.uvuplayer.ext.danmaku.android.R
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUDeclarativeFormDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUDeferredSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUFormChoiceOption
import io.github.beingnoability.uvuplayer.ui.components.UvUFormField
import io.github.beingnoability.uvuplayer.ui.components.UvUFormFieldVisibility
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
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

    var showKeywordsDialog by rememberSaveable { mutableStateOf(false) }
    var editingSourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceConfigVersion by remember { mutableIntStateOf(0) }
    var cardExpanded by rememberSaveable { mutableStateOf(false) }
    var styleExpanded by rememberSaveable { mutableStateOf(false) }
    var sourcesExpanded by rememberSaveable { mutableStateOf(false) }
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current
    val editingSource = remember(editingSourceId, orderedSources) {
        editingSourceId?.let { id -> orderedSources.firstOrNull { it.sourceId == id } }
    }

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
            UvUSwitchRow(
                title = stringResource(R.string.dm_settings_show_toast),
                checked = settings.showMatchToast,
                onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(showMatchToast = v) } } },
            )

            // 外观与屏蔽折叠组（不透明度等实时视觉项留在播放器快捷抽屉调节，避免主设置冗余）
            UvUAdvancedFoldout(
                expanded = styleExpanded,
                onToggle = { styleExpanded = !styleExpanded },
                title = stringResource(R.string.dm_settings_style_title),
                summary = stringResource(R.string.dm_settings_style_summary),
            ) {
                UvUSwitchRow(
                    title = stringResource(R.string.dm_settings_merge_title),
                    subtitle = stringResource(R.string.dm_settings_merge_subtitle),
                    checked = settings.mergeDuplicates,
                    onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(mergeDuplicates = v) } } },
                )
                UvUSegmentedRow(
                    title = stringResource(R.string.dm_settings_bold_title),
                    subtitle = stringResource(R.string.dm_settings_bold_subtitle),
                    options = listOf(
                        UvUSegmentedOption(DanmakuBoldMode.AUTO, stringResource(R.string.dm_auto)),
                        UvUSegmentedOption(DanmakuBoldMode.ON, stringResource(R.string.dm_settings_bold_on)),
                        UvUSegmentedOption(DanmakuBoldMode.OFF, stringResource(R.string.dm_settings_bold_off)),
                    ),
                    selectedValue = settings.boldMode,
                    onSelect = { mode -> scope.launch { settingsStore.update { it.copy(boldMode = mode) } } },
                    isTv = isTv,
                )
                UvUActionRow(
                    title = stringResource(R.string.dm_settings_keywords_title),
                    subtitle = if (settings.blockedKeywords.isEmpty()) {
                        stringResource(R.string.dm_settings_keywords_empty)
                    } else {
                        settings.blockedKeywords.joinToString(" · ")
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
                    valueRange = DanmakuBounds.STROKE_MIN..DanmakuBounds.STROKE_MAX,
                    onCommitValue = { v -> scope.launch { settingsStore.update { it.copy(strokeWidth = v) } } },
                    isTv = isTv,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                val autoLabel = stringResource(R.string.dm_auto)
                val maxCountFmt = stringResource(R.string.dm_settings_max_count_fmt)
                UvUDeferredSliderRow(
                    title = stringResource(R.string.dm_settings_max_title),
                    valueLabel = { if (it < 1f) autoLabel else maxCountFmt.format(it.toInt()) },
                    value = settings.maxOnScreen.toFloat(),
                    valueRange = DanmakuBounds.MAX_ON_SCREEN_MIN.toFloat()..DanmakuBounds.MAX_ON_SCREEN_MAX.toFloat(),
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
                    val canMoveUp = idx > 0
                    val canMoveDown = idx < orderedSources.lastIndex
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
                            // TV 端触顶/触底保持可聚焦不触发焦点树丢失
                            IconButton(
                                enabled = isTv || canMoveUp,
                                onClick = {
                                    if (canMoveUp) {
                                        val ids = orderedSources.map { it.sourceId }.toMutableList()
                                        val tmp = ids[idx - 1]
                                        ids[idx - 1] = ids[idx]
                                        ids[idx] = tmp
                                        scope.launch { settingsStore.update { it.copy(sourceOrder = ids) } }
                                    }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(
                                    Icons.Rounded.ArrowUpward,
                                    contentDescription = stringResource(R.string.dm_move_up),
                                    tint = if (canMoveUp) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                )
                            }
                            IconButton(
                                enabled = isTv || canMoveDown,
                                onClick = {
                                    if (canMoveDown) {
                                        val ids = orderedSources.map { it.sourceId }.toMutableList()
                                        val tmp = ids[idx + 1]
                                        ids[idx + 1] = ids[idx]
                                        ids[idx] = tmp
                                        scope.launch { settingsStore.update { it.copy(sourceOrder = ids) } }
                                    }
                                },
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Icon(
                                    Icons.Rounded.ArrowDownward,
                                    contentDescription = stringResource(R.string.dm_move_down),
                                    tint = if (canMoveDown) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                                )
                            }
                        }
                        if (!source.settingsSchema.isEmpty()) {
                            TextButton(
                                onClick = { editingSourceId = source.sourceId },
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
            }
        }
    }

    if (showKeywordsDialog) {
        var text by rememberSaveable { mutableStateOf(settings.blockedKeywords.joinToString("\n")) }
        AlertDialog(
            onDismissRequest = { showKeywordsDialog = false },
            title = { Text(stringResource(R.string.dm_settings_keywords_dialog_title)) },
            text = {
                TvFriendlyOutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.dm_settings_keywords_dialog_label)) },
                    placeholder = { Text(stringResource(R.string.dm_settings_keywords_dialog_placeholder)) },
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsed = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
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

    editingSource?.let { src ->
        val uiFields = remember(src.sourceId, isChinese) {
            src.settingsSchema.fields.map { it.toUvUFormField(isChinese) }
        }
        UvUDeclarativeFormDialog(
            formId = "dm:${src.sourceId}",
            title = src.displayName.resolve(isChinese),
            fields = uiFields,
            isTv = isTv,
            loadInitial = { sourceRegistry.loadSourceSettings(src.sourceId) },
            validate = { vMap, sMap ->
                src.validateSettings(vMap, sMap).associate { it.fieldKey to it.message.resolve(isChinese) }
            },
            save = { vMap, sMap ->
                sourceRegistry.saveSourceSettings(src.sourceId, vMap, sMap)
            },
            onSaved = {
                sourceConfigVersion++
                showMessage(
                    context.localizedStringOrFallback(
                        R.string.dm_settings_source_saved,
                        "Saved ${src.displayName.resolve(isChinese)} settings",
                        src.displayName.resolve(isChinese),
                    ),
                )
                editingSourceId = null
            },
            onDismiss = { editingSourceId = null },
        )
    }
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
