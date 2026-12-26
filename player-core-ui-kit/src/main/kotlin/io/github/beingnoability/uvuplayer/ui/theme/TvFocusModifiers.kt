package io.github.beingnoability.uvuplayer.ui.theme

import android.content.res.Configuration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice

/**
 * 统一的 Material3 三通道 D-Pad 焦点外框高亮修饰符（轻量 `Modifier.Node` 实现，零 `composed {}` 重组开销）：
 * 1. 匹配组件圆角的 2.5dp 亮环（内缩 `strokeWidth / 2f` 防止裁切）；
 * 2. 柔和容器底色提亮（`focusedContainerAlpha`）；
 * 3. 可选微缩放 + `zIndex` 浮层（仅当 `scaleOnFocus != 1f` 时走 `placeWithLayer`，
 *    默认 `1f` 走零图层 `place(0, 0)`，绝不对 `PlayerVideoSurface` 任何祖先套 `graphicsLayer`）。
 */
public fun Modifier.tvFocusHighlight(
    shape: Shape = RoundedCornerShape(10.dp),
    focusedColor: Color? = null,
    scaleOnFocus: Float = 1f,
    focusedContainerAlpha: Float = 0.08f,
): Modifier = this
    // 外层仅在 scaleOnFocus != 1f 时分配 placeWithLayer 缩放容器，与内层 DrawModifierNode 严格分离，
    // 防止单节点同时实现 Layout+Draw 时被子层 RenderNode 覆盖焦点描边。
    .then(if (scaleOnFocus != 1f) TvFocusScaleElement(scaleOnFocus) else Modifier)
    .then(
        TvFocusDrawElement(
            shape = shape,
            focusedColor = focusedColor,
            focusedContainerAlpha = focusedContainerAlpha,
        ),
    )

private data class TvFocusScaleElement(
    val scaleOnFocus: Float,
) : ModifierNodeElement<TvFocusScaleNode>() {
    override fun create(): TvFocusScaleNode = TvFocusScaleNode(scaleOnFocus)

    override fun update(node: TvFocusScaleNode) {
        if (node.scaleOnFocus != scaleOnFocus) {
            node.scaleOnFocus = scaleOnFocus
            node.invalidatePlacement()
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvFocusScale"
        properties["scaleOnFocus"] = scaleOnFocus
    }
}

private class TvFocusScaleNode(
    var scaleOnFocus: Float,
) : Modifier.Node(),
    FocusEventModifierNode,
    LayoutModifierNode {

    private var isFocused: Boolean = false

    override fun onFocusEvent(focusState: FocusState) {
        val next = focusState.isFocused || focusState.hasFocus
        if (isFocused != next) {
            isFocused = next
            invalidatePlacement()
        }
    }

    override fun onDetach() {
        isFocused = false
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            val targetScale = if (isFocused) scaleOnFocus else 1f
            val targetZ = if (isFocused) 1f else 0f
            placeable.placeWithLayer(0, 0, zIndex = targetZ) {
                scaleX = targetScale
                scaleY = targetScale
            }
        }
    }
}

