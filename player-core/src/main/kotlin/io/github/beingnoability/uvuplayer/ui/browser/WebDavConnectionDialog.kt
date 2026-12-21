package io.github.beingnoability.uvuplayer.ui.browser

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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight

@Composable
internal fun AddWebDavConnectionDialog(
    onConfirm: (WebDavConnection, Boolean) -> Unit,
    onDismiss: () -> Unit,
    initialConnection: WebDavConnection? = null,
    busy: Boolean = false,
    operationError: String? = null,
) {
    val isTv = rememberIsTvDevice()
    val form = remember(initialConnection) { AddWebDavConnectionState(initialConnection) }
    var urlTouched by remember(initialConnection) { mutableStateOf(false) }
    val urlValidation = form.urlValidation
    val showUrlError = urlTouched && !urlValidation.isValid

    form.pendingCleartextConnection?.let {
        AlertDialog(
            onDismissRequest = form::returnToForm,
            title = { Text("确认使用明文 HTTP") },
            text = {
                Column {
                    Text(
                        "HTTP 不会加密传输。用户名、密码、浏览目录和视频流可能被同一网络中的设备观察或篡改。" +
                            "仅建议在可信局域网或 VPN 内使用。",
                    )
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
                        form.confirmCleartext()?.let { submission ->
                            onConfirm(submission.connection, submission.allowCleartext)
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text("仍然添加") }
            },
            dismissButton = {
                TextButton(onClick = form::returnToForm, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                    Text("返回")
                }
            },
        )
        return
    }

    val titleText = if (initialConnection == null) "添加 WebDAV 连接" else "编辑 WebDAV 连接"
    val submitAction = {
        form.requestSubmit()?.let { submission ->
            onConfirm(submission.connection, submission.allowCleartext)
        }
    }

    if (isTv) {
        val maxHeight = rememberWindowContainerHeightDp() * 0.82f
        val focusManager = LocalFocusManager.current
        val moveNext = {
            focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
        }
        Dialog(
            onDismissRequest = { if (!busy) onDismiss() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = UvUShapes.extraLarge,
                modifier = Modifier
                    .widthIn(min = 520.dp, max = 640.dp)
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
                                label = { Text("名称(别名)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                modifier = Modifier.weight(0.85f),
                            )
                            TvFriendlyOutlinedTextField(
                                value = form.baseUrl,
                                onValueChange = {
                                    urlTouched = true
                                    form.baseUrl = it
                                },
                                label = { Text("服务器地址") },
                                singleLine = true,
                                isError = showUrlError,
                                supportingText = when {
                                    showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                                    urlValidation.requiresCleartextConfirmation -> ({
                                        Text("HTTP 为明文连接，保存前需确认")
                                    })
                                    else -> null
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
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
                                onValueChange = { form.username = it },
                                label = { Text("用户名") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                modifier = Modifier.weight(1f),
                            )
                            TvFriendlyOutlinedTextField(
                                value = form.password,
                                onValueChange = { form.password = it },
                                label = { Text("密码") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        if (form.canSubmit && !busy) submitAction() else moveNext()
                                    },
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (initialConnection?.credentialUnavailable == true) {
                            Text(
                                "凭据已失效，请重新输入密码后保存",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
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
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                            Text("取消")
                        }
                        TextButton(
                            onClick = { submitAction() },
                            enabled = form.canSubmit && !busy,
                            modifier = Modifier.tvFocusHighlight(),
                        ) { Text("确定") }
                    }
                }
            }
        }
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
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
                    label = { Text("名称(别名)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.baseUrl,
                    onValueChange = {
                        urlTouched = true
                        form.baseUrl = it
                    },
                    label = { Text("服务器地址") },
                    singleLine = true,
                    isError = showUrlError,
                    supportingText = when {
                        showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                        urlValidation.requiresCleartextConfirmation -> ({
                            Text("HTTP 为明文连接，保存前需要单独确认风险")
                        })
                        else -> null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.username,
                    onValueChange = { form.username = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                TvFriendlyOutlinedTextField(
                    value = form.password,
                    onValueChange = { form.password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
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
                if (initialConnection?.credentialUnavailable == true) {
                    Text(
                        "凭据已失效，请重新输入密码后保存",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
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
        },
        confirmButton = {
            TextButton(
                onClick = { submitAction() },
                enabled = form.canSubmit && !busy,
                modifier = Modifier.tvFocusHighlight(),
            ) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight()) { Text("取消") }
        },
    )
}
