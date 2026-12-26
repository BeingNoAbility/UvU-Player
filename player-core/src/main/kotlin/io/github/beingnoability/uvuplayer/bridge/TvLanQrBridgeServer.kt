package io.github.beingnoability.uvuplayer.bridge

import io.github.beingnoability.uvuplayer.platform.isOnAndroidMainThread
import kotlinx.coroutines.CancellationException

import io.github.beingnoability.uvuplayer.backup.InvalidBackupPassphraseException
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.backup.webdav.SyncConnectionTestResult
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfig
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.webdav.validateWebDavBaseUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class LanInterfaceCandidate(
    val interfaceName: String,
    val ipv4Address: String,
)

enum class TvBridgeStatus {
    RUNNING,
    COMPLETED,
    LOCKED,
    EXPIRED,
    CLOSED,
}

data class TvBridgeSessionState(
    val status: TvBridgeStatus = TvBridgeStatus.RUNNING,
    val port: Int = 0,
    val token: String = "",
    val pin: String = "",
    val interfaces: List<LanInterfaceCandidate> = emptyList(),
    val selectedInterfaceIndex: Int = 0,
    val expiresAtMs: Long = 0L,
    val remainingPinAttempts: Int = TvLanQrBridgeServer.MAX_PIN_ATTEMPTS,
    val completionAction: String? = null,
) {
    val activeInterface: LanInterfaceCandidate?
        get() = interfaces.getOrNull(selectedInterfaceIndex) ?: interfaces.firstOrNull()

    val qrUrl: String?
        get() = activeInterface?.let { iface ->
            if (port > 0 && token.isNotEmpty()) "http://${iface.ipv4Address}:$port/?t=$token" else null
        }
}

interface TvBridgeCallbacks {
    suspend fun testWebDav(connection: WebDavConnection): ConnectionTestResult
    suspend fun saveWebDav(connection: WebDavConnection)
    suspend fun testSmb(connection: SmbConnection): ConnectionTestResult
    suspend fun saveSmb(connection: SmbConnection)
    suspend fun exportBackup(passphrase: String, includeSecrets: Boolean): ByteArray
    suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean): String
    suspend fun exportDiagnosticsZip(): ByteArray
    suspend fun testWebDavSync(config: WebDavSyncConfig): SyncConnectionTestResult =
        SyncConnectionTestResult.NetworkError("WebDAV cloud sync is not supported")
    suspend fun saveWebDavSync(config: WebDavSyncConfig) {
        error("WebDAV cloud sync is not supported")
    }
    fun onBridgeActionCompleted(action: String, languageChanged: Boolean = false) {}
}

/**
 * 严格 RFC1918 私网 IPv4 网卡枚举：自动排除 loopback、`tun*`/`tap*`/`ppp*`/`wg*`/`rmnet*`/`ccmni*`/`dummy*`/`v4-*`，
 * 优先排序 `eth*` 与 `wlan*`，供 TV 端防 VPN/双网卡踩坑与一键切换。
 */
fun enumerateLanIpv4Candidates(): List<LanInterfaceCandidate> {
    val found = mutableListOf<LanInterfaceCandidate>()
    val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
    while (ifaces.hasMoreElements()) {
        val nif = ifaces.nextElement()
        val name = nif.name.orEmpty().lowercase(Locale.US)
        if (!runCatching { nif.isUp && !nif.isLoopback && !nif.isPointToPoint }.getOrDefault(false)) continue
        if (isExcludedInterfaceName(name)) continue
        val addrs = nif.inetAddresses
        while (addrs.hasMoreElements()) {
            val addr = addrs.nextElement()
            if (addr is Inet4Address && isRfc1918Ipv4(addr)) {
                val host = addr.hostAddress ?: continue
                found += LanInterfaceCandidate(interfaceName = nif.name.orEmpty(), ipv4Address = host)
            }
        }
    }
    return found
        .distinctBy { it.ipv4Address }
        .sortedWith(
            compareBy<LanInterfaceCandidate> { interfacePriority(it.interfaceName) }
                .thenBy { it.interfaceName }
                .thenBy { it.ipv4Address },
        )
}

