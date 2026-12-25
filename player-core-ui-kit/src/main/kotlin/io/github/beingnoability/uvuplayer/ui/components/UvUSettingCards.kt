package io.github.beingnoability.uvuplayer.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import io.github.beingnoability.uvuplayer.uikit.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUMotion
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.ui.theme.tvSliderDpadStep

/**
 * TV 双栏设置右栏首控件焦点桥接器：
 * 通过 CompositionLocal 下发，使跨模块扩展设置（如弹幕/评论扩展设置卡片、
 * `WebDavMediaSourceProvider.SettingsSectionContent`）无需修改 SPI 即可无缝接入显式左右焦点桥接。
 */
public val LocalTvSettingsFirstFocusRequester: ProvidableCompositionLocal<FocusRequester?> =
    staticCompositionLocalOf<FocusRequester?> { null }

/** 卡片内部 16dp 缩进细分隔线，替代通栏硬分割线。 */
@Composable
public fun UvUSettingDivider(
    modifier: Modifier = Modifier,
) {
    HorizontalDivider(
        modifier = modifier.padding(horizontal = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    )
}

/** 卡片内部轻量分组小标题（不可聚焦，不增加 TV 遥控器焦点步数）。 */
@Composable
public fun UvUSettingGroupHeader(
    title: String,
    modifier: Modifier = Modifier,
    showTopDivider: Boolean = true,
) {
    if (showTopDivider) {
        UvUSettingDivider()
    }
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(
            start = 16.dp,
            end = 16.dp,
            top = if (showTopDivider) 12.dp else 10.dp,
            bottom = 4.dp,
        ),
    )
}

/** 家电级设置分组卡片容器（`surfaceContainerLow` + `UvUShapes.large`）。 */
@Composable
public fun UvUSettingCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.large,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            content = content,
        )
    }
}

/**
 * 手机端单页折叠设置卡片：
 * 收起态展示图标 + 标题 + 动态摘要；点击头部以 200ms 克制动效丝滑展开/收起。
 */
@Composable
public fun UvUCollapsibleCard(
    title: String,
    summary: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    headerTrailing: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = UvUMotion.CHEVRON_ROTATE_MS, easing = FastOutSlowInEasing),
        label = "collapsibleCardChevron",
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = UvUShapes.large,
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = tween(
                    durationMillis = if (expanded) UvUMotion.EXPAND_MS else UvUMotion.COLLAPSE_MS,
                    easing = FastOutSlowInEasing,
                ),
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusHighlight(shape = UvUShapes.large)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(UvUShapes.small)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!expanded && summary.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (headerTrailing != null) {
                    headerTrailing()
                }
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = stringResource(if (expanded) R.string.uikit_collapse else R.string.uikit_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.rotate(chevronRotation),
                )
            }
            if (expanded) {
                UvUSettingDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 8.dp),
                    content = content,
                )
            }
        }
    }
}

/** 卡片底部次级折叠区（默认收起工程师/高级参数，避免主屏拥挤）。 */
@Composable
public fun UvUAdvancedFoldout(
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.uikit_advanced_options),
    summary: String = "",
    content: @Composable ColumnScope.() -> Unit,
) {
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = UvUMotion.CHEVRON_ROTATE_MS, easing = FastOutSlowInEasing),
        label = "advancedFoldoutChevron",
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = tween(
                    durationMillis = if (expanded) UvUMotion.EXPAND_MS else UvUMotion.COLLAPSE_MS,
                    easing = FastOutSlowInEasing,
                ),
            ),
    ) {
        UvUSettingDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .tvFocusHighlight()
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!expanded && summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(if (expanded) R.string.uikit_collapse_advanced else R.string.uikit_expand_advanced),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(chevronRotation),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                content = content,
            )
        }
    }
}

public data class UvUSegmentedOption<T>(
    val value: T,
    val label: String,
)

