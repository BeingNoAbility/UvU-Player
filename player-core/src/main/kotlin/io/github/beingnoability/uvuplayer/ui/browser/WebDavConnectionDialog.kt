package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.toDisplayMessage
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavSource
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class WebDavDialogSession(
    val form: AddWebDavConnectionState,
    private val context: Context,
    private val scope: CoroutineScope,
    private val onConfirm: (WebDavConnection, Boolean) -> Unit,
    private val onDismiss: () -> Unit,
) {
    var urlTouched by mutableStateOf(false)
    var passwordVisible by mutableStateOf(false)
    var isTesting by mutableStateOf(false)
    var testResult by mutableStateOf<ConnectionTestResult?>(null)
    var testHint by mutableStateOf<String?>(null)
    private var testJob: Job? = null

    val showUrlError: Boolean get() = urlTouched && !form.urlValidation.isValid

    fun resetTestFeedback() {
        testResult = null
        testHint = null
    }

    fun cancelTest() {
        testJob?.cancel()
        testJob = null
        isTesting = false
    }

    fun safeDismiss(busy: Boolean) {
        if (!busy) {
            cancelTest()
            onDismiss()
        }
    }

    fun submit() {
        cancelTest()
        form.requestSubmit()?.let { submission ->
            onConfirm(submission.connection, submission.allowCleartext)
        }
    }

    fun confirmCleartext() {
        cancelTest()
        form.confirmCleartext()?.let { submission ->
            onConfirm(submission.connection, submission.allowCleartext)
        }
    }

    fun runConnectionTest(busy: Boolean) {
        if (busy || isTesting) return
        val draft = form.buildDraftForTest()
        if (draft == null) {
            urlTouched = true
            testResult = null
            testHint = form.customHeadersError ?: form.urlValidation.errorMessage
                ?: context.localizedStringOrFallback(
                    R.string.ui_webdav_invalid_url_hint,
                    "Please enter a valid server URL first",
                )
            return
        }
        resetTestFeedback()
        isTesting = true
        testJob?.cancel()
        testJob = scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    WebDavSource(draft).testConnectionDetailed()
                }
                testResult = res
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                testResult = ConnectionTestResult.Unreachable(err.message?.take(120))
            } finally {
                isTesting = false
            }
        }
    }
}

@Composable
internal fun AddWebDavConnectionDialog(
    onConfirm: (WebDavConnection, Boolean) -> Unit,
    onDismiss: () -> Unit,
    initialConnection: WebDavConnection? = null,
    busy: Boolean = false,
    operationError: String? = null,
) {
    val context = LocalContext.current
    val isTv = rememberIsTvDevice()
    val scope = rememberCoroutineScope()
    val session = remember(initialConnection, context, scope) {
        WebDavDialogSession(
            form = AddWebDavConnectionState(initialConnection),
            context = context,
            scope = scope,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
    val initialFocusRequester = remember { FocusRequester() }

    DisposableEffect(session) {
        onDispose { session.cancelTest() }
    }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { initialFocusRequester.requestFocus() }
        }
    }

    session.form.pendingCleartextConnection?.let {
        WebDavCleartextConfirmDialog(
            busy = busy,
            operationError = operationError,
            onConfirm = session::confirmCleartext,
            onDismiss = session.form::returnToForm,
        )
        return
    }

    val titleText = stringResource(
        if (initialConnection == null) R.string.ui_webdav_add_title else R.string.ui_webdav_edit_title,
    )
    val credentialUnavailable = initialConnection?.credentialUnavailable == true

    if (isTv) {
        TvWebDavConnectionDialog(
            titleText = titleText,
            session = session,
            busy = busy,
            operationError = operationError,
            credentialUnavailable = credentialUnavailable,
            initialFocusRequester = initialFocusRequester,
        )
    } else {
        PhoneWebDavConnectionDialog(
            titleText = titleText,
            session = session,
            busy = busy,
            operationError = operationError,
            credentialUnavailable = credentialUnavailable,
        )
    }
}

@Composable
private fun WebDavCleartextConfirmDialog(
    busy: Boolean,
    operationError: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_webdav_cleartext_title)) },
        text = {
            Column {
                Text(stringResource(R.string.ui_webdav_cleartext_body))
                if (operationError != null) {
                    Text(
                        operationError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !busy,
                modifier = Modifier.tvFocusHighlight(),
            ) { Text(stringResource(R.string.ui_webdav_cleartext_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_back))
            }
        },
    )
}