internal fun isExcludedInterfaceName(lowerName: String): Boolean =
    lowerName == "lo" ||
        lowerName.startsWith("tun") ||
        lowerName.startsWith("tap") ||
        lowerName.startsWith("ppp") ||
        lowerName.startsWith("wg") ||
        lowerName.startsWith("rmnet") ||
        lowerName.startsWith("ccmni") ||
        lowerName.startsWith("dummy") ||
        lowerName.startsWith("v4-") ||
        lowerName.startsWith("docker")

internal fun interfacePriority(name: String): Int {
    val lower = name.lowercase(Locale.US)
    return when {
        lower.startsWith("eth") -> 0
        lower.startsWith("wlan") || lower.startsWith("wifi") -> 1
        lower.startsWith("en") -> 2
        else -> 3
    }
}

internal fun isRfc1918Ipv4(address: InetAddress?): Boolean {
    if (address !is Inet4Address) return false
    val b = address.address
    if (b.size != 4) return false
    val o0 = b[0].toInt() and 0xFF
    val o1 = b[1].toInt() and 0xFF
    return o0 == 10 ||
        (o0 == 172 && o1 in 16..31) ||
        (o0 == 192 && o1 == 168)
}

/**
 * TV 三合一临时局域网扫码桥（零外部服务端依赖，纯 stdlib `ServerSocket`）：
 * 1. 仅用户主动打开弹窗时启动，5 分钟硬性 TTL，单次保存/导入/关窗/`onStop()` 立即关闭；
 * 2. 强制校验 RFC1918 局域网来源 IP；
 * 3. URL 含 128-bit CSPRNG 一次性 Token + TV 屏幕展示独立 6 位数字 PIN（错 5 次立即锁定关停）；
 * 4. 所有密码与备份口令仅经 HTTP `POST` 请求体提交、响应带 `Cache-Control: no-store`、零 TV 端遥控器输密码、只写不回读；
 * 5. 内置 `zh-CN` / `en` 双语手机端网页（默认跟随 TV 当前语言并支持一键 `中 / EN` 切换）。
 */
