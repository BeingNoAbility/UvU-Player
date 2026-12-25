package io.github.beingnoability.uvuplayer.ui.source

import android.content.Context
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
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.smb.DiscoveredSmbService
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.smb.rememberDiscoveredSmbServices
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.random.Random

private class SmbDialogSession(
    val initialConnection: SmbConnection?,
    private val context: Context,
    private val scope: CoroutineScope,
    private val onConfirm: (SmbConnection) -> Unit,
    private val onDismiss: () -> Unit,
) {
    var name by mutableStateOf(initialConnection?.name.orEmpty())
    var host by mutableStateOf(initialConnection?.host.orEmpty())
    var port by mutableStateOf((initialConnection?.port ?: 445).toString())
    var share by mutableStateOf(initialConnection?.share.orEmpty())
    var username by mutableStateOf(initialConnection?.username.orEmpty())
    var password by mutableStateOf("")
    var passwordVisible by mutableStateOf(false)
    var useEmptyPassword by mutableStateOf(false)
    var domain by mutableStateOf(initialConnection?.domain.orEmpty())
    var requireEncryption by mutableStateOf(initialConnection?.requireEncryption ?: false)

    var isTesting by mutableStateOf(false)
    var testResult by mutableStateOf<ConnectionTestResult?>(null)
    var testHint by mutableStateOf<String?>(null)
    private var testJob: Job? = null

    private val parsedPort: Int? get() = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val canTest: Boolean
        get() = host.isNotBlank() && share.isNotBlank() && parsedPort != null &&
            smbPasswordReady(initialConnection, password, useEmptyPassword)
    val valid: Boolean get() = name.isNotBlank() && canTest

    fun cancelTest() {
        testJob?.cancel()
        testJob = null
        isTesting = false
    }

    fun applyDiscoveredService(svc: DiscoveredSmbService) {
        host = svc.host
        port = svc.port.toString()
        if (name.isBlank()) name = svc.serviceName
        testResult = null
        testHint = null
    }

    private fun buildConnectionDraft(fallbackName: String = "SMB"): SmbConnection? {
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

    fun runConnectionTest(busy: Boolean) {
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

    fun safeDismiss(busy: Boolean) {
        if (!busy) {
            cancelTest()
            onDismiss()
        }
    }

    fun submit() {
        cancelTest()
        buildConnectionDraft(fallbackName = "")?.takeIf { it.name.isNotBlank() }?.let(onConfirm)
    }
}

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
    val session = remember(initialConnection, context, scope) {
        SmbDialogSession(
            initialConnection = initialConnection,
            context = context,
            scope = scope,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
    val initialFocusRequester = remember { FocusRequester() }
    val discoveredServices by rememberDiscoveredSmbServices(enabled = !busy)

    DisposableEffect(session) {
        onDispose { session.cancelTest() }
    }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { initialFocusRequester.requestFocus() }
        }
    }

    val titleText = stringResource(
        if (initialConnection == null) R.string.ui_smb_add_title else R.string.ui_smb_edit_title,
    )

    if (isTv) {
        TvAddSmbConnectionDialog(
            titleText = titleText,
            session = session,
            discoveredServices = discoveredServices,
            initialFocusRequester = initialFocusRequester,
            busy = busy,
            operationError = operationError,
        )
    } else {
        PhoneAddSmbConnectionDialog(
            titleText = titleText,
            session = session,
            discoveredServices = discoveredServices,
            busy = busy,
            operationError = operationError,
        )
    }
}

@Composable
private fun TvAddSmbConnectionDialog(
    titleText: String,
    session: SmbDialogSession,
    discoveredServices: List<DiscoveredSmbService>,
    initialFocusRequester: FocusRequester,
    busy: Boolean,
    operationError: String?,
) {
    val maxHeight = rememberWindowContainerHeightDp() * 0.84f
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
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (discoveredServices.isNotEmpty()) {
                        SmbLanDiscoveryStrip(
                            services = discoveredServices,
                            enabled = !busy,
                            onSelect = session::applyDiscoveredService,
                        )
                    }
                    TvSmbFormFields(
                        session = session,
                        initialFocusRequester = initialFocusRequester,
                        busy = busy,
                    )
                    SmbDialogFeedback(
                        session = session,
                        operationError = operationError,
                        addTopPadding = false,
                    )
                }
                Spacer(Modifier.height(12.dp))
                SmbDialogFooterRow(
                    isTv = true,
                    busy = busy,
                    isTesting = session.isTesting,
                    canTest = true,
                    canSubmit = session.valid,
                    onTest = { session.runConnectionTest(busy) },
                    onDismiss = { session.safeDismiss(busy) },
                    onSubmit = session::submit,
                )
            }
        }
    }
}

