package io.github.beingnoability.uvuplayer.ui.source

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.AssistChip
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
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.smb.DiscoveredSmbService
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.smb.rememberDiscoveredSmbServices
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
    val context = LocalContext.current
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
    val discoveredServices by rememberDiscoveredSmbServices(enabled = !busy)

    val parsedPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val validPort = parsedPort != null
    val canTest = host.isNotBlank() && share.isNotBlank() && validPort &&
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

    fun applyDiscoveredService(svc: DiscoveredSmbService) {
        host = svc.host
        port = svc.port.toString()
        if (name.isBlank()) name = svc.serviceName
        testResult = null
        testHint = null
    }

    fun buildConnectionDraft(fallbackName: String = "SMB"): SmbConnection? {
        val portNum = parsedPort ?: return null
        if (host.isBlank() || share.isBlank()) return null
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
            testHint = context.localizedStringOrFallback(
                R.string.ui_smb_test_incomplete_hint,
                "Enter host, port, and share name first (leave username blank for guest access)",
            )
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

    val titleText = stringResource(
        if (initialConnection == null) R.string.ui_smb_add_title else R.string.ui_smb_edit_title,
    )
    val submitAction: () -> Unit = {
        cancelTest()
        buildConnectionDraft(fallbackName = "")?.takeIf { it.name.isNotBlank() }?.let(onConfirm)
    }

    val testFeedbackText: String? = when {
        isTesting -> stringResource(R.string.ui_conn_testing_status)
        testResult != null -> testResult!!.toDisplayMessage(context, isWebDavHttps = false)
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
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (discoveredServices.isNotEmpty()) {
                            SmbLanDiscoveryStrip(
                                services = discoveredServices,
                                enabled = !busy,
                                onSelect = ::applyDiscoveredService,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField(
                                label = stringResource(R.string.ui_smb_field_name),
                                value = name,
                                modifier = Modifier.weight(1f).focusRequester(initialFocusRequester),
                                enabled = !busy,
                                isTv = true,
                            ) { name = it }
                            SmbFormField(
                                stringResource(R.string.ui_smb_field_host),
                                host,
                                modifier = Modifier.weight(1f),
                                keyboardType = KeyboardType.Uri,
                                enabled = !busy,
                                isTv = true,
                            ) {
                                host = it
                                testResult = null
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField(
                                stringResource(R.string.ui_smb_field_port),
                                port,
                                modifier = Modifier.weight(0.65f),
                                keyboardType = KeyboardType.Number,
                                enabled = !busy,
                                isTv = true,
                            ) {
                                port = it
                                testResult = null
                            }
                            SmbFormField(
                                stringResource(R.string.ui_smb_field_share),
                                share,
                                modifier = Modifier.weight(1.35f),
                                enabled = !busy,
                                isTv = true,
                            ) {
                                share = it
                                testResult = null
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SmbFormField(
                                stringResource(R.string.ui_smb_field_username_guest_short),
                                username,
                                modifier = Modifier.weight(1f),
                                keyboardType = KeyboardType.Ascii,
                                enabled = !busy,
                                isTv = true,
                            ) {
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
                                label = {
                                    Text(
                                        stringResource(
                                            if (initialConnection == null) {
                                                R.string.ui_conn_field_password
                                            } else {
                                                R.string.ui_conn_field_password_keep_short
                                            },
                                        ),
                                    )
                                },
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
                                label = stringResource(R.string.ui_smb_field_domain),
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
                                    Text(
                                        stringResource(R.string.ui_smb_require_encryption),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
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
                                        Text(
                                            stringResource(R.string.ui_conn_use_empty_password),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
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
                        ) {
                            Text(
                                stringResource(
                                    if (isTesting) R.string.ui_conn_testing_button else R.string.ui_conn_test_button,
                                ),
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                enabled = !busy,
                                onClick = safeDismiss,
                                modifier = Modifier.tvFocusHighlight(),
                            ) { Text(stringResource(R.string.ui_action_cancel)) }
                            TextButton(
                                enabled = valid && !busy,
                                onClick = submitAction,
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
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).imePadding()) {
                if (discoveredServices.isNotEmpty()) {
                    SmbLanDiscoveryStrip(
                        services = discoveredServices,
                        enabled = !busy,
                        onSelect = ::applyDiscoveredService,
                    )
                }
                SmbFormField(stringResource(R.string.ui_smb_field_name), name, enabled = !busy) { name = it }
                SmbFormField(stringResource(R.string.ui_smb_field_host), host, keyboardType = KeyboardType.Uri, enabled = !busy) { host = it; testResult = null }
                SmbFormField(stringResource(R.string.ui_smb_field_port), port, keyboardType = KeyboardType.Number, enabled = !busy) { port = it; testResult = null }
                SmbFormField(stringResource(R.string.ui_smb_field_share), share, enabled = !busy) { share = it; testResult = null }
                SmbFormField(stringResource(R.string.ui_smb_field_username_guest), username, keyboardType = KeyboardType.Ascii, enabled = !busy) { username = it; testResult = null }
                val focusManager = LocalFocusManager.current
                TvFriendlyOutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (it.isNotEmpty()) useEmptyPassword = false
                        testResult = null
                    },
                    label = {
                        Text(
                            stringResource(
                                if (initialConnection == null) {
                                    R.string.ui_conn_field_password
                                } else {
                                    R.string.ui_conn_field_password_keep
                                },
                            ),
                        )
                    },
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
                        Text(stringResource(R.string.ui_conn_use_empty_password))
                    }
                }
                SmbFormField(stringResource(R.string.ui_smb_field_domain), domain, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, enabled = !busy) { domain = it; testResult = null }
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
                    Text(stringResource(R.string.ui_smb_require_encryption))
                }
                Text(
                    stringResource(R.string.ui_smb_encryption_hint),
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
                    TextButton(enabled = !busy, onClick = safeDismiss) {
                        Text(stringResource(R.string.ui_action_cancel), maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        enabled = valid && !busy,
                        onClick = submitAction,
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

internal fun smbPasswordReady(
    initialConnection: SmbConnection?,
    enteredPassword: String,
    useEmptyPassword: Boolean,
): Boolean = initialConnection == null ||
    !initialConnection.credentialUnavailable ||
    useEmptyPassword ||
    enteredPassword.isNotEmpty() ||
    initialConnection.password.isNotEmpty()

@Composable
private fun SmbLanDiscoveryStrip(
    services: List<DiscoveredSmbService>,
    enabled: Boolean,
    onSelect: (DiscoveredSmbService) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.ui_smb_lan_discovery_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            services.forEach { svc ->
                AssistChip(
                    onClick = { onSelect(svc) },
                    enabled = enabled,
                    label = {
                        val portSuffix = if (svc.port != 445) ":${svc.port}" else ""
                        Text("${svc.serviceName} (${svc.host}$portSuffix)", maxLines = 1)
                    },
                    modifier = Modifier.tvFocusHighlight(),
                )
            }
        }
    }
}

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
