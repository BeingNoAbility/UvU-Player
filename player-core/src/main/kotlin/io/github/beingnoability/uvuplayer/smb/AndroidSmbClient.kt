package io.github.beingnoability.uvuplayer.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

internal data class SmbSearchOptions(
    val maxDepth: Int,
    val maxResults: Int = 500,
    val timeoutMs: Long = 30_000L,
    val connectionId: String = "",
    val onProgress: ((searched: Int, found: Int) -> Unit)? = null,
    val onResultFound: ((WebDavSearchResult) -> Unit)? = null,
    val onStopRequested: (() -> Boolean)? = null,
)

internal interface SmbAbortable {
    fun abort()
}

internal class SmbServerRequiresSigningException(
    message: String = "SMB server requires message signing",
) : IOException(message)

/** 只封装 SMBJ，不把第三方类型泄漏到 commonMain。所有调用方必须在 IO 调度器执行。 */
internal class AndroidSmbClient(
    private val connection: SmbConnection,
    private val socketFactory: SocketFactory = ShutdownAwareSocketFactory(),
) : AutoCloseable, SmbAbortable {
    private val shutdownSocketFactory = socketFactory as? ShutdownAwareSocketFactory
    @Volatile private var aborted = false
    @Volatile private var activeConnection: com.hierynomus.smbj.connection.Connection? = null
    @Volatile private var activeClient: SMBClient = createClient(signingRequired = shouldStartWithSigning(connection))

    /**
     * SMBJ 0.14 在启用 SMB 3.x 方言时强制要求 `withSigningEnabled(true)`，且 `Session.send()` 会对所有非访客请求逐包签名；
     * 因此当服务器未要求签名且未开启加密时，优先使用 SMB 2.1/2.0.2 + `withSigningEnabled(false)` 零签名高速通道；
     * 若握手发现 `connectionContext.isServerRequiresSigning` 或仅支持 SMB 3.x / 强制签名，再缓存并自动切换 SMB 3.x 签名连接。
     */
    private fun createClient(signingRequired: Boolean): SMBClient {
        val builder = SmbConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .withReadTimeout(30, TimeUnit.SECONDS)
            .withWriteTimeout(30, TimeUnit.SECONDS)
            .withNegotiatedBufferSize()
            .withEncryptData(connection.requireEncryption)
            .withSocketFactory(socketFactory)
        if (signingRequired || connection.requireEncryption) {
            builder
                .withSigningEnabled(true)
                .withSigningRequired(signingRequired)
        } else {
            builder
                .withDialects(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
                .withSigningEnabled(false)
                .withSigningRequired(false)
        }
        return SMBClient(builder.build())
    }

    fun list(path: String): List<MediaEntry> = withShare { share ->
        listEntries(share, path)
    }

    private fun listEntries(share: DiskShare, path: String): List<MediaEntry> =
        share.list(normalizePath(path))
            .asSequence()
            .filterNot { it.fileName == "." || it.fileName == ".." }
            .map { info ->
                val isDirectory = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val lastModifiedMs = runCatching {
                    info.lastWriteTime?.toEpochMillis()?.takeIf { it > 0L } ?: 0L
                }.getOrDefault(0L)
                MediaEntry(
                    name = info.fileName,
                    path = joinPath(path, info.fileName),
                    isDirectory = isDirectory,
                    size = if (isDirectory) 0L else info.endOfFile,
                    lastModified = lastModifiedMs,
                )
            }
            .toList()

    /**
     * 在单个 `withShare` 会话内执行 BFS 递归搜索（严禁逐目录重建 TCP/SMB 会话）：
     * - 仅对单子目录 `SMBApiException`（如 `#recycle` / `STATUS_ACCESS_DENIED`）跳过继续，
     *   对根目录异常、签名升级错误、连接断链及 `aborted` 上抛；
     * - 使用小写规范路径 `visited` 防软链成环；每步检查 `aborted`、`deadlineMs`、`maxResults` 与 `onStopRequested`。
     */
    fun searchRecursive(
        startPath: String,
        keyword: String,
        options: SmbSearchOptions,
    ): List<WebDavSearchResult> {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty() || options.maxResults <= 0) return emptyList()

        val effectiveDepth = options.maxDepth.coerceIn(0, 5)
        val effectiveConnectionId = options.connectionId.ifEmpty { connection.id }
        val normalizedStart = normalizePath(startPath)
        val startPrefixSlash = normalizedStart.replace('\\', '/')
        val deadlineMs = if (options.timeoutMs > 0L) System.currentTimeMillis() + options.timeoutMs else Long.MAX_VALUE

        return withShare { share ->
            val results = mutableListOf<WebDavSearchResult>()
            var searched = 0
            val visited = HashSet<String>()
            val queue = ArrayDeque<Pair<String, Int>>()
            visited.add(normalizedStart.lowercase())
            queue.addLast(normalizedStart to 0)

            fun shouldStop(): Boolean =
                aborted ||
                    options.onStopRequested?.invoke() == true ||
                    System.currentTimeMillis() >= deadlineMs ||
                    results.size >= options.maxResults

            while (queue.isNotEmpty() && !shouldStop()) {
                val (currentDir, depth) = queue.removeFirst()
                val entries = try {
                    listEntries(share, currentDir)
                } catch (apiError: SMBApiException) {
                    // depth == 0 若已成功说明当前共享无需强制签名；深层子目录异常（如无权限/DFS/STATUS_NOT_SUPPORTED）一律局部跳过防触发整树重跑
                    if (depth == 0 || aborted) {
                        throw apiError
                    }
                    continue
                }
                if (aborted || options.onStopRequested?.invoke() == true) break
                searched += entries.size

                for (entry in entries) {
                    if (shouldStop()) break
                    val isCandidate = entry.isDirectory || isVideoFile(entry.name)
                    if (isCandidate && entry.name.lowercase().contains(kw)) {
                        val rel = relativeSmbPath(entry.path, startPrefixSlash)
                        val found = WebDavSearchResult(
                            file = entry,
                            fullPath = entry.path,
                            relativePath = if (entry.isDirectory && rel.isNotEmpty()) "$rel/" else rel,
                            connectionId = effectiveConnectionId,
                        )
                        results.add(found)
                        options.onResultFound?.invoke(found)
                        options.onProgress?.invoke(searched, results.size)
                    }
                    if (entry.isDirectory && depth < effectiveDepth && !shouldStop()) {
                        val childNorm = normalizePath(entry.path)
                        if (visited.add(childNorm.lowercase())) {
                            queue.addLast(childNorm to (depth + 1))
                        }
                    }
                }
                options.onProgress?.invoke(searched, results.size)
            }
            results
        }
    }

    private fun relativeSmbPath(entryPath: String, startPrefixSlash: String): String {
        val cleanEntry = entryPath.replace('\\', '/').trim('/')
        if (startPrefixSlash.isEmpty()) return cleanEntry
        return if (cleanEntry.startsWith("$startPrefixSlash/", ignoreCase = true)) {
            cleanEntry.substring(startPrefixSlash.length + 1)
        } else if (cleanEntry.equals(startPrefixSlash, ignoreCase = true)) {
            ""
        } else {
            cleanEntry
        }
    }

    /**
     * 在单次 SMB2 会话内按顺序探测并读取首个存在的旁挂小文件（如 `.danmaku.xml` / `.xml`），
     * 使用独立 16 KiB 暂存缓冲写入 [java.io.ByteArrayOutputStream]，避免多块读覆写与多后缀重复握手/断连。
     */
    fun readFirstExistingFile(paths: List<String>, maxBytes: Long): Pair<String, ByteArray>? {
        if (paths.isEmpty() || maxBytes <= 0L) return null
        return withShare { share ->
            val buf = ByteArray(16 * 1024)
            for (path in paths) {
                if (aborted) return@withShare null
                val bytes = runCatching {
                    share.openFile(
                        normalizePath(path),
                        EnumSet.of(AccessMask.GENERIC_READ),
                        EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                        EnumSet.of(
                            SMB2ShareAccess.FILE_SHARE_READ,
                            SMB2ShareAccess.FILE_SHARE_WRITE,
                            SMB2ShareAccess.FILE_SHARE_DELETE,
                        ),
                        SMB2CreateDisposition.FILE_OPEN,
                        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_RANDOM_ACCESS),
                    ).use { file ->
                        val size = file.getFileInformation(FileStandardInformation::class.java).endOfFile
                        if (size !in 1L..maxBytes) return@use null
                        val out = java.io.ByteArrayOutputStream(size.toInt().coerceAtMost(64 * 1024))
                        var offset = 0L
                        while (offset < size) {
                            if (aborted) return@use null
                            val want = minOf(buf.size.toLong(), size - offset).toInt()
                            val n = file.read(buf, offset, 0, want)
                            if (n <= 0) break
                            if (out.size().toLong() + n > maxBytes) return@use null
                            out.write(buf, 0, n)
                            offset += n
                        }
                        if (out.size() > 0) out.toByteArray() else null
                    }
                }.getOrNull()
                if (bytes != null) return@withShare (path to bytes)
            }
            null
        }
    }

    fun openRead(path: String): AndroidSmbFileHandle {
        val connected = connectShare()
        return try {
            val file = connected.share.openFile(
                normalizePath(path),
                EnumSet.of(AccessMask.GENERIC_READ),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(
                    SMB2ShareAccess.FILE_SHARE_READ,
                    SMB2ShareAccess.FILE_SHARE_WRITE,
                    SMB2ShareAccess.FILE_SHARE_DELETE,
                ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_RANDOM_ACCESS),
            )
            val size = file.getFileInformation(FileStandardInformation::class.java).endOfFile
            AndroidSmbFileHandle(
                file = file,
                size = size,
                onAbort = { abort() },
                onClosed = { forceOnly ->
                    connected.close(forceOnly = forceOnly || aborted)
                    activeConnection = null
                    close()
                },
            )
        } catch (error: Throwable) {
            connected.close(forceOnly = aborted)
            activeConnection = null
            throw error
        }
    }

    /** 无锁快速断连：直接关闭底层 TCP socket 并强制结束 SMBJ 连接，不发任何 SMB2 RPC，毫秒级打断阻塞读/打开。 */
    override fun abort() {
        aborted = true
        shutdownSocketFactory?.abortAllSockets()
        runCatching { activeConnection?.close(true) }
    }

    override fun close() = runCatching { activeClient.close() }.getOrDefault(Unit)

    private fun <T> withShare(block: (DiskShare) -> T): T {
        val startedSigned = shouldStartWithSigning(connection)
        return try {
            val connected = connectShare()
            try {
                block(connected.share)
            } finally {
                connected.close(forceOnly = aborted)
                activeConnection = null
            }
        } catch (firstError: Throwable) {
            // 若 connectShare() 内部已完成签名升级重试，则 shouldStartWithSigning(connection) 已为 true，不再做冗余第三次重试
            if (aborted || startedSigned || shouldStartWithSigning(connection) || !isSigningRequiredError(firstError)) {
                throw firstError
            }
            markConnectionRequiresSigning(connection)
            runCatching { activeClient.close() }
            activeClient = createClient(signingRequired = true)
            val connected = connectShareOnce(activeClient, signingRequired = true)
            try {
                block(connected.share)
            } finally {
                connected.close(forceOnly = aborted)
                activeConnection = null
            }
        }
    }

    internal fun connectShare(): ConnectedShare {
        val startedSigned = shouldStartWithSigning(connection)
        return try {
            connectShareOnce(activeClient, signingRequired = startedSigned)
        } catch (firstError: Throwable) {
            if (aborted || startedSigned || !isSigningRequiredError(firstError)) {
                throw firstError
            }
            // 服务器强制要求 SMB2/3 签名或仅支持 SMB3（如 Windows 11 24H2 / 严格 NAS）：缓存标记并自动重试一次
            markConnectionRequiresSigning(connection)
            runCatching { activeClient.close() }
            val signedClient = createClient(signingRequired = true)
            activeClient = signedClient
            connectShareOnce(signedClient, signingRequired = true)
        }
    }

    private fun connectShareOnce(smbClient: SMBClient, signingRequired: Boolean): ConnectedShare {
        if (aborted) throw IOException("SMB client aborted")
        val tcp = smbClient.connect(connection.host, connection.port)
        activeConnection = tcp
        if (aborted) {
            runCatching { tcp.close(true) }
            activeConnection = null
            throw IOException("SMB client aborted")
        }
        return try {
            if (!signingRequired && !connection.requireEncryption && tcp.connectionContext.isServerRequiresSigning) {
                throw SmbServerRequiresSigningException()
            }
            val authCandidates = buildAuthContexts(connection)
            connectWithAuthCandidates(smbClient, tcp, authCandidates)
        } catch (error: Throwable) {
            runCatching { (activeConnection ?: tcp).close(true) }
            if (activeConnection !== tcp) runCatching { tcp.close(true) }
            activeConnection = null
            throw error
        }
    }

    /**
     * 执行认证并挂载磁盘共享：
     * - 当用户名与密码均为空时依次尝试 `AuthenticationContext.guest()` 与 `AuthenticationContext.anonymous()`；
     * - 首次访客认证被服务端拒绝时关闭已污染的 TCP 连接并新建干净连接后回退匿名会话，兼容 OpenWrt / Samba / Windows 无密共享。
     */
    private fun connectWithAuthCandidates(
        smbClient: SMBClient,
        initialTcp: com.hierynomus.smbj.connection.Connection,
        authCandidates: List<AuthenticationContext>,
    ): ConnectedShare {
        var tcp = initialTcp
        var lastError: Throwable? = null
        for ((index, auth) in authCandidates.withIndex()) {
            if (aborted) throw IOException("SMB client aborted")
            if (index > 0) {
                runCatching { tcp.close(true) }
                activeConnection = null
                tcp = smbClient.connect(connection.host, connection.port)
                activeConnection = tcp
                if (aborted) {
                    runCatching { tcp.close(true) }
                    activeConnection = null
                    throw IOException("SMB client aborted")
                }
            }
            try {
                val session = tcp.authenticate(auth)
                val share = session.connectShare(connection.share) as? DiskShare
                    ?: error("SMB share is not a disk share")
                return ConnectedShare(tcp, session, share)
            } catch (error: Throwable) {
                lastError = error
                val hasNext = index < authCandidates.lastIndex
                if (!hasNext || aborted || !shouldFallbackToAnonymousAuth(error)) {
                    runCatching { tcp.close(true) }
                    if (activeConnection === tcp) activeConnection = null
                    throw error
                }
            }
        }
        throw lastError ?: IOException("SMB authentication failed")
    }

    internal data class ConnectedShare(
        val connection: com.hierynomus.smbj.connection.Connection,
        val session: com.hierynomus.smbj.session.Session,
        val share: DiskShare,
    ) : AutoCloseable {
        override fun close() = close(forceOnly = false)

        fun close(forceOnly: Boolean) {
            if (!forceOnly) {
                runCatching { share.close() }
                runCatching { session.close() }
            }
            // force=true 避免 Connection.close() 重复对已注销或已断连会话再发 SMB2_LOGOFF
            runCatching { connection.close(true) }
        }
    }

    companion object {
        private val signingRequiredCache = ConcurrentHashMap<String, Boolean>()

        internal fun signingCacheKey(conn: SmbConnection): String =
            "${conn.host.lowercase()}:${conn.port}:${conn.share.lowercase()}"

        internal fun shouldStartWithSigning(conn: SmbConnection): Boolean =
            conn.requireEncryption || signingRequiredCache[signingCacheKey(conn)] == true

        /** 用户名与密码均为空时依次返回 Guest 与 Anonymous 上下文，否则返回显式凭据。 */
        internal fun buildAuthContexts(conn: SmbConnection): List<AuthenticationContext> =
            if (conn.username.isBlank() && conn.password.isBlank()) {
                listOf(AuthenticationContext.guest(), AuthenticationContext.anonymous())
            } else {
                listOf(
                    AuthenticationContext(
                        conn.username,
                        conn.password.toCharArray(),
                        conn.domain.ifBlank { null },
                    ),
                )
            }

        /** 判断 Guest 认证失败后是否应回退至 Anonymous 会话（排除共享名错误、签名升级错误与网络不可达）。 */
        internal fun shouldFallbackToAnonymousAuth(error: Throwable): Boolean {
            if (isSigningRequiredError(error)) return false
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is SMBApiException) {
                    val statusName = cur.status?.name.orEmpty()
                    if ("BAD_NETWORK_NAME" in statusName) return false
                    return true
                }
                val msg = cur.message.orEmpty().lowercase()
                if ("logon" in msg || "access_denied" in msg || "guest" in msg || "account" in msg || "auth" in msg) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun markConnectionRequiresSigning(conn: SmbConnection) {
            signingRequiredCache[signingCacheKey(conn)] = true
        }

        internal fun clearSigningCacheForTest() {
            signingRequiredCache.clear()
        }

        internal fun isSigningRequiredError(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is SmbServerRequiresSigningException) return true
                val msg = cur.message.orEmpty().lowercase()
                val cls = cur::class.java.simpleName.lowercase()
                if ("signing" in msg ||
                    "signature" in msg ||
                    "invalid_signature" in msg ||
                    "dialect" in msg ||
                    "status_not_supported" in msg ||
                    "signing" in cls
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        fun normalizePath(path: String): String = path.trim().trim('/', '\\').replace('/', '\\')

        fun joinPath(parent: String, child: String): String = listOf(
            parent.trim().trim('/', '\\'),
            child.trim().trim('/', '\\'),
        ).filter { it.isNotEmpty() }.joinToString("/")
    }
}