private data class TvFocusDrawElement(
    val shape: Shape,
    val focusedColor: Color?,
    val focusedContainerAlpha: Float,
) : ModifierNodeElement<TvFocusDrawNode>() {
    override fun create(): TvFocusDrawNode = TvFocusDrawNode(
        shape = shape,
        focusedColor = focusedColor,
        focusedContainerAlpha = focusedContainerAlpha,
    )

    override fun update(node: TvFocusDrawNode) {
        val drawChanged = node.shape != shape ||
            node.focusedColor != focusedColor ||
            node.focusedContainerAlpha != focusedContainerAlpha
        if (drawChanged) {
            node.shape = shape
            node.focusedColor = focusedColor
            node.focusedContainerAlpha = focusedContainerAlpha
            node.invalidateDraw()
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvFocusHighlight"
        properties["shape"] = shape
        properties["focusedColor"] = focusedColor
        properties["focusedContainerAlpha"] = focusedContainerAlpha
    }
}

internal enum class TvConfirmKeyDecision {
    PASS,
    CONSUME,
}

internal fun isTvConfirmKey(key: Key): Boolean =
    key == Key.DirectionCenter ||
        key == Key.Enter ||
        key == Key.NumPadEnter ||
        key == Key.Spacebar

/**
 * 遥控器确认键对称守卫：
 * 仅允许在本节点已获焦且亲历 `repeatCount == 0` 初始 `KeyDown` 后的同键同按压序列（`downTime` 一致）
 * 连发与 `KeyUp` 放行；当长按唤起独立弹窗或跨窗口/跨节点切焦时，新获焦节点从未收到过该次按下的初始
 * `KeyDown`（旧窗口节点即使未收到 `onFocusEvent(false)` 也与后续新按压 `downTime` 不匹配），直接吞掉
 * 遗留的 `repeatCount > 0` `KeyDown` 与松手 `KeyUp`，彻底根除 Compose `FocusOwnerImpl.validateKeyEvent`
 * 与 `AbstractClickableNode` 未校验 `repeatCount == 0` 导致松手立即误触发首个按钮点击的通病。
 */
internal class TvConfirmKeySymmetryGuard {
    private var armedKeyCode: Long? = null
    private var armedDownTime: Long? = null

    fun onFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) reset()
    }

    fun reset() {
        armedKeyCode = null
        armedDownTime = null
    }

    fun onPreviewKey(
        key: Key,
        eventType: KeyEventType,
        repeatCount: Int,
        downTime: Long,
        hasModifiers: Boolean,
    ): TvConfirmKeyDecision {
        if (hasModifiers || !isTvConfirmKey(key)) return TvConfirmKeyDecision.PASS
        val code = key.keyCode
        return when (eventType) {
            KeyEventType.KeyDown -> {
                if (repeatCount == 0) {
                    armedKeyCode = code
                    armedDownTime = downTime
                    TvConfirmKeyDecision.PASS
                } else if (armedKeyCode == code && armedDownTime == downTime) {
                    TvConfirmKeyDecision.PASS
                } else {
                    TvConfirmKeyDecision.CONSUME
                }
            }
            KeyEventType.KeyUp -> {
                if (armedKeyCode == code && armedDownTime == downTime) {
                    reset()
                    TvConfirmKeyDecision.PASS
                } else {
                    TvConfirmKeyDecision.CONSUME
                }
            }
            else -> TvConfirmKeyDecision.PASS
        }
    }
}

private class TvFocusDrawNode(
    var shape: Shape,
    var focusedColor: Color?,
    var focusedContainerAlpha: Float,
) : Modifier.Node(),
    FocusEventModifierNode,
    DrawModifierNode,
    KeyInputModifierNode,
    CompositionLocalConsumerModifierNode {

    private var isFocused: Boolean = false
    private val confirmKeyGuard = TvConfirmKeySymmetryGuard()

    override fun onFocusEvent(focusState: FocusState) {
        val next = focusState.isFocused || focusState.hasFocus
        confirmKeyGuard.onFocusChanged(next)
        if (isFocused != next) {
            isFocused = next
            invalidateDraw()
        }
    }

    override fun onDetach() {
        isFocused = false
        confirmKeyGuard.reset()
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean =
        confirmKeyGuard.onPreviewKey(
            key = event.key,
            eventType = event.type,
            repeatCount = event.nativeKeyEvent.repeatCount,
            downTime = event.nativeKeyEvent.downTime,
            hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed,
        ) == TvConfirmKeyDecision.CONSUME

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!isFocused) return
        val strokeWidthPx = 2.5.dp.toPx()
        val halfStroke = strokeWidthPx / 2f
        val insetWidth = (size.width - strokeWidthPx).coerceAtLeast(0f)
        val insetHeight = (size.height - strokeWidthPx).coerceAtLeast(0f)
        if (insetWidth <= 0f || insetHeight <= 0f) return

        val ringColor = focusedColor ?: currentValueOf(LocalUvUFocusRingColor)
        if (focusedContainerAlpha > 0f) {
            val fillOutline = shape.createOutline(
                size = size,
                layoutDirection = layoutDirection,
                density = this,
            )
            drawOutline(
                outline = fillOutline,
                color = ringColor.copy(alpha = focusedContainerAlpha),
            )
        }
        val outline = shape.createOutline(
            size = Size(insetWidth, insetHeight),
            layoutDirection = layoutDirection,
            density = this,
        )
        translate(left = halfStroke, top = halfStroke) {
            drawOutline(
                outline = outline,
                color = ringColor,
                style = Stroke(width = strokeWidthPx),
            )
        }
    }
}

