package io.github.beingnoability.uvuplayer.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.platform.AndroidImportedFont
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchOpenDocument
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val EXCLUDED_SYSTEM_FONT_PREFIXES = listOf(
    "androidclock",
    "notocoloremoji",
    "notosanssymbols",
)

/**
 * 过滤时钟、Emoji 与符号专用字体，避免字幕字体选择器出现大量不可用于正文字幕的杂项；
 * 同时始终保留用户当前已选字体，并在过滤结果为空时回退至原列表。
 */
internal fun filterUsableSubtitleFonts(
    rawSystemFonts: List<String>,
    currentSelectedFont: String,
): List<String> {
    if (rawSystemFonts.isEmpty()) return emptyList()
    val filtered = rawSystemFonts.filter { name ->
        val lower = name.lowercase()
        val isExcluded = EXCLUDED_SYSTEM_FONT_PREFIXES.any { prefix -> lower.startsWith(prefix) || prefix in lower }
        !isExcluded || name.equals(currentSelectedFont, ignoreCase = true)
    }
    return filtered.ifEmpty { rawSystemFonts }
}

private data class FontChoiceItem(
    val key: String,
    val label: String,
    val subtitle: String?,
    val fontFamily: String,
    val fontDir: String?,
)

@Composable
fun SubtitleFontsSlot(
    repository: SettingsRepository,
    isTv: Boolean = rememberIsTvDevice(),
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var systemFonts by remember { mutableStateOf<List<String>>(emptyList()) }
    var importedFonts by remember { mutableStateOf<List<AndroidImportedFont>>(emptyList()) }
    var fontDirPath by remember { mutableStateOf("") }
    var refreshToken by remember { mutableIntStateOf(0) }
    var showPicker by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val canImportFont = remember(context) { hasOpenDocumentHandler(context) }

    LaunchedEffect(refreshToken) {
        val loaded = withContext(Dispatchers.IO) {
            AndroidFontSnapshot(
                systemFonts = SystemFonts.listSystemFontNames(),
                importedFonts = SystemFonts.listImportedFonts(context),
                fontDirPath = SystemFonts.fontDirPath(context),
            )
        }
        systemFonts = loaded.systemFonts
        importedFonts = loaded.importedFonts
        fontDirPath = loaded.fontDirPath
    }

    val pickFontLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val result = runSuspendCatching {
                    withContext(Dispatchers.IO) {
                        val imported = SystemFonts.importFont(context, uri)
                        imported.faces.first().family to imported.directoryPath
                    }
                }
                result.onSuccess { (name, dir) ->
                    runSuspendCatching {
                        repository.update { it.copy(subtitle = it.subtitle.copy(font = name, fontDir = dir)) }
                    }.onSuccess { refreshToken++ }
                        .onFailure { err ->
                            val detail = err.message ?: err.javaClass.simpleName
                            errorMessage = context.localizedStringOrFallback(
                                R.string.ui_fonts_save_failed,
                                "Failed to save font setting: $detail",
                                detail,
                            )
                        }
                }.onFailure { err ->
                    val detail = err.message ?: err.javaClass.simpleName
                    errorMessage = context.localizedStringOrFallback(
                        R.string.ui_fonts_import_failed,
                        "Failed to import font: $detail",
                        detail,
                    )
                }
            }
        }
    }

    val sub = state.subtitle
    val currentLabel = sub.font.ifBlank { stringResource(R.string.ui_fonts_system_default) }
    UvUPickerRow(
        title = stringResource(R.string.ui_fonts_title),
        subtitle = stringResource(
            if (sub.fontDir != null) R.string.ui_fonts_using_imported else R.string.ui_fonts_using_system,
        ),
        valueLabel = currentLabel,
        onClick = { showPicker = true },
    )

    if (showPicker) {
        val choices = rememberSubtitleFontChoices(
            systemFonts = systemFonts,
            importedFonts = importedFonts,
            fontDirPath = fontDirPath,
            currentFont = sub.font,
        )
        SubtitleFontPickerContainer(
            isTv = isTv,
            onDismiss = { showPicker = false },
        ) {
            SubtitleFontChoiceList(
                choices = choices,
                selectedFont = sub.font,
                selectedFontDir = sub.fontDir,
                isTv = isTv,
                canImportFont = canImportFont,
                hasImportedFonts = importedFonts.isNotEmpty(),
                onSelectChoice = { item ->
                    scope.launch {
                        repository.update {
                            it.copy(subtitle = it.subtitle.copy(font = item.fontFamily, fontDir = item.fontDir))
                        }
                    }
                    showPicker = false
                },
                onImportClick = {
                    safeLaunchOpenDocument(
                        launcher = pickFontLauncher,
                        mimeTypes = arrayOf("font/ttf", "font/otf", "font/collection", "application/octet-stream"),
                        onUnavailable = {
                            errorMessage = context.localizedStringOrFallback(
                                R.string.ui_fonts_no_file_picker,
                                "No system file picker on this device; choose a system font from the list instead.",
                            )
                        },
                    )
                },
                onClearImportedClick = {
                    scope.launch {
                        val result = runSuspendCatching {
                            withContext(Dispatchers.IO) { SystemFonts.clearFonts(context) }
                            repository.update { it.copy(subtitle = it.subtitle.copy(font = "", fontDir = null)) }
                        }
                        result.onSuccess { refreshToken++ }
                            .onFailure { err ->
                                val detail = err.message ?: err.javaClass.simpleName
                                errorMessage = context.localizedStringOrFallback(
                                    R.string.ui_fonts_clear_failed,
                                    "Failed to clear fonts: $detail",
                                    detail,
                                )
                            }
                    }
                },
            )
        }
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            title = { Text(stringResource(R.string.ui_fonts_alert_title)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { errorMessage = null }, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_ok))
                }
            },
        )
    }
}

