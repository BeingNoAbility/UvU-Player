package io.github.beingnoability.uvuplayer.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.domain.SmbConnection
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
        if (aborted) throw IOException("SMB 客户端已中止")
        val tcp = smbClient.connect(connection.host, connection.port)
        activeConnection = tcp
        if (aborted) {
            runCatching { tcp.close(true) }
            activeConnection = null
            throw IOException("SMB 客户端已中止")
        }
        return try {
            if (!signingRequired && !connection.requireEncryption && tcp.connectionContext.isServerRequiresSigning) {
                throw SmbServerRequiresSigningException()
            }
            val authentication = AuthenticationContext(
                connection.username,
                connection.password.toCharArray(),
                connection.domain.ifBlank { null },
            )
            val session = tcp.authenticate(authentication)
            val share = session.connectShare(connection.share) as? DiskShare
                ?: error("SMB 共享不是磁盘共享")
            ConnectedShare(tcp, session, share)
        } catch (error: Throwable) {
            runCatching { tcp.close(true) }
            activeConnection = null
            throw error
        }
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
        check(!closed && !aborted) { "SMB 文件已关闭" }
        require(offset >= 0L && size >= 0 && size <= destination.size) { "SMB 读取范围无效" }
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
        lateinit var wrapped: ShutdownOnCloseSocket
        wrapped = ShutdownOnCloseSocket(raw) { activeSockets.remove(wrapped) }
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
