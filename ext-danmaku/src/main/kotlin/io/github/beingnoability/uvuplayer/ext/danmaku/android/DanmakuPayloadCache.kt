package io.github.beingnoability.uvuplayer.ext.danmaku.android

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto
import io.github.beingnoability.uvuplayer.ext.runtime.currentTimeMillis
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
internal data class CachedDanmakuRow(
    val t: Double,
    val m: Int,
    val c: Int,
    val x: String,
    val s: Int? = null,
)

@Serializable
internal data class CachedDanmakuEnvelope(
    val schemaVersion: Int = DanmakuPayloadCache.SCHEMA_VERSION,
    val cachedAtMs: Long,
    val items: List<CachedDanmakuRow>,
)

/**
 * 32 MiB 原子 gzip 弹幕正文离线 LRU 缓存：
 * - 文件落盘于 `files/ext/uvu.ext.danmaku/payload_cache/<sha256(sourceId|itemId).take(32)>.dm.gz`（扁平无路径穿越）；
 * - 读写全部在 [Mutex] 下串行化，写入先落 `.tmp.<uuid>` 再原子重命名；
 * - 严格守住 8 MiB 解压硬上限（防 gzip 炸弹）、14 天 TTL 与 32 MiB LRU 驱逐；
 * - 无痕/外部会话（`persistHistory == false`）与本地源严禁读写，且绝不纳入 `.uvubak` 备份。
 */