@Composable
private fun rememberSubtitleFontChoices(
    systemFonts: List<String>,
    importedFonts: List<AndroidImportedFont>,
    fontDirPath: String,
    currentFont: String,
): List<FontChoiceItem> {
    val filteredSystem = remember(systemFonts, currentFont) {
        filterUsableSubtitleFonts(systemFonts, currentFont)
    }
    val defaultOptionLabel = stringResource(R.string.ui_fonts_default_option_label)
    val defaultOptionSubtitle = stringResource(R.string.ui_fonts_default_option_subtitle)
    val systemFontSubtitle = stringResource(R.string.ui_fonts_system_subtitle)
    return buildList {
        add(
            FontChoiceItem(
                key = "default",
                label = defaultOptionLabel,
                subtitle = defaultOptionSubtitle,
                fontFamily = "",
                fontDir = null,
            ),
        )
        importedFonts.forEach { font ->
            add(
                FontChoiceItem(
                    key = "imp:${font.fileName}:${font.family}",
                    label = font.family,
                    subtitle = stringResource(R.string.ui_fonts_imported_subtitle, font.fileName),
                    fontFamily = font.family,
                    fontDir = fontDirPath,
                ),
            )
        }
        filteredSystem.forEach { name ->
            add(
                FontChoiceItem(
                    key = "sys:$name",
                    label = name,
                    subtitle = systemFontSubtitle,
                    fontFamily = name,
                    fontDir = null,
                ),
            )
        }
    }
}

@Composable
private fun SubtitleFontChoiceList(
    choices: List<FontChoiceItem>,
    selectedFont: String,
    selectedFontDir: String?,
    isTv: Boolean,
    canImportFont: Boolean,
    hasImportedFonts: Boolean,
    onSelectChoice: (FontChoiceItem) -> Unit,
    onImportClick: () -> Unit,
    onClearImportedClick: () -> Unit,
) {
    val selectedIndex = remember(choices, selectedFont, selectedFontDir) {
        choices.indexOfFirst { selectedFont == it.fontFamily && selectedFontDir == it.fontDir }
            .coerceAtLeast(0)
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
    val selectedFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv, choices.size, selectedIndex) {
        if (isTv && choices.isNotEmpty()) {
            withFrameNanos { }
            runCatching { selectedFocusRequester.requestFocus() }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = rememberWindowContainerHeightDp() * 0.50f),
        ) {
            itemsIndexed(choices, key = { _, it -> it.key }) { index, item ->
                val selected = selectedFont == item.fontFamily && selectedFontDir == item.fontDir
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (isTv && index == selectedIndex) Modifier.focusRequester(selectedFocusRequester) else Modifier)
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .clip(UvUShapes.medium)
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0f),
                        )
                        .tvFocusHighlight(shape = UvUShapes.medium)
                        .selectable(selected = selected, role = Role.RadioButton) { onSelectChoice(item) }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                        item.subtitle?.let { subLabel ->
                            Text(
                                text = subLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = stringResource(R.string.ui_selected_cd),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        if (canImportFont || hasImportedFonts) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (canImportFont) {
                    FilledTonalButton(
                        onClick = onImportClick,
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_fonts_import_button))
                    }
                }
                if (hasImportedFonts) {
                    OutlinedButton(
                        onClick = onClearImportedClick,
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_fonts_clear_imported))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubtitleFontPickerContainer(
    isTv: Boolean,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (isTv) {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.extraLarge,
                modifier = Modifier
                    .widthIn(min = 380.dp, max = 520.dp)
                    .heightIn(max = rememberWindowContainerHeightDp() * 0.82f)
                    .padding(horizontal = 24.dp),
            ) {
                Column(modifier = Modifier.padding(vertical = 20.dp)) {
                    Text(
                        text = stringResource(R.string.ui_fonts_picker_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    content()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                            Text(stringResource(R.string.ui_action_close))
                        }
                    }
                }
            }
        }
    } else {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.ui_fonts_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                Spacer(Modifier.height(10.dp))
                content()
            }
        }
    }
}

private data class AndroidFontSnapshot(
    val systemFonts: List<String>,
    val importedFonts: List<AndroidImportedFont>,
    val fontDirPath: String,
)
