package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.beingnoability.uvuplayer.util.Crypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 轻量「继续观看」进度帧缩略图仓库：
 * - 落盘路径：`filesDir/playback_thumbs/${sha256Hex(mediaKey)}.jpg`（零 DB 迁移）；
 * - 内存缓存：约 8 MiB 按像素字节计费的 LRU（不引入 `coil3`，保持 `:player-core` 与 `pureRelease` 零增量依赖）；
 * - 落盘管线：独立应用生命周期 IO 作用域原子写（`.part` -> `renameTo`，JPEG q=80）并在 `finally` 安全回收 `Bitmap`。
 */
class PlaybackThumbnailStore(
    private val thumbDir: File,
    private val ioScope: CoroutineScope = defaultWriteScope,
    private val maxMemoryBytes: Long = DEFAULT_MEMORY_CACHE_BYTES,
) {
    private val cacheLock = Any()
    private val memoryCache = LinkedHashMap<String, CachedBitmap>(16, 0.75f, true)
    private var memoryBytesUsed: Long = 0L

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    private data class CachedBitmap(
        val image: ImageBitmap,
        val byteSize: Long,
    )

    internal fun fileFor(mediaKey: String): File =
        File(thumbDir, "${Crypto.sha256Hex(mediaKey)}.jpg")

    /** 同步读取内存缓存，供 Compose 首帧无闪烁渲染。 */
    fun peekCached(mediaKey: String): ImageBitmap? {
        if (mediaKey.isBlank()) return null
        return synchronized(cacheLock) { memoryCache[mediaKey]?.image }
    }

    /** 读取指定记录的缩略图（命中内存缓存直返，否则 IO 解码并写入 LRU）。 */
    suspend fun loadImageBitmap(mediaKey: String): ImageBitmap? {
        if (mediaKey.isBlank()) return null
        peekCached(mediaKey)?.let { return it }
        val decoded = withContext(Dispatchers.IO) {
            val file = fileFor(mediaKey)
            if (!file.isFile || file.length() <= 0L) return@withContext null
            runCatching {
                BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
            }.getOrNull()
        } ?: return null
        putMemoryCache(mediaKey, decoded)
        return decoded
    }

    /**
     * 接管 `PixelCopy` 回调产出的 [Bitmap]，在应用生命周期 IO 作用域异步原子落盘并保证回收。
     * 调用方移交 [bitmap] 后不得再访问或回收它。
     */
    fun saveBitmapAsync(mediaKey: String, bitmap: Bitmap): Job = ioScope.launch {
        try {
            if (mediaKey.isBlank() || bitmap.isRecycled) return@launch
            saveBitmapSync(mediaKey, bitmap)
        } finally {
            if (!bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
        }
    }

    internal fun saveBitmapSync(mediaKey: String, bitmap: Bitmap): Boolean {
        if (mediaKey.isBlank() || bitmap.isRecycled) return false
        ensureDir()
        val target = fileFor(mediaKey)
        val part = File(thumbDir, "${target.name}.${System.nanoTime()}.part")
        var scaled: Bitmap? = null
        return try {
            val toEncode = if (bitmap.width > MAX_PERSIST_WIDTH_PX) {
                val dstH = ((bitmap.height.toLong() * MAX_PERSIST_WIDTH_PX) / bitmap.width).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, MAX_PERSIST_WIDTH_PX, dstH, true).also {
                    if (it !== bitmap) scaled = it
                }
            } else {
                bitmap
            }
            val encoded = part.outputStream().buffered().use { output ->
                toEncode.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            }
            if (!encoded || part.length() <= 0L) {
                part.delete()
                return false
            }
            replaceAtomically(part, target)
            evictMemory(mediaKey)
            bumpVersion()
            true
        } catch (t: Throwable) {
            runCatching { Log.w("UvUThumb", "saveBitmapSync failed", t) }
            part.delete()
            false
        } finally {
            scaled?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        }
    }

    /** 原子落盘原始 JPEG 字节（供单测与纯字节写入复用）。 */
    internal fun saveEncodedBytesSync(mediaKey: String, bytes: ByteArray): Boolean {
        if (mediaKey.isBlank() || bytes.isEmpty()) return false
        ensureDir()
        val target = fileFor(mediaKey)
        val part = File(thumbDir, "${target.name}.${System.nanoTime()}.part")
        return try {
            part.writeBytes(bytes)
            if (part.length() <= 0L) {
                part.delete()
                return false
            }
            replaceAtomically(part, target)
            evictMemory(mediaKey)
            bumpVersion()
            true
        } catch (_: Throwable) {
            part.delete()
            false
        }
    }

    fun delete(mediaKey: String) {
        if (mediaKey.isBlank()) return
        evictMemory(mediaKey)
        val removed = runCatching {
            val file = fileFor(mediaKey)
            file.exists() && file.delete()
        }.getOrDefault(false)
        if (removed) bumpVersion()
    }

    fun deleteAll() {
        clearMemoryCache()
        val changed = runCatching {
            var anyDeleted = false
            thumbDir.listFiles()?.forEach { file ->
                if (file.isFile && file.delete()) anyDeleted = true
            }
            anyDeleted
        }.getOrDefault(false)
        if (changed) bumpVersion()
    }

    fun clearMemoryCache() {
        synchronized(cacheLock) {
            memoryCache.clear()
            memoryBytesUsed = 0L
        }
    }

    fun totalBytes(): Long = runCatching {
        thumbDir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(".jpg") }
            ?.sumOf { it.length() }
            ?: 0L
    }.getOrDefault(0L)

    /**
     * 清理无对应历史记录的孤儿缩略图。
     * 调用方必须传入全量 `playbackRepo.listAll()` 键集合，严禁传分页子集以免误删较早记录缩略图。
     */
    fun pruneOrphans(
        validMediaKeys: Collection<String>,
        stalePartCutoffMs: Long = System.currentTimeMillis() - STALE_PART_MAX_AGE_MS,
    ): Int {
        val files = thumbDir.listFiles() ?: return 0
        val validNames = validMediaKeys.mapTo(HashSet(validMediaKeys.size * 2 + 1)) {
            "${Crypto.sha256Hex(it)}.jpg"
        }
        var deleted = 0
        for (file in files) {
            if (!file.isFile) continue
            val shouldDelete = when {
                file.name.endsWith(".jpg") -> file.name !in validNames
                file.name.endsWith(".part") -> file.lastModified() < stalePartCutoffMs
                else -> false
            }
            if (shouldDelete && runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        if (deleted > 0) {
            clearMemoryCache()
            bumpVersion()
        }
        return deleted
    }

    internal fun putMemoryCacheForTest(mediaKey: String, image: ImageBitmap) = putMemoryCache(mediaKey, image)

    private fun putMemoryCache(mediaKey: String, image: ImageBitmap) {
        val bytes = (image.width.toLong() * image.height.toLong() * 4L).coerceAtLeast(1L)
        if (bytes > maxMemoryBytes) return
        synchronized(cacheLock) {
            memoryCache.remove(mediaKey)?.let { memoryBytesUsed -= it.byteSize }
            memoryCache[mediaKey] = CachedBitmap(image, bytes)
            memoryBytesUsed += bytes
            val iter = memoryCache.entries.iterator()
            while (memoryBytesUsed > maxMemoryBytes && iter.hasNext()) {
                val eldest = iter.next()
                memoryBytesUsed -= eldest.value.byteSize
                iter.remove()
            }
        }
    }

    private fun evictMemory(mediaKey: String) {
        synchronized(cacheLock) {
            memoryCache.remove(mediaKey)?.let {
                memoryBytesUsed = (memoryBytesUsed - it.byteSize).coerceAtLeast(0L)
            }
        }
    }

    private fun ensureDir() {
        if (!thumbDir.exists()) {
            thumbDir.mkdirs()
        }
    }

    private fun replaceAtomically(part: File, target: File) {
        if (part.renameTo(target)) return
        if (target.exists()) target.delete()
        check(part.renameTo(target)) { "Failed to write thumbnail atomically" }
    }

    private fun bumpVersion() {
        _version.update { it + 1L }
    }

    companion object {
        const val DIR_NAME = "playback_thumbs"
        private const val JPEG_QUALITY = 80
        private const val MAX_PERSIST_WIDTH_PX = 480
        private const val DEFAULT_MEMORY_CACHE_BYTES = 8L * 1024L * 1024L
        private const val STALE_PART_MAX_AGE_MS = 5L * 60L * 1000L

        private val defaultWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

object PlaybackThumbnailStoreProvider {
    @Volatile private var instance: PlaybackThumbnailStore? = null

    fun get(context: Context): PlaybackThumbnailStore =
        instance ?: synchronized(this) {
            instance ?: PlaybackThumbnailStore(
                thumbDir = File(context.applicationContext.filesDir, PlaybackThumbnailStore.DIR_NAME),
            ).also { instance = it }
        }

    fun getIfInitialized(): PlaybackThumbnailStore? = instance
}