public enum class TextFieldDpadAction {
    NONE,
    MOVE_DOWN_OR_NEXT,
    MOVE_UP_OR_PREVIOUS,
    ACTIVATE_IME,
}

public fun resolveTextFieldDpadAction(
    key: Key,
    eventType: KeyEventType,
    singleLine: Boolean,
    hasModifiers: Boolean = false,
    tvDeferredEditReady: Boolean = false,
): TextFieldDpadAction {
    if (hasModifiers || eventType != KeyEventType.KeyDown) {
        return TextFieldDpadAction.NONE
    }
    if (tvDeferredEditReady && (key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter)) {
        return TextFieldDpadAction.ACTIVATE_IME
    }
    if (!singleLine) {
        return TextFieldDpadAction.NONE
    }
    return when (key) {
        Key.DirectionDown -> TextFieldDpadAction.MOVE_DOWN_OR_NEXT
        Key.DirectionUp -> TextFieldDpadAction.MOVE_UP_OR_PREVIOUS
        else -> TextFieldDpadAction.NONE
    }
}

public fun resolveSliderDpadStep(
    key: Key,
    eventType: KeyEventType,
    currentValue: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    hasModifiers: Boolean = false,
): Float? {
    if (hasModifiers || eventType != KeyEventType.KeyDown) return null
    val direction = when (key) {
        Key.DirectionLeft -> -1f
        Key.DirectionRight -> 1f
        else -> return null
    }
    val span = valueRange.endInclusive - valueRange.start
    if (span <= 0f) return null
    val delta = if (steps > 0) span / (steps + 1) else span / 20f
    return (currentValue + direction * delta).coerceIn(valueRange.start, valueRange.endInclusive)
}

public fun Modifier.tvSliderDpadStep(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onStep: (Float) -> Unit,
): Modifier = composed {
    val focusManager = LocalFocusManager.current
    this.onPreviewKeyEvent { event ->
        val hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed
        if (!hasModifiers && event.type == KeyEventType.KeyDown) {
            when (event.key) {
                Key.DirectionUp -> {
                    focusManager.moveFocus(FocusDirection.Up) || focusManager.moveFocus(FocusDirection.Previous)
                    return@onPreviewKeyEvent true
                }
                Key.DirectionDown -> {
                    focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
                    return@onPreviewKeyEvent true
                }
                else -> Unit
            }
        }
        val next = resolveSliderDpadStep(
            key = event.key,
            eventType = event.type,
            currentValue = value,
            valueRange = valueRange,
            steps = steps,
            hasModifiers = hasModifiers,
        ) ?: return@onPreviewKeyEvent false
        onStep(next)
        true
    }
}
/**
 * 防止 Compose TextField 在 Android TV 单行状态下吞掉 DPAD_DOWN / DPAD_UP 导致遥控器焦点死锁。
 * 在 preview 阶段优先用 FocusManager 移出焦点；若向下寻址失败且提供了 downFocusRequester，则回退聚焦目标按钮。
 */
