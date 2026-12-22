package io.github.beingnoability.uvuplayer.ui.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 历史散落播放器临时文件前缀集合（供旧缓存统计与清理兼容，新会话均落在 play_session_<token>/ 目录内）。 */
internal val PLAYBACK_TEMP_FILE_PREFIXES: Set<String> = setOf(
    "local_play_",
    "sub_import_",
    "sub_auto_",
    "font_import_",
    "ext_play_",
)

internal fun isPlaybackTempFileName(name: String): Boolean =
    PLAYBACK_TEMP_FILE_PREFIXES.any { prefix -> name.startsWith(prefix) }

/**
 * 每播放会话独立临时目录 `cacheDir/play_session_<token>/` + 原子活跃写入计数。
 *
 * 彻底取代 cleanupQueue / cleanupAdmission / 30s CountDownLatch / lateCleanupScheduler：
 * - [newFile] 原子递增活跃写入计数，[PlaybackTempFileLease.close] 原子递减；
 * - [closeSession] 置关闭位：若无活跃写入立即异步递归删除目录并注销活跃登记，否则由最后一个退出的 lease 触发删除；
 * - 全局 [activeSessionDirNames] 保护正在使用的会话目录不被设置页或冷启清理误删。
 */
class PlaybackTempFileSession internal constructor(
    private val cacheDir: File,
    sessionId: Long = nextSessionId.incrementAndGet(),
    private val cleanupScope: CoroutineScope = defaultCleanupScope,
) {
    private val token = sessionId.toString(36)
    internal val sessionDirName: String = "$SESSION_DIR_PREFIX$token"
    internal val sessionDir: File = File(cacheDir, sessionDirName)

    /** Bit 63: closed flag; Bits 0..62: active writer lease count. */
    private val state = AtomicLong(0L)
    private val nextFileId = AtomicLong(0L)
    private val cleanupScheduled = AtomicBoolean(false)
    private val cleanupJobRef = AtomicReference<Job?>(null)

    init {
        activeSessionDirNames.add(sessionDirName)
    }

    private val activeWriterFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    internal fun activeWriterCount(): Long = state.get() and COUNT_MASK

    internal fun newFile(prefix: String, extension: String): PlaybackTempFileLease {
        while (true) {
            val current = state.get()
            check((current and CLOSED_BIT) == 0L) { "Player temp file session is closed" }
            if (state.compareAndSet(current, current + 1L)) break
        }
        return try {
            if (!sessionDir.exists()) {
                sessionDir.mkdirs()
            }
            val safeExtension = extension.lowercase().filter(Char::isLetterOrDigit).take(10).ifEmpty { "tmp" }
            val file = File(sessionDir, "${prefix}_${nextFileId.getAndIncrement()}.$safeExtension")
            activeWriterFiles.add(file.name)
            PlaybackTempFileLease(file) {
                activeWriterFiles.remove(file.name)
                completeWriter()
            }
        } catch (error: Throwable) {
            completeWriter()
            throw error
        }
    }

    /** 切集时异步清理上一集产出的临时外挂字幕（跳过仍在途写入及指定活跃代次前缀的文件，避免快速切集误删新集刚落盘字幕）。 */
    internal fun clearFilesWithPrefixAsync(prefix: String, keepPrefix: String? = null) {
        if (!sessionDir.exists()) return
        cleanupScope.launch {
            sessionDir.listFiles()?.forEach { file ->
                if (file.isFile &&
                    file.name.startsWith(prefix) &&
                    (keepPrefix == null || !file.name.startsWith(keepPrefix)) &&
                    file.name !in activeWriterFiles
                ) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    /**
     * 标记会话关闭。若当前无活跃写入则立即调度异步删除目录并返回对应 [Job]；
     * 若仍有慢写入未结束，返回 null，待最后一个 [PlaybackTempFileLease.close] 自动触发删除。
     */
    internal fun closeSession(): Job? {
        while (true) {
            val current = state.get()
            if ((current and CLOSED_BIT) != 0L) return cleanupJobRef.get()
            val next = current or CLOSED_BIT
            if (state.compareAndSet(current, next)) {
                return if ((next and COUNT_MASK) == 0L) {
                    scheduleCleanupOnce()
                } else {
                    null
                }
            }
        }
    }

    internal fun cleanupJobOrNull(): Job? = cleanupJobRef.get()

    private fun completeWriter() {
        while (true) {
            val current = state.get()
            val count = current and COUNT_MASK
            check(count > 0L) { "Temp file writer lease count underflow" }
            val next = (current and CLOSED_BIT) or (count - 1L)
            if (state.compareAndSet(current, next)) {
                if ((next and CLOSED_BIT) != 0L && (next and COUNT_MASK) == 0L) {
                    scheduleCleanupOnce()
                }
                return
            }
        }
    }

    private fun scheduleCleanupOnce(): Job? {
        if (!cleanupScheduled.compareAndSet(false, true)) return cleanupJobRef.get()
        if (!sessionDir.exists()) {
            activeSessionDirNames.remove(sessionDirName)
            return null
        }
        val job = cleanupScope.launch {
            try {
                if (sessionDir.exists()) {
                    runCatching { sessionDir.deleteRecursively() }
                }
            } finally {
                activeSessionDirNames.remove(sessionDirName)
            }
        }
        cleanupJobRef.set(job)
        return job
    }

    companion object {
        const val SESSION_DIR_PREFIX: String = "play_session_"
        private const val CLOSED_BIT: Long = Long.MIN_VALUE
        private const val COUNT_MASK: Long = Long.MAX_VALUE

        private val nextSessionId = AtomicLong(System.currentTimeMillis())
        private val defaultCleanupScope: CoroutineScope by lazy {
            CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }

        internal val activeSessionDirNames: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private fun isPlaybackTempEntry(entry: File): Boolean =
            entry.name.startsWith(SESSION_DIR_PREFIX) || isPlaybackTempFileName(entry.name)

        /** 递归统计 `play_session_*` 子目录与残留播放临时文件总字节数。 */
        fun totalCacheBytes(cacheDir: File): Long {
            val entries = cacheDir.listFiles() ?: return 0L
            var total = 0L
            for (entry in entries) {
                if (!isPlaybackTempEntry(entry)) continue
                total += if (entry.isDirectory) {
                    entry.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                } else {
                    entry.length()
                }
            }
            return total
        }

        /** 递归清理非活跃 `play_session_*` 目录与残留播放临时文件，跳过当前活跃会话目录。 */
        fun clearInactiveCache(cacheDir: File) {
            val entries = cacheDir.listFiles() ?: return
            for (entry in entries) {
                if (!isPlaybackTempEntry(entry)) continue
                if (entry.isDirectory && entry.name in activeSessionDirNames) continue
                runCatching {
                    if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
                }
            }
        }
    }
}

internal class PlaybackTempFileLease internal constructor(
    val file: File,
    private val onClose: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClose()
        }
    }
}
