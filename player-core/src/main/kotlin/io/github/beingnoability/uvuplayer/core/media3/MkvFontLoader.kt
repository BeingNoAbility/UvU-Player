package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

internal data class ExtractedMkvFont(
    val name: String,
    val bytes: ByteArray,
)

/**
 * MKV `Attachments` 内嵌字体异步流式提取器（严格过滤封面图、分档内存预算、磁盘 LRU ≤48 MiB）：
 * - 32 位 / 受限内存设备：单片内存预算 ≤24 MiB；
 * - 64 位设备：单片内存预算 ≤64 MiB；
 * - 仅提取 `.ttf` / `.otf` / `.ttc` 或 `font` / `truetype` / `opentype` MIME，跳过 `.jpg`/`.png` 等封面图；
 * - 提取后通过回调渐进写入 `libass` (`ass_add_font`) 并缓存到 `cacheDir/mkv_fonts` LRU。
 */
internal object MkvFontLoader {

    private const val ID_ATTACHED_FILE = 0x61A7L
    private const val ID_FILE_NAME = 0x466EL
    private const val ID_FILE_MIME_TYPE = 0x4660L
    private const val ID_FILE_DATA = 0x465CL

    private const val MAX_DISK_CACHE_BYTES = 48L * 1024L * 1024L
    private const val MAX_SINGLE_FONT_BYTES = 20 * 1024 * 1024
    private val FONT_EXTENSIONS = setOf("ttf", "otf", "ttc")

    fun memoryBudgetBytes(isConstrainedMemory: Boolean): Long =
        if (isConstrainedMemory) 24L * 1024L * 1024L else 64L * 1024L * 1024L

    /**
     * 按 `Attachments` EBML 区间流式遍历 `AttachedFile`（不将整段 `Attachments` 一次性读入堆，
     * 避免大封面图或超大字体集合造成峰值双倍 OOM）。
     */
    fun extractFonts(
        source: MediaByteSource,
        attachmentsOffset: Long,
        attachmentsSize: Long,
        isConstrainedMemory: Boolean,
        cacheDir: File? = null,
        isCancelled: () -> Boolean = { false },
        onFontReady: (name: String, data: ByteArray) -> Unit,
    ): Int {
        val fileLen = source.length
        val sectionEnd = (attachmentsOffset + attachmentsSize).coerceAtMost(fileLen)
        if (attachmentsOffset < 0 || sectionEnd <= attachmentsOffset) return 0

        val budgetBytes = memoryBudgetBytes(isConstrainedMemory)
        var usedMemory = 0L
        var loadedCount = 0
        val hdrBuf = ByteArray(16)
        var pos = attachmentsOffset

        while (pos < sectionEnd && !isCancelled()) {
            val hRead = readFully(source, pos, hdrBuf, 16)
            if (hRead < 2) break
            val idRes = MediaContainerProbe.readEbmlId(hdrBuf, 0, hRead) ?: break
            val szRes = MediaContainerProbe.readEbmlSize(hdrBuf, idRes.second, hRead) ?: break
            val elDataStart = pos + idRes.second + szRes.second
            val elDataSize = szRes.first
            if (elDataSize < 0) break
            val elEnd = (elDataStart + elDataSize).coerceAtMost(sectionEnd)

            if (idRes.first == ID_ATTACHED_FILE && elEnd > elDataStart) {
                val extracted = extractSingleAttachedFile(
                    source = source,
                    start = elDataStart,
                    end = elEnd,
                    remainingBudget = budgetBytes - usedMemory,
                    isCancelled = isCancelled,
                )
                if (extracted != null) {
                    usedMemory += extracted.bytes.size
                    loadedCount++
                    onFontReady(extracted.name, extracted.bytes)
                    if (cacheDir != null) {
                        runCatching { writeFontToDiskCache(cacheDir, extracted.name, extracted.bytes) }
                    }
                    if (usedMemory >= budgetBytes) break
                }
            }

            if (elEnd <= pos) break
            pos = elEnd
        }

        if (cacheDir != null && loadedCount > 0) {
            runCatching { pruneDiskCacheLru(cacheDir, MAX_DISK_CACHE_BYTES) }
        }
        return loadedCount
    }

