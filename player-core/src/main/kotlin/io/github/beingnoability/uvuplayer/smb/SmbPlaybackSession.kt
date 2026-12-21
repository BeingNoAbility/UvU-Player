package io.github.beingnoability.uvuplayer.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.File as SmbFile
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 播放会话级 SMB2 池化连接与断线按偏移自愈读取器：
 * - 单一播放会话内复用同一 TCP + NTLM + DiskShare（供 Media3 主流、SeekHead 字体、流式 .sup 共用）；
 * - 严禁次级读流取消时调用 `abortAllSockets()` 误杀正在播放的视频连接——单句柄 `abort()`/`close()` 仅关闭自身 [SmbFile]；
 * - 仅在整条播放会话 teardown（[abortSession] / [close]）时强制打断底层 TCP Socket。
 */
internal class SmbPlaybackSession(
    private val connection: SmbConnection,
    private val clientFactory: (SmbConnection) -> AndroidSmbClient = { AndroidSmbClient(it) },
) : AutoCloseable {

    private val sessionLock = Any()
    private val sessionAborted = AtomicBoolean(false)
    @Volatile private var sessionClosed = false
    @Volatile private var client: AndroidSmbClient? = null
    private var share: AndroidSmbClient.ConnectedShare? = null
    private var epoch: Long = 0L
    private val closeCallbacks = ConcurrentHashMap.newKeySet<() -> Unit>()

    fun isClosedOrAborted(): Boolean = sessionClosed || sessionAborted.get()

    fun registerOnClose(callback: () -> Unit) {
        if (isClosedOrAborted()) {
            runCatching(callback)
            return
        }
        closeCallbacks.add(callback)
        if (isClosedOrAborted() && closeCallbacks.remove(callback)) {
            runCatching(callback)
        }
    }

    private fun ensureConnectedLocked(): Pair<AndroidSmbClient.ConnectedShare, Long> {
        if (sessionClosed || sessionAborted.get()) throw IOException("SMB 播放会话已中止")
        val existing = share
        if (existing != null && existing.connection.isConnected) {
            return existing to epoch
        }
        resetConnectionLocked(forceOnly = true)
        val c = clientFactory(connection)
        // 先发布 @Volatile client，确保 connectShare() 阻塞期间 abortSession() 可毫秒级打断握手
        client = c
        if (sessionAborted.get() || sessionClosed) {
            client = null
            runCatching { c.abort() }
            runCatching { c.close() }
            throw IOException("SMB 播放会话已中止")
        }
        val s = try {
            c.connectShare()
        } catch (t: Throwable) {
            if (client === c) client = null
            runCatching { c.close() }
            throw t
        }
        share = s
        epoch += 1L
        return s to epoch
    }

    private fun resetConnectionLocked(forceOnly: Boolean) {
        val oldShare = share
        val oldClient = client
        share = null
        client = null
        runCatching { oldShare?.close(forceOnly = forceOnly) }
        runCatching { oldClient?.close() }
    }

    /** 打开该播放会话上的独立随机读句柄（句柄 close/abort 不影响同会话其他句柄）。 */
    fun openByteSource(relativePath: String): MediaByteSource =
        PooledSmbByteSource(AndroidSmbClient.normalizePath(relativePath))

    /** 仅在整条播放会话切集或退出时调用：无锁打断全部底层 Socket。 */
    fun abortSession() {
        sessionAborted.set(true)
        runCatching { client?.abort() }
    }

    override fun close() {
        sessionAborted.set(true)
        synchronized(sessionLock) {
            if (sessionClosed) return
            sessionClosed = true
            runCatching { client?.abort() }
            resetConnectionLocked(forceOnly = true)
        }
        closeCallbacks.toList().forEach { cb -> runCatching(cb) }
        closeCallbacks.clear()
    }

    private inner class PooledSmbByteSource(
        private val normalizedPath: String,
    ) : MediaByteSource {
        private val handleLock = Any()
        private val handleAborted = AtomicBoolean(false)
        private var handleClosed = false
        private var file: SmbFile? = null
        private var openedEpoch: Long = -1L
        @Volatile private var cachedLength: Long = -1L

        override val length: Long
            get() {
                val cached = cachedLength
                if (cached >= 0L) return cached
                return synchronized(handleLock) {
                    if (cachedLength >= 0L) return@synchronized cachedLength
                    ensureOpenLocked()
                    cachedLength
                }
            }

        private fun ensureOpenLocked(): SmbFile {
            if (handleClosed || handleAborted.get() || sessionAborted.get()) {
                throw IOException("SMB 读句柄已中止")
            }
            val (activeShare, curEpoch) = synchronized(sessionLock) { ensureConnectedLocked() }
            val currentFile = file
            if (currentFile != null && openedEpoch == curEpoch) {
                return currentFile
            }
            runCatching { currentFile?.close() }
            val opened = activeShare.share.openFile(
                normalizedPath,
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
            try {
                if (cachedLength < 0L) {
                    cachedLength = opened.getFileInformation(FileStandardInformation::class.java).endOfFile
                }
            } catch (err: Throwable) {
                runCatching { opened.close() }
                throw err
            }
            file = opened
            openedEpoch = curEpoch
            return opened
        }

        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
            if (count <= 0) return 0
            require(offset >= 0L && dstOffset >= 0 && dstOffset + count <= buffer.size)
            var lastError: Throwable? = null
            for (attempt in 0..MAX_RECONNECT_RETRIES) {
                if (handleClosed || handleAborted.get() || sessionAborted.get()) {
                    throw IOException("SMB 读句柄已中止")
                }
                try {
                    return synchronized(handleLock) {
                        val f = ensureOpenLocked()
                        val total = cachedLength
                        if (total >= 0L && offset >= total) return@synchronized -1
                        val n = f.read(buffer, offset, dstOffset, count)
                        if (n <= 0) -1 else n
                    }
                } catch (err: Throwable) {
                    lastError = err
                    val canReconnect = isConnectionResettableError(err)
                    if (!canReconnect || handleClosed || handleAborted.get() || sessionAborted.get() || attempt >= MAX_RECONNECT_RETRIES) {
                        throw (err as? IOException) ?: IOException("SMB 读取失败: ${err.message}", err)
                    }
                    // 仅当传输/会话断开类错误且会话仍存活时触发干净重连，绝不因次级读流文件不存在/无权限踢断主视频 Socket
                    synchronized(handleLock) {
                        runCatching { file?.close() }
                        file = null
                        openedEpoch = -1L
                    }
                    synchronized(sessionLock) {
                        if (!sessionAborted.get() && !sessionClosed) {
                            resetConnectionLocked(forceOnly = true)
                        }
                    }
                    runCatching { Thread.sleep(RECONNECT_BACKOFF_MS[attempt]) }
                }
            }
            throw (lastError as? IOException) ?: IOException("SMB 读取失败", lastError)
        }

        /** 仅标记本句柄取消并关闭自身文件句柄，绝不波及同会话视频流 Socket。 */
        override fun abort() {
            handleAborted.set(true)
        }

        override fun close() {
            handleAborted.set(true)
            synchronized(handleLock) {
                if (handleClosed) return
                handleClosed = true
                val f = file
                file = null
                if (!sessionAborted.get()) {
                    runCatching { f?.close() }
                }
            }
        }
    }

    internal companion object {
        const val MAX_RECONNECT_RETRIES = 2
        val RECONNECT_BACKOFF_MS = longArrayOf(150L, 400L)

        /** 判断异常是否为连接/传输/会话失效类（可安全触发会话重连）；文件不存在/无权限等语义错误返回 false 避免误杀共享视频 Socket。 */
        internal fun isConnectionResettableError(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 8) {
                val msg = cur.message.orEmpty().lowercase()
                if ("status_object_name_not_found" in msg ||
                    "status_object_path_not_found" in msg ||
                    "status_no_such_file" in msg ||
                    "status_access_denied" in msg ||
                    "status_sharing_violation" in msg ||
                    "status_file_is_a_directory" in msg ||
                    "status_invalid_parameter" in msg ||
                    "status_logon_failure" in msg
                ) {
                    return false
                }
                cur = cur.cause
                depth++
            }
            return true
        }
    }
}