@Composable
private fun TvWebDavConnectionDialog(
    titleText: String,
    session: WebDavDialogSession,
    busy: Boolean,
    operationError: String?,
    credentialUnavailable: Boolean,
    initialFocusRequester: FocusRequester,
) {
    val maxHeight = rememberWindowContainerHeightDp() * 0.84f
    val focusManager = LocalFocusManager.current
    // TV 双列网格先 Next 再 Down，避免第一行左列直接越过右列
    val moveNext = {
        focusManager.moveFocus(FocusDirection.Next) || focusManager.moveFocus(FocusDirection.Down)
    }
    Dialog(
        onDismissRequest = { session.safeDismiss(busy) },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = UvUShapes.extraLarge,
            modifier = Modifier
                .widthIn(min = 520.dp, max = 660.dp)
                .heightIn(max = maxHeight)
                .padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                Text(text = titleText, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .imePadding(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvWebDavFormFields(
                        session = session,
                        busy = busy,
                        initialFocusRequester = initialFocusRequester,
                        moveNext = moveNext,
                    )
                    WebDavEditAndTlsOptions(
                        form = session.form,
                        busy = busy,
                        isTv = true,
                        onResetTest = { session.testResult = null },
                    )
                    WebDavAdvancedHeadersFoldout(
                        form = session.form,
                        busy = busy,
                        onResetTest = session::resetTestFeedback,
                    )
                    WebDavDialogFeedback(
                        session = session,
                        credentialUnavailable = credentialUnavailable,
                        operationError = operationError,
                        addTopPadding = false,
                    )
                }
                Spacer(Modifier.height(12.dp))
                WebDavDialogFooterRow(
                    isTv = true,
                    busy = busy,
                    isTesting = session.isTesting,
                    canTest = true,
                    canSubmit = session.form.canSubmit,
                    onTest = { session.runConnectionTest(busy) },
                    onDismiss = { session.safeDismiss(busy) },
                    onSubmit = session::submit,
                )
            }
        }
    }
}

@Composable
private fun TvWebDavFormFields(
    session: WebDavDialogSession,
    busy: Boolean,
    initialFocusRequester: FocusRequester,
    moveNext: () -> Boolean,
) {
    val form = session.form
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvFriendlyOutlinedTextField(
            value = form.name,
            onValueChange = { form.name = it },
            modifier = Modifier.weight(0.85f).focusRequester(initialFocusRequester),
            label = { Text(stringResource(R.string.ui_webdav_field_name)) },
            config = TvTextFieldConfig(
                enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { moveNext() }),
            ),
        )
        WebDavUrlField(
            session = session,
            busy = busy,
            isTv = true,
            moveNext = moveNext,
            modifier = Modifier.weight(1.35f),
        )
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvFriendlyOutlinedTextField(
            value = form.username,
            onValueChange = {
                session.testResult = null
                form.username = it
            },
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.ui_conn_field_username)) },
            config = TvTextFieldConfig(
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { moveNext() }),
            ),
        )
        WebDavPasswordField(
            session = session,
            busy = busy,
            isTv = true,
            moveNext = moveNext,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PhoneWebDavConnectionDialog(
    titleText: String,
    session: WebDavDialogSession,
    busy: Boolean,
    operationError: String?,
    credentialUnavailable: Boolean,
) {
    AlertDialog(
        onDismissRequest = { session.safeDismiss(busy) },
        title = { Text(titleText) },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
            ) {
                PhoneWebDavFormFields(session = session, busy = busy)
                WebDavEditAndTlsOptions(
                    form = session.form,
                    busy = busy,
                    isTv = false,
                    onResetTest = { session.testResult = null },
                )
                WebDavAdvancedHeadersFoldout(
                    form = session.form,
                    busy = busy,
                    onResetTest = session::resetTestFeedback,
                )
                WebDavDialogFeedback(
                    session = session,
                    credentialUnavailable = credentialUnavailable,
                    operationError = operationError,
                    addTopPadding = true,
                )
            }
        },
        confirmButton = {
            WebDavDialogFooterRow(
                isTv = false,
                busy = busy,
                isTesting = session.isTesting,
                canTest = session.form.canTest && !session.isTesting,
                canSubmit = session.form.canSubmit,
                onTest = { session.runConnectionTest(busy) },
                onDismiss = { session.safeDismiss(busy) },
                onSubmit = session::submit,
            )
        },
        dismissButton = null,
    )
}