    fun diskCacheDir(context: Context): File =
        File(context.cacheDir, "mkv_fonts").apply { mkdirs() }

    internal fun isFontAttachment(fileName: String?, mimeType: String?): Boolean {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        if (ext in FONT_EXTENSIONS) return true
        val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        if (mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/")) return false
        return "truetype" in mime || "opentype" in mime || "font" in mime
    }

    private fun extractSingleAttachedFile(
        source: MediaByteSource,
        start: Long,
        end: Long,
        remainingBudget: Long,
        isCancelled: () -> Boolean,
    ): ExtractedMkvFont? {
        val hdrBuf = ByteArray(16)
        var pos = start
        var fileName: String? = null
        var mimeType: String? = null
        var dataOffset = -1L
        var dataSize = 0L

        while (pos < end && !isCancelled()) {
            val hRead = readFully(source, pos, hdrBuf, 16)
            if (hRead < 2) break
            val idRes = MediaContainerProbe.readEbmlId(hdrBuf, 0, hRead) ?: break
            val szRes = MediaContainerProbe.readEbmlSize(hdrBuf, idRes.second, hRead) ?: break
            val childStart = pos + idRes.second + szRes.second
            val childSize = szRes.first
            if (childSize < 0) break
            val childEnd = (childStart + childSize).coerceAtMost(end)

            when (idRes.first) {
                ID_FILE_NAME -> if (childSize in 1..1024) {
                    val b = ByteArray(childSize.toInt())
                    if (readFully(source, childStart, b, b.size) == b.size) {
                        fileName = String(b, StandardCharsets.UTF_8).trim('\u0000')
                    }
                }
                ID_FILE_MIME_TYPE -> if (childSize in 1..256) {
                    val b = ByteArray(childSize.toInt())
                    if (readFully(source, childStart, b, b.size) == b.size) {
                        mimeType = String(b, StandardCharsets.US_ASCII).trim('\u0000')
                    }
                }
                ID_FILE_DATA -> {
                    dataOffset = childStart
                    dataSize = childSize
                }
            }

            if (childEnd <= pos) break
            pos = childEnd
        }

        if (isCancelled() || dataOffset < 0L || dataSize <= 0L) return null
        if (!isFontAttachment(fileName, mimeType)) return null
        if (dataSize > MAX_SINGLE_FONT_BYTES || dataSize > remainingBudget) return null

        val data = ByteArray(dataSize.toInt())
        val got = readFully(source, dataOffset, data, data.size)
        if (got != data.size) return null

        val safeName = fileName?.takeIf { it.isNotBlank() } ?: "embedded_${dataOffset}.ttf"
        return ExtractedMkvFont(name = safeName, bytes = data)
    }

    private fun writeFontToDiskCache(cacheDir: File, name: String, bytes: ByteArray) {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        val ext = name.substringAfterLast('.', "ttf").lowercase(Locale.ROOT).takeIf { it in FONT_EXTENSIONS } ?: "ttf"
        val target = File(cacheDir, "$hex.$ext")
        if (target.isFile && target.length() == bytes.size.toLong()) {
            target.setLastModified(System.currentTimeMillis())
            return
        }
        val tmp = File(cacheDir, ".$hex.part")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.delete()
        }
    }

    internal fun pruneDiskCacheLru(cacheDir: File, maxBytes: Long) {
        val files = cacheDir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val sortedOldestFirst = files.sortedBy { it.lastModified() }
        for (f in sortedOldestFirst) {
            if (total <= maxBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun readFully(source: MediaByteSource, offset: Long, dst: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = source.readAt(offset + total, dst, total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
    }
}