public fun Modifier.tvTextFieldDpadEscape(
    singleLine: Boolean = true,
    downFocusRequester: FocusRequester? = null,
): Modifier = composed {
    val focusManager = LocalFocusManager.current
    this.onPreviewKeyEvent { event ->
        val hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed
        when (
            resolveTextFieldDpadAction(
                key = event.key,
                eventType = event.type,
                singleLine = singleLine,
                hasModifiers = hasModifiers,
            )
        ) {
            TextFieldDpadAction.MOVE_DOWN_OR_NEXT -> {
                if (focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)) {
                    true
                } else if (downFocusRequester != null) {
                    runCatching { downFocusRequester.requestFocus() }.isSuccess
                } else {
                    false
                }
            }
            TextFieldDpadAction.MOVE_UP_OR_PREVIOUS -> {
                focusManager.moveFocus(FocusDirection.Up) || focusManager.moveFocus(FocusDirection.Previous)
            }
            TextFieldDpadAction.ACTIVATE_IME,
            TextFieldDpadAction.NONE -> false
        }
    }
}

/**
 * [TvFriendlyOutlinedTextField] 的行为与键盘配置对象。
 */
public data class TvTextFieldConfig(
    public val enabled: Boolean = true,
    public val readOnly: Boolean = false,
    public val isError: Boolean = false,
    public val visualTransformation: VisualTransformation = VisualTransformation.None,
    public val keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    public val keyboardActions: KeyboardActions = KeyboardActions.Default,
    public val singleLine: Boolean = true,
    public val downFocusRequester: FocusRequester? = null,
)

/**
 * TV 友好的单行输入封装：
 * - 非 TV 设备或只读/禁用状态与标准 OutlinedTextField 行为一致；
 * - Android TV 上由外层焦点容器承接 D-Pad 导航（内部 OutlinedTextField 初始 canFocus=false、readOnly=true），
 *   避免路过输入框触发 CoreTextField/输入法劫持焦点或导致 DPAD_UP/DOWN 停滞；
 *   用户按确定键（DPAD_CENTER/Enter）或点击时才激活内部输入与软键盘，按返回/完成/上下键即退出编辑态。
 */
@Composable
public fun TvFriendlyOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    config: TvTextFieldConfig = TvTextFieldConfig(),
) {
    val configuration = LocalConfiguration.current
    val isTvMode = rememberIsTvDevice() ||
        ((configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION)

    if (!isTvMode || !config.enabled || config.readOnly) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = config.enabled,
            readOnly = config.readOnly,
            label = label,
            placeholder = placeholder,
            supportingText = supportingText,
            trailingIcon = trailingIcon,
            isError = config.isError,
            visualTransformation = config.visualTransformation,
            keyboardOptions = config.keyboardOptions,
            keyboardActions = config.keyboardActions,
            singleLine = config.singleLine,
            modifier = modifier.tvTextFieldDpadEscape(
                singleLine = config.singleLine,
                downFocusRequester = config.downFocusRequester,
            ),
        )
        return
    }

    TvDeferredEditOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        label = label,
        placeholder = placeholder,
        supportingText = supportingText,
        trailingIcon = trailingIcon,
        config = config,
    )
}