@Composable
private fun TvSmbFormFields(
    session: SmbDialogSession,
    initialFocusRequester: FocusRequester,
    busy: Boolean,
) {
    val focusManager = LocalFocusManager.current
    // TV 双列网格先 Next 再 Down，避免第一行左列直接越过右列
    val moveNext = {
        focusManager.moveFocus(FocusDirection.Next) || focusManager.moveFocus(FocusDirection.Down)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SmbFormField(
            label = stringResource(R.string.ui_smb_field_name),
            value = session.name,
            modifier = Modifier.weight(1f).focusRequester(initialFocusRequester),
            enabled = !busy,
            isTv = true,
        ) { session.name = it }
        SmbFormField(
            stringResource(R.string.ui_smb_field_host),
            session.host,
            modifier = Modifier.weight(1f),
            keyboardType = KeyboardType.Uri,
            enabled = !busy,
            isTv = true,
        ) {
            session.host = it
            session.testResult = null
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SmbFormField(
            stringResource(R.string.ui_smb_field_port),
            session.port,
            modifier = Modifier.weight(0.65f),
            keyboardType = KeyboardType.Number,
            enabled = !busy,
            isTv = true,
        ) {
            session.port = it
            session.testResult = null
        }
        SmbFormField(
            stringResource(R.string.ui_smb_field_share),
            session.share,
            modifier = Modifier.weight(1.35f),
            enabled = !busy,
            isTv = true,
        ) {
            session.share = it
            session.testResult = null
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SmbFormField(
            stringResource(R.string.ui_smb_field_username_guest_short),
            session.username,
            modifier = Modifier.weight(1f),
            keyboardType = KeyboardType.Ascii,
            enabled = !busy,
            isTv = true,
        ) {
            session.username = it
            session.testResult = null
        }
        SmbPasswordInputField(
            session = session,
            busy = busy,
            isTv = true,
            modifier = Modifier.weight(1f).padding(vertical = 2.dp),
            onNext = moveNext,
        )
    }
    TvSmbDomainAndFlagsRow(session = session, busy = busy)
}

@Composable
private fun TvSmbDomainAndFlagsRow(
    session: SmbDialogSession,
    busy: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmbFormField(
            label = stringResource(R.string.ui_smb_field_domain),
            value = session.domain,
            modifier = Modifier.weight(1f),
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Done,
            enabled = !busy,
            isTv = true,
        ) {
            session.domain = it
            session.testResult = null
        }
        Column(modifier = Modifier.weight(1f)) {
            SmbCheckboxRow(
                label = stringResource(R.string.ui_smb_require_encryption),
                checked = session.requireEncryption,
                enabled = !busy,
                isTv = true,
                onCheckedChange = {
                    session.requireEncryption = it
                    session.testResult = null
                },
            )
            if (session.initialConnection != null) {
                SmbCheckboxRow(
                    label = stringResource(R.string.ui_conn_use_empty_password),
                    checked = session.useEmptyPassword,
                    enabled = !busy,
                    isTv = true,
                    onCheckedChange = {
                        session.useEmptyPassword = it
                        session.testResult = null
                    },
                )
            }
        }
    }
}

@Composable
private fun PhoneAddSmbConnectionDialog(
    titleText: String,
    session: SmbDialogSession,
    discoveredServices: List<DiscoveredSmbService>,
    busy: Boolean,
    operationError: String?,
) {
    AlertDialog(
        onDismissRequest = { session.safeDismiss(busy) },
        title = { Text(titleText) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).imePadding()) {
                if (discoveredServices.isNotEmpty()) {
                    SmbLanDiscoveryStrip(
                        services = discoveredServices,
                        enabled = !busy,
                        onSelect = session::applyDiscoveredService,
                    )
                }
                PhoneSmbFormFields(session = session, busy = busy)
                SmbDialogFeedback(
                    session = session,
                    operationError = operationError,
                    addTopPadding = true,
                )
            }
        },
        confirmButton = {
            SmbDialogFooterRow(
                isTv = false,
                busy = busy,
                isTesting = session.isTesting,
                canTest = session.canTest && !session.isTesting,
                canSubmit = session.valid,
                onTest = { session.runConnectionTest(busy) },
                onDismiss = { session.safeDismiss(busy) },
                onSubmit = session::submit,
            )
        },
        dismissButton = null,
    )
}

