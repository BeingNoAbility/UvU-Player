package io.github.beingnoability.uvuplayer.platform

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale

internal const val MAX_IMPORTED_FONT_BYTES: Long = 64L * 1024L * 1024L

internal data class AndroidImportedFont(
    val family: String,
    val fullName: String,
    val fileName: String,
)

internal data class AndroidFontImportResult(
    val directoryPath: String,
    val faces: List<AndroidImportedFont>,
)

/** Android 字幕字体发现和 SAF 导入。 */
object SystemFonts {

    private const val FONT_DIR_NAME = "subtitle_fonts"
    private const val MAX_SFNT_TABLES = 4096
    private const val MAX_NAME_RECORDS = 4096
    private const val MAX_NAME_BYTES = 4096
    private const val MAX_TTC_FACES = 64
    private val operationLock = Any()
    private val supportedExtensions = setOf("ttf", "otf", "ttc")

    fun fontDirPath(context: Context): String = File(context.filesDir, FONT_DIR_NAME).absolutePath

    fun fontDir(context: Context): File {
        val directory = File(fontDirPath(context))
        ensureFontDirectory(directory, context)
        return directory
    }

    /** 列出 Android 系统字体目录中的可读字体名。 */
    fun listSystemFontNames(): List<String> {
        return runCatching {
            val directory = File("/system/fonts")
            if (!directory.isDirectory) return emptyList()
            directory.listFiles { file ->
                file.extension.equals("ttf", true) || file.extension.equals("otf", true)
            }?.map { fileNameToReadable(it.nameWithoutExtension) }
                ?.distinct()
                ?.sorted()
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** 导入单个 SAF 字体，并返回文件中包含的全部字体 family。 */
    internal fun importFont(context: Context, uri: Uri): AndroidFontImportResult = synchronized(operationLock) {
        val directory = fontDir(context)
        cleanupOrphanParts(directory)
        val displayName = queryDisplayName(context, uri)
        val input = checkNotNull(context.contentResolver.openInputStream(uri)) {
            fontMessage(context, R.string.player_err_font_open, "Unable to open font file")
        }
        input.use { source -> importFontStreamLocked(directory, displayName, source, context) }
    }

    internal fun importFontStream(
        directory: File,
        displayName: String,
        input: InputStream,
        context: Context? = null,
    ): AndroidFontImportResult = synchronized(operationLock) {
        ensureFontDirectory(directory, context)
        cleanupOrphanParts(directory)
        importFontStreamLocked(directory, displayName, input, context)
    }

    private fun importFontStreamLocked(
        directory: File,
        displayName: String,
        input: InputStream,
        context: Context?,
    ): AndroidFontImportResult {
        val extension = extensionOf(displayName, context)
        val sourceStem = sanitizeFontFileStem(displayName.substringBeforeLast('.'))
        val part = File.createTempFile(".font-import-", ".part", directory)
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            input.use { source ->
                FileOutputStream(part).use { output ->
                    val digestOutput = DigestOutputStream(output, digest)
                    copied = copyFontStreamLimited(source, digestOutput, context = context)
                    digestOutput.flush()
                    output.fd.sync()
                }
            }
            check(copied > 0L) {
                fontMessage(context, R.string.player_err_font_empty, "Font file is empty")
            }

            val parsedFaces = parseAndroidFontFaces(part, context)
            require(parsedFaces.isNotEmpty()) {
                fontMessage(context, R.string.player_err_font_no_faces, "No usable fonts found in file")
            }
            val hexDigest = digest.toHexString()
            val target = File(directory, "$sourceStem-${hexDigest.take(12)}.$extension")
            check(target.parentFile?.canonicalFile == directory.canonicalFile) {
                fontMessage(context, R.string.player_err_font_path_escape, "Font destination path is out of bounds")
            }

            if (target.exists()) {
                require(isSafeRegularFile(target)) {
                    fontMessage(
                        context,
                        R.string.player_err_font_unsafe_target,
                        "Destination font file is unsafe; overwrite rejected",
                    )
                }
                require(sha256(target, context) == hexDigest) {
                    fontMessage(
                        context,
                        R.string.player_err_font_conflict,
                        "Destination font file conflict; overwrite rejected",
                    )
                }
                check(part.delete() || !part.exists()) {
                    fontMessage(
                        context,
                        R.string.player_err_font_cleanup_temp,
                        "Failed to clean up temporary font file",
                    )
                }
            } else {
                publishAtomically(part, target, context)
            }

            val faces = parsedFaces.map { face ->
                AndroidImportedFont(
                    family = face.family,
                    fullName = face.fullName,
                    fileName = target.name,
                )
            }
            AndroidFontImportResult(directory.absolutePath, faces)
        } finally {
            runCatching { part.delete() }
        }
    }

    /** 列出解析成功的 family；非法文件和中断遗留文件不会进入 UI。 */
    internal fun listImportedFonts(context: Context): List<AndroidImportedFont> = synchronized(operationLock) {
        val directory = fontDir(context)
        cleanupOrphanParts(directory)
        directory.listFiles().orEmpty()
            .filter { file ->
                isSafeRegularFile(file) && file.extension.lowercase(Locale.ROOT) in supportedExtensions
            }
            .flatMap { file ->
                runCatching {
                    parseAndroidFontFaces(file).map { face ->
                        AndroidImportedFont(
                            family = face.family,
                            fullName = face.fullName,
                            fileName = file.name,
                        )
                    }
                }.getOrDefault(emptyList())
            }
            .distinctBy { "${it.family.lowercase(Locale.ROOT)}\u0000${it.fileName.lowercase(Locale.ROOT)}" }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.family })
    }

    fun clearFonts(context: Context) = synchronized(operationLock) {
        val failed = fontDir(context).listFiles().orEmpty().filter { file ->
            file.exists() && !file.delete()
        }
        check(failed.isEmpty()) {
            val names = failed.joinToString { it.name }
            fontMessage(
                context,
                R.string.player_err_font_delete_failed,
                "Failed to delete font files: $names",
                names,
            )
        }
    }

    /** 最多复制 [MAX_IMPORTED_FONT_BYTES]，到达上限后额外探测一个字节。 */
    internal fun copyFontStreamLimited(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_IMPORTED_FONT_BYTES,
        context: Context? = null,
    ): Long {
        require(maxBytes >= 0L)
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (total < maxBytes) {
            val remaining = (maxBytes - total).coerceAtMost(buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, remaining)
            if (read < 0) return total
            if (read == 0) continue
            output.write(buffer, 0, read)
            total += read
        }
        if (input.read() >= 0) {
            throw IllegalArgumentException(
                fontMessage(context, R.string.player_err_font_too_large, "Font file exceeds the 64 MiB limit"),
            )
        }
        return total
    }

    internal fun parseAndroidFontFaces(
        file: File,
        context: Context? = null,
    ): List<ParsedAndroidFontFace> {
        RandomAccessFile(file, "r").use { randomAccess ->
            val fileLength = randomAccess.length()
            require(fileLength in 1L..MAX_IMPORTED_FONT_BYTES) {
                fontMessage(context, R.string.player_err_font_invalid_size, "Invalid font file size")
            }
            val tag = readTag(randomAccess, 0L)
            val offsets = if (tag == "ttcf") {
                readTtcOffsets(randomAccess, fileLength, context)
            } else {
                listOf(0L)
            }
            return offsets.flatMap { offset -> parseSfnt(randomAccess, offset, fileLength, context) }
                .distinctBy { "${it.family.lowercase(Locale.ROOT)}\u0000${it.fullName.lowercase(Locale.ROOT)}" }
        }
    }

    internal data class ParsedAndroidFontFace(val family: String, val fullName: String)

    private fun parseSfnt(
        randomAccess: RandomAccessFile,
        offset: Long,
        fileLength: Long,
        context: Context?,
    ): List<ParsedAndroidFontFace> {
        requireRange(offset, 12L, fileLength, context)
        val scaler = readTag(randomAccess, offset)
        require(scaler == "\u0000\u0001\u0000\u0000" || scaler == "OTTO" || scaler == "true") {
            fontMessage(context, R.string.player_err_font_unsupported_format, "Unsupported font format")
        }
        randomAccess.seek(offset + 4L)
        val tableCount = randomAccess.readUnsignedShort()
        require(tableCount in 1..MAX_SFNT_TABLES) {
            fontMessage(context, R.string.player_err_font_invalid_tables, "Invalid font table count")
        }
        val directoryLength = 12L + tableCount.toLong() * 16L
        requireRange(offset, directoryLength, fileLength, context)
        var nameOffset = -1L
        var nameLength = -1L
        repeat(tableCount) { index ->
            val record = offset + 12L + index * 16L
            val tableTag = readTag(randomAccess, record)
            randomAccess.seek(record + 8L)
            val tableOffset = readUnsignedInt(randomAccess)
            val tableLength = readUnsignedInt(randomAccess)
            requireRange(tableOffset, tableLength, fileLength, context)
            if (tableTag == "name") {
                nameOffset = tableOffset
                nameLength = tableLength
            }
        }
        require(nameOffset >= 0L && nameLength >= 0L) {
            fontMessage(context, R.string.player_err_font_missing_name_table, "Font is missing a name table")
        }
        return parseNameTable(randomAccess, nameOffset, nameLength, fileLength, context)
    }

    private fun parseNameTable(
        randomAccess: RandomAccessFile,
        tableOffset: Long,
        tableLength: Long,
        fileLength: Long,
        context: Context?,
    ): List<ParsedAndroidFontFace> {
        require(tableLength >= 6L)
        randomAccess.seek(tableOffset)
        randomAccess.readUnsignedShort()
        val recordCount = randomAccess.readUnsignedShort()
        val stringOffset = randomAccess.readUnsignedShort()
        require(recordCount in 1..MAX_NAME_RECORDS)
        require(6L + recordCount.toLong() * 12L <= tableLength)
        val candidates = mutableListOf<NameCandidate>()
        repeat(recordCount) { index ->
            val record = tableOffset + 6L + index * 12L
            randomAccess.seek(record)
            val platform = randomAccess.readUnsignedShort()
            randomAccess.readUnsignedShort()
            val language = randomAccess.readUnsignedShort()
            val nameId = randomAccess.readUnsignedShort()
            val length = randomAccess.readUnsignedShort()
            val relativeOffset = randomAccess.readUnsignedShort()
            if (nameId != 1 && nameId != 4 && nameId != 16) return@repeat
            if (length == 0 || length > MAX_NAME_BYTES) return@repeat
            val stringStart = tableOffset + stringOffset + relativeOffset
            requireRange(stringStart, length.toLong(), tableOffset + tableLength, context)
            requireRange(stringStart, length.toLong(), fileLength, context)
            val bytes = ByteArray(length)
            randomAccess.seek(stringStart)
            randomAccess.readFully(bytes)
            decodeName(platform, bytes)?.let { value ->
                candidates += NameCandidate(nameId, language, platform, value)
            }
        }
        val family = chooseName(candidates, 16) ?: chooseName(candidates, 1) ?: return emptyList()
        val fullName = chooseName(candidates, 4) ?: family
        return listOf(ParsedAndroidFontFace(family, fullName))
    }

    private fun readTtcOffsets(
        randomAccess: RandomAccessFile,
        fileLength: Long,
        context: Context?,
    ): List<Long> {
        requireRange(0L, 12L, fileLength, context)
        randomAccess.seek(8L)
        val count = readUnsignedInt(randomAccess)
        require(count in 1L..MAX_TTC_FACES.toLong())
        requireRange(12L, count * 4L, fileLength, context)
        return buildList(count.toInt()) {
            repeat(count.toInt()) {
                add(readUnsignedInt(randomAccess))
            }
        }
    }

    private data class NameCandidate(
        val nameId: Int,
        val language: Int,
        val platform: Int,
        val value: String,
    )

    private fun chooseName(candidates: List<NameCandidate>, nameId: Int): String? =
        candidates.asSequence()
            .filter { it.nameId == nameId }
            .sortedWith(
                compareBy<NameCandidate>(
                    { if (it.language == 0x0409) 0 else if (it.language == 0) 1 else 2 },
                    { if (it.platform == 3 || it.platform == 0) 0 else 1 },
                ),
            )
            .map { it.value }
            .firstOrNull()

    private fun decodeName(platform: Int, bytes: ByteArray): String? {
        val charset = when (platform) {
            0, 3 -> StandardCharsets.UTF_16BE
            1 -> runCatching { Charset.forName("x-MacRoman") }.getOrDefault(StandardCharsets.ISO_8859_1)
            else -> StandardCharsets.UTF_8
        }
        val value = runCatching { String(bytes, charset) }
            .getOrNull()
            ?.replace('\u0000', ' ')
            ?.trim()
            ?: return null
        return value.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "imported.ttf"
    }

    private fun extensionOf(displayName: String, context: Context?): String {
        val extension = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(extension.isEmpty() || extension in supportedExtensions) {
            fontMessage(
                context,
                R.string.player_err_font_supported_ext,
                "Only .ttf, .otf, and .ttc font files are supported",
            )
        }
        return extension.ifEmpty { "ttf" }
    }

    private fun sha256(file: File, context: Context?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= MAX_IMPORTED_FONT_BYTES) {
                    fontMessage(context, R.string.player_err_font_invalid_size, "Invalid font file size")
                }
                digest.update(buffer, 0, read)
            }
        }
        return digest.toHexString()
    }

    private fun MessageDigest.toHexString(): String =
        digest().joinToString("") { byte -> "%02x".format(byte) }

    private fun publishAtomically(part: File, target: File, context: Context?) {
        try {
            Files.move(
                part.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            check(part.renameTo(target)) {
                fontMessage(context, R.string.player_err_font_atomic_publish, "Failed to publish font file atomically")
            }
        }
    }

    private fun cleanupOrphanParts(directory: File) {
        directory.listFiles().orEmpty()
            .filter { it.name.startsWith(".font-import-") && it.name.endsWith(".part") }
            .forEach { file -> runCatching { file.delete() } }
    }

    private fun ensureFontDirectory(directory: File, context: Context? = null) {
        if (!directory.exists()) check(directory.mkdirs() || directory.isDirectory) {
            fontMessage(context, R.string.player_err_font_create_dir, "Failed to create font directory")
        }
        check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) {
            fontMessage(context, R.string.player_err_font_unsafe_dir, "Font storage path is not a safe directory")
        }
    }

    private fun isSafeRegularFile(file: File): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun requireRange(offset: Long, length: Long, fileLength: Long, context: Context? = null) {
        require(offset >= 0L && length >= 0L && offset <= fileLength - length) {
            fontMessage(context, R.string.player_err_font_table_bounds, "Font table range is out of bounds")
        }
    }

    private fun fontMessage(
        context: Context?,
        @StringRes resId: Int,
        fallback: String,
        vararg args: Any,
    ): String = context?.localizedStringOrFallback(resId, fallback, *args) ?: fallback

    private fun readUnsignedInt(randomAccess: RandomAccessFile): Long =
        Integer.toUnsignedLong(randomAccess.readInt())

    private fun readTag(randomAccess: RandomAccessFile, offset: Long): String {
        randomAccess.seek(offset)
        val bytes = ByteArray(4)
        randomAccess.readFully(bytes)
        return String(bytes, StandardCharsets.ISO_8859_1)
    }

    private fun sanitizeFontFileStem(raw: String): String = raw
        .replace(Regex("[<>:\"/\\\\|?*\\p{Cntrl}]"), "_")
        .trim(' ', '.')
        .take(80)
        .ifBlank { "imported-font" }

    private fun fileNameToReadable(name: String): String = name
        .replace("-", " ")
        .replace("_", " ")
        .trim()
}
