package io.github.beingnoability.uvuplayer.ui.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.core.graphics.scale
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * 校验常见图片格式魔数（JPEG / PNG / WebP），拒绝伪装图片、HTML 错误页与畸形文件。
 */
internal fun isSupportedCoverImageBytes(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    // JPEG: FF D8 FF
    if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return true
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() && bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
    ) {
        return true
    }
    // WebP: RIFF....WEBP
    if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    ) {
        return true
    }
    return false
}

internal fun isJpegImageBytes(bytes: ByteArray): Boolean =
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

internal fun sha256Hex(raw: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    val chars = CharArray(digest.size * 2)
    val hex = "0123456789abcdef"
    for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        chars[i * 2] = hex[v ushr 4]
        chars[i * 2 + 1] = hex[v and 0x0F]
    }
    return String(chars)
}

internal fun computeDownsampleInSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    reqWidth: Int,
    reqHeight: Int,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
    var inSampleSize = 1
    while ((srcWidth / (inSampleSize * 2)) >= reqWidth && (srcHeight / (inSampleSize * 2)) >= reqHeight) {
        inSampleSize *= 2
    }
    return inSampleSize.coerceAtLeast(1)
}

@Serializable
private data class NegativeCacheSnapshot(
    val entries: Map<String, Long> = emptyMap(),
)

/**
 * 纯 JVM 可测受控封面探测、并发限流、24h 防抖持久负缓存、4 MiB 魔数门禁与哈希磁盘缓存引擎：
 * - 固定探测候选 ≤ 2：`folder.jpg`、`poster.jpg`；
 * - 硬并发隔离：HTTP/Local 全局 `Semaphore(2)`，SMB 全局 `Semaphore(1)`；
 * - 单飞去重 + 生命周期代际取消（`cancelActiveProbes()` 立即中断全部在途 SMB/WebDAV 探测）；
 * - 持久化 24h 无封面负缓存（4,000 条 LRU，SHA-256 键，1.5s 防抖批量刷盘）；
 * - 4 MiB 流式上限 + 魔数校验 + 48 MiB 哈希磁盘缓存（文件名仅 SHA-256，不泄露原始目录名）。
 */
