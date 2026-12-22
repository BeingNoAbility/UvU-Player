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
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val form = remember(initialConnection) { AddWebDavConnectionState(initialConnection) }
    var urlTouched by remember(initialConnection) { mutableStateOf(false) }
    var passwordVisible by remember(initialConnection) { mutableStateOf(false) }
    var isTesting by remember(initialConnection) { mutableStateOf(false) }
    var testResult by remember(initialConnection) { mutableStateOf<ConnectionTestResult?>(null) }
    var testHint by remember(initialConnection) { mutableStateOf<String?>(null) }
    var testJob by remember(initialConnection) { mutableStateOf<Job?>(null) }
    val initialFocusRequester = remember { FocusRequester() }

    val urlValidation = form.urlValidation
    val showUrlError = urlTouched && !urlValidation.isValid

    fun cancelTest() {
        testJob?.cancel()
        testJob = null
        isTesting = false
    }

    DisposableEffect(Unit) {
        onDispose { cancelTest() }
    }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { initialFocusRequester.requestFocus() }
        }
    }

    fun runConnectionTest() {
        if (busy || isTesting) return
        val draft = form.buildDraftForTest()
        if (draft == null) {
            urlTouched = true
            testResult = null
            testHint = form.customHeadersError ?: urlValidation.errorMessage
                ?: context.localizedStringOrFallback(
                    R.string.ui_webdav_invalid_url_hint,
                    "Please enter a valid server URL first",
                )
            return
        }
        testResult = null
        testHint = null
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

    val safeDismiss: () -> Unit = {
        if (!busy) {
            cancelTest()
            onDismiss()
        }
    }

    form.pendingCleartextConnection?.let {
        AlertDialog(
            onDismissRequest = form::returnToForm,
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
                    onClick = {
                        cancelTest()
                        form.confirmCleartext()?.let { submission ->
                            onConfirm(submission.connection, submission.allowCleartext)
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_webdav_cleartext_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = form::returnToForm, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_action_back))
                }
            },
        )
        return
    }

    val titleText = stringResource(
        if (initialConnection == null) R.string.ui_webdav_add_title else R.string.ui_webdav_edit_title,
    )
    val submitAction = {
        cancelTest()
        form.requestSubmit()?.let { submission ->
            onConfirm(submission.connection, submission.allowCleartext)
        }
    }

    val testFeedbackText: String? = when {
        isTesting -> stringResource(R.string.ui_conn_testing_status)
        testResult != null -> testResult!!.toDisplayMessage(context, isWebDavHttps = form.isHttpsScheme)
        else -> testHint
    }
    val testFeedbackColor = when (testResult) {
        ConnectionTestResult.Success -> MaterialTheme.colorScheme.primary
        null -> if (testHint != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }

    val passwordEyeIcon: @Composable () -> Unit = {
        IconButton(
            onClick = { passwordVisible = !passwordVisible },
            enabled = !busy && !form.useEmptyPassword,
            modifier = Modifier.tvFocusHighlight(),
        ) {
            Icon(
                imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                contentDescription = stringResource(
                    if (passwordVisible) R.string.ui_conn_hide_password else R.string.ui_conn_show_password,
                ),
            )
        }
    }

    if (isTv) {
        val maxHeight = rememberWindowContainerHeightDp() * 0.84f
        val focusManager = LocalFocusManager.current
        // TV 双列网格先 Next 再 Down，避免第一行左列直接越过右列
        val moveNext = {
            focusManager.moveFocus(FocusDirection.Next) || focusManager.moveFocus(FocusDirection.Down)
        }
        Dialog(
            onDismissRequest = safeDismiss,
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TvFriendlyOutlinedTextField(
                                value = form.name,
                                onValueChange = { form.name = it },
                                label = { Text(stringResource(R.string.ui_webdav_field_name)) },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                modifier = Modifier.weight(0.85f).focusRequester(initialFocusRequester),
                            )
                            TvFriendlyOutlinedTextField(
                                value = form.baseUrl,
                                onValueChange = {
                                    urlTouched = true
                                    testResult = null
                                    testHint = null
                                    form.baseUrl = it
                                },
                                label = { Text(stringResource(R.string.ui_webdav_field_url)) },
                                singleLine = true,
                                enabled = !busy,
                                isError = showUrlError,
                                supportingText = when {
                                    showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                                    urlValidation.requiresCleartextConfirmation -> ({
                                        Text(stringResource(R.string.ui_webdav_http_warning_short))
                                    })
                                    else -> null
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                modifier = Modifier.weight(1.35f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TvFriendlyOutlinedTextField(
                                value = form.username,
                                onValueChange = {
                                    testResult = null
                                    form.username = it
                                },
                                label = { Text(stringResource(R.string.ui_conn_field_username)) },
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                modifier = Modifier.weight(1f),
                            )
                            TvFriendlyOutlinedTextField(
                                value = form.password,
                                onValueChange = {
                                    testResult = null
                                    form.password = it
                                    if (it.isNotEmpty()) form.useEmptyPassword = false
                                },
                                label = {
                                    Text(
                                        stringResource(
                                            if (form.isEditing) {
                                                R.string.ui_conn_field_password_keep_short
                                            } else {
                                                R.string.ui_conn_field_password
                                            },
                                        ),
                                    )
                                },
                                singleLine = true,
                                enabled = !busy && !form.useEmptyPassword,
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = passwordEyeIcon,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        if (form.canSubmit && !busy) submitAction() else moveNext()
                                    },
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (form.isEditing) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusGroup()
                                    .tvFocusHighlight()
                                    .toggleable(
                                        value = form.useEmptyPassword,
                                        enabled = !busy,
                                        role = Role.Checkbox,
                                        onValueChange = {
                                            form.useEmptyPassword = it
                                            testResult = null
                                        },
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = form.useEmptyPassword, onCheckedChange = null, enabled = !busy)
                                Text(
                                    stringResource(R.string.ui_webdav_use_empty_password_anonymous),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                        if (form.isHttpsScheme) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusGroup()
                                    .tvFocusHighlight()
                                    .toggleable(
                                        value = form.allowInsecureTls,
                                        enabled = !busy,
                                        role = Role.Switch,
                                        onValueChange = {
                                            form.allowInsecureTls = it
                                            testResult = null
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
                                stringResource(R.string.ui_webdav_self_signed_hint_tv),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        WebDavAdvancedHeadersFoldout(
                            form = form,
                            busy = busy,
                            isTv = true,
                            onResetTest = {
                                testResult = null
                                testHint = null
                            },
                        )
                        if (initialConnection?.credentialUnavailable == true) {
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
                            )
                        }
                        if (operationError != null) {
                            Text(
                                operationError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // TV 端测试中保持按钮 enabled = true 防失焦，仅切换文案并忽略重复点击
                        TextButton(
                            onClick = ::runConnectionTest,
                            enabled = !busy,
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Text(
                                stringResource(
                                    if (isTesting) R.string.ui_conn_testing_button else R.string.ui_conn_test_button,
                                ),
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = safeDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                                Text(stringResource(R.string.ui_action_cancel))
                            }
                            TextButton(
                                onClick = { submitAction() },
                                enabled = form.canSubmit && !busy,
                                modifier = Modifier.tvFocusHighlight(),
                            ) {
                                Text(
                                    stringResource(
                                        if (busy) R.string.ui_action_saving else R.string.ui_action_ok,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    AlertDialog(
        onDismissRequest = safeDismiss,
        title = { Text(titleText) },
        text = {
            val focusManager = LocalFocusManager.current
            val moveNext = {
                focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
            }
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
            ) {
                TvFriendlyOutlinedTextField(
                    value = form.name,
                    onValueChange = { form.name = it },
                    label = { Text(stringResource(R.string.ui_webdav_field_name)) },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.baseUrl,
                    onValueChange = {
                        urlTouched = true
                        testResult = null
                        testHint = null
                        form.baseUrl = it
                    },
                    label = { Text(stringResource(R.string.ui_webdav_field_url)) },
                    singleLine = true,
                    enabled = !busy,
                    isError = showUrlError,
                    supportingText = when {
                        showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                        urlValidation.requiresCleartextConfirmation -> ({
                            Text(stringResource(R.string.ui_webdav_http_warning))
                        })
                        else -> null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.username,
                    onValueChange = {
                        testResult = null
                        form.username = it
                    },
                    label = { Text(stringResource(R.string.ui_conn_field_username)) },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.password,
                    onValueChange = {
                        testResult = null
                        form.password = it
                        if (it.isNotEmpty()) form.useEmptyPassword = false
                    },
                    label = {
                        Text(
                            stringResource(
                                if (form.isEditing) {
                                    R.string.ui_conn_field_password_keep
                                } else {
                                    R.string.ui_conn_field_password
                                },
                            ),
                        )
                    },
                    singleLine = true,
                    enabled = !busy && !form.useEmptyPassword,
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = passwordEyeIcon,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (form.canSubmit && !busy) {
                                submitAction()
                            } else {
                                moveNext()
                            }
                        },
                    ),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                if (form.isEditing) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = form.useEmptyPassword,
                                enabled = !busy,
                                role = Role.Checkbox,
                                onValueChange = {
                                    form.useEmptyPassword = it
                                    testResult = null
                                },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = form.useEmptyPassword, onCheckedChange = null, enabled = !busy)
                        Text(stringResource(R.string.ui_conn_use_empty_password))
                    }
                }
                if (form.isHttpsScheme) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = form.allowInsecureTls,
                                enabled = !busy,
                                role = Role.Switch,
                                onValueChange = {
                                    form.allowInsecureTls = it
                                    testResult = null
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
                        stringResource(R.string.ui_webdav_self_signed_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                WebDavAdvancedHeadersFoldout(
                    form = form,
                    busy = busy,
                    isTv = false,
                    onResetTest = {
                        testResult = null
                        testHint = null
                    },
                )
                if (initialConnection?.credentialUnavailable == true) {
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
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                if (operationError != null) {
                    Text(
                        operationError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = ::runConnectionTest,
                    enabled = form.canTest && !busy && !isTesting,
                ) {
                    Text(
                        stringResource(
                            if (isTesting) R.string.ui_conn_testing_button else R.string.ui_conn_test_button,
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = safeDismiss, enabled = !busy) {
                        Text(stringResource(R.string.ui_action_cancel), maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        onClick = { submitAction() },
                        enabled = form.canSubmit && !busy,
                    ) {
                        Text(
                            stringResource(
                                if (busy) R.string.ui_action_saving else R.string.ui_action_ok,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        },
        dismissButton = null,
    )
}

@Composable
private fun WebDavAdvancedHeadersFoldout(
    form: AddWebDavConnectionState,
    busy: Boolean,
    isTv: Boolean,
    onResetTest: () -> Unit,
) {
    @Suppress("UNUSED_VARIABLE")
    val unusedIsTv = isTv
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
                label = { Text(stringResource(R.string.ui_webdav_custom_ua_label)) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            TvFriendlyOutlinedTextField(
                value = form.extraHeadersText,
                onValueChange = {
                    form.extraHeadersText = it
                    onResetTest()
                },
                label = { Text(stringResource(R.string.ui_webdav_extra_headers_label)) },
                singleLine = false,
                enabled = !busy,
                isError = form.customHeadersError != null,
                supportingText = {
                    Text(
                        form.customHeadersError
                            ?: stringResource(R.string.ui_webdav_extra_headers_hint),
                    )
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 140.dp),
            )
        }
    }
}
