package io.github.beingnoability.uvuplayer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.uikit.R
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 声明式表单「测试连接」按钮的 UI 结果模型（零 SPI / 领域耦合）。 */
public sealed interface UvUFormTestResult {
    public data class Success(val message: String) : UvUFormTestResult
    public data class Failure(val message: String) : UvUFormTestResult
}

/** 纯 UI 层声明式表单条件显隐描述符（零 SPI / 领域耦合）。 */
public data class UvUFormFieldVisibility(
    val fieldKey: String,
    val expectedValues: Set<String>,
)

public data class UvUFormChoiceOption(
    val value: String,
    val label: String,
)

public sealed interface UvUFormField {
    public val key: String
    public val label: String
    public val description: String?
    public val visibleWhen: UvUFormFieldVisibility?
    public val advanced: Boolean

    public data class Toggle(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val defaultValue: Boolean = false,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField

    public data class Text(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val defaultValue: String = "",
        val placeholder: String? = null,
        val multiline: Boolean = false,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField

    public data class Secret(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val placeholder: String? = null,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField

    public data class HttpsEndpoint(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val defaultUrl: String = "",
        val placeholder: String? = null,
        val allowSelfSignedToggleKey: String? = null,
        val allowSelfSignedLabel: String? = null,
        val allowSelfSignedDefault: Boolean = false,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField

    public data class SingleChoice(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val options: List<UvUFormChoiceOption>,
        val defaultValue: String,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField

    public data class ReorderableSet(
        override val key: String,
        override val label: String,
        override val description: String? = null,
        val options: List<UvUFormChoiceOption>,
        val defaultOrder: List<String>,
        override val visibleWhen: UvUFormFieldVisibility? = null,
        override val advanced: Boolean = false,
    ) : UvUFormField
}

internal fun UvUFormField.isVisibleFor(
    values: Map<String, String>,
    defaults: Map<String, String>,
): Boolean {
    val cond = visibleWhen ?: return true
    val current = values[cond.fieldKey] ?: defaults[cond.fieldKey].orEmpty()
    return current in cond.expectedValues
}

internal fun shouldCancelFormTestOnDraftChange(
    loaded: Boolean,
    previousDraftSnapshot: Pair<Map<String, String>, Map<String, String>>?,
    currentDraftSnapshot: Pair<Map<String, String>, Map<String, String>>,
): Boolean = loaded && previousDraftSnapshot != null && previousDraftSnapshot != currentDraftSnapshot

internal class FormConnectionTestState {
    var inProgress by mutableStateOf(false)
        private set
    var result by mutableStateOf<UvUFormTestResult?>(null)
        private set

    private var activeJob: Job? = null

    @Volatile
    private var runGeneration: Int = 0
    private val inFlightJobs = mutableListOf<Job>()

    fun cancelAndClear() {
        runGeneration++
        activeJob?.cancel()
        activeJob = null
        inProgress = false
        result = null
        synchronized(inFlightJobs) {
            inFlightJobs.removeAll { it.isCompleted }
        }
    }

    fun start(
        scope: CoroutineScope,
        callback: suspend (Map<String, String>, Map<String, String>) -> UvUFormTestResult,
        values: Map<String, String>,
        secrets: Map<String, String>,
    ) {
        val gen = ++runGeneration
        activeJob?.cancel()
        val priorJobs = synchronized(inFlightJobs) {
            inFlightJobs.removeAll { it.isCompleted }
            inFlightJobs.forEach { it.cancel() }
            inFlightJobs.toList()
        }
        inProgress = true
        result = null
        val launched = scope.launch {
            try {
                priorJobs.forEach { it.join() }
                val outcome = executeFormTestConnection(callback, values, secrets)
                if (runGeneration == gen) {
                    result = outcome
                }
            } finally {
                if (runGeneration == gen) {
                    inProgress = false
                    activeJob = null
                }
            }
        }
        if (launched.isActive && runGeneration == gen) {
            activeJob = launched
        }
        synchronized(inFlightJobs) {
            if (!launched.isCompleted) {
                inFlightJobs.add(launched)
            }
        }
    }

    suspend fun cancelAndAwaitSettled() {
        runGeneration++
        activeJob?.cancel()
        activeJob = null
        inProgress = false
        val pending = synchronized(inFlightJobs) {
            val snapshot = inFlightJobs.toList()
            inFlightJobs.clear()
            snapshot
        }
        pending.forEach { it.cancel() }
        pending.forEach { it.join() }
    }
}

/**
 * 跨扩展共享声明式表单弹窗（支持 `visibleWhen` 条件显隐、`advanced` 高级折叠、文本默认恢复、密钥显隐与 TV D-Pad 防失焦）。
 */
@Composable
public fun UvUDeclarativeFormDialog(
    formId: String,
    title: String,
    fields: List<UvUFormField>,
    isTv: Boolean,
    loadInitial: suspend () -> Pair<Map<String, String>, Map<String, String>>,
    validate: (values: Map<String, String>, secrets: Map<String, String>) -> Map<String, String>,
    save: suspend (values: Map<String, String>, secrets: Map<String, String>) -> Unit,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
    onTestConnection: (suspend (values: Map<String, String>, secrets: Map<String, String>) -> UvUFormTestResult)? = null,
    testConnectionLabel: String? = null,
) {
    val scope = rememberCoroutineScope()
    val values = remember(formId) { mutableStateMapOf<String, String>() }
    val secrets = remember(formId) { mutableStateMapOf<String, String>() }
    val revealedSecrets = remember(formId) { mutableStateMapOf<String, Boolean>() }
    var errors by remember(formId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loaded by remember(formId) { mutableStateOf(false) }
    var saving by remember(formId) { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable(formId) { mutableStateOf(false) }
    val testState = remember(formId) { FormConnectionTestState() }
    var lastDraftSnapshot by remember(formId) { mutableStateOf<Pair<Map<String, String>, Map<String, String>>?>(null) }

    DisposableEffect(testState) { onDispose { testState.cancelAndClear() } }

    val draftSnapshot = values.toMap() to secrets.toMap()
    LaunchedEffect(loaded, draftSnapshot) {
        if (!loaded) return@LaunchedEffect
        val previous = lastDraftSnapshot
        lastDraftSnapshot = draftSnapshot
        if (shouldCancelFormTestOnDraftChange(loaded, previous, draftSnapshot)) {
            testState.cancelAndClear()
        }
    }

    val defaultMap = remember(fields) { buildFormDefaultValues(fields) }

    LaunchedEffect(formId) {
        val (v, s) = loadInitial()
        applyInitialFormValues(fields, v, s, values, secrets)
        loaded = true
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (!loaded) {
                Spacer(Modifier.size(24.dp))
            } else {
                val visibleFields = fields.filter { it.isVisibleFor(values, defaultMap) }
                val primaryFields = visibleFields.filterNot { it.advanced }
                val advancedFields = visibleFields.filter { it.advanced }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    primaryFields.forEach { field ->
                        FormFieldItem(
                            field = field,
                            values = values,
                            secrets = secrets,
                            revealedSecrets = revealedSecrets,
                            errors = errors,
                            isTv = isTv,
                            onClearError = { errors = errors - it },
                        )
                    }
                    if (advancedFields.isNotEmpty()) {
                        UvUAdvancedFoldout(
                            title = stringResource(R.string.uikit_advanced_options),
                            expanded = advancedExpanded,
                            onToggle = { advancedExpanded = !advancedExpanded },
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                advancedFields.forEach { field ->
                                    FormFieldItem(
                                        field = field,
                                        values = values,
                                        secrets = secrets,
                                        revealedSecrets = revealedSecrets,
                                        errors = errors,
                                        isTv = isTv,
                                        onClearError = { errors = errors - it },
                                    )
                                }
                            }
                        }
                    }
                    if (onTestConnection != null) {
                        FormConnectionTestBar(
                            label = testConnectionLabel ?: stringResource(R.string.uikit_test_connection),
                            inProgress = testState.inProgress,
                            result = testState.result,
                            onClick = {
                                val vMap = values.toMap()
                                val sMap = secrets.toMap()
                                val validation = validate(vMap, sMap)
                                if (validation.isNotEmpty()) {
                                    errors = validation
                                    if (fields.any { it.advanced && it.key in validation }) advancedExpanded = true
                                    testState.cancelAndClear()
                                } else {
                                    testState.start(scope, onTestConnection, vMap, sMap)
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!loaded || saving) return@TextButton
                    val vMap = values.toMap()
                    val sMap = secrets.toMap()
                    val validation = validate(vMap, sMap)
                    if (validation.isNotEmpty()) {
                        errors = validation
                        if (fields.any { it.advanced && it.key in validation }) advancedExpanded = true
                        return@TextButton
                    }
                    saving = true
                    scope.launch {
                        try {
                            testState.cancelAndAwaitSettled()
                            save(vMap, sMap)
                            onSaved()
                        } finally {
                            saving = false
                        }
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text(stringResource(R.string.uikit_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.uikit_cancel))
            }
        },
    )
}

private fun applyInitialFormValues(
    fields: List<UvUFormField>,
    loadedValues: Map<String, String>,
    loadedSecrets: Map<String, String>,
    values: MutableMap<String, String>,
    secrets: MutableMap<String, String>,
) {
    values.clear()
    values.putAll(loadedValues)
    fields.forEach { field ->
        if (field is UvUFormField.SingleChoice && field.options.isNotEmpty()) {
            val cur = values[field.key]
            if (cur == null || field.options.none { it.value == cur }) {
                values[field.key] = field.defaultValue
            }
        }
    }
    secrets.clear()
    secrets.putAll(loadedSecrets)
}

private fun buildFormDefaultValues(fields: List<UvUFormField>): Map<String, String> = buildMap {
    fields.forEach { field ->
        when (field) {
            is UvUFormField.Toggle -> put(field.key, field.defaultValue.toString())
            is UvUFormField.Text -> put(field.key, field.defaultValue)
            is UvUFormField.Secret -> Unit
            is UvUFormField.HttpsEndpoint -> {
                put(field.key, field.defaultUrl)
                field.allowSelfSignedToggleKey?.takeIf { it.isNotBlank() }?.let { tk ->
                    put(tk, field.allowSelfSignedDefault.toString())
                }
            }
            is UvUFormField.SingleChoice -> put(field.key, field.defaultValue)
            is UvUFormField.ReorderableSet -> put(field.key, field.defaultOrder.joinToString(","))
        }
    }
}

private suspend fun executeFormTestConnection(
    callback: suspend (Map<String, String>, Map<String, String>) -> UvUFormTestResult,
    values: Map<String, String>,
    secrets: Map<String, String>,
): UvUFormTestResult = try {
    callback(values, secrets)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (err: Throwable) {
    UvUFormTestResult.Failure(err.message ?: err.javaClass.simpleName)
}

@Composable
private fun FormConnectionTestBar(
    label: String,
    inProgress: Boolean,
    result: UvUFormTestResult?,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedButton(
            onClick = onClick,
            enabled = !inProgress,
            modifier = Modifier.tvFocusHighlight(),
        ) {
            if (inProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.uikit_testing_connection))
            } else {
                Text(label)
            }
        }
        when (result) {
            is UvUFormTestResult.Success -> Text(
                text = result.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            is UvUFormTestResult.Failure -> Text(
                text = result.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            null -> Unit
        }
    }
}

@Composable
private fun FormFieldItem(
    field: UvUFormField,
    values: MutableMap<String, String>,
    secrets: MutableMap<String, String>,
    revealedSecrets: MutableMap<String, Boolean>,
    errors: Map<String, String>,
    isTv: Boolean,
    onClearError: (String) -> Unit,
) {
    when (field) {
        is UvUFormField.Toggle -> {
            val checked = values[field.key]?.toBooleanStrictOrNull() ?: field.defaultValue
            UvUSwitchRow(
                title = field.label,
                subtitle = field.description,
                checked = checked,
                onCheckedChange = { values[field.key] = it.toString() },
                horizontalPadding = 0.dp,
            )
        }
        is UvUFormField.Text -> TextFormFieldItem(
            field = field,
            values = values,
            error = errors[field.key],
            onClearError = onClearError,
        )
        is UvUFormField.Secret -> SecretFormFieldItem(
            field = field,
            secrets = secrets,
            revealedSecrets = revealedSecrets,
            error = errors[field.key],
            onClearError = onClearError,
        )
        is UvUFormField.HttpsEndpoint -> HttpsEndpointFormFieldItem(
            field = field,
            values = values,
            error = errors[field.key],
            onClearError = onClearError,
        )
        is UvUFormField.SingleChoice -> SingleChoiceFormFieldItem(
            field = field,
            values = values,
        )
        is UvUFormField.ReorderableSet -> ReorderableSetFormFieldItem(
            field = field,
            values = values,
            isTv = isTv,
        )
    }
}

@Composable
private fun TextFormFieldItem(
    field: UvUFormField.Text,
    values: MutableMap<String, String>,
    error: String?,
    onClearError: (String) -> Unit,
) {
    val currentVal = values[field.key] ?: field.defaultValue
    TvFriendlyOutlinedTextField(
        value = currentVal,
        onValueChange = {
            values[field.key] = it
            onClearError(field.key)
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(field.label) },
        placeholder = field.placeholder?.let { { Text(it) } },
        config = TvTextFieldConfig(singleLine = !field.multiline),
    )
    field.description?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (field.defaultValue.isNotEmpty() && currentVal != field.defaultValue) {
        TextButton(
            onClick = {
                values[field.key] = field.defaultValue
                onClearError(field.key)
            },
            modifier = Modifier.tvFocusHighlight(),
        ) {
            Text(stringResource(R.string.uikit_reset_default))
        }
    }
    error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SecretFormFieldItem(
    field: UvUFormField.Secret,
    secrets: MutableMap<String, String>,
    revealedSecrets: MutableMap<String, Boolean>,
    error: String?,
    onClearError: (String) -> Unit,
) {
    val show = revealedSecrets[field.key] == true
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TvFriendlyOutlinedTextField(
            value = secrets[field.key].orEmpty(),
            onValueChange = {
                secrets[field.key] = it
                onClearError(field.key)
            },
            modifier = Modifier.weight(1f),
            label = { Text(field.label) },
            placeholder = field.placeholder?.let { { Text(it) } },
            config = TvTextFieldConfig(
                visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
            ),
        )
        TextButton(onClick = { revealedSecrets[field.key] = !show }, modifier = Modifier.tvFocusHighlight()) {
            Text(if (show) stringResource(R.string.uikit_secret_hide) else stringResource(R.string.uikit_secret_show))
        }
    }
    field.description?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun HttpsEndpointFormFieldItem(
    field: UvUFormField.HttpsEndpoint,
    values: MutableMap<String, String>,
    error: String?,
    onClearError: (String) -> Unit,
) {
    TvFriendlyOutlinedTextField(
        value = values[field.key] ?: field.defaultUrl,
        onValueChange = {
            values[field.key] = it
            onClearError(field.key)
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(field.label) },
        placeholder = field.placeholder?.let { { Text(it) } },
    )
    field.description?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    val toggleKey = field.allowSelfSignedToggleKey
    if (!toggleKey.isNullOrBlank()) {
        val checked = values[toggleKey]?.toBooleanStrictOrNull() ?: field.allowSelfSignedDefault
        UvUSwitchRow(
            title = field.allowSelfSignedLabel ?: toggleKey,
            checked = checked,
            onCheckedChange = { values[toggleKey] = it.toString() },
            horizontalPadding = 0.dp,
        )
    }
}

@Composable
private fun SingleChoiceFormFieldItem(
    field: UvUFormField.SingleChoice,
    values: MutableMap<String, String>,
) {
    val selected = values[field.key] ?: field.defaultValue
    Text(field.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    field.description?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        field.options.forEach { opt ->
            FilterChip(
                selected = selected == opt.value,
                onClick = { values[field.key] = opt.value },
                label = { Text(opt.label) },
                modifier = Modifier.tvFocusHighlight(),
            )
        }
    }
}

@Composable
private fun ReorderableSetFormFieldItem(
    field: UvUFormField.ReorderableSet,
    values: MutableMap<String, String>,
    isTv: Boolean,
) {
    val currentOrder = (values[field.key] ?: field.defaultOrder.joinToString(","))
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { field.defaultOrder }
    val optionLabels = field.options.associate { it.value to it.label }
    Text(field.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    field.description?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    currentOrder.forEachIndexed { idx, item ->
        val canUp = idx > 0
        val canDown = idx < currentOrder.lastIndex
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${idx + 1}. ${optionLabels[item] ?: item}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            // TV 端触顶/触底保持可聚焦不触发焦点树丢失，仅置淡色且点击无操作
            IconButton(
                enabled = isTv || canUp,
                onClick = {
                    if (canUp) {
                        val next = currentOrder.toMutableList()
                        val t = next[idx - 1]; next[idx - 1] = next[idx]; next[idx] = t
                        values[field.key] = next.joinToString(",")
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Icon(
                    Icons.Rounded.ArrowUpward,
                    contentDescription = stringResource(R.string.uikit_move_up),
                    tint = if (canUp) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                )
            }
            IconButton(
                enabled = isTv || canDown,
                onClick = {
                    if (canDown) {
                        val next = currentOrder.toMutableList()
                        val t = next[idx + 1]; next[idx + 1] = next[idx]; next[idx] = t
                        values[field.key] = next.joinToString(",")
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Icon(
                    Icons.Rounded.ArrowDownward,
                    contentDescription = stringResource(R.string.uikit_move_down),
                    tint = if (canDown) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                )
            }
        }
    }
}
