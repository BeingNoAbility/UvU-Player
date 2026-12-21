package io.github.beingnoability.uvuplayer.smb

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.player.MpvLoadTargetException
import io.github.beingnoability.uvuplayer.core.player.MpvRemoteFdAccessSession
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 将一次 SMB 随机访问文件映射成可 seek 的 Android proxy fd。
 *
 * 1. 优先复用 [PreparedPlaybackTarget.remoteFdContext] 携带的预解析 [SmbConnection]，消除二次查库与解密；
 * 2. SmbProxyCallback.onRead() 捕获任意异常转为 ErrnoException(..., OsConstants.EIO, e)，防止 SMBJ IO 异常
 *    在 HandlerThread 抛出未捕获崩溃；
 * 3. 单锁 [SmbSessionRegistry] 原子管理 `opening -> active` 交接与延迟退出 `HandlerThread`。
 */
internal class SmbProxyFileDescriptorAccess internal constructor(
    private val storageManagerProvider: () -> StorageManager,
    private val repository: SmbConnectionRepository,
) : MpvRemoteFdAccessSession {
    constructor(
        context: Context,
        repository: SmbConnectionRepository,
    ) : this(
        storageManagerProvider = {
            context.getSystemService(StorageManager::class.java)
                ?: error("设备不支持 StorageManager")
        },
        repository = repository,
    )

    private val storageManager: StorageManager by lazy { storageManagerProvider() }
    private val callbackThreadStarted = AtomicBoolean(false)
    private val callbackThread: HandlerThread by lazy {
        callbackThreadStarted.set(true)
        HandlerThread("smb-proxy-fd").also { it.start() }
    }
    private val callbackHandler: Handler by lazy { Handler(callbackThread.looper) }
    private val sessionRegistry = SmbSessionRegistry {
        if (callbackThreadStarted.get()) {
            callbackThread.quitSafely()
        }
    }
    private val preResolvedConnections = ConcurrentHashMap<String, SmbConnection>()

    override suspend fun prepare(target: PreparedPlaybackTarget) {
        val locator = SmbPlaybackLocator.parse(target.url) ?: return
        val preResolved = target.remoteFdContext as? SmbConnection
        if (preResolved != null && preResolved.id == locator.connectionId) {
            setPreResolvedConnection(preResolved)
            return
        }
        preResolveConnection(locator.connectionId)
    }

    suspend fun preResolveConnection(connectionId: String? = null) {
        val loaded = withContext(Dispatchers.IO) { repository.loadAll() }
        if (connectionId == null) {
            preResolvedConnections.clear()
            loaded.forEach { preResolvedConnections[it.id] = it }
        } else {
            val hit = loaded.firstOrNull { it.id == connectionId }
            if (hit != null) {
                preResolvedConnections[hit.id] = hit
            } else {
                preResolvedConnections.remove(connectionId)
            }
        }
    }

    internal fun setPreResolvedConnection(connection: SmbConnection) {
        preResolvedConnections[connection.id] = connection
    }

    internal fun resolveCachedConnection(connectionId: String): SmbConnection? =
        preResolvedConnections[connectionId]

    internal fun clearResolvedCache() {
        preResolvedConnections.clear()
    }

    override fun openReadOnly(url: String): Int? {
        val locator = SmbPlaybackLocator.parse(url) ?: return null
        return try {
            openLocator(locator)
        } catch (error: MpvLoadTargetException) {
            throw error
        } catch (error: Exception) {
            throw MpvLoadTargetException(
                "SMB 连接失败，请检查网络、服务器、共享和凭据",
                error,
            )
        }
    }

    private fun openLocator(locator: SmbPlaybackLocator): Int {
        if (sessionRegistry.isCloseRequested) {
            throw MpvLoadTargetException("SMB 播放会话已关闭，请重新进入播放器")
        }
        val connection = preResolvedConnections[locator.connectionId]
            ?: throw MpvLoadTargetException("SMB 连接未预解析或不存在，请返回影视源重新选择")
        if (connection.credentialUnavailable) {
            throw MpvLoadTargetException("SMB 凭据已失效，请重新输入密码")
        }

        val client = AndroidSmbClient(connection)
        try {
            sessionRegistry.beginOpen(client)
        } catch (closed: IllegalStateException) {
            throw MpvLoadTargetException("SMB 播放会话已关闭，请重新进入播放器", closed)
        }
        var promoted = false
        val callback = try {
            val file = try {
                if (sessionRegistry.isCloseRequested) {
                    client.abort()
                    throw MpvLoadTargetException("SMB 播放会话已关闭，请重新进入播放器")
                }
                client.openRead(locator.path)
            } catch (error: Throwable) {
                runCatching { client.abort() }
                runCatching { client.close() }
                throw error
            }
            lateinit var created: SmbProxyCallback
            created = SmbProxyCallback(file) { releasedCallback ->
                sessionRegistry.release(releasedCallback)
            }
            val accepted = sessionRegistry.promoteOpening(client, created)
            promoted = true
            if (!accepted) {
                runCatching { created.abort() }
                runCatching { created.onRelease() }
                throw MpvLoadTargetException("SMB 播放会话已关闭，请重新进入播放器")
            }
            created
        } finally {
            if (!promoted) {
                sessionRegistry.abortOpen(client)
            }
        }
        return try {
            storageManager.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                callback,
                callbackHandler,
            ).use { it.detachFd() }
        } catch (error: Throwable) {
            runCatching { callback.abort() }
            runCatching { callback.onRelease() }
            throw error
        }
    }

    /** 快速打断所有在途 openRead 与活跃 onRead，必须在 destroyNativeTarget() 之前调用。 */
    override fun abortActive() {
        sessionRegistry.abortAll()
    }

    override fun close() {
        // 先标记关闭意图再在锁外中止全部活跃会话，确保并发 openLocator 不会在 abortActive 之后进入 openRead
        sessionRegistry.close()
        sessionRegistry.abortAll()
    }

    internal class SmbProxyCallback(
        private val file: SmbReadSource,
        private val onReleased: (SmbProxyCallback) -> Unit,
    ) : ProxyFileDescriptorCallback(), SmbAbortable {
        private val released = AtomicBoolean(false)
        private val aborted = AtomicBoolean(false)

        override fun abort() {
            if (aborted.compareAndSet(false, true)) {
                runCatching { file.abort() }
            }
        }

        override fun onGetSize(): Long = try {
            file.size
        } catch (error: ErrnoException) {
            throw error
        } catch (error: Exception) {
            throw ErrnoException("onGetSize", OsConstants.EIO, error)
        }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (released.get()) return 0
            if (aborted.get()) throw ErrnoException("onRead", OsConstants.EIO)
            if (offset >= file.size || size <= 0) return 0
            val count = minOf(size, data.size, (file.size - offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            return try {
                file.read(offset, data, count)
            } catch (error: ErrnoException) {
                throw error
            } catch (error: Exception) {
                throw ErrnoException("onRead", OsConstants.EIO, error)
            }
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int =
            throw UnsupportedOperationException("SMB 播放 fd 只读")

        override fun onFsync() = Unit

        override fun onRelease() {
            if (!released.compareAndSet(false, true)) return
            try {
                file.close()
            } finally {
                onReleased(this)
            }
        }
    }
}

/**
 * 单锁单表 SMB 活跃会话与生命周期注册表：
 * - 在同一监视器内完成 `opening -> active` 原子交接，彻底消除 `abortAll()` 的交接空窗；
 * - [abortAll] 仅在锁内拷贝快照并在锁外调用 `abort()`，杜绝重入回调死锁；
 * - [close] 后拒绝新 `beginOpen` / `promoteOpening`，待全部在途打开与活跃 callback 释放后触发一次 [onClosed]。
 */
internal class SmbSessionRegistry(
    private val onClosed: () -> Unit = {},
) : AutoCloseable {
    private val lock = Any()
    private val openingClients = LinkedHashSet<SmbAbortable>()
    private val activeCallbacks = LinkedHashSet<SmbAbortable>()

    @Volatile
    var isCloseRequested: Boolean = false
        private set
    private var closed = false

    fun beginOpen(client: SmbAbortable) {
        synchronized(lock) {
            check(!isCloseRequested) { "SMB fd 访问器已关闭" }
            openingClients.add(client)
        }
    }

    fun promoteOpening(client: SmbAbortable, callback: SmbAbortable): Boolean {
        val accepted: Boolean
        val notifyClosed: Boolean
        synchronized(lock) {
            check(openingClients.remove(client)) { "没有待完成的 SMB fd 打开操作" }
            accepted = !isCloseRequested
            if (accepted) {
                activeCallbacks.add(callback)
            }
            notifyClosed = markClosedIfReadyLocked()
        }
        if (notifyClosed) onClosed()
        return accepted
    }

    fun abortOpen(client: SmbAbortable) {
        val notifyClosed = synchronized(lock) {
            if (!openingClients.remove(client)) return
            markClosedIfReadyLocked()
        }
        if (notifyClosed) onClosed()
    }

    fun release(callback: SmbAbortable) {
        val notifyClosed = synchronized(lock) {
            activeCallbacks.remove(callback)
            markClosedIfReadyLocked()
        }
        if (notifyClosed) onClosed()
    }

    fun abortAll() {
        val targets = synchronized(lock) {
            ArrayList<SmbAbortable>(openingClients.size + activeCallbacks.size).apply {
                addAll(openingClients)
                addAll(activeCallbacks)
            }
        }
        targets.forEach { target -> runCatching { target.abort() } }
    }

    override fun close() {
        val notifyClosed = synchronized(lock) {
            isCloseRequested = true
            markClosedIfReadyLocked()
        }
        if (notifyClosed) onClosed()
    }

    private fun markClosedIfReadyLocked(): Boolean {
        if (closed || !isCloseRequested || openingClients.isNotEmpty() || activeCallbacks.isNotEmpty()) return false
        closed = true
        return true
    }
}