/**
 * 2–4 项紧凑分段单选行：
 * - Phone 端强制上下堆叠 + `icon = {}` + 单行截断，确保 360dp 窄屏 0 折行；
 * - TV 端将 `SegmentedButtonDefaults.itemShape(index, count)` 同步传给 `tvFocusHighlight(shape)`。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun <T> UvUSegmentedRow(
    title: String,
    options: List<UvUSegmentedOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    isTv: Boolean = rememberIsTvDevice(),
    firstOptionFocusRequester: FocusRequester? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            options.forEachIndexed { index, option ->
                val itemShape = SegmentedButtonDefaults.itemShape(index = index, count = options.size)
                SegmentedButton(
                    selected = option.value == selectedValue,
                    onClick = { onSelect(option.value) },
                    shape = itemShape,
                    icon = {},
                    modifier = Modifier
                        .then(
                            if (index == 0 && firstOptionFocusRequester != null) {
                                Modifier.focusRequester(firstOptionFocusRequester)
                            } else {
                                Modifier
                            },
                        )
                        .then(if (isTv) Modifier.tvFocusHighlight(shape = itemShape) else Modifier),
                    label = {
                        Text(
                            text = option.label,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }
}

public data class UvUPickerOption<T>(
    val value: T,
    val label: String,
    val subtitle: String? = null,
)

/** 单行选择器入口（左标题 + 右当前值胶囊 + 右箭头），替代铺满屏幕的裸 RadioButton 列表。 */
@Composable
public fun UvUPickerRow(
    title: String,
    valueLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .tvFocusHighlight()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (valueLabel.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.small,
            ) {
                Text(
                    text = valueLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .widthIn(max = 180.dp)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** 通用导航/弹窗动作行（左标题/副标题，右可选胶囊 + 箭头）。 */
@Composable
public fun UvUActionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingText: String = "",
    enabled: Boolean = true,
) {
    UvUPickerRow(
        title = title,
        valueLabel = trailingText,
        onClick = onClick,
        modifier = modifier,
        subtitle = subtitle,
        enabled = enabled,
    )
}

/**
 * 统一选项选择器：
 * - Phone 端弹出 `ModalBottomSheet`；
 * - TV 端弹出居中限宽 `Dialog` 并自动聚焦当前已选项。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun <T> UvUOptionPickerSheetOrDialog(
    title: String,
    options: List<UvUPickerOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
    isTv: Boolean = rememberIsTvDevice(),
    subtitle: String? = null,
) {
    if (isTv) {
        val maxHeight = rememberWindowContainerHeightDp() * 0.80f
        val selectedFocusRequester = remember { FocusRequester() }
        val selectedIndex = remember(options, selectedValue) {
            options.indexOfFirst { it.value == selectedValue }.coerceAtLeast(0)
        }
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
        LaunchedEffect(options.size, selectedIndex) {
            if (options.isNotEmpty()) {
                withFrameNanos { }
                runCatching { selectedFocusRequester.requestFocus() }
            }
        }
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.extraLarge,
                modifier = Modifier
                    .widthIn(min = 360.dp, max = 500.dp)
                    .heightIn(max = maxHeight)
                    .padding(horizontal = 24.dp),
            ) {
                Column(modifier = Modifier.padding(vertical = 20.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        itemsIndexed(options, key = { idx, _ -> idx }) { index, option ->
                            PickerOptionRow(
                                option = option,
                                selected = option.value == selectedValue,
                                onClick = {
                                    onSelect(option.value)
                                    onDismiss()
                                },
                                modifier = if (index == selectedIndex) {
                                    Modifier.focusRequester(selectedFocusRequester)
                                } else {
                                    Modifier
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 16.dp, top = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                            Text(stringResource(R.string.uikit_cancel))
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
                    .padding(bottom = 16.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(modifier = Modifier.heightIn(max = rememberWindowContainerHeightDp() * 0.62f)) {
                    itemsIndexed(options, key = { idx, _ -> idx }) { _, option ->
                        PickerOptionRow(
                            option = option,
                            selected = option.value == selectedValue,
                            onClick = {
                                onSelect(option.value)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> PickerOptionRow(
    option: UvUPickerOption<T>,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(UvUShapes.medium)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0f),
            )
            .tvFocusHighlight(shape = UvUShapes.medium)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            if (!option.subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = option.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = stringResource(R.string.uikit_selected),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * TV 端限宽（≤ 380dp）大触达步进条，替代 1,872px 通栏滑块：
 * 聚焦后按方向键左右步进，按上下切到相邻行，按返回键由父双栏容器回落左分类栏。
 */
@Composable
public fun UvUTvStepperRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    horizontalPadding: Dp = 16.dp,
) {
    val clamped = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val fraction = ((clamped - valueRange.start) / span).coerceIn(0f, 1f)
    val stepDelta = if (steps > 0) span / (steps + 1) else span / 20f

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 8.dp)
            .clip(UvUShapes.medium)
            .tvFocusHighlight(shape = UvUShapes.medium)
            .tvSliderDpadStep(clamped, valueRange, steps, onValueChange)
            .focusable()
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = CircleShape,
                modifier = Modifier
                    .size(28.dp)
                    // 仅响应指针/触控点击，不参与 TV D-Pad 焦链，避免焦点掉入无高亮环的内部小圆按钮
                    .focusProperties { canFocus = false }
                    .clickable {
                        onValueChange((clamped - stepDelta).coerceIn(valueRange.start, valueRange.endInclusive))
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Remove,
                        contentDescription = stringResource(R.string.uikit_decrease),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = CircleShape,
                modifier = Modifier
                    .size(28.dp)
                    .focusProperties { canFocus = false }
                    .clickable {
                        onValueChange((clamped + stepDelta).coerceIn(valueRange.start, valueRange.endInclusive))
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.uikit_increase),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/** 端态自适应调节行：TV 走限宽步进条，Phone 走标准 Material3 滑块。 */
@Composable
public fun UvUAdaptiveSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    isTv: Boolean = rememberIsTvDevice(),
) {
    if (isTv) {
        UvUTvStepperRow(
            title = title,
            valueLabel = valueLabel,
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            modifier = modifier,
            steps = steps,
        )
    } else {
        UvUSliderRow(
            title = title,
            valueLabel = valueLabel,
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            modifier = modifier,
            steps = steps,
        )
    }
}

/** 单行文本/正则编辑弹窗（收口工程师输入，避免设置主页出现大量裸输入框）。 */
@Composable
public fun UvUTextEditDialog(
    title: String,
    initialValue: String,
    label: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
    placeholder: String? = null,
    helperText: String? = null,
    defaultValue: String? = null,
) {
    var draft by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvFriendlyOutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(label) },
                    placeholder = placeholder?.let { { Text(it) } },
                )
                if (!helperText.isNullOrBlank()) {
                    Text(
                        text = helperText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (defaultValue != null && draft != defaultValue) {
                    TextButton(
                        onClick = { draft = defaultValue },
                        modifier = Modifier.tvFocusHighlight(),
                    ) { Text(stringResource(R.string.uikit_reset_default)) }
                }
                TextButton(
                    onClick = {
                        onSave(draft)
                        onDismiss()
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.uikit_save)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) { Text(stringResource(R.string.uikit_cancel)) }
        },
    )
}