@Composable
private fun WebDavDialogFooterRow(
    isTv: Boolean,
    busy: Boolean,
    isTesting: Boolean,
    canTest: Boolean,
    canSubmit: Boolean,
    onTest: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    val btnModifier = if (isTv) Modifier.tvFocusHighlight() else Modifier
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // TV 端测试中保持按钮 enabled = true 防失焦，仅切换文案并忽略重复点击
        TextButton(onClick = onTest, enabled = canTest && !busy, modifier = btnModifier) {
            Text(
                stringResource(if (isTesting) R.string.ui_conn_testing_button else R.string.ui_conn_test_button),
                maxLines = 1,
                softWrap = false,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = btnModifier) {
                Text(stringResource(R.string.ui_action_cancel), maxLines = 1, softWrap = false)
            }
            TextButton(onClick = onSubmit, enabled = canSubmit && !busy, modifier = btnModifier) {
                Text(
                    stringResource(if (busy) R.string.ui_action_saving else R.string.ui_action_ok),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun PhoneWebDavFormFields(
    session: WebDavDialogSession,
    busy: Boolean,
) {
    val form = session.form
    val focusManager = LocalFocusManager.current
    val moveNext = {
        focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
    }
    TvFriendlyOutlinedTextField(
        value = form.name,
        onValueChange = { form.name = it },
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        label = { Text(stringResource(R.string.ui_webdav_field_name)) },
        config = TvTextFieldConfig(
            enabled = !busy,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { moveNext() }),
        ),
    )
    WebDavUrlField(
        session = session,
        busy = busy,
        isTv = false,
        moveNext = moveNext,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
    TvFriendlyOutlinedTextField(
        value = form.username,
        onValueChange = {
            session.testResult = null
            form.username = it
        },
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        label = { Text(stringResource(R.string.ui_conn_field_username)) },
        config = TvTextFieldConfig(
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { moveNext() }),
        ),
    )
    WebDavPasswordField(
        session = session,
        busy = busy,
        isTv = false,
        moveNext = moveNext,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

@Composable
private fun WebDavUrlField(
    session: WebDavDialogSession,
    busy: Boolean,
    isTv: Boolean,
    moveNext: () -> Boolean,
    modifier: Modifier,
) {
    val form = session.form
    val urlValidation = form.urlValidation
    TvFriendlyOutlinedTextField(
        value = form.baseUrl,
        onValueChange = {
            session.urlTouched = true
            session.resetTestFeedback()
            form.baseUrl = it
        },
        modifier = modifier,
        label = { Text(stringResource(R.string.ui_webdav_field_url)) },
        supportingText = when {
            session.showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
            urlValidation.requiresCleartextConfirmation -> ({
                Text(stringResource(if (isTv) R.string.ui_webdav_http_warning_short else R.string.ui_webdav_http_warning))
            })
            else -> null
        },
        config = TvTextFieldConfig(
            enabled = !busy,
            isError = session.showUrlError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { moveNext() }),
        ),
    )
}

@Composable
private fun WebDavPasswordField(
    session: WebDavDialogSession,
    busy: Boolean,
    isTv: Boolean,
    moveNext: () -> Boolean,
    modifier: Modifier,
) {
    val form = session.form
    val labelRes = when {
        !form.isEditing -> R.string.ui_conn_field_password
        isTv -> R.string.ui_conn_field_password_keep_short
        else -> R.string.ui_conn_field_password_keep
    }
    TvFriendlyOutlinedTextField(
        value = form.password,
        onValueChange = {
            session.testResult = null
            form.password = it
            if (it.isNotEmpty()) form.useEmptyPassword = false
        },
        modifier = modifier,
        label = { Text(stringResource(labelRes)) },
        trailingIcon = {
            WebDavPasswordEyeButton(
                visible = session.passwordVisible,
                enabled = !busy && !form.useEmptyPassword,
                onToggle = { session.passwordVisible = !session.passwordVisible },
            )
        },
        config = TvTextFieldConfig(
            enabled = !busy && !form.useEmptyPassword,
            visualTransformation = if (session.passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = { if (form.canSubmit && !busy) session.submit() else moveNext() },
            ),
        ),
    )
}

@Composable
private fun WebDavEditAndTlsOptions(
    form: AddWebDavConnectionState,
    busy: Boolean,
    isTv: Boolean,
    onResetTest: () -> Unit,
) {
    if (form.isEditing) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isTv) Modifier.focusGroup().tvFocusHighlight() else Modifier)
                .toggleable(
                    value = form.useEmptyPassword,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = {
                        form.useEmptyPassword = it
                        onResetTest()
                    },
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = form.useEmptyPassword, onCheckedChange = null, enabled = !busy)
            Text(
                stringResource(
                    if (isTv) R.string.ui_webdav_use_empty_password_anonymous else R.string.ui_conn_use_empty_password,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    if (form.isHttpsScheme) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isTv) Modifier.focusGroup().tvFocusHighlight() else Modifier)
                .toggleable(
                    value = form.allowInsecureTls,
                    enabled = !busy,
                    role = Role.Switch,
                    onValueChange = {
                        form.allowInsecureTls = it
                        onResetTest()
                    },
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.ui_webdav_allow_self_signed),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = form.allowInsecureTls, onCheckedChange = null, enabled = !busy)
        }
        Text(
            stringResource(
                if (isTv) R.string.ui_webdav_self_signed_hint_tv else R.string.ui_webdav_self_signed_hint,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WebDavDialogFeedback(
    session: WebDavDialogSession,
    credentialUnavailable: Boolean,
    operationError: String?,
    addTopPadding: Boolean,
) {
    val context = LocalContext.current
    val currentTestResult = session.testResult
    val testFeedbackText: String? = when {
        session.isTesting -> stringResource(R.string.ui_conn_testing_status)
        currentTestResult != null -> currentTestResult.toDisplayMessage(
            context,
            isWebDavHttps = session.form.isHttpsScheme,
        )
        else -> session.testHint
    }
    val testFeedbackColor: Color = when (currentTestResult) {
        ConnectionTestResult.Success -> MaterialTheme.colorScheme.primary
        null -> if (session.testHint != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    if (credentialUnavailable) {
        Text(
            stringResource(R.string.ui_conn_credential_reenter_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    testFeedbackText?.let { feedback ->
        Text(
            text = feedback,
            style = MaterialTheme.typography.bodySmall,
            color = testFeedbackColor,
            modifier = if (addTopPadding) Modifier.padding(top = 6.dp) else Modifier,
        )
    }
    if (operationError != null) {
        Text(
            operationError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = if (addTopPadding) Modifier.padding(top = 4.dp) else Modifier,
        )
    }
}

@Composable
private fun WebDavPasswordEyeButton(
    visible: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    IconButton(
        onClick = onToggle,
        enabled = enabled,
        modifier = Modifier.tvFocusHighlight(),
    ) {
        Icon(
            imageVector = if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = stringResource(
                if (visible) R.string.ui_conn_hide_password else R.string.ui_conn_show_password,
            ),
        )
    }
}

@Composable
private fun WebDavAdvancedHeadersFoldout(
    form: AddWebDavConnectionState,
    busy: Boolean,
    onResetTest: () -> Unit,
) {
    var expanded by remember(form) { mutableStateOf(form.hasCustomHeadersConfigured) }
    val summary = if (form.hasCustomHeadersConfigured) {
        stringResource(R.string.ui_webdav_headers_configured_summary, form.customHeadersParse.headers.size)
    } else {
        stringResource(R.string.ui_webdav_headers_default_summary)
    }
    UvUAdvancedFoldout(
        title = stringResource(R.string.ui_webdav_headers_title),
        summary = summary,
        expanded = expanded,
        onToggle = { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TvFriendlyOutlinedTextField(
                value = form.customUserAgent,
                onValueChange = {
                    form.customUserAgent = it
                    onResetTest()
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.ui_webdav_custom_ua_label)) },
                config = TvTextFieldConfig(
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                ),
            )
            TvFriendlyOutlinedTextField(
                value = form.extraHeadersText,
                onValueChange = {
                    form.extraHeadersText = it
                    onResetTest()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 140.dp),
                label = { Text(stringResource(R.string.ui_webdav_extra_headers_label)) },
                supportingText = {
                    Text(
                        form.customHeadersError
                            ?: stringResource(R.string.ui_webdav_extra_headers_hint),
                    )
                },
                config = TvTextFieldConfig(
                    enabled = !busy,
                    isError = form.customHeadersError != null,
                    singleLine = false,
                ),
            )
        }
    }
}