internal class DanmakuPayloadCache(
    private val cacheDir: File,
    private val maxCacheBytes: Long = MAX_CACHE_BYTES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxDecompressedBytes: Int = MAX_DECOMPRESSED_BYTES,
    private val nowMillis: () -> Long = ::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal fun cacheFileFor(sourceId: String, itemId: String): File {
        val hash = SourceCrypto.sha256Hex("$sourceId|$itemId").take(32)
        return File(cacheDir, "$hash$FILE_SUFFIX")
    }

    suspend fun get(
        sourceId: String,
        itemId: String,
        persistHistory: Boolean,
    ): List<DanmakuItem>? {
        if (!persistHistory) return null
        if (sourceId.isBlank() || itemId.isBlank() || isLocalSource(sourceId)) return null
        return mutex.withLock {
            withContext(ioDispatcher) {
                readEntryLocked(sourceId, itemId)
            }
        }
    }

    suspend fun put(
        sourceId: String,
        itemId: String,
        items: List<DanmakuItem>,
        persistHistory: Boolean,
    ) {
        if (!persistHistory) return
        if (sourceId.isBlank() || itemId.isBlank() || items.isEmpty() || isLocalSource(sourceId)) return
        mutex.withLock {
            withContext(ioDispatcher) {
                writeEntryLocked(sourceId, itemId, items)
            }
        }
    }

    suspend fun sizeBytes(): Long = mutex.withLock {
        withContext(ioDispatcher) {
            if (!cacheDir.isDirectory) return@withContext 0L
            cacheDir.listFiles()
                ?.asSequence()
                ?.filter { it.isFile && it.name.endsWith(FILE_SUFFIX) }
                ?.sumOf { it.length() }
                ?: 0L
        }
    }

    suspend fun clearAll() {
        mutex.withLock {
            withContext(ioDispatcher) {
                if (!cacheDir.isDirectory) return@withContext
                cacheDir.listFiles()?.forEach { file ->
                    if (file.isFile) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    private fun readEntryLocked(sourceId: String, itemId: String): List<DanmakuItem>? {
        val target = cacheFileFor(sourceId, itemId)
        if (!target.isFile) return null
        val fileLen = target.length()
        if (fileLen <= 0L || fileLen > maxCacheBytes) {
            runCatching { target.delete() }
            return null
        }
        val rawJson = readGzipBoundedOrNull(target)
        if (rawJson == null) {
            runCatching { target.delete() }
            return null
        }
        val envelope = runCatching {
            json.decodeFromString(CachedDanmakuEnvelope.serializer(), rawJson)
        }.getOrNull()
        val now = nowMillis()
        if (envelope == null ||
            envelope.schemaVersion != SCHEMA_VERSION ||
            envelope.cachedAtMs <= 0L ||
            now - envelope.cachedAtMs > ttlMs ||
            envelope.items.isEmpty()
        ) {
            runCatching { target.delete() }
            return null
        }
        runCatching { target.setLastModified(now) }
        return envelope.items.map { row ->
            DanmakuItem(
                timeSec = row.t,
                mode = DanmakuMode.fromCode(row.m),
                colorRgb = row.c,
                text = row.x,
                sourceId = sourceId,
                fontSize = row.s,
            )
        }
    }

    private fun readGzipBoundedOrNull(file: File): String? {
        return try {
            GZIPInputStream(FileInputStream(file).buffered()).use { gzip ->
                val out = ByteArrayOutputStream(INITIAL_BUFFER_BYTES.coerceAtMost(maxDecompressedBytes))
                val buf = ByteArray(IO_CHUNK_BYTES)
                var totalDecompressed = 0
                while (true) {
                    val read = gzip.read(buf)
                    if (read <= 0) break
                    totalDecompressed += read
                    if (totalDecompressed > maxDecompressedBytes) {
                        return null
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray().decodeToString()
            }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun writeEntryLocked(
        sourceId: String,
        itemId: String,
        items: List<DanmakuItem>,
    ) {
        val now = nowMillis()
        val envelope = CachedDanmakuEnvelope(
            schemaVersion = SCHEMA_VERSION,
            cachedAtMs = now,
            items = items.map { item ->
                CachedDanmakuRow(
                    t = item.timeSec,
                    m = item.mode.code,
                    c = item.colorRgb,
                    x = item.text,
                    s = item.fontSize,
                )
            },
        )
        val rawBytes = json.encodeToString(CachedDanmakuEnvelope.serializer(), envelope).toByteArray(Charsets.UTF_8)
        if (rawBytes.size > maxDecompressedBytes) return

        if (!cacheDir.exists() && !cacheDir.mkdirs()) return
        val target = cacheFileFor(sourceId, itemId)
        val tmp = File(cacheDir, ".${target.name}.tmp.${UUID.randomUUID()}")
        try {
            GZIPOutputStream(FileOutputStream(tmp).buffered()).use { gzip ->
                gzip.write(rawBytes)
                gzip.flush()
            }
            if (tmp.length() <= 0L || tmp.length() > maxCacheBytes) {
                runCatching { tmp.delete() }
                return
            }
            runCatching { tmp.setLastModified(now) }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching { target.setLastModified(now) }
            evictToBudgetLocked(protectedFileName = target.name)
        } catch (_: IOException) {
            runCatching { tmp.delete() }
        } catch (_: RuntimeException) {
            runCatching { tmp.delete() }
        }
    }

    private fun evictToBudgetLocked(protectedFileName: String) {
        val entries = cacheDir.listFiles()?.toList().orEmpty()
        var totalBytes = 0L
        val cachedFiles = ArrayList<File>(entries.size)
        for (file in entries) {
            if (!file.isFile) continue
            if (file.name.contains(".tmp.")) {
                runCatching { file.delete() }
                continue
            }
            if (file.name.endsWith(FILE_SUFFIX)) {
                totalBytes += file.length()
                cachedFiles.add(file)
            }
        }
        if (totalBytes <= maxCacheBytes) return
        cachedFiles.sortWith(compareBy<File>({ it.lastModified() }, { it.name }))
        for (file in cachedFiles) {
            if (totalBytes <= maxCacheBytes) break
            if (file.name == protectedFileName) continue
            val len = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                totalBytes -= len
            }
        }
    }

    private fun isLocalSource(sourceId: String): Boolean =
        sourceId == LOCAL_DANMAKU_SOURCE_ID

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val MAX_CACHE_BYTES: Long = 32L * 1024L * 1024L
        const val MAX_DECOMPRESSED_BYTES: Int = 8 * 1024 * 1024
        const val DEFAULT_TTL_MS: Long = 14L * 24L * 3600L * 1000L
        const val FILE_SUFFIX: String = ".dm.gz"
        private const val IO_CHUNK_BYTES: Int = 16 * 1024
        private const val INITIAL_BUFFER_BYTES: Int = 32 * 1024
    }
}
