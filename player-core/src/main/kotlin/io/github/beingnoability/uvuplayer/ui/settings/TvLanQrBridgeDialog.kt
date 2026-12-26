package io.github.beingnoability.uvuplayer.ui.settings

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.backup.webdav.SyncConnectionTestResult
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavBackupSyncCoordinator
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfig
import io.github.beingnoability.uvuplayer.bridge.PureKotlinQrGenerator
import io.github.beingnoability.uvuplayer.bridge.QrCodeMatrix
import io.github.beingnoability.uvuplayer.bridge.TvBridgeCallbacks
import io.github.beingnoability.uvuplayer.bridge.TvBridgeSessionState
import io.github.beingnoability.uvuplayer.bridge.TvBridgeStatus
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeServer
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.DiagnosticsBundleBuilder
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.smb.SmbSource
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.github.beingnoability.uvuplayer.webdav.WebDavClient
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.webdav.createHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * TV 端三合一临时局域网扫码桥弹窗：
 * - 10-Foot 双列布局（左高清白底 QR Canvas + URL，右超大 6 位 PIN + 剩余倒计时 + 多网卡一键切换）；
 * - 零遥控器输密码；绑定 `Lifecycle.Event.ON_STOP` 离屏立即释放端口。
 */
@Composable
fun TvLanQrBridgeDialog(
    buildInfo: AppBuildInfo = AppBuildInfo(),
    onDismiss: () -> Unit,
    onCompleted: (action: String, languageChanged: Boolean) -> Unit = { _, _ -> },
) {
    val appContext = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val server = remember(appContext) {
        createTvBridgeServer(appContext, buildInfo, scope, onCompleted)
    }

    DisposableEffect(server, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                server.close()
                onDismiss()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            server.close()
        }
    }

    val state by server.state.collectAsStateWithLifecycle()
    var remainingSec by remember(state.expiresAtMs) {
        mutableLongStateOf(((state.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(state.status, state.expiresAtMs) {
        while (state.status == TvBridgeStatus.RUNNING) {
            remainingSec = ((state.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            if (remainingSec <= 0L) break
            delay(1_000L)
        }
    }

    val closeFocusRequester = remember { FocusRequester() }
    val qrMatrix = remember(state.qrUrl) {
        state.qrUrl?.let { url -> runCatching { PureKotlinQrGenerator.encode(url) }.getOrNull() }
    }
    LaunchedEffect(state.status) {
        withFrameNanos { }
        withFrameNanos { }
        runCatching { closeFocusRequester.requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            server.close()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = UvUShapes.extraLarge,
            modifier = Modifier
                .widthIn(min = 480.dp, max = 720.dp)
                .padding(horizontal = 24.dp),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TvLanQrBridgeHeader(status = state.status, remainingSec = remainingSec)
                TvLanQrBridgeStatusContent(
                    state = state,
                    qrMatrix = qrMatrix,
                    onSelectInterface = server::selectInterface,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = {
                            server.close()
                            onDismiss()
                        },
                        modifier = Modifier
                            .focusRequester(closeFocusRequester)
                            .tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_action_close))
                    }
                }
            }
        }
    }
}

private fun createTvBridgeServer(
    appContext: Context,
    buildInfo: AppBuildInfo,
    scope: CoroutineScope,
    onCompleted: (action: String, languageChanged: Boolean) -> Unit,
): TvLanQrBridgeServer {
    val lang = when (AppLocaleStore.get(appContext)) {
        AppLanguage.ZH_CN -> "zh"
        AppLanguage.EN -> "en"
        AppLanguage.SYSTEM -> {
            val sys = Locale.getDefault().language
            if (sys.startsWith("zh", ignoreCase = true)) "zh" else "en"
        }
    }
    val callbacks = object : TvBridgeCallbacks {
        override suspend fun testWebDav(connection: WebDavConnection): ConnectionTestResult =
            withContext(Dispatchers.IO) {
                val client = WebDavClient(
                    httpClient = createHttpClient(connection.baseUrl, connection.allowInsecureTls),
                    baseUrl = connection.baseUrl,
                    username = connection.username,
                    password = connection.password,
                    customHeaders = connection.customHeaders,
                )
                client.pingDetailed()
            }

        override suspend fun saveWebDav(connection: WebDavConnection) {
            WebDavConnectionRepositoryProvider.get(appContext).add(connection, allowCleartext = true)
        }

        override suspend fun testSmb(connection: SmbConnection): ConnectionTestResult =
            SmbSource(connection).testConnectionDetailed()

        override suspend fun saveSmb(connection: SmbConnection) {
            SmbConnectionRepositoryProvider.get(appContext).add(connection)
        }

        override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean): ByteArray =
            UvuBackupManager.forContext(appContext).exportArchive(passphrase, includeSecrets)

        override suspend fun importBackup(
            archiveBytes: ByteArray,
            passphrase: String,
            restoreSecrets: Boolean,
        ): String {
            val s = UvuBackupManager.forContext(appContext)
                .importArchive(archiveBytes, passphrase, restoreSecrets)
            val missingPart = if (s.missingCredentialsCount > 0) {
                " (${s.missingCredentialsCount} need password re-entered)"
            } else {
                ""
            }
            val base = "WebDAV:${s.webDavCount}, SMB:${s.smbCount}, Pins:${s.pinnedFolderCount}, History:${s.historyCount}$missingPart"
            return if (s.languageChanged) "$base|LANG_CHANGED" else base
        }

        override suspend fun exportDiagnosticsZip(): ByteArray =
            DiagnosticsBundleBuilder.buildZipBytes(
                context = appContext,
                versionName = buildInfo.versionName,
                flavor = buildInfo.flavor,
            )

        override suspend fun testWebDavSync(config: WebDavSyncConfig): SyncConnectionTestResult =
            WebDavBackupSyncCoordinator.forContext(appContext)
                .testTarget(config, allowCleartext = config.allowCleartext)

        override suspend fun saveWebDavSync(config: WebDavSyncConfig) {
            WebDavBackupSyncCoordinator.forContext(appContext)
                .saveConfig(config, allowCleartext = config.allowCleartext)
        }

        override fun onBridgeActionCompleted(action: String, languageChanged: Boolean) {
            scope.launch(Dispatchers.Main.immediate) {
                onCompleted(action, languageChanged)
            }
        }
    }
    return TvLanQrBridgeServer(callbacks = callbacks, defaultLang = lang)
}

