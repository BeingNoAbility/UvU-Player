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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.toDisplayMessage
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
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
            testHint = urlValidation.errorMessage ?: "请先填写合法的服务器地址"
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
                        cancelTest()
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
        cancelTest()
        form.requestSubmit()?.let { submission ->
            onConfirm(submission.connection, submission.allowCleartext)
        }
    }

    val testFeedbackText: String? = when {
        isTesting -> "正在测试连接..."
        testResult != null -> testResult!!.toDisplayMessage(isWebDavHttps = form.isHttpsScheme)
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
                contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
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
                                label = { Text("名称(别名)") },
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
                                label = { Text("服务器地址") },
                                singleLine = true,
                                enabled = !busy,
                                isError = showUrlError,
                                supportingText = when {
                                    showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                                    urlValidation.requiresCleartextConfirmation -> ({
                                        Text("HTTP 为明文连接，保存前需确认")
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
                                label = { Text("用户名") },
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
                                label = { Text(if (form.isEditing) "密码（留空不变）" else "密码") },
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
                                Text("使用空密码（切换为匿名访问）", style = MaterialTheme.typography.bodyMedium)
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
                                    "允许自签 HTTPS 证书",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(checked = form.allowInsecureTls, onCheckedChange = null, enabled = !busy)
                            }
                            Text(
                                "仅对该 WebDAV 连接生效，不影响其他网站或官方接口，建议仅用于可信局域网或自建 NAS。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (initialConnection?.credentialUnavailable == true) {
                            Text(
                                "凭据已失效，请重新输入密码后保存",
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
                        ) { Text(if (isTesting) "测试中..." else "测试连接") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = safeDismiss, enabled = !busy, modifier = Modifier.tvFocusHighlight()) {
                                Text("取消")
                            }
                            TextButton(
                                onClick = { submitAction() },
                                enabled = form.canSubmit && !busy,
                                modifier = Modifier.tvFocusHighlight(),
                            ) { Text(if (busy) "保存中..." else "确定") }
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
                    label = { Text("名称(别名)") },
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
                    label = { Text("服务器地址") },
                    singleLine = true,
                    enabled = !busy,
                    isError = showUrlError,
                    supportingText = when {
                        showUrlError -> ({ Text(urlValidation.errorMessage.orEmpty()) })
                        urlValidation.requiresCleartextConfirmation -> ({
                            Text("HTTP 为明文连接，保存前需要单独确认风险")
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
                    label = { Text("用户名") },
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
                    label = { Text(if (form.isEditing) "密码（留空保持不变）" else "密码") },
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
                        Text("使用空密码")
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
                            "允许自签 HTTPS 证书",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = form.allowInsecureTls, onCheckedChange = null, enabled = !busy)
                    }
                    Text(
                        "仅对该 WebDAV 连接生效，不会影响其他网站或官方接口，建议仅用于自建私有 NAS。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (initialConnection?.credentialUnavailable == true) {
                    Text(
                        "凭据已失效，请重新输入密码后保存",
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
                ) { Text(if (isTesting) "测试中..." else "测试连接", maxLines = 1, softWrap = false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = safeDismiss, enabled = !busy) { Text("取消", maxLines = 1, softWrap = false) }
                    TextButton(
                        onClick = { submitAction() },
                        enabled = form.canSubmit && !busy,
                    ) { Text(if (busy) "保存中..." else "确定", maxLines = 1, softWrap = false) }
                }
            }
        },
        dismissButton = null,
    )
}
