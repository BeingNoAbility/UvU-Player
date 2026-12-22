package io.github.beingnoability.uvuplayer.bridge

import io.github.beingnoability.uvuplayer.backup.InvalidBackupPassphraseException
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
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

    fun refreshInterfaces() {
        val current = _state.value
        val updated = interfacesOverride ?: enumerateLanIpv4Candidates()
        val prevIp = current.activeInterface?.ipv4Address
        val nextIdx = updated.indexOfFirst { it.ipv4Address == prevIp }.takeIf { it >= 0 } ?: 0
        _state.value = current.copy(interfaces = updated, selectedInterfaceIndex = nextIdx)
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

            kotlinx.coroutines.runBlocking {
                if (isBinaryBackupImport) {
                    val passphrase = runCatching {
                        String(Base64.getDecoder().decode(headers["x-uvu-passphrase-b64"].orEmpty()), Charsets.UTF_8)
                    }.getOrDefault("")
                    val restoreSecrets = headers["x-uvu-restore-secrets"]?.equals("false", ignoreCase = true) != true
                    handleBinaryBackupImport(socket, bodyBytes, passphrase, restoreSecrets)
                } else {
                    val bodyText = String(bodyBytes, Charsets.UTF_8)
                    when (path) {
                        "/api/test-source" -> handleSourceAction(socket, bodyText, persist = false)
                        "/api/push-source" -> handleSourceAction(socket, bodyText, persist = true)
                        "/api/backup/export" -> handleBackupExport(socket, bodyText)
                        "/api/backup/import" -> handleBackupImport(socket, bodyText)
                        "/api/diagnostics/download" -> handleDiagnosticsDownload(socket)
                        else -> writeJson(socket, 404, """{"ok":false,"error":"Not found"}""")
                    }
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
                        writeJson(socket, 200, """{"ok":true,"action":"webdav_saved"}""")
                        completeAndClose("webdav_saved")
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
                        writeJson(socket, 200, """{"ok":true,"action":"smb_saved"}""")
                        completeAndClose("smb_saved")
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
            writeJson(socket, 200, """{"ok":true,"action":"backup_imported","summary":${jsonString(cleanSummary)}}""")
            completeAndClose("backup_imported", languageChanged = langChanged)
        } catch (_: InvalidBackupPassphraseException) {
            writeJson(socket, 400, """{"ok":false,"error":"Incorrect passphrase or tampered backup"}""")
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
            writeJson(socket, 200, """{"ok":true,"action":"backup_imported","summary":${jsonString(cleanSummary)}}""")
            completeAndClose("backup_imported", languageChanged = langChanged)
        } catch (_: InvalidBackupPassphraseException) {
            writeJson(socket, 400, """{"ok":false,"error":"Incorrect passphrase or tampered backup"}""")
        } catch (t: Throwable) {
            writeJson(socket, 400, errorJson(redactSensitiveText(t.message ?: "Import failed")))
        }
    }

    private suspend fun handleDiagnosticsDownload(socket: Socket) {
        val zipBytes = try {
            callbacks.exportDiagnosticsZip()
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

    private fun completeAndClose(action: String, languageChanged: Boolean = false) {
        _state.value = _state.value.copy(status = TvBridgeStatus.COMPLETED, completionAction = action)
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
 * 默认跟随 TV 语言并提供顶栏一键 `中 / EN` 切换；所有凭据与口令严格经由 HTTP `POST` 请求体提交。
 */
internal object TvBridgeWebAppHtml {
    fun render(token: String, nonce: String, initialLang: String): String = """<!doctype html>
<html lang="$initialLang">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>UvU Player · TV Companion</title>
<style>
:root{color-scheme:dark light;--bg:#111318;--card:#1b1f27;--bd:#2e3542;--fg:#e8ecf2;--mut:#9aa4b5;--pri:#6ea8fe;--ok:#52c41a;--err:#ff6b6b;}
@media(prefers-color-scheme:light){:root{--bg:#f5f7fb;--card:#fff;--bd:#dce1ea;--fg:#181c24;--mut:#5f6b7c;--pri:#1a66ff;}}
*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg);padding:16px}
.wrap{max-width:520px;margin:0 auto}.hdr{display:flex;justify-content:space-between;align-items:center;margin-bottom:14px}
h1{font-size:18px;margin:0}.lang{border:1px solid var(--bd);background:var(--card);color:var(--fg);border-radius:8px;padding:6px 10px;cursor:pointer}
.card{background:var(--card);border:1px solid var(--bd);border-radius:14px;padding:16px;margin-bottom:14px}
.tabs{display:flex;gap:8px;margin-bottom:14px}.tab{flex:1;padding:10px 8px;border:1px solid var(--bd);border-radius:10px;background:var(--card);color:var(--fg);cursor:pointer;font-weight:600}
.tab.active{background:var(--pri);color:#fff;border-color:var(--pri)}
label{display:block;font-size:13px;color:var(--mut);margin:10px 0 4px}
input[type=text],input[type=password],input[type=number],input[type=file]{width:100%;padding:10px 12px;border-radius:10px;border:1px solid var(--bd);background:var(--bg);color:var(--fg);font-size:15px}
.chk{display:flex;align-items:center;gap:8px;margin-top:10px;font-size:14px;color:var(--fg)}.chk input{width:18px;height:18px}
.row{display:flex;gap:8px;margin-top:14px}.btn{flex:1;padding:11px 14px;border:none;border-radius:10px;background:var(--pri);color:#fff;font-weight:600;font-size:15px;cursor:pointer}
.btn.sec{background:transparent;border:1px solid var(--bd);color:var(--fg)}.msg{margin-top:10px;font-size:13px;white-space:pre-wrap}.msg.ok{color:var(--ok)}.msg.err{color:var(--err)}
.hide{display:none}
</style>
</head>
<body>
<div class="wrap">
  <div class="hdr">
    <h1 data-i18n="title">UvU Player TV Companion</h1>
    <button class="lang" id="langBtn">中 / EN</button>
  </div>
  <div class="card">
    <label for="pin" data-i18n="pinLabel">TV 6-digit PIN</label>
    <input id="pin" type="text" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="000000"/>
  </div>
  <div class="tabs">
    <button class="tab active" data-tab="source" data-i18n="tabSource">Media Source</button>
    <button class="tab" data-tab="backup" data-i18n="tabBackup">Backup / Restore</button>
    <button class="tab" data-tab="diag" data-i18n="tabDiag">Diagnostics</button>
  </div>

  <div class="card" id="pane-source">
    <div class="tabs">
      <button class="tab active" data-kind="webdav">WebDAV</button>
      <button class="tab" data-kind="smb">SMB 2/3</button>
    </div>
    <label data-i18n="nameLabel">Display Name (optional)</label>
    <input id="s-name" type="text"/>
    <div id="f-webdav">
      <label data-i18n="davUrl">WebDAV URL (https:// or http://)</label>
      <input id="s-url" type="text" placeholder="https://nas.local:5006/dav"/>
      <div class="msg err hide" id="dav-http-warn" data-i18n="httpWarn">Warning: plain http:// sends credentials unencrypted. Use only on a trusted LAN.</div>
      <label class="chk"><input id="s-tls" type="checkbox"/><span data-i18n="allowTls">Allow self-signed HTTPS certificate</span></label>
    </div>
    <div id="f-smb" class="hide">
      <label data-i18n="smbHost">Host / IP</label>
      <input id="s-host" type="text" placeholder="nas.local"/>
      <label data-i18n="smbPort">Port</label>
      <input id="s-port" type="number" value="445"/>
      <label data-i18n="smbShare">Share Name</label>
      <input id="s-share" type="text" placeholder="Media"/>
      <label data-i18n="smbDomain">Domain (optional)</label>
      <input id="s-domain" type="text"/>
      <label class="chk"><input id="s-enc" type="checkbox"/><span data-i18n="smbEnc">Require SMB3 encryption</span></label>
    </div>
    <label data-i18n="userLabel">Username (blank for guest/anonymous)</label>
    <input id="s-user" type="text"/>
    <label data-i18n="passLabel">Password</label>
    <input id="s-pass" type="password"/>
    <div class="row">
      <button class="btn sec" id="btnTest" data-i18n="btnTest">Test</button>
      <button class="btn" id="btnPush" data-i18n="btnPush">Push to TV</button>
    </div>
    <div class="msg" id="msg-source"></div>
  </div>

  <div class="card hide" id="pane-backup">
    <h3 style="margin-top:0" data-i18n="expTitle">Export Encrypted Backup (.uvubak)</h3>
    <label data-i18n="passphrase">Encryption Passphrase (min 10 chars with secrets / 8 without)</label>
    <input id="exp-pass" type="password"/>
    <label class="chk"><input id="exp-sec" type="checkbox" checked/><span data-i18n="incSec">Include server passwords &amp; plugin tokens</span></label>
    <div class="row"><button class="btn" id="btnExp" data-i18n="btnExp">Download Backup</button></div>
    <div class="msg" id="msg-exp"></div>
    <hr style="border:none;border-top:1px solid var(--bd);margin:18px 0"/>
    <h3 style="margin-top:0" data-i18n="impTitle">Import Encrypted Backup</h3>
    <label data-i18n="pickFile">Select .uvubak file</label>
    <input id="imp-file" type="file" accept=".uvubak,application/octet-stream,*/*"/>
    <label data-i18n="impPassphrase">Encryption Passphrase</label>
    <input id="imp-pass" type="password"/>
    <label class="chk"><input id="imp-sec" type="checkbox" checked/><span data-i18n="resSec">Restore passwords &amp; plugin tokens (if included)</span></label>
    <div class="row"><button class="btn" id="btnImp" data-i18n="btnImp">Upload &amp; Restore</button></div>
    <div class="msg" id="msg-imp"></div>
  </div>

  <div class="card hide" id="pane-diag">
    <p style="margin-top:0;color:var(--mut);font-size:14px" data-i18n="diagDesc">Downloads a redacted ZIP containing device info, crash ring logs, and diagnostic logs. Passwords and tokens are stripped.</p>
    <div class="row"><button class="btn" id="btnDiag" data-i18n="btnDiag">Download Diagnostics (.zip)</button></div>
    <div class="msg" id="msg-diag"></div>
  </div>
</div>
<script nonce="$nonce">
const TOKEN = ${"\"$token\""};
const I18N = {
  en: {
    title:"UvU Player · TV Companion", pinLabel:"TV 6-digit PIN (shown on TV screen)",
    tabSource:"Media Source", tabBackup:"Backup / Restore", tabDiag:"Diagnostics",
    nameLabel:"Display Name (optional)", davUrl:"WebDAV URL (https:// or http://)",
    httpWarn:"Warning: plain http:// transmits passwords unencrypted. Use only on a trusted LAN.",
    allowTls:"Allow self-signed HTTPS certificate", smbHost:"Host / IP", smbPort:"Port",
    smbShare:"Share Name", smbDomain:"Domain (optional)", smbEnc:"Require SMB3 encryption",
    userLabel:"Username (leave blank for guest)", passLabel:"Password",
    btnTest:"Test", btnPush:"Save to TV", expTitle:"Export Encrypted Backup (.uvubak)",
    impTitle:"Import Backup to TV", passphrase:"Backup Passphrase (min 10 chars with secrets / 8 without)",
    impPassphrase:"Backup Passphrase",
    incSec:"Include server passwords & plugin tokens", resSec:"Restore passwords & tokens (if included)",
    pickFile:"Choose .uvubak file", btnExp:"Download Backup", btnImp:"Upload & Restore",
    diagDesc:"Downloads a redacted ZIP with device info, crash ring buffer, and logs (credentials, hosts, and media paths stripped).",
    btnDiag:"Download Diagnostics (.zip)", needPin:"Please enter the 6-digit PIN shown on TV.",
    working:"Working...", saved:"Saved to TV! Bridge closed.", imported:"Backup restored to TV! Bridge closed.",
    downloaded:"Download started."
  },
  zh: {
    title:"UvU Player · 电视扫码助手", pinLabel:"电视屏幕上的 6 位 PIN 码",
    tabSource:"推送媒体源", tabBackup:"备份与恢复", tabDiag:"诊断日志",
    nameLabel:"显示名称（可选）", davUrl:"WebDAV 地址（https:// 或 http://）",
    httpWarn:"风险提示：明文 http:// 会以未加密方式传输账号密码，仅建议在受信任的局域网使用。",
    allowTls:"允许自签 HTTPS 证书", smbHost:"主机地址 / IP", smbPort:"端口",
    smbShare:"共享目录名", smbDomain:"域（可选）", smbEnc:"强制 SMB3 加密",
    userLabel:"用户名（留空使用匿名/Guest）", passLabel:"密码",
    btnTest:"测试连接", btnPush:"推送保存到电视", expTitle:"导出加密备份（.uvubak）",
    impTitle:"上传备份恢复到电视", passphrase:"备份加密口令（含密码至少 10 位，仅结构至少 8 位）",
    impPassphrase:"备份加密口令",
    incSec:"包含媒体源密码与插件令牌", resSec:"恢复密码与插件令牌（若备份包含）",
    pickFile:"选择 .uvubak 备份文件", btnExp:"导出并下载备份", btnImp:"上传并恢复到电视",
    diagDesc:"下载已脱敏的诊断日志包（含设备信息、崩溃环缓存与应用日志，已剔除密码、主机与媒体路径）。",
    btnDiag:"下载脱敏诊断包（.zip）", needPin:"请先输入电视屏幕上显示的 6 位 PIN 码。",
    working:"正在处理...", saved:"已成功保存到电视，临时桥已自动关闭。", imported:"备份已恢复到电视，临时桥已自动关闭。",
    downloaded:"已开始下载。"
  }
};
let lang = "$initialLang" === "zh" ? "zh" : "en";
let sourceKind = "webdav";
function t(k){ return (I18N[lang]||I18N.en)[k] || k; }
function applyLang(){
  document.querySelectorAll("[data-i18n]").forEach(el => { el.textContent = t(el.dataset.i18n); });
}
applyLang();
function updateHttpWarn(){
  const v = (document.getElementById("s-url").value || "").trim().toLowerCase();
  document.getElementById("dav-http-warn").classList.toggle("hide", !v.startsWith("http://"));
}
document.getElementById("s-url").oninput = updateHttpWarn;
document.getElementById("langBtn").onclick = () => { lang = lang === "zh" ? "en" : "zh"; applyLang(); };
document.querySelectorAll(".tab[data-tab]").forEach(btn => btn.onclick = () => {
  document.querySelectorAll(".tab[data-tab]").forEach(b => b.classList.remove("active"));
  btn.classList.add("active");
  ["source","backup","diag"].forEach(p => document.getElementById("pane-"+p).classList.toggle("hide", p !== btn.dataset.tab));
});
document.querySelectorAll(".tab[data-kind]").forEach(btn => btn.onclick = () => {
  document.querySelectorAll(".tab[data-kind]").forEach(b => b.classList.remove("active"));
  btn.classList.add("active");
  sourceKind = btn.dataset.kind;
  document.getElementById("f-webdav").classList.toggle("hide", sourceKind !== "webdav");
  document.getElementById("f-smb").classList.toggle("hide", sourceKind !== "smb");
});
function setMsg(id, text, ok){ const el = document.getElementById(id); el.textContent = text; el.className = "msg " + (ok ? "ok" : "err"); }
function getPin(msgId){ const p = document.getElementById("pin").value.trim(); if(p.length !== 6){ setMsg(msgId, t("needPin"), false); return null; } return p; }
async function postJson(url, pin, body){
  const res = await fetch(url, {method:"POST", headers:{"Content-Type":"application/json","X-UvU-Token":TOKEN,"X-UvU-Pin":pin}, body:JSON.stringify(body)});
  const data = await res.json().catch(()=>({ok:false,error:"HTTP "+res.status}));
  return {status:res.status, data};
}
function collectSource(){
  return {
    kind:sourceKind, name:document.getElementById("s-name").value,
    baseUrl:document.getElementById("s-url").value, allowInsecureTls:document.getElementById("s-tls").checked,
    host:document.getElementById("s-host").value, port:parseInt(document.getElementById("s-port").value||"445",10),
    share:document.getElementById("s-share").value, domain:document.getElementById("s-domain").value,
    requireEncryption:document.getElementById("s-enc").checked,
    username:document.getElementById("s-user").value, password:document.getElementById("s-pass").value
  };
}
document.getElementById("btnTest").onclick = async () => {
  const pin = getPin("msg-source"); if(!pin) return;
  setMsg("msg-source", t("working"), true);
  const {data} = await postJson("/api/test-source", pin, collectSource());
  setMsg("msg-source", data.message || data.error || String(data.ok), !!data.ok);
};
document.getElementById("btnPush").onclick = async () => {
  const pin = getPin("msg-source"); if(!pin) return;
  setMsg("msg-source", t("working"), true);
  const {data} = await postJson("/api/push-source", pin, collectSource());
  setMsg("msg-source", data.ok ? t("saved") : (data.error || "Failed"), !!data.ok);
};
document.getElementById("btnExp").onclick = async () => {
  const pin = getPin("msg-exp"); if(!pin) return;
  setMsg("msg-exp", t("working"), true);
  const res = await fetch("/api/backup/export", {
    method:"POST", headers:{"Content-Type":"application/json","X-UvU-Token":TOKEN,"X-UvU-Pin":pin},
    body:JSON.stringify({passphrase:document.getElementById("exp-pass").value, includeSecrets:document.getElementById("exp-sec").checked})
  });
  if(!res.ok){ const d = await res.json().catch(()=>({})); setMsg("msg-exp", d.error||("HTTP "+res.status), false); return; }
  const blob = await res.blob();
  const a = document.createElement("a"); a.href = URL.createObjectURL(blob); a.download = "uvu-backup.uvubak"; a.click();
  setMsg("msg-exp", t("downloaded"), true);
};
document.getElementById("btnImp").onclick = async () => {
  const pin = getPin("msg-imp"); if(!pin) return;
  const f = document.getElementById("imp-file").files[0];
  if(!f){ setMsg("msg-imp", t("pickFile"), false); return; }
  setMsg("msg-imp", t("working"), true);
  const passBytes = new TextEncoder().encode(document.getElementById("imp-pass").value);
  let passBin = ""; for(let i=0;i<passBytes.length;i++) passBin += String.fromCharCode(passBytes[i]);
  const res = await fetch("/api/backup/import", {
    method:"POST",
    headers:{
      "Content-Type":"application/octet-stream",
      "X-UvU-Token":TOKEN,
      "X-UvU-Pin":pin,
      "X-UvU-Passphrase-B64":btoa(passBin),
      "X-UvU-Restore-Secrets":String(document.getElementById("imp-sec").checked)
    },
    body:f
  });
  const data = await res.json().catch(()=>({ok:false,error:"HTTP "+res.status}));
  setMsg("msg-imp", data.ok ? (t("imported") + (data.summary ? "\n"+data.summary : "")) : (data.error || "Failed"), !!data.ok);
};
document.getElementById("btnDiag").onclick = async () => {
  const pin = getPin("msg-diag"); if(!pin) return;
  setMsg("msg-diag", t("working"), true);
  const res = await fetch("/api/diagnostics/download", {
    method:"POST", headers:{"Content-Type":"application/json","X-UvU-Token":TOKEN,"X-UvU-Pin":pin}, body:"{}"
  });
  if(!res.ok){ const d = await res.json().catch(()=>({})); setMsg("msg-diag", d.error||("HTTP "+res.status), false); return; }
  const blob = await res.blob();
  const a = document.createElement("a"); a.href = URL.createObjectURL(blob); a.download = "uvu-diagnostics.zip"; a.click();
  setMsg("msg-diag", t("downloaded"), true);
};
</script>
</body>
</html>"""
}
