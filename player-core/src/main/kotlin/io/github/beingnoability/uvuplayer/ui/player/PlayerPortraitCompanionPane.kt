package io.github.beingnoability.uvuplayer.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import kotlinx.coroutines.launch

internal data class PlayerExtensionUiState(
    val portraitCompanionExtIds: List<String>,
    val activePortraitCompanionExtId: String?,
    val anyPortraitCompanion: Boolean,
    val activePortraitCompanionCollapsed: Boolean,
    val anyExtensionModal: Boolean,
    val declarativeExtensionActions: List<ControlBarActionSlotItem>,
    val timelineDensityCurve: TimelineDensityCurve = TimelineDensityCurve.EMPTY,
)

@Composable
internal fun rememberPlayerExtensionUiState(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    selectedPortraitCompanionExtId: String?,
): PlayerExtensionUiState {
    var portraitCompanionMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasPortraitCompanion.value })
    }
    var portraitCompanionCollapsedMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.isPortraitCompanionCollapsed.value })
    }
    var extensionModalMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.hasActiveModal.value })
    }
    var extensionActionsMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.controlActions.value })
    }
    var densityBucketsMap by remember(controllers) {
        mutableStateOf(controllers.mapValues { it.value.timelineDensityBuckets.value })
    }
    LaunchedEffect(controllers) {
        portraitCompanionMap = controllers.mapValues { it.value.hasPortraitCompanion.value }
        portraitCompanionCollapsedMap = controllers.mapValues { it.value.isPortraitCompanionCollapsed.value }
        extensionModalMap = controllers.mapValues { it.value.hasActiveModal.value }
        extensionActionsMap = controllers.mapValues { it.value.controlActions.value }
        densityBucketsMap = controllers.mapValues { it.value.timelineDensityBuckets.value }
        controllers.forEach { (extId, ctrl) ->
            launch {
                ctrl.hasPortraitCompanion.collect { enabled ->
                    portraitCompanionMap = portraitCompanionMap + (extId to enabled)
                }
            }
            launch {
                ctrl.isPortraitCompanionCollapsed.collect { collapsed ->
                    portraitCompanionCollapsedMap = portraitCompanionCollapsedMap + (extId to collapsed)
                }
            }
            launch {
                ctrl.hasActiveModal.collect { activeModal ->
                    extensionModalMap = extensionModalMap + (extId to activeModal)
                }
            }
            launch {
                ctrl.controlActions.collect { actions ->
                    extensionActionsMap = extensionActionsMap + (extId to actions)
                }
            }
            launch {
                ctrl.timelineDensityBuckets.collect { buckets ->
                    densityBucketsMap = densityBucketsMap + (extId to buckets)
                }
            }
        }
    }

    val portraitCompanionExtIds = remember(extensions, portraitCompanionMap) {
        extensions.map { it.id }.filter { portraitCompanionMap[it] == true }
    }
    val activePortraitCompanionExtId = remember(selectedPortraitCompanionExtId, portraitCompanionExtIds) {
        resolveSelectedPortraitCompanionExtId(selectedPortraitCompanionExtId, portraitCompanionExtIds)
    }
    val activePortraitCompanionCollapsed = activePortraitCompanionExtId?.let {
        portraitCompanionCollapsedMap[it] == true
    } ?: false
    val declarativeExtensionActions = remember(extensions, extensionActionsMap) {
        extensions.flatMap { ext ->
            extensionActionsMap[ext.id].orEmpty().map { action ->
                ControlBarActionSlotItem(extensionId = ext.id, action = action)
            }
        }
    }
    val timelineDensityCurve = remember(extensions, densityBucketsMap) {
        val firstNonEmpty = extensions.firstNotNullOfOrNull { ext ->
            densityBucketsMap[ext.id]?.takeIf { it.isNotEmpty() }
        } ?: densityBucketsMap.values.firstOrNull { it.isNotEmpty() }
        if (firstNonEmpty != null) TimelineDensityCurve(firstNonEmpty) else TimelineDensityCurve.EMPTY
    }
    return PlayerExtensionUiState(
        portraitCompanionExtIds = portraitCompanionExtIds,
        activePortraitCompanionExtId = activePortraitCompanionExtId,
        anyPortraitCompanion = portraitCompanionExtIds.isNotEmpty(),
        activePortraitCompanionCollapsed = activePortraitCompanionCollapsed,
        anyExtensionModal = extensionModalMap.values.any { it },
        declarativeExtensionActions = declarativeExtensionActions,
        timelineDensityCurve = timelineDensityCurve,
    )
}

/** 竖屏伴生内容槽（如评论/番剧详情区），展开态占满剩余空间，折叠态贴底包裹 48dp 暗色停靠条。 */
@Composable
internal fun ColumnScope.PlayerPortraitCompanionPane(
    extensions: List<PlayerExtension>,
    controllers: Map<String, ExtensionSessionController>,
    portraitCompanionExtIds: List<String>,
    activeCompanionId: String?,
    onSelectCompanionExtId: (String) -> Unit,
    collapsed: Boolean = false,
) {
    val companionCtrl = activeCompanionId?.let { controllers[it] } ?: return
    if (collapsed) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        ) {
            PortraitCompanionTabsIfMultiple(extensions, portraitCompanionExtIds, activeCompanionId, onSelectCompanionExtId)
            Box(modifier = Modifier.fillMaxWidth().wrapContentHeight()) {
                companionCtrl.PortraitCompanionContent(Modifier.fillMaxWidth())
            }
        }
        return
    }
    HorizontalDivider()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        PortraitCompanionTabsIfMultiple(extensions, portraitCompanionExtIds, activeCompanionId, onSelectCompanionExtId)
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            companionCtrl.PortraitCompanionContent(Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun PortraitCompanionTabsIfMultiple(
    extensions: List<PlayerExtension>,
    portraitCompanionExtIds: List<String>,
    activeCompanionId: String,
    onSelectCompanionExtId: (String) -> Unit,
) {
    if (portraitCompanionExtIds.size <= 1) return
    val context = LocalContext.current
    val selectedTabIdx = portraitCompanionExtIds.indexOf(activeCompanionId).coerceAtLeast(0)
    SecondaryTabRow(selectedTabIndex = selectedTabIdx) {
        portraitCompanionExtIds.forEach { extId ->
            val title = extensions.firstOrNull { it.id == extId }?.resolveShortDisplayName(context) ?: extId
            Tab(
                selected = extId == activeCompanionId,
                onClick = { onSelectCompanionExtId(extId) },
                text = { Text(title, maxLines = 1) },
            )
        }
    }
}