internal interface SmbReadSource : AutoCloseable, SmbAbortable {
    val size: Long
    fun read(offset: Long, destination: ByteArray, size: Int): Int
    override fun abort() {}
}

internal class AndroidSmbFileHandle(
    private val file: SmbFile,
    override val size: Long,
    private val onAbort: () -> Unit = {},
    private val onClosed: (forceOnly: Boolean) -> Unit,
) : SmbReadSource {
    @Volatile private var aborted = false
    private var closed = false

    @Synchronized
    override fun read(offset: Long, destination: ByteArray, size: Int): Int {
        check(!closed && !aborted) { "SMB file is closed" }
        require(offset >= 0L && size >= 0 && size <= destination.size) { "Invalid SMB read range" }
        return file.read(destination, offset, 0, size).let { if (it < 0) 0 else it }
    }

    /** 无锁快速中止：绝不竞争 @Synchronized read() 锁，直接触发底层 socket 断连唤醒阻塞读。 */
    override fun abort() {
        aborted = true
        runCatching { onAbort() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val wasAborted = aborted
        if (!wasAborted) {
            runCatching { file.close() }
        }
        onClosed(wasAborted)
    }
}

/**
 * Android 上 `DirectTcpTransport.disconnect()` 会先调用 `socket.getInputStream().close()`，
 * 此时后台 `PacketReader` 线程仍阻塞在 `SO_RCVTIMEO = 30s` 的 `read()` 上，导致关闭被拖满 30 秒。
 * 在流/套接字关闭前先 `shutdownInput()` 可立即唤醒阻塞读取，并跟踪全部活跃套接字支持无锁 `abortAllSockets()`。
 */
internal class ShutdownAwareSocketFactory(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
) : SocketFactory() {
    private val activeSockets = ConcurrentHashMap.newKeySet<ShutdownOnCloseSocket>()
    @Volatile private var aborted = false

    fun abortAllSockets() {
        aborted = true
        val snapshot = activeSockets.toList()
        snapshot.forEach { socket ->
            runCatching { socket.close() }
        }
    }

    internal fun activeSocketCountForTest(): Int = activeSockets.size

    private fun trackSocket(raw: Socket): ShutdownOnCloseSocket {
        val holder = arrayOfNulls<ShutdownOnCloseSocket>(1)
        val wrapped = ShutdownOnCloseSocket(raw) { holder[0]?.let(activeSockets::remove) }
        holder[0] = wrapped
        activeSockets.add(wrapped)
        if (aborted) {
            runCatching { wrapped.close() }
            throw IOException("SMB socket factory aborted")
        }
        return wrapped
    }

    override fun createSocket(): Socket = trackSocket(Socket(Proxy.NO_PROXY))

    override fun createSocket(host: String, port: Int): Socket =
        connectNew(InetSocketAddress(host, port), localAddress = null)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectNew(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connectNew(InetSocketAddress(host, port), localAddress = null)

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        connectNew(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun connectNew(remote: SocketAddress, localAddress: SocketAddress?): Socket {
        val raw = Socket(Proxy.NO_PROXY)
        val tracked = trackSocket(raw)
        return try {
            if (localAddress != null) raw.bind(localAddress)
            raw.connect(remote, connectTimeoutMs)
            if (aborted) {
                runCatching { tracked.close() }
                throw IOException("SMB socket factory aborted")
            }
            tracked
        } catch (error: Throwable) {
            runCatching { tracked.close() }
            throw error
        }
    }

    private companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
    }
}

private class ShutdownOnCloseSocket(
    private val delegate: Socket,
    private val onClosed: () -> Unit = {},
) : Socket() {
    private val inputLock = Any()
    private var wrappedInput: InputStream? = null

    override fun connect(endpoint: SocketAddress?) = delegate.connect(endpoint)

    override fun connect(endpoint: SocketAddress?, timeout: Int) = delegate.connect(endpoint, timeout)

    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)

    override fun getInetAddress(): InetAddress? = delegate.inetAddress

    override fun getLocalAddress(): InetAddress = delegate.localAddress

    override fun getPort(): Int = delegate.port

    override fun getLocalPort(): Int = delegate.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

    override fun getInputStream(): InputStream = synchronized(inputLock) {
        wrappedInput ?: object : FilterInputStream(delegate.getInputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, len)

            override fun close() {
                shutdownInputQuietly()
                super.close()
            }
        }.also { wrappedInput = it }
    }

    override fun getOutputStream(): OutputStream = delegate.getOutputStream()

    override fun setTcpNoDelay(on: Boolean) {
        delegate.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

    override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)

    override fun getSoLinger(): Int = delegate.soLinger

    override fun setOOBInline(on: Boolean) {
        delegate.oobInline = on
    }

    override fun getOOBInline(): Boolean = delegate.oobInline

    override fun setSoTimeout(timeout: Int) {
        delegate.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = delegate.soTimeout

    override fun setSendBufferSize(size: Int) {
        delegate.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = delegate.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        delegate.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize

    override fun setKeepAlive(on: Boolean) {
        delegate.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = delegate.keepAlive

    override fun setTrafficClass(tc: Int) {
        delegate.trafficClass = tc
    }

    override fun getTrafficClass(): Int = delegate.trafficClass

    override fun setReuseAddress(on: Boolean) {
        delegate.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = delegate.reuseAddress

    override fun shutdownInput() = delegate.shutdownInput()

    override fun shutdownOutput() = delegate.shutdownOutput()

    override fun isConnected(): Boolean = delegate.isConnected

    override fun isBound(): Boolean = delegate.isBound

    override fun isClosed(): Boolean = delegate.isClosed

    override fun isInputShutdown(): Boolean = delegate.isInputShutdown

    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown

    override fun close() {
        try {
            shutdownInputQuietly()
            delegate.close()
        } finally {
            onClosed()
        }
    }

    private fun shutdownInputQuietly() {
        runCatching {
            if (!delegate.isClosed && delegate.isConnected && !delegate.isInputShutdown) {
                delegate.shutdownInput()
            }
        }
    }
}
