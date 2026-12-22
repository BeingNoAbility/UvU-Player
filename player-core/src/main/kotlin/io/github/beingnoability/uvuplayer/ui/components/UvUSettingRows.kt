package io.github.beingnoability.uvuplayer.ui.components

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.ui.theme.tvSliderDpadStep
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 跨模块共享分组小标题。 */
@Composable
fun UvUSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** 跨模块共享开关设置行（带 [Role.Switch] 语义、TV 焦点环与焦点组）。 */
@Composable
fun UvUSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    horizontalPadding: Dp = 16.dp,
    verticalPadding: Dp = 12.dp,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .tvFocusHighlight()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** 跨模块共享单选设置行（带 [Role.RadioButton] 语义、TV 焦点环与焦点组）。 */
@Composable
fun UvURadioRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 16.dp,
    verticalPadding: Dp = 10.dp,
    boldWhenSelected: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .tvFocusHighlight()
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (boldWhenSelected && selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

/** 跨模块共享滑块设置行（实时回调版本，支持 TV 方向键步进）。 */
@Composable
fun UvUSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    horizontalPadding: Dp = 16.dp,
    verticalPadding: Dp = 8.dp,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(valueLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        val clamped = value.coerceIn(valueRange.start, valueRange.endInclusive)
        Slider(
            value = clamped,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier
                .fillMaxWidth()
                .tvFocusHighlight()
                .tvSliderDpadStep(clamped, valueRange, steps) { next ->
                    onValueChange(next)
                    onValueChangeFinished?.invoke()
                },
        )
    }
}

/**
 * 跨模块共享滑块设置行（拖动本地预览、松手或 TV 防抖提交，适用于播放设置抽屉与弹幕快捷设置）：
 * - TV 端自动走 `UvUTvStepperRow`（统一 10-Foot 步进器视觉与左右微调）+ 200ms 防抖提交（失焦/离屏立即 flush，防 20Hz 写盘）；
 * - 手机端走标准 Material3 `UvUSliderRow`。
 */
@Composable
fun UvUDeferredSliderRow(
    title: String,
    valueLabel: (Float) -> String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onCommitValue: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    horizontalPadding: Dp = 0.dp,
    verticalPadding: Dp = 4.dp,
    isTv: Boolean = rememberIsTvDevice(),
) {
    var local by remember { mutableFloatStateOf(value) }
    val latestOnCommit by rememberUpdatedState(onCommitValue)
    val scope = rememberCoroutineScope()
    var commitJob by remember { mutableStateOf<Job?>(null) }
    var pendingCommitValue by remember { mutableStateOf<Float?>(null) }

    fun flushPendingCommit() {
        commitJob?.cancel()
        commitJob = null
        val pending = pendingCommitValue ?: return
        pendingCommitValue = null
        latestOnCommit(pending)
    }

    LaunchedEffect(value) {
        if (pendingCommitValue == null) {
            local = value
        }
    }

    DisposableEffect(Unit) {
        onDispose { flushPendingCommit() }
    }

    if (isTv) {
        UvUTvStepperRow(
            title = title,
            valueLabel = valueLabel(local),
            value = local,
            valueRange = valueRange,
            steps = steps,
            horizontalPadding = horizontalPadding,
            onValueChange = { next ->
                local = next
                pendingCommitValue = next
                commitJob?.cancel()
                commitJob = scope.launch {
                    delay(200L)
                    flushPendingCommit()
                }
            },
            modifier = modifier.onFocusChanged { focusState ->
                if (!focusState.isFocused && pendingCommitValue != null) {
                    flushPendingCommit()
                }
            },
        )
    } else {
        UvUSliderRow(
            title = title,
            valueLabel = valueLabel(local),
            value = local,
            valueRange = valueRange,
            onValueChange = { local = it },
            modifier = modifier,
            steps = steps,
            onValueChangeFinished = { latestOnCommit(local) },
            horizontalPadding = horizontalPadding,
            verticalPadding = verticalPadding,
        )
    }
}

/** 跨模块共享单行文本输入行（TV 下自动采用延迟编辑态，避免 D-Pad 焦点死锁）。 */
@Composable
fun UvUTextInputRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: @Composable (() -> Unit)? = null,
) {
    val focusManager = LocalFocusManager.current
    TvFriendlyOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        trailingIcon = trailingIcon,
        visualTransformation = visualTransformation,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(
            onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    )
}