@Composable
private fun TvDeferredEditOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
    label: @Composable (() -> Unit)?,
    placeholder: @Composable (() -> Unit)?,
    supportingText: @Composable (() -> Unit)?,
    trailingIcon: @Composable (() -> Unit)?,
    config: TvTextFieldConfig,
) {
    val focusManager = LocalFocusManager.current
    var tvImeEditing by remember { mutableStateOf(false) }
    var isBoxFocused by remember { mutableStateOf(false) }
    var isChildTextFieldFocused by remember { mutableStateOf(false) }
    var pendingRefocusBox by remember { mutableStateOf(false) }
    val ringColor = UvUDesignTokens.focusRingColor
    val keyboardController = LocalSoftwareKeyboardController.current
    val boxFocusRequester = remember { FocusRequester() }
    val textFieldFocusRequester = remember { FocusRequester() }
    val boxInteractionSource = remember { MutableInteractionSource() }
    val fieldInteractionSource = remember { MutableInteractionSource() }
    val boxConfirmKeyGuard = remember { TvConfirmKeySymmetryGuard() }

    val exitImeToBox: () -> Unit = {
        isChildTextFieldFocused = false
        tvImeEditing = false
        keyboardController?.hide()
        // 等下帧外层 Box 的 canFocus = !isChildTextFieldFocused 生效后再稳定落焦，避免同步 requestFocus 静默失败
        pendingRefocusBox = true
    }
    val dismissIme: () -> Unit = {
        tvImeEditing = false
        keyboardController?.hide()
    }

    LaunchedEffect(pendingRefocusBox, isChildTextFieldFocused) {
        if (pendingRefocusBox && !isChildTextFieldFocused) {
            withFrameNanos { }
            pendingRefocusBox = false
            runCatching { boxFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(fieldInteractionSource) {
        fieldInteractionSource.interactions.collect { interaction ->
            if (interaction is PressInteraction.Release && !tvImeEditing) {
                tvImeEditing = true
            }
        }
    }
    LaunchedEffect(tvImeEditing) {
        if (tvImeEditing) {
            // 等待一帧确保 canFocus = tvImeEditing 生效后再请求焦点，避免 TV 首帧竞态丢失编辑焦点
            withFrameNanos { }
            runCatching { textFieldFocusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    val wrappedActions = rememberTvWrappedKeyboardActions(
        keyboardActions = config.keyboardActions,
        onFinishImeAction = {
            if (isChildTextFieldFocused) exitImeToBox() else dismissIme()
        },
    )

    Box(
        propagateMinConstraints = true,
        modifier = modifier
            .focusRequester(boxFocusRequester)
            .focusProperties {
                // 仅当进入内部文本编辑态时禁用外层容器焦点，避免尾标密码眼标获焦时反锁外层导致左键跳过密码框。
                canFocus = !tvImeEditing
            }
            .onFocusChanged { state ->
                // 仅监听外层 Box 自身聚焦（不用 hasFocus），防止聚焦尾标密码眼标时触发双焦点环
                isBoxFocused = state.isFocused
                boxConfirmKeyGuard.onFocusChanged(state.isFocused && !tvImeEditing)
            }
            .onPreviewKeyEvent { event ->
                if (!tvImeEditing && boxConfirmKeyGuard.onPreviewKey(
                        key = event.key,
                        eventType = event.type,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        downTime = event.nativeKeyEvent.downTime,
                        hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed,
                    ) == TvConfirmKeyDecision.CONSUME
                ) {
                    return@onPreviewKeyEvent true
                }
                handleTvBoxPreviewKeyEvent(event, tvImeEditing, config, focusManager)
            }
            .clickable(
                enabled = true,
                interactionSource = boxInteractionSource,
                indication = null,
            ) {
                if (!tvImeEditing) {
                    tvImeEditing = true
                }
            },
    ) {
        // 用原生 OutlinedTextField 边框/底色直接表达外层待编辑焦点，彻底消除外框重影
        val tvFieldColors = if (isBoxFocused && !isChildTextFieldFocused) {
            OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = ringColor,
                unfocusedLabelColor = ringColor,
                unfocusedContainerColor = ringColor.copy(alpha = 0.08f),
            )
        } else {
            OutlinedTextFieldDefaults.colors()
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = true,
            readOnly = !tvImeEditing,
            label = label,
            placeholder = placeholder,
            supportingText = supportingText,
            trailingIcon = trailingIcon,
            isError = config.isError,
            visualTransformation = config.visualTransformation,
            keyboardOptions = config.keyboardOptions,
            keyboardActions = wrappedActions,
            singleLine = config.singleLine,
            colors = tvFieldColors,
            interactionSource = fieldInteractionSource,
            modifier = Modifier
                .focusRequester(textFieldFocusRequester)
                .focusProperties { canFocus = tvImeEditing }
                .onFocusChanged { state ->
                    val focusedNow = state.isFocused || state.hasFocus
                    isChildTextFieldFocused = tvImeEditing && focusedNow
                    if (!focusedNow && tvImeEditing) dismissIme()
                }
                .onPreviewKeyEvent { event ->
                    handleTvTextFieldPreviewKeyEvent(
                        event = event,
                        value = value,
                        config = config,
                        tvImeEditing = tvImeEditing,
                        focusManager = focusManager,
                        onExitToBox = exitImeToBox,
                        onDismissIme = dismissIme,
                    )
                },
        )
    }
}

@Composable
private fun rememberTvWrappedKeyboardActions(
    keyboardActions: KeyboardActions,
    onFinishImeAction: () -> Unit,
): KeyboardActions {
    val currentOnFinish by rememberUpdatedState(onFinishImeAction)
    return remember(keyboardActions) {
        KeyboardActions(
            onDone = {
                keyboardActions.onDone?.invoke(this)
                currentOnFinish()
            },
            onGo = {
                keyboardActions.onGo?.invoke(this)
                currentOnFinish()
            },
            onNext = {
                keyboardActions.onNext?.invoke(this)
                currentOnFinish()
            },
            onPrevious = {
                keyboardActions.onPrevious?.invoke(this)
                currentOnFinish()
            },
            onSearch = {
                keyboardActions.onSearch?.invoke(this)
                currentOnFinish()
            },
            onSend = {
                keyboardActions.onSend?.invoke(this)
                currentOnFinish()
            },
        )
    }
}

private fun handleTvBoxPreviewKeyEvent(
    event: KeyEvent,
    tvImeEditing: Boolean,
    config: TvTextFieldConfig,
    focusManager: FocusManager,
): Boolean {
    val downRequester = config.downFocusRequester ?: return false
    if (tvImeEditing || !config.singleLine) return false
    if (event.type != KeyEventType.KeyDown || event.key != Key.DirectionDown) return false
    val hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed
    if (hasModifiers) return false
    return focusManager.moveFocus(FocusDirection.Down) || runCatching { downRequester.requestFocus() }.isSuccess
}

private fun handleTvTextFieldPreviewKeyEvent(
    event: KeyEvent,
    value: String,
    config: TvTextFieldConfig,
    tvImeEditing: Boolean,
    focusManager: FocusManager,
    onExitToBox: () -> Unit,
    onDismissIme: () -> Unit,
): Boolean {
    val hasModifiers = event.isAltPressed || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed
    if (!hasModifiers && event.type == KeyEventType.KeyDown &&
        (event.key == Key.Back || event.key == Key.Escape) &&
        tvImeEditing
    ) {
        onExitToBox()
        return true
    }
    // 多行输入框在 TV IME 关闭后若仍驻留 tvImeEditing，允许上/下方向键在首行/末行边界自动退出编辑态防焦点死锁
    if (!hasModifiers && !config.singleLine && tvImeEditing && event.type == KeyEventType.KeyDown &&
        (event.key == Key.DirectionUp || event.key == Key.DirectionDown) &&
        value.indexOf('\n') < 0
    ) {
        val dir = if (event.key == Key.DirectionUp) FocusDirection.Up else FocusDirection.Down
        onExitToBox()
        focusManager.moveFocus(dir)
        return true
    }
    return when (
        resolveTextFieldDpadAction(
            key = event.key,
            eventType = event.type,
            singleLine = config.singleLine,
            hasModifiers = hasModifiers,
            tvDeferredEditReady = false,
        )
    ) {
        TextFieldDpadAction.MOVE_DOWN_OR_NEXT -> {
            val downRequester = config.downFocusRequester
            val moved = focusManager.moveFocus(FocusDirection.Down) ||
                focusManager.moveFocus(FocusDirection.Next) ||
                (downRequester != null && runCatching { downRequester.requestFocus() }.isSuccess)
            if (!moved) onExitToBox() else onDismissIme()
            true
        }
        TextFieldDpadAction.MOVE_UP_OR_PREVIOUS -> {
            val moved = focusManager.moveFocus(FocusDirection.Up) ||
                focusManager.moveFocus(FocusDirection.Previous)
            if (!moved) onExitToBox() else onDismissIme()
            true
        }
        TextFieldDpadAction.ACTIVATE_IME,
        TextFieldDpadAction.NONE -> false
    }
}