@Composable
private fun PhoneSmbFormFields(
    session: SmbDialogSession,
    busy: Boolean,
) {
    SmbFormField(stringResource(R.string.ui_smb_field_name), session.name, enabled = !busy) { session.name = it }
    SmbFormField(stringResource(R.string.ui_smb_field_host), session.host, keyboardType = KeyboardType.Uri, enabled = !busy) {
        session.host = it; session.testResult = null
    }
    SmbFormField(stringResource(R.string.ui_smb_field_port), session.port, keyboardType = KeyboardType.Number, enabled = !busy) {
        session.port = it; session.testResult = null
    }
    SmbFormField(stringResource(R.string.ui_smb_field_share), session.share, enabled = !busy) {
        session.share = it; session.testResult = null
    }
    SmbFormField(stringResource(R.string.ui_smb_field_username_guest), session.username, keyboardType = KeyboardType.Ascii, enabled = !busy) {
        session.username = it; session.testResult = null
    }
    val focusManager = LocalFocusManager.current
    SmbPasswordInputField(
        session = session,
        busy = busy,
        isTv = false,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        onNext = { focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next) },
    )
    if (session.initialConnection != null) {
        SmbCheckboxRow(
            label = stringResource(R.string.ui_conn_use_empty_password),
            checked = session.useEmptyPassword,
            enabled = !busy,
            isTv = false,
            onCheckedChange = { session.useEmptyPassword = it; session.testResult = null },
        )
    }
    SmbFormField(stringResource(R.string.ui_smb_field_domain), session.domain, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, enabled = !busy) {
        session.domain = it; session.testResult = null
    }
    SmbCheckboxRow(
        label = stringResource(R.string.ui_smb_require_encryption),
        checked = session.requireEncryption,
        enabled = !busy,
        isTv = false,
        onCheckedChange = { session.requireEncryption = it; session.testResult = null },
    )
    Text(
        stringResource(R.string.ui_smb_encryption_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SmbCheckboxRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    isTv: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isTv) Modifier.focusGroup().tvFocusHighlight() else Modifier)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun SmbDialogFeedback(
    session: SmbDialogSession,
    operationError: String?,
    addTopPadding: Boolean,
) {
    val context = LocalContext.current
    val currentTestResult = session.testResult
    val testFeedbackText: String? = when {
        session.isTesting -> stringResource(R.string.ui_conn_testing_status)
        currentTestResult != null -> currentTestResult.toDisplayMessage(context, isWebDavHttps = false)
        else -> session.testHint
    }
    val testFeedbackColor: Color = when (currentTestResult) {
        ConnectionTestResult.Success -> MaterialTheme.colorScheme.primary
        null -> if (session.testHint != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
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
            text = operationError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = if (addTopPadding) Modifier.padding(top = 4.dp) else Modifier,
        )
    }
}

@Composable
private fun SmbDialogFooterRow(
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
        TextButton(enabled = canTest && !busy, onClick = onTest, modifier = btnModifier) {
            Text(
                stringResource(if (isTesting) R.string.ui_conn_testing_button else R.string.ui_conn_test_button),
                maxLines = 1,
                softWrap = false,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !busy, onClick = onDismiss, modifier = btnModifier) {
                Text(stringResource(R.string.ui_action_cancel), maxLines = 1, softWrap = false)
            }
            TextButton(enabled = canSubmit && !busy, onClick = onSubmit, modifier = btnModifier) {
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
private fun SmbPasswordInputField(
    session: SmbDialogSession,
    busy: Boolean,
    isTv: Boolean,
    modifier: Modifier,
    onNext: () -> Boolean,
) {
    val labelRes = when {
        session.initialConnection == null -> R.string.ui_conn_field_password
        isTv -> R.string.ui_conn_field_password_keep_short
        else -> R.string.ui_conn_field_password_keep
    }
    TvFriendlyOutlinedTextField(
        value = session.password,
        onValueChange = {
            session.password = it
            if (it.isNotEmpty()) session.useEmptyPassword = false
            session.testResult = null
        },
        modifier = modifier,
        label = { Text(stringResource(labelRes)) },
        trailingIcon = {
            SmbPasswordEyeButton(
                visible = session.passwordVisible,
                enabled = !busy && !session.useEmptyPassword,
                onToggle = { session.passwordVisible = !session.passwordVisible },
            )
        },
        config = TvTextFieldConfig(
            enabled = !busy && !session.useEmptyPassword,
            visualTransformation = if (session.passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { onNext() }),
        ),
    )
}

@Composable
private fun SmbPasswordEyeButton(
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
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
        label = { Text(label) },
        config = TvTextFieldConfig(
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(
                onNext = { moveAction() },
                onDone = { moveAction() },
            ),
        ),
    )
}

private fun randomId(): String = Random.nextBytes(16).joinToString("") { "%02x".format(it) }
