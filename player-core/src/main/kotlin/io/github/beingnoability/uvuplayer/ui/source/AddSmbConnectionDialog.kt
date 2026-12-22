package io.github.beingnoability.uvuplayer.ui.source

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
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.random.Random

@Composable
internal fun AddSmbConnectionDialog(
    onConfirm: (SmbConnection) -> Unit,
    onDismiss: () -> Unit,
    initialConnection: SmbConnection? = null,
    busy: Boolean = false,
    operationError: String? = null,
) {
    val isTv = rememberIsTvDevice()
    val scope = rememberCoroutineScope()
    var name by remember(initialConnection) { mutableStateOf(initialConnection?.name.orEmpty()) }
    var host by remember(initialConnection) { mutableStateOf(initialConnection?.host.orEmpty()) }
    var port by remember(initialConnection) { mutableStateOf((initialConnection?.port ?: 445).toString()) }
    var share by remember(initialConnection) { mutableStateOf(initialConnection?.share.orEmpty()) }
    var username by remember(initialConnection) { mutableStateOf(initialConnection?.username.orEmpty()) }
    var password by remember(initialConnection) { mutableStateOf("") }
    var passwordVisible by remember(initialConnection) { mutableStateOf(false) }
    var useEmptyPassword by remember(initialConnection) { mutableStateOf(false) }
    var domain by remember(initialConnection) { mutableStateOf(initialConnection?.domain.orEmpty()) }
    var requireEncryption by remember(initialConnection) { mutableStateOf(initialConnection?.requireEncryption ?: false) }

    var isTesting by remember(initialConnection) { mutableStateOf(false) }
    var testResult by remember(initialConnection) { mutableStateOf<ConnectionTestResult?>(null) }
    var testHint by remember(initialConnection) { mutableStateOf<String?>(null) }
    var testJob by remember(initialConnection) { mutableStateOf<Job?>(null) }
    val initialFocusRequester = remember { FocusRequester() }

    val parsedPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val validPort = parsedPort != null
    val canTest = host.isNotBlank() && share.isNotBlank() && username.isNotBlank() && validPort &&
        smbPasswordReady(initialConnection, password, useEmptyPassword)
    val valid = name.isNotBlank() && canTest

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

    fun buildConnectionDraft(fallbackName: String = "SMB"): SmbConnection? {
        val portNum = parsedPort ?: return null
        if (host.isBlank() || share.isBlank() || username.isBlank()) return null
        return SmbConnection(
            id = initialConnection?.id ?: randomId(),
            name = name.trim().ifBlank { fallbackName },
            host = host.trim(),
            port = portNum,
            share = share.trim(),
            username = username.trim(),
            password = effectiveSmbPassword(
                enteredPassword = password,
                storedPassword = initialConnection?.password.orEmpty(),
                useEmptyPassword = useEmptyPassword,
            ),
            domain = domain.trim(),
            requireEncryption = requireEncryption,
        )
    }

    fun runConnectionTest() {
        if (busy || isTesting) return
        val draft = buildConnectionDraft()
        if (!canTest || draft == null) {
            testResult = null
            testHint = "请先填写主机、端口、共享名与用户名"
            return
        }
        testResult = null
        testHint = null
        isTesting = true
        testJob?.cancel()
        testJob = scope.launch {
            try {
                testResult = SmbSource(draft).testConnectionDetailed()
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

    val titleText = if (initialConnection == null) "添加 SMB 连接" else "编辑 SMB 连接"
    val submitAction: () -> Unit = {
        cancelTest()
        buildConnectionDraft(fallbackName = "")?.takeIf { it.name.isNotBlank() }?.let(onConfirm)
    }

    val testFeedbackText: String? = when {
        isTesting -> "正在测试连接..."
        testResult != null -> testResult!!.toDisplayMessage(isWebDavHttps = false)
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
            enabled = !busy && !useEmptyPassword,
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
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField(
                                label = "名称",
                                value = name,
                                modifier = Modifier.weight(1f).focusRequester(initialFocusRequester),
                                enabled = !busy,
                                isTv = true,
                            ) { name = it }
                            SmbFormField("主机或 IP", host, modifier = Modifier.weight(1f), keyboardType = KeyboardType.Uri, enabled = !busy, isTv = true) {
                                host = it
                                testResult = null
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField("端口", port, modifier = Modifier.weight(0.65f), keyboardType = KeyboardType.Number, enabled = !busy, isTv = true) {
                                port = it
                                testResult = null
                            }
                            SmbFormField("共享名", share, modifier = Modifier.weight(1.35f), enabled = !busy, isTv = true) {
                                share = it
                                testResult = null
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField("用户名", username, modifier = Modifier.weight(1f), keyboardType = KeyboardType.Ascii, enabled = !busy, isTv = true) {
                                username = it
                                testResult = null
                            }
                            TvFriendlyOutlinedTextField(
                                value = password,
                                onValueChange = {
                                    password = it
                                    if (it.isNotEmpty()) useEmptyPassword = false
                                    testResult = null
                                },
                                label = { Text(if (initialConnection == null) "密码" else "密码（留空不变）") },
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = passwordEyeIcon,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(onNext = { moveNext() }),
                                enabled = !busy && !useEmptyPassword,
                                singleLine = true,
                                modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SmbFormField(
                                label = "域（可选）",
                                value = domain,
                                modifier = Modifier.weight(1f),
                                keyboardType = KeyboardType.Ascii,
                                imeAction = ImeAction.Done,
                                enabled = !busy,
                                isTv = true,
                            ) {
                                domain = it
                                testResult = null
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusGroup()
                                        .tvFocusHighlight()
                                        .toggleable(
                                            value = requireEncryption,
                                            enabled = !busy,
                                            role = Role.Checkbox,
                                            onValueChange = {
                                                requireEncryption = it
                                                testResult = null
                                            },
                                        )
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = requireEncryption, onCheckedChange = null, enabled = !busy)
                                    Text("要求 SMB3 加密", style = MaterialTheme.typography.bodyMedium)
                                }
                                if (initialConnection != null) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusGroup()
                                            .tvFocusHighlight()
                                            .toggleable(
                                                value = useEmptyPassword,
                                                enabled = !busy,
                                                role = Role.Checkbox,
                                                onValueChange = {
                                                    useEmptyPassword = it
                                                    testResult = null
                                                },
                                            )
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(checked = useEmptyPassword, onCheckedChange = null, enabled = !busy)
                                        Text("使用空密码", style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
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
                                text = operationError,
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
                        TextButton(
                            enabled = !busy,
                            onClick = ::runConnectionTest,
                            modifier = Modifier.tvFocusHighlight(),
                        ) { Text(if (isTesting) "测试中..." else "测试连接") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                enabled = !busy,
                                onClick = safeDismiss,
                                modifier = Modifier.tvFocusHighlight(),
                            ) { Text("取消") }
                            TextButton(
                                enabled = valid && !busy,
                                onClick = submitAction,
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
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).imePadding()) {
                SmbFormField("名称", name, enabled = !busy) { name = it }
                SmbFormField("主机或 IP", host, keyboardType = KeyboardType.Uri, enabled = !busy) { host = it; testResult = null }
                SmbFormField("端口", port, keyboardType = KeyboardType.Number, enabled = !busy) { port = it; testResult = null }
                SmbFormField("共享名", share, enabled = !busy) { share = it; testResult = null }
                SmbFormField("用户名", username, keyboardType = KeyboardType.Ascii, enabled = !busy) { username = it; testResult = null }
                val focusManager = LocalFocusManager.current
                TvFriendlyOutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (it.isNotEmpty()) useEmptyPassword = false
                        testResult = null
                    },
                    label = { Text(if (initialConnection == null) "密码" else "密码（留空保持不变）") },
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = passwordEyeIcon,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
                    ),
                    enabled = !busy && !useEmptyPassword,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                if (initialConnection != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = useEmptyPassword,
                                enabled = !busy,
                                role = Role.Checkbox,
                                onValueChange = { useEmptyPassword = it; testResult = null },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = useEmptyPassword, onCheckedChange = null, enabled = !busy)
                        Text("使用空密码")
                    }
                }
                SmbFormField("域（可选）", domain, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, enabled = !busy) { domain = it; testResult = null }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = requireEncryption,
                            enabled = !busy,
                            role = Role.Checkbox,
                            onValueChange = { requireEncryption = it; testResult = null },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = requireEncryption, onCheckedChange = null, enabled = !busy)
                    Text("要求 SMB3 加密")
                }
                Text(
                    "默认启用签名协商；勾选后服务端不支持 SMB3 加密时连接会失败。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
                        text = operationError,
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
                    enabled = canTest && !busy && !isTesting,
                    onClick = ::runConnectionTest,
                ) { Text(if (isTesting) "测试中..." else "测试连接", maxLines = 1, softWrap = false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = safeDismiss) { Text("取消", maxLines = 1, softWrap = false) }
                    TextButton(
                        enabled = valid && !busy,
                        onClick = submitAction,
                    ) { Text(if (busy) "保存中..." else "确定", maxLines = 1, softWrap = false) }
                }
            }
        },
        dismissButton = null,
    )
}

internal fun smbPasswordReady(
    initialConnection: SmbConnection?,
    enteredPassword: String,
    useEmptyPassword: Boolean,
): Boolean = initialConnection == null || useEmptyPassword ||
    enteredPassword.isNotEmpty() || initialConnection.password.isNotEmpty()

internal fun effectiveSmbPassword(
    enteredPassword: String,
    storedPassword: String,
    useEmptyPassword: Boolean,
): String = when {
    useEmptyPassword -> ""
    enteredPassword.isNotEmpty() -> enteredPassword
    else -> storedPassword
}

@Composable
private fun SmbFormField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    enabled: Boolean = true,
    isTv: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val moveAction = {
        if (isTv) {
            focusManager.moveFocus(FocusDirection.Next) || focusManager.moveFocus(FocusDirection.Down)
        } else {
            focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
        }
    }
    TvFriendlyOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onNext = { moveAction() },
            onDone = { moveAction() },
        ),
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}

private fun randomId(): String = Random.nextBytes(16).joinToString("") { "%02x".format(it) }