internal class FolderCoverEngine<T : Any>(
    private val cacheDir: File,
    private val memoryGet: (String) -> T?,
    private val memoryPut: (String, T) -> Unit,
    private val memoryClear: () -> Unit,
    private val decodeAndNormalize: (rawBytes: ByteArray) -> Pair<T, ByteArray>?,
    private val decodeDiskCached: (diskBytes: ByteArray) -> T?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val negativeCacheFlushDebounceMs: Long = NEGATIVE_CACHE_FLUSH_DEBOUNCE_MS,
    private val httpLocalConcurrency: Int = HTTP_LOCAL_MAX_CONCURRENCY,
    private val smbConcurrency: Int = SMB_MAX_CONCURRENCY,
    private val negativeTtlMs: Long = NEGATIVE_CACHE_TTL_MS,
    private val maxRawBytes: Int = MAX_COVER_RAW_BYTES,
    private val diskCacheMaxBytes: Long = DISK_CACHE_MAX_BYTES,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpLocalSemaphore = Semaphore(httpLocalConcurrency.coerceAtLeast(1))
    private val smbSemaphore = Semaphore(smbConcurrency.coerceAtLeast(1))
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<T?>>()
    private val activeProbeGroup = AtomicReference<CompletableJob>(SupervisorJob())

    private val missFileWriteLock = Any()
    private val missCacheLock = Any()
    private val diskTrimLock = Any()
    private val diskWriteCounter = AtomicInteger(0)
    private var missCacheLoaded = false
    private val missCache = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > NEGATIVE_CACHE_MAX_ENTRIES
    }
    private var missFlushJob: Job? = null
    private val missFile: File get() = File(cacheDir, NEGATIVE_CACHE_FILE_NAME)

    fun getMemoryCached(cacheKey: String): T? = memoryGet(sha256Hex(cacheKey))

    fun cancelActiveProbes() {
        val old = activeProbeGroup.getAndSet(SupervisorJob())
        old.cancel(CancellationException("Folder cover probes cancelled"))
    }

    suspend fun clearNegativeCacheForKeys(cacheKeys: Collection<String>) {
        if (cacheKeys.isEmpty()) return
        withContext(Dispatchers.IO) {
            ensureMissCacheLoaded()
            var changed = false
            synchronized(missCacheLock) {
                cacheKeys.forEach { key ->
                    if (missCache.remove(sha256Hex(key)) != null) changed = true
                }
            }
            if (changed) scheduleMissCacheFlush()
        }
    }

    suspend fun loadFolderCover(
        cacheKey: String,
        source: MediaSource,
        folderPath: String,
    ): T? = loadInternal(
        cacheKey = cacheKey,
        kind = source.kind,
        fetchRawBytes = { source.loadFolderCover(folderPath, COVER_CANDIDATES, maxRawBytes) },
    )

    private suspend fun loadInternal(
        cacheKey: String,
        kind: MediaSourceKind,
        fetchRawBytes: suspend () -> ByteArray?,
    ): T? {
        if (cacheKey.isBlank()) return null
        val hashedKey = sha256Hex(cacheKey)

        // 1. 内存缓存秒出（纯内存，零磁盘 IO）
        memoryGet(hashedKey)?.let { return it }

        // 2 & 3. 24h 负缓存与哈希磁盘缓存统一在 Dispatchers.IO 执行，绝不阻塞主线程
        val diskFile = File(cacheDir, "$hashedKey.jpg")
        when (val ioFastCheck = lookupDiskOrNegativeCache(hashedKey, diskFile)) {
            DiskLookupResult.NegativelyCached -> return null
            is DiskLookupResult.Hit -> {
                memoryPut(hashedKey, ioFastCheck.value)
                return ioFastCheck.value
            }
            DiskLookupResult.Miss -> Unit
        }

        // 4. 单飞去重 + 生命周期代际取消绑定（领跑方取消时不伤及仍在屏上的等待方，允许回环接管一次）
        val callerJob = currentCoroutineContext()[Job]
        val groupJob = activeProbeGroup.get()
        val probeJob = Job(callerJob)
        val groupHandle = groupJob.invokeOnCompletion { cause ->
            probeJob.cancel(CancellationException("Probe group cancelled", cause))
        }
        try {
            repeat(3) {
                currentCoroutineContext().ensureActive()
                if (!probeJob.isActive) return null
                val existing = inFlight[hashedKey]
                if (existing != null) {
                    if (existing.isCancelled) {
                        inFlight.remove(hashedKey, existing)
                    } else {
                        when (val outcome = awaitInFlightProbe(hashedKey, existing, probeJob, callerJob)) {
                            is AwaitOutcome.Completed -> return outcome.value
                            AwaitOutcome.Cancelled -> return null
                            AwaitOutcome.RetryTakeover -> return@repeat
                        }
                    }
                }
                val created = CompletableDeferred<T?>()
                val prior = inFlight.putIfAbsent(hashedKey, created)
                if (prior != null) {
                    if (prior.isCancelled) {
                        inFlight.remove(hashedKey, prior)
                        return@repeat
                    }
                    when (val outcome = awaitInFlightProbe(hashedKey, prior, probeJob, callerJob)) {
                        is AwaitOutcome.Completed -> return outcome.value
                        AwaitOutcome.Cancelled -> return null
                        AwaitOutcome.RetryTakeover -> return@repeat
                    }
                }
                return runOwnedProbe(hashedKey, created, diskFile, kind, probeJob, callerJob, fetchRawBytes)
            }
            return null
        } catch (cancelled: CancellationException) {
            if (callerJob?.isActive == false) throw cancelled
            return null
        } finally {
            groupHandle.dispose()
            probeJob.cancel()
        }
    }

    private suspend fun lookupDiskOrNegativeCache(
        hashedKey: String,
        diskFile: File,
    ): DiskLookupResult<T> = withContext(Dispatchers.IO) {
        if (isNegativelyCached(hashedKey)) return@withContext DiskLookupResult.NegativelyCached
        if (!diskFile.isFile) return@withContext DiskLookupResult.Miss
        val decoded = runCatching {
            val bytes = diskFile.readBytes()
            if (bytes.size > maxRawBytes || !isSupportedCoverImageBytes(bytes)) {
                diskFile.delete()
                return@runCatching null
            }
            decodeDiskCached(bytes)?.also {
                diskFile.setLastModified(nowMs())
            }
        }.getOrNull()
        if (decoded != null) DiskLookupResult.Hit(decoded) else DiskLookupResult.Miss
    }

    private suspend fun awaitInFlightProbe(
        hashedKey: String,
        deferred: CompletableDeferred<T?>,
        probeJob: Job,
        callerJob: Job?,
    ): AwaitOutcome<T> = try {
        AwaitOutcome.Completed(withContext(probeJob) { deferred.await() })
    } catch (cancelled: CancellationException) {
        if (callerJob?.isActive == false) throw cancelled
        if (probeJob.isActive) {
            // 领跑方被滑出取消，但本调用方仍在屏上：确保移出已取消条目后回环接管探测
            inFlight.remove(hashedKey, deferred)
            AwaitOutcome.RetryTakeover
        } else {
            AwaitOutcome.Cancelled
        }
    }

    private suspend fun runOwnedProbe(
        hashedKey: String,
        created: CompletableDeferred<T?>,
        diskFile: File,
        kind: MediaSourceKind,
        probeJob: Job,
        callerJob: Job?,
        fetchRawBytes: suspend () -> ByteArray?,
    ): T? {
        val sem = if (kind == MediaSourceKind.SMB) smbSemaphore else httpLocalSemaphore
        return try {
            val decoded = withContext(probeJob) {
                sem.withPermit {
                    currentCoroutineContext().ensureActive()
                    val raw = fetchRawBytes()
                    if (raw == null || raw.isEmpty() || raw.size > maxRawBytes || !isSupportedCoverImageBytes(raw)) {
                        recordNegativeMiss(hashedKey)
                        return@withPermit null
                    }
                    val normalized = withContext(Dispatchers.Default) {
                        runCatching { decodeAndNormalize(raw) }.getOrNull()
                    }
                    if (normalized == null) {
                        recordNegativeMiss(hashedKey)
                        return@withPermit null
                    }
                    val (value, normalizedBytes) = normalized
                    memoryPut(hashedKey, value)
                    withContext(Dispatchers.IO) {
                        writeDiskCacheAtomically(diskFile, normalizedBytes)
                    }
                    value
                }
            }
            inFlight.remove(hashedKey, created)
            created.complete(decoded)
            decoded
        } catch (cancelled: CancellationException) {
            // 先移出 inFlight 再取消 created，防止唤醒的同 key 等待方抢在 finally 前重读到已取消条目
            // 取消绝不写负缓存，便于用户滑回或播放返回后正常重探
            inFlight.remove(hashedKey, created)
            created.cancel(cancelled)
            if (callerJob?.isActive == false) throw cancelled
            null
        } catch (_: Throwable) {
            // 瞬时网络错误（429/5xx/超时）绝不写负缓存；先移出 inFlight 再唤醒等待方
            inFlight.remove(hashedKey, created)
            created.complete(null)
            null
        } finally {
            inFlight.remove(hashedKey, created)
        }
    }

    private sealed interface AwaitOutcome<out T> {
        data class Completed<T>(val value: T?) : AwaitOutcome<T>
        data object RetryTakeover : AwaitOutcome<Nothing>
        data object Cancelled : AwaitOutcome<Nothing>
    }

    private sealed interface DiskLookupResult<out T> {
        data object NegativelyCached : DiskLookupResult<Nothing>
        data object Miss : DiskLookupResult<Nothing>
        data class Hit<T>(val value: T) : DiskLookupResult<T>
    }

    fun trimMemory() {
        memoryClear()
    }

    fun diskCacheBytes(): Long = runCatching {
        if (!cacheDir.isDirectory) return@runCatching 0L
        cacheDir.listFiles()?.asSequence()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    fun clearAllCaches() {
        cancelActiveProbes()
        memoryClear()
        synchronized(missCacheLock) {
            missCache.clear()
            missCacheLoaded = true
            missFlushJob?.cancel()
            missFlushJob = null
        }
        runCatching {
            if (cacheDir.isDirectory) {
                cacheDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    internal fun flushNegativeCacheNowForTest() {
        synchronized(missCacheLock) {
            missFlushJob?.cancel()
            missFlushJob = null
        }
        flushMissCacheToDisk()
    }

    private fun isNegativelyCached(hashedKey: String): Boolean {
        ensureMissCacheLoaded()
        val now = nowMs()
        synchronized(missCacheLock) {
            val exp = missCache[hashedKey] ?: return false
            if (exp > now) return true
            missCache.remove(hashedKey)
        }
        scheduleMissCacheFlush()
        return false
    }

    private fun recordNegativeMiss(hashedKey: String) {
        ensureMissCacheLoaded()
        synchronized(missCacheLock) {
            missCache[hashedKey] = nowMs() + negativeTtlMs
        }
        scheduleMissCacheFlush()
    }

    private fun ensureMissCacheLoaded() {
        synchronized(missCacheLock) {
            if (missCacheLoaded) return
            missCacheLoaded = true
            val file = missFile
            if (!file.isFile) return
            runCatching {
                val snap = json.decodeFromString(NegativeCacheSnapshot.serializer(), file.readText(Charsets.UTF_8))
                val now = nowMs()
                for ((k, exp) in snap.entries) {
                    if (exp > now && k.length == 64) {
                        missCache[k] = exp
                    }
                }
            }
        }
    }

    private fun scheduleMissCacheFlush() {
        synchronized(missCacheLock) {
            missFlushJob?.cancel()
            missFlushJob = ioScope.launch {
                if (negativeCacheFlushDebounceMs > 0L) {
                    delay(negativeCacheFlushDebounceMs)
                }
                flushMissCacheToDisk()
            }
        }
    }

    private fun flushMissCacheToDisk() {
        synchronized(missFileWriteLock) {
            val snapshot = synchronized(missCacheLock) {
                val now = nowMs()
                missCache.entries.removeIf { it.value <= now }
                NegativeCacheSnapshot(entries = HashMap(missCache))
            }
            runCatching {
                cacheDir.mkdirs()
                val encoded = json.encodeToString(NegativeCacheSnapshot.serializer(), snapshot)
                val tmp = File(cacheDir, "$NEGATIVE_CACHE_FILE_NAME.${System.nanoTime()}.part")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(missFile)) {
                    missFile.delete()
                    if (!tmp.renameTo(missFile)) tmp.delete()
                }
            }
        }
    }

    private fun writeDiskCacheAtomically(target: File, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        runCatching {
            cacheDir.mkdirs()
            val tmp = File(cacheDir, "${target.name}.${System.nanoTime()}.part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) tmp.delete()
            }
            if (diskWriteCounter.incrementAndGet() % DISK_TRIM_WRITE_INTERVAL == 0) {
                trimDiskCacheIfNeeded()
            }
        }
    }

    private fun trimDiskCacheIfNeeded() {
        synchronized(diskTrimLock) {
            val files = cacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= diskCacheMaxBytes) return
            val sorted = files.sortedBy { it.lastModified() }
            val targetBytes = (diskCacheMaxBytes * 0.85).toLong()
            for (f in sorted) {
                if (total <= targetBytes) break
                val len = f.length()
                if (f.delete()) {
                    total -= len
                }
            }
        }
    }

    companion object {
        val COVER_CANDIDATES: List<String> = listOf("folder.jpg", "poster.jpg")
        const val MAX_COVER_RAW_BYTES: Int = 4 * 1024 * 1024
        const val HTTP_LOCAL_MAX_CONCURRENCY: Int = 2
        const val SMB_MAX_CONCURRENCY: Int = 1
        const val NEGATIVE_CACHE_TTL_MS: Long = 24L * 60L * 60L * 1000L
        const val NEGATIVE_CACHE_MAX_ENTRIES: Int = 4_000
        const val NEGATIVE_CACHE_FLUSH_DEBOUNCE_MS: Long = 1_500L
        const val DISK_CACHE_MAX_BYTES: Long = 48L * 1024L * 1024L
        const val DISK_TRIM_WRITE_INTERVAL: Int = 16
        const val NEGATIVE_CACHE_FILE_NAME: String = "cover_miss_cache.json"
    }
}

/**
 * Android 受管目录封面仓库：
 * - 两段式 `inJustDecodeBounds` 强制降采样至 `<= 360x540`；
 * - 32-bit / 低内存 TV 非透明 JPEG 强制 `RGB_565` 解码（内存减半），内存 `LruCache` 覆写 `sizeOf = allocationByteCount` 硬顶 12 MiB（普通设备 24 MiB）；
 * - 磁盘缓存落 `cacheDir/folder_covers/<sha256>.jpg`（48 MiB LRU），不暴露任何原始路径/片名。
 */
class FolderCoverRepository internal constructor(
    cacheDir: File,
    private val isConstrainedDevice: Boolean,
) {
    private val memoryLimitBytes: Int = if (isConstrainedDevice) {
        12 * 1024 * 1024
    } else {
        24 * 1024 * 1024
    }

    private val memoryCache = object : LruCache<String, Bitmap>(memoryLimitBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    private val engine = FolderCoverEngine<Bitmap>(
        cacheDir = cacheDir,
        memoryGet = { key -> synchronized(memoryCache) { memoryCache.get(key) } },
        memoryPut = { key, bmp -> synchronized(memoryCache) { memoryCache.put(key, bmp) } },
        memoryClear = { synchronized(memoryCache) { memoryCache.evictAll() } },
        decodeAndNormalize = { raw -> decodeAndNormalizeBitmap(raw, preferRgb565 = isConstrainedDevice) },
        decodeDiskCached = { diskBytes -> decodeBitmapBounded(diskBytes, preferRgb565 = isConstrainedDevice) },
    )

    fun getMemoryCached(cacheKey: String): Bitmap? = engine.getMemoryCached(cacheKey)

    suspend fun loadFolderCover(
        cacheKey: String,
        source: MediaSource,
        folderPath: String,
    ): Bitmap? = engine.loadFolderCover(cacheKey, source, folderPath)

    suspend fun clearNegativeCacheForKeys(cacheKeys: Collection<String>) = engine.clearNegativeCacheForKeys(cacheKeys)

    fun cancelActiveProbes() = engine.cancelActiveProbes()

    fun trimMemory() = engine.trimMemory()

    fun diskCacheBytes(): Long = engine.diskCacheBytes()

    fun clearAllCaches() = engine.clearAllCaches()

    private companion object {
        const val TARGET_MAX_WIDTH = 360
        const val TARGET_MAX_HEIGHT = 540
        const val MAX_ALLOWED_DIMENSION = 16_384
        const val DISK_JPEG_QUALITY = 82

        fun decodeBitmapBounded(rawBytes: ByteArray, preferRgb565: Boolean): Bitmap? {
            if (!isSupportedCoverImageBytes(rawBytes)) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW !in 1..MAX_ALLOWED_DIMENSION || srcH !in 1..MAX_ALLOWED_DIMENSION) return null

            val sampleSize = computeDownsampleInSampleSize(srcW, srcH, TARGET_MAX_WIDTH, TARGET_MAX_HEIGHT)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                // 32-bit / 低内存 TV 非透明 JPEG 强制 RGB_565，堆内存直接减半
                inPreferredConfig = if (preferRgb565 && isJpegImageBytes(rawBytes)) {
                    Bitmap.Config.RGB_565
                } else {
                    Bitmap.Config.ARGB_8888
                }
            }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            if (decoded.width <= TARGET_MAX_WIDTH && decoded.height <= TARGET_MAX_HEIGHT) {
                return decoded
            }
            val scale = minOf(
                TARGET_MAX_WIDTH.toFloat() / decoded.width.toFloat(),
                TARGET_MAX_HEIGHT.toFloat() / decoded.height.toFloat(),
            )
            val dstW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val dstH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = decoded.scale(dstW, dstH)
            if (scaled !== decoded) decoded.recycle()
            return scaled
        }

        fun decodeAndNormalizeBitmap(rawBytes: ByteArray, preferRgb565: Boolean): Pair<Bitmap, ByteArray>? {
            val bmp = decodeBitmapBounded(rawBytes, preferRgb565) ?: return null
            val encodedOut = ByteArrayOutputStream(24 * 1024)
            val ok = if (bmp.hasAlpha()) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, encodedOut)
            } else {
                bmp.compress(Bitmap.CompressFormat.JPEG, DISK_JPEG_QUALITY, encodedOut)
            }
            val bytes = if (ok) encodedOut.toByteArray() else rawBytes
            return bmp to bytes
        }
    }
}

object FolderCoverRepositoryProvider {
    private val lock = Any()

    @Volatile
    private var instance: FolderCoverRepository? = null

    fun get(context: Context): FolderCoverRepository {
        instance?.let { return it }
        return synchronized(lock) {
            instance ?: FolderCoverRepository(
                cacheDir = File(context.applicationContext.cacheDir, "folder_covers"),
                isConstrainedDevice = AndroidPlatformInfo(context.applicationContext).isConstrainedMemoryDevice,
            ).also { instance = it }
        }
    }

    fun getIfInitialized(): FolderCoverRepository? = instance
}