@Composable
private fun TvLanQrBridgeHeader(
    status: TvBridgeStatus,
    remainingSec: Long,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.ui_tv_bridge_dialog_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        if (status == TvBridgeStatus.RUNNING) {
            val mm = remainingSec / 60L
            val ss = remainingSec % 60L
            Text(
                text = stringResource(R.string.ui_tv_bridge_ttl_remaining, "%02d:%02d".format(mm, ss)),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun TvLanQrBridgeStatusContent(
    state: TvBridgeSessionState,
    qrMatrix: QrCodeMatrix?,
    onSelectInterface: (Int) -> Unit,
) {
    when (state.status) {
        TvBridgeStatus.COMPLETED -> Text(
            text = stringResource(R.string.ui_tv_bridge_status_completed),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        TvBridgeStatus.LOCKED -> Text(
            text = stringResource(R.string.ui_tv_bridge_status_locked),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.error,
        )
        TvBridgeStatus.EXPIRED -> Text(
            text = stringResource(R.string.ui_tv_bridge_status_expired),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.error,
        )
        else -> {
            if (qrMatrix == null || state.qrUrl == null) {
                Text(
                    text = stringResource(R.string.ui_tv_bridge_no_lan),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                TvLanQrBridgePairingRow(
                    state = state,
                    qrMatrix = qrMatrix,
                    onSelectInterface = onSelectInterface,
                )
            }
        }
    }
}

@Composable
private fun TvLanQrBridgePairingRow(
    state: TvBridgeSessionState,
    qrMatrix: QrCodeMatrix,
    onSelectInterface: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QrCodeCanvas(
                matrix = qrMatrix,
                modifier = Modifier.size(210.dp),
            )
            Text(
                text = "http://${state.activeInterface?.ipv4Address}:${state.port}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.ui_tv_bridge_pin_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val formattedPin = if (state.pin.length == 6) {
                "${state.pin.substring(0, 3)} ${state.pin.substring(3)}"
            } else {
                state.pin
            }
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                shape = UvUShapes.medium,
            ) {
                Text(
                    text = formattedPin,
                    style = MaterialTheme.typography.displaySmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
            }
            if (state.remainingPinAttempts < TvLanQrBridgeServer.MAX_PIN_ATTEMPTS) {
                Text(
                    text = stringResource(R.string.ui_tv_bridge_attempts_left, state.remainingPinAttempts),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (state.interfaces.size > 1) {
                Text(
                    text = stringResource(R.string.ui_tv_bridge_nic_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.interfaces.forEachIndexed { idx, nic ->
                        FilterChip(
                            selected = idx == state.selectedInterfaceIndex,
                            onClick = { onSelectInterface(idx) },
                            label = { Text("${nic.interfaceName} · ${nic.ipv4Address}") },
                            modifier = Modifier.tvFocusHighlight(shape = RoundedCornerShape(8.dp)),
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.ui_tv_bridge_security_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QrCodeCanvas(
    matrix: QrCodeMatrix,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(UvUShapes.medium)
            .background(Color.White)
            .padding(12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val cellSize = size.minDimension / matrix.size.toFloat()
            val offsetX = (size.width - cellSize * matrix.size) / 2f
            val offsetY = (size.height - cellSize * matrix.size) / 2f
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix[x, y]) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(offsetX + x * cellSize, offsetY + y * cellSize),
                            size = Size(cellSize + 0.5f, cellSize + 0.5f),
                        )
                    }
                }
            }
        }
    }
}
