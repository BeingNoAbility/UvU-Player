package io.github.beingnoability.uvuplayer.ui.source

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
import androidx.compose.material3.Checkbox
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
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlin.random.Random

@Composable
internal fun AddSmbConnectionDialog(
    onConfirm: (SmbConnection) -> Unit,
    onDismiss: () -> Unit,
    initialConnection: SmbConnection? = null,
    busy: Boolean = false,
) {
    val isTv = rememberIsTvDevice()
    var name by remember(initialConnection) { mutableStateOf(initialConnection?.name.orEmpty()) }
    var host by remember(initialConnection) { mutableStateOf(initialConnection?.host.orEmpty()) }
    var port by remember(initialConnection) { mutableStateOf((initialConnection?.port ?: 445).toString()) }
    var share by remember(initialConnection) { mutableStateOf(initialConnection?.share.orEmpty()) }
    var username by remember(initialConnection) { mutableStateOf(initialConnection?.username.orEmpty()) }
    var password by remember(initialConnection) { mutableStateOf("") }
    var useEmptyPassword by remember(initialConnection) { mutableStateOf(false) }
    var domain by remember(initialConnection) { mutableStateOf(initialConnection?.domain.orEmpty()) }
    var requireEncryption by remember(initialConnection) { mutableStateOf(initialConnection?.requireEncryption ?: false) }
    val validPort = port.toIntOrNull()?.let { it in 1..65535 } == true
    val valid = name.isNotBlank() && host.isNotBlank() && share.isNotBlank() && username.isNotBlank() && validPort &&
        smbPasswordReady(initialConnection, password, useEmptyPassword)

    val titleText = if (initialConnection == null) "添加 SMB 连接" else "编辑 SMB 连接"
    val submitAction: () -> Unit = {
        onConfirm(
            SmbConnection(
                id = initialConnection?.id ?: randomId(),
                name = name.trim(),
                host = host.trim(),
                port = port.toInt(),
                share = share.trim(),
                username = username.trim(),
                password = effectiveSmbPassword(
                    enteredPassword = password,
                    storedPassword = initialConnection?.password.orEmpty(),
                    useEmptyPassword = useEmptyPassword,
                ),
                domain = domain.trim(),
                requireEncryption = requireEncryption,
            ),
        )
    }

    if (isTv) {
        val maxHeight = rememberWindowContainerHeightDp() * 0.82f
        val focusManager = LocalFocusManager.current
        // TV 双列防爆屏表单：名称|主机、端口|共享名、用户名|密码、域|加密选项，严格控高 ≤ 82% 视窗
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
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField("名称", name, modifier = Modifier.weight(1f), enabled = !busy) { name = it }
                            SmbFormField("主机或 IP", host, modifier = Modifier.weight(1f), enabled = !busy) { host = it }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField("端口", port, modifier = Modifier.weight(0.65f), keyboardType = KeyboardType.Number, enabled = !busy) { port = it }
                            SmbFormField("共享名", share, modifier = Modifier.weight(1.35f), enabled = !busy) { share = it }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField("用户名", username, modifier = Modifier.weight(1f), enabled = !busy) { username = it }
                            TvFriendlyOutlinedTextField(
                                value = password,
                                onValueChange = { password = it; useEmptyPassword = false },
                                label = { Text(if (initialConnection == null) "密码" else "密码（留空不变）") },
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(
                                    onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
                                ),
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
                                imeAction = ImeAction.Done,
                                enabled = !busy,
                            ) { domain = it }
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = requireEncryption,
                                        onCheckedChange = { requireEncryption = it },
                                        enabled = !busy,
                                        modifier = Modifier.tvFocusHighlight(),
                                    )
                                    Text("要求 SMB3 加密", style = MaterialTheme.typography.bodyMedium)
                                }
                                if (initialConnection != null) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = useEmptyPassword,
                                            onCheckedChange = { useEmptyPassword = it },
                                            enabled = !busy,
                                            modifier = Modifier.tvFocusHighlight(),
                                        )
                                        Text("使用空密码", style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            enabled = !busy,
                            onClick = onDismiss,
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
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(titleText) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).imePadding()) {
                SmbFormField("名称", name, enabled = !busy) { name = it }
                SmbFormField("主机或 IP", host, enabled = !busy) { host = it }
                SmbFormField("端口", port, keyboardType = KeyboardType.Number, enabled = !busy) { port = it }
                SmbFormField("共享名", share, enabled = !busy) { share = it }
                SmbFormField("用户名", username, enabled = !busy) { username = it }
                val focusManager = LocalFocusManager.current
                TvFriendlyOutlinedTextField(
                    value = password,
                    onValueChange = { password = it; useEmptyPassword = false },
                    label = { Text(if (initialConnection == null) "密码" else "密码（留空保持不变）") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
                    ),
                    enabled = !busy && !useEmptyPassword,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
                if (initialConnection != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = useEmptyPassword,
                            onCheckedChange = { useEmptyPassword = it },
                            enabled = !busy,
                            modifier = Modifier.tvFocusHighlight(),
                        )
                        Text("使用空密码")
                    }
                }
                SmbFormField("域（可选）", domain, imeAction = ImeAction.Done, enabled = !busy) { domain = it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = requireEncryption,
                        onCheckedChange = { requireEncryption = it },
                        enabled = !busy,
                        modifier = Modifier.tvFocusHighlight(),
                    )
                    Text("要求 SMB3 加密")
                }
                Text(
                    "默认启用签名协商；勾选后服务端不支持 SMB3 加密时连接会失败。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && !busy,
                modifier = Modifier.tvFocusHighlight(),
                onClick = submitAction,
            ) { Text(if (busy) "保存中..." else "确定") }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = onDismiss,
                modifier = Modifier.tvFocusHighlight(),
            ) { Text("取消") }
        },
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
    onValueChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    TvFriendlyOutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
            onDone = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
        ),
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}

private fun randomId(): String = Random.nextBytes(16).joinToString("") { "%02x".format(it) }