class TvLanQrBridgeServer(
    private val callbacks: TvBridgeCallbacks,
    private val defaultLang: String = "zh",
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val allowLoopbackForTest: Boolean = false,
    private val interfacesOverride: List<LanInterfaceCandidate>? = null,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val wrongPinCount = AtomicInteger(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "uvu-qr-bridge").apply { isDaemon = true }
    }
    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress("0.0.0.0", 0))
        soTimeout = 1_500
    }
    private val random = SecureRandom()
    val token: String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    val pin: String = "%06d".format(random.nextInt(1_000_000))
    val port: Int = serverSocket.localPort
    val expiresAtMs: Long = System.currentTimeMillis() + ttlMs

    private val _state = MutableStateFlow(
        TvBridgeSessionState(
            status = TvBridgeStatus.RUNNING,
            port = port,
            token = token,
            pin = pin,
            interfaces = interfacesOverride ?: enumerateLanIpv4Candidates(),
            selectedInterfaceIndex = 0,
            expiresAtMs = expiresAtMs,
            remainingPinAttempts = MAX_PIN_ATTEMPTS,
        ),
    )
    val state: StateFlow<TvBridgeSessionState> = _state.asStateFlow()

    private val acceptJob: Job
    private val ttlJob: Job

    init {
        acceptJob = scope.launch { acceptLoop() }
        ttlJob = scope.launch {
            delay(ttlMs.coerceAtLeast(100L))
            terminate(TvBridgeStatus.EXPIRED)
        }
    }

    fun selectInterface(index: Int) {
        val current = _state.value
        if (index in current.interfaces.indices) {
            _state.value = current.copy(selectedInterfaceIndex = index)
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }
            val remote = socket.inetAddress
            val allowedPeer = isRfc1918Ipv4(remote) || (allowLoopbackForTest && remote?.isLoopbackAddress == true)
            if (!allowedPeer) {
                runCatching { socket.close() }
                continue
            }
            try {
                executor.execute { handleClient(socket) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                runCatching { socket.close() }
            }
        }
    }

    private class HeaderLimitExceededException(message: String) : IllegalStateException(message)

    private fun handleClient(socket: Socket) {
        try {
            // 认证前收紧读头超时，防未认证慢连接或超长/海量 Header 在 32-bit TV 上打爆堆内存
            socket.soTimeout = HEADER_READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val requestLine = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")

            val headers = LinkedHashMap<String, String>()
            var headerCount = 0
            var totalHeaderBytes = requestLine.length
            while (true) {
                val line = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: break
                if (line.isEmpty()) break
                headerCount++
                totalHeaderBytes += line.length + 2
                if (headerCount > MAX_HEADER_COUNT || totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                    throw HeaderLimitExceededException("HTTP headers exceed bridge limits")
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            if (closed.get() || System.currentTimeMillis() > expiresAtMs) {
                writeJson(socket, 410, """{"ok":false,"error":"Session expired"}""")
                return
            }

            val reqToken = parseQueryParam(query, "t").ifEmpty { headers["x-uvu-token"].orEmpty() }
            if (!constantTimeEquals(reqToken, token)) {
                writeJson(socket, 403, """{"ok":false,"error":"Invalid or missing token"}""")
                return
            }

            if (method == "GET" && (path == "/" || path == "/index.html")) {
                val scriptNonce = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                val html = TvBridgeWebAppHtml.render(
                    token = token,
                    nonce = scriptNonce,
                    initialLang = resolveInitialLang(defaultLang, headers["accept-language"]),
                )
                writeBytes(
                    socket = socket,
                    statusCode = 200,
                    contentType = "text/html; charset=utf-8",
                    body = html.toByteArray(Charsets.UTF_8),
                    extraHeaders = mapOf(
                        "Content-Security-Policy" to
                            "default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-$scriptNonce'; connect-src 'self'",
                    ),
                )
                return
            }

            if (method != "POST") {
                writeJson(socket, 405, """{"ok":false,"error":"Method not allowed"}""")
                return
            }

            // Verify 6-digit PIN from X-UvU-Pin header BEFORE reading or allocating the request body
            // to prevent unauthenticated large-body memory pressure on 32-bit TVs; 5 consecutive failures lock & close bridge.
            val submittedPin = headers["x-uvu-pin"]?.trim().orEmpty()
            if (!verifyPinOrLock(submittedPin)) {
                val remaining = (MAX_PIN_ATTEMPTS - wrongPinCount.get()).coerceAtLeast(0)
                val status = if (remaining == 0) 423 else 403
                writeJson(
                    socket,
                    status,
                    """{"ok":false,"error":"Invalid PIN","remainingAttempts":$remaining,"locked":${remaining == 0}}""",
                )
                return
            }

            socket.soTimeout = 15_000
            val contentType = headers["content-type"].orEmpty().lowercase(Locale.US)
            val isBinaryBackupImport = path == "/api/backup/import" && contentType.startsWith("application/octet-stream")
            val maxBodyBytes = if (isBinaryBackupImport) MAX_BINARY_BACKUP_IMPORT_BYTES else MAX_REQUEST_BODY_BYTES
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength < 0 || contentLength > maxBodyBytes) {
                writeJson(socket, 413, """{"ok":false,"error":"Request payload too large"}""")
                return
            }
            val bodyBytes = readExactBytes(input, contentLength)

            check(!isOnAndroidMainThread()) { "TvLanQrBridgeServer must handle sockets off the Android main thread" }
            kotlinx.coroutines.runBlocking {
                if (isBinaryBackupImport) {
                    val passphrase = runCatching {
                        String(Base64.getDecoder().decode(headers["x-uvu-passphrase-b64"].orEmpty()), Charsets.UTF_8)
                    }.getOrDefault("")
                    val restoreSecrets = headers["x-uvu-restore-secrets"]?.equals("false", ignoreCase = true) != true
                    handleBinaryBackupImport(socket, bodyBytes, passphrase, restoreSecrets)
                } else {
                    dispatchJsonRoute(socket, path, String(bodyBytes, Charsets.UTF_8))
                }
            }
        } catch (_: HeaderLimitExceededException) {
            runCatching { writeJson(socket, 431, """{"ok":false,"error":"Request header fields too large"}""") }
        } catch (_: Throwable) {
            runCatching { writeJson(socket, 500, """{"ok":false,"error":"Internal bridge error"}""") }
        } finally {
            runCatching { socket.close() }
        }
    }

    private suspend fun dispatchJsonRoute(socket: Socket, path: String, bodyText: String) {
        when (path) {
            "/api/test-source" -> handleSourceAction(socket, bodyText, persist = false)
            "/api/push-source" -> handleSourceAction(socket, bodyText, persist = true)
            "/api/backup/export" -> handleBackupExport(socket, bodyText)
            "/api/backup/import" -> handleBackupImport(socket, bodyText)
            "/api/diagnostics/download" -> handleDiagnosticsDownload(socket)
            TvLanQrBridgeSyncEndpoints.PATH_SYNC_TEST ->
                TvLanQrBridgeSyncEndpoints.handleSyncAction(bodyText, persist = false, callbacks, syncResponder(socket))
            TvLanQrBridgeSyncEndpoints.PATH_SYNC_SAVE ->
                TvLanQrBridgeSyncEndpoints.handleSyncAction(bodyText, persist = true, callbacks, syncResponder(socket))
            else -> writeJson(socket, 404, """{"ok":false,"error":"Not found"}""")
        }
    }

    private suspend fun handleSourceAction(socket: Socket, bodyText: String, persist: Boolean) {
        val req = runCatching { json.decodeFromString(SourcePushRequest.serializer(), bodyText) }.getOrNull()
        if (req == null) {
            writeJson(socket, 400, """{"ok":false,"error":"Invalid JSON request"}""")
            return
        }
        when (req.kind.lowercase(Locale.US)) {
            "webdav" -> {
                val urlCheck = validateWebDavBaseUrl(req.baseUrl)
                if (!urlCheck.isValid) {
                    writeJson(socket, 400, errorJson(urlCheck.errorMessage ?: "Invalid WebDAV URL"))
                    return
                }
                val conn = WebDavConnection(
                    id = UUID.randomUUID().toString(),
                    name = req.name.trim().ifBlank { urlCheck.normalizedUrl.orEmpty() },
                    baseUrl = requireNotNull(urlCheck.normalizedUrl),
                    username = req.username.trim(),
                    password = req.password,
                    allowInsecureTls = req.allowInsecureTls &&
                        urlCheck.normalizedUrl.startsWith("https://", ignoreCase = true),
                )
                if (!persist) {
                    val result = callbacks.testWebDav(conn)
                    writeTestResult(socket, result)
                } else {
                    try {
                        callbacks.saveWebDav(conn)
                        writeCompletedJsonAndClose(socket, "webdav_saved", """{"ok":true,"action":"webdav_saved"}""")
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        writeJson(socket, 400, errorJson(redactSensitiveText(t.message ?: "Save failed")))
                    }
                }
            }
            "smb" -> {
                val host = req.host.trim()
                val share = req.share.trim().trim('/')
                if (host.isEmpty() || share.isEmpty() || req.port !in 1..65535) {
                    writeJson(socket, 400, """{"ok":false,"error":"Host, port, and share name are required"}""")
                    return
                }
                val conn = SmbConnection(
                    id = UUID.randomUUID().toString(),
                    name = req.name.trim().ifBlank { "$host/$share" },
                    host = host,
                    port = req.port,
                    share = share,
                    username = req.username.trim(),
                    password = req.password,
                    domain = req.domain.trim(),
                    requireEncryption = req.requireEncryption,
                )
                if (!persist) {
                    val result = callbacks.testSmb(conn)
                    writeTestResult(socket, result)
                } else {
                    try {
                        callbacks.saveSmb(conn)
                        writeCompletedJsonAndClose(socket, "smb_saved", """{"ok":true,"action":"smb_saved"}""")
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        writeJson(socket, 400, errorJson(redactSensitiveText(t.message ?: "Save failed")))
                    }
                }
            }
            else -> writeJson(socket, 400, """{"ok":false,"error":"Unsupported source kind"}""")
        }
    }

    private suspend fun handleBackupExport(socket: Socket, bodyText: String) {
        val req = runCatching { json.decodeFromString(BackupExportRequest.serializer(), bodyText) }.getOrNull()
        val minLen = minBackupPassphraseLength(req?.includeSecrets != false)
        if (req == null || req.passphrase.length < minLen) {
            writeJson(
                socket,
                400,
                errorJson("Passphrase must be at least $minLen characters"),
            )
            return
        }
        val bytes = try {
            callbacks.exportBackup(req.passphrase, req.includeSecrets)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            writeJson(socket, 500, errorJson(redactSensitiveText(t.message ?: "Export failed")))
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        writeBytes(
            socket = socket,
            statusCode = 200,
            contentType = "application/octet-stream",
            body = bytes,
            extraHeaders = mapOf(
                "Content-Disposition" to "attachment; filename=\"uvu-backup-$stamp.uvubak\"",
            ),
        )
    }

    private suspend fun handleBinaryBackupImport(
        socket: Socket,
        archiveBytes: ByteArray,
        passphrase: String,
        restoreSecrets: Boolean,
    ) {
        if (passphrase.isEmpty() || archiveBytes.isEmpty()) {
            writeJson(socket, 400, """{"ok":false,"error":"Backup file and passphrase are required"}""")
            return
        }
        try {
            val summary = callbacks.importBackup(archiveBytes, passphrase, restoreSecrets)
            val langChanged = summary.contains("LANG_CHANGED")
            val cleanSummary = summary.removeSuffix("|LANG_CHANGED")
            writeCompletedJsonAndClose(
                socket = socket,
                action = "backup_imported",
                bodyJson = """{"ok":true,"action":"backup_imported","summary":${jsonString(cleanSummary)}}""",
                languageChanged = langChanged,
            )
        } catch (_: InvalidBackupPassphraseException) {
            writeJson(socket, 400, """{"ok":false,"error":"Incorrect passphrase or tampered backup"}""")
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            writeJson(socket, 400, errorJson(redactSensitiveText(t.message ?: "Import failed")))
        }
    }

    private suspend fun handleBackupImport(socket: Socket, bodyText: String) {
        val req = runCatching { json.decodeFromString(BackupImportRequest.serializer(), bodyText) }.getOrNull()
        if (req == null || req.passphrase.isEmpty() || req.archiveBase64.isBlank()) {
            writeJson(socket, 400, """{"ok":false,"error":"Backup file and passphrase are required"}""")
            return
        }
        val archiveBytes = try {
            Base64.getDecoder().decode(req.archiveBase64)
        } catch (_: Throwable) {
            writeJson(socket, 400, """{"ok":false,"error":"Invalid backup file encoding"}""")
            return
        }
        try {
            val summary = callbacks.importBackup(archiveBytes, req.passphrase, req.restoreSecrets)
            val langChanged = summary.contains("LANG_CHANGED")
            val cleanSummary = summary.removeSuffix("|LANG_CHANGED")
            writeCompletedJsonAndClose(
                socket = socket,
                action = "backup_imported",
                bodyJson = """{"ok":true,"action":"backup_imported","summary":${jsonString(cleanSummary)}}""",
                languageChanged = langChanged,
            )
        } catch (_: InvalidBackupPassphraseException) {
            writeJson(socket, 400, """{"ok":false,"error":"Incorrect passphrase or tampered backup"}""")
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            writeJson(socket, 400, errorJson(redactSensitiveText(t.message ?: "Import failed")))
        }
    }

    private suspend fun handleDiagnosticsDownload(socket: Socket) {
        val zipBytes = try {
            callbacks.exportDiagnosticsZip()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            writeJson(socket, 500, errorJson(redactSensitiveText(t.message ?: "Diagnostics export failed")))
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        writeBytes(
            socket = socket,
            statusCode = 200,
            contentType = "application/zip",
            body = zipBytes,
            extraHeaders = mapOf(
                "Content-Disposition" to "attachment; filename=\"uvu-diagnostics-$stamp.zip\"",
            ),
        )
    }

    private fun writeTestResult(socket: Socket, result: ConnectionTestResult) {
        val ok = result is ConnectionTestResult.Success
        val msg = when (result) {
            ConnectionTestResult.Success -> "Connection successful"
            is ConnectionTestResult.TlsUntrusted -> "Certificate not trusted (enable self-signed HTTPS if private NAS)"
            is ConnectionTestResult.AuthFailed -> result.detail?.takeIf { it.isNotBlank() } ?: "Authentication failed"
            is ConnectionTestResult.Unreachable -> result.detail?.takeIf { it.isNotBlank() } ?: "Host unreachable"
        }
        writeJson(socket, 200, """{"ok":$ok,"message":${jsonString(redactSensitiveText(msg))}}""")
    }

    private fun verifyPinOrLock(submittedPin: String): Boolean {
        if (constantTimeEquals(submittedPin, pin)) {
            wrongPinCount.set(0)
            _state.value = _state.value.copy(remainingPinAttempts = MAX_PIN_ATTEMPTS)
            return true
        }
        val count = wrongPinCount.incrementAndGet()
        val remaining = (MAX_PIN_ATTEMPTS - count).coerceAtLeast(0)
        _state.value = _state.value.copy(remainingPinAttempts = remaining)
        if (count >= MAX_PIN_ATTEMPTS) {
            terminate(TvBridgeStatus.LOCKED)
        }
        return false
    }

    private fun writeCompletedJsonAndClose(
        socket: Socket,
        action: String,
        bodyJson: String,
        languageChanged: Boolean = false,
    ) {
        // 先发布 COMPLETED 状态再刷出 HTTP 200，避免客户端收到 200 后瞬间读到滞后的 RUNNING 状态
        _state.value = _state.value.copy(status = TvBridgeStatus.COMPLETED, completionAction = action)
        writeJson(socket, 200, bodyJson)
        scope.launch {
            delay(250L) // allow HTTP 200 response bytes to flush to phone browser before closing socket
            terminate(TvBridgeStatus.COMPLETED)
            callbacks.onBridgeActionCompleted(action, languageChanged)
        }
    }

    private fun terminate(finalStatus: TvBridgeStatus) {
        if (!closed.compareAndSet(false, true)) return
        _state.value = _state.value.copy(status = finalStatus)
        runCatching { serverSocket.close() }
        ttlJob.cancel()
        acceptJob.cancel()
        scope.cancel()
        executor.shutdownNow()
    }

    override fun close() {
        terminate(TvBridgeStatus.CLOSED)
    }

    private fun resolveInitialLang(defaultLang: String, acceptLanguage: String?): String {
        if (defaultLang.startsWith("zh", ignoreCase = true)) return "zh"
        if (defaultLang.startsWith("en", ignoreCase = true)) return "en"
        return if (acceptLanguage?.contains("zh", ignoreCase = true) == true) "zh" else "en"
    }

    private fun syncResponder(socket: Socket): TvBridgeSyncResponder = object : TvBridgeSyncResponder {
        override fun writeJson(statusCode: Int, jsonBody: String) {
            this@TvLanQrBridgeServer.writeJson(socket, statusCode, jsonBody)
        }
        override fun writeCompletedAndClose(action: String, bodyJson: String) {
            writeCompletedJsonAndClose(socket, action, bodyJson)
        }
    }

    private fun writeJson(socket: Socket, statusCode: Int, jsonBody: String) {
        writeBytes(socket, statusCode, "application/json; charset=utf-8", jsonBody.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(
        socket: Socket,
        statusCode: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            410 -> "Gone"
            413 -> "Payload Too Large"
            423 -> "Locked"
            else -> "Internal Server Error"
        }
        val headerText = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Connection: close\r\n")
            extraHeaders.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headerText.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun errorJson(message: String): String = """{"ok":false,"error":${jsonString(message)}}"""

    private fun jsonString(s: String): String = json.encodeToString(String.serializer(), s)

    private fun readAsciiLine(input: BufferedInputStream, maxLineBytes: Int = MAX_HEADER_LINE_BYTES): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else String(baos.toByteArray(), Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > maxLineBytes) throw HeaderLimitExceededException("HTTP header line too long")
        }
        return String(baos.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(out, off, length - off)
            if (n <= 0) break
            off += n
        }
        return if (off == length) out else out.copyOf(off)
    }

    private fun parseQueryParam(query: String, key: String): String {
        if (query.isEmpty()) return ""
        return query.split('&')
            .firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')
            ?.trim()
            .orEmpty()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val ba = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return ba.isNotEmpty() && MessageDigest.isEqual(ba, bb)
    }

    @Serializable
    private data class SourcePushRequest(
        val kind: String = "",
        val name: String = "",
        val baseUrl: String = "",
        val host: String = "",
        val port: Int = 445,
        val share: String = "",
        val username: String = "",
        val password: String = "",
        val domain: String = "",
        val allowInsecureTls: Boolean = false,
        val requireEncryption: Boolean = false,
    )

    @Serializable
    private data class BackupExportRequest(
        val passphrase: String = "",
        val includeSecrets: Boolean = true,
    )

    @Serializable
    private data class BackupImportRequest(
        val passphrase: String = "",
        val restoreSecrets: Boolean = true,
        val archiveBase64: String = "",
    )

    companion object {
        const val DEFAULT_TTL_MS: Long = 5L * 60L * 1_000L
        const val MAX_PIN_ATTEMPTS: Int = 5
        private const val HEADER_READ_TIMEOUT_MS: Int = 5_000
        private const val MAX_HEADER_COUNT: Int = 64
        private const val MAX_HEADER_LINE_BYTES: Int = 4 * 1024
        private const val MAX_TOTAL_HEADER_BYTES: Int = 16 * 1024
        private const val MAX_REQUEST_BODY_BYTES: Int = 6 * 1024 * 1024
        private const val MAX_BINARY_BACKUP_IMPORT_BYTES: Int = io.github.beingnoability.uvuplayer.backup.UVU_BACKUP_MAX_ARCHIVE_BYTES
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * 零外部 CDN 离线双语（`zh-CN` / `en`）手机伴侣网页：
 * 模板存放于 Java classpath 资源 `/bridge/tv_bridge_webapp.html`，在纯 JVM 单测与 Android APK/AAB 中均无缝加载。
 */
internal object TvBridgeWebAppHtml {
    private val template: String by lazy {
        val stream = requireNotNull(
            TvBridgeWebAppHtml::class.java.getResourceAsStream("/bridge/tv_bridge_webapp.html"),
        ) { "Missing classpath resource: /bridge/tv_bridge_webapp.html" }
        stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun render(token: String, nonce: String, initialLang: String): String =
        TvLanQrBridgeSyncEndpoints.augmentWebAppHtml(
            template
                .replace("{{INITIAL_LANG}}", initialLang)
                .replace("{{NONCE}}", nonce)
                .replace("{{TOKEN}}", token),
        )
}
