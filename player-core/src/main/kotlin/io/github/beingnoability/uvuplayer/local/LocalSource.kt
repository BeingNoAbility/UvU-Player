package io.github.beingnoability.uvuplayer.local

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 本地文件来源：同时支持 SAF tree URI (content://) 与直接目录 (file:// / 绝对路径)。
 */
class LocalSource(
    private val context: Context,
    private val treeUri: Uri,
    private val configuredDisplayName: String? = null,
) : MediaSource {

    private val isDirectFilesystem: Boolean =
        treeUri.scheme.equals("file", ignoreCase = true) || treeUri.toString().startsWith("/")

    private val directRootDir: File? = if (isDirectFilesystem) {
        File(treeUri.path ?: treeUri.toString())
    } else null

    override val kind: MediaSourceKind = MediaSourceKind.LOCAL
    override val displayName: String =
        configuredDisplayName?.takeIf { it.isNotBlank() }
            ?: directRootDir?.name?.takeIf { it.isNotBlank() }
            ?: treeUri.lastPathSegment?.substringAfterLast('/')
            ?: context.localizedStringOrFallback(R.string.player_source_local, "Local")

    override suspend fun listFolder(path: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        if (isDirectFilesystem) {
            listDirectDirectory(path, videosOnly = true)
        } else {
            listSafDirectory(path, videosOnly = true)
        }
    }

    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia {
        val isLocalFile = isDirectFilesystem || entry.path.startsWith("/") || entry.path.startsWith("file://")
        return PlayableMedia(
            url = entry.path,
            title = entry.name,
            sourceKind = MediaSourceKind.LOCAL,
            contentUri = if (isLocalFile) entry.path else entry.path,
            mediaKey = MediaKeys.local(entry.path),
            fileSizeBytes = entry.size.takeIf { it > 0L },
        )
    }

    override suspend fun testConnection(): Boolean = withContext(Dispatchers.IO) {
        if (isDirectFilesystem) {
            directRootDir?.let { it.isDirectory && it.canRead() } == true
        } else {
            DocumentFile.fromTreeUri(context, treeUri)?.canRead() == true
        }
    }

    override suspend fun listFolderAll(path: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        if (isDirectFilesystem) {
            listDirectDirectory(path, videosOnly = false)
        } else {
            listSafDirectory(path, videosOnly = false)
        }
    }

    private fun listDirectDirectory(path: String, videosOnly: Boolean): List<MediaEntry> {
        val dir = when {
            path.isEmpty() -> directRootDir
            path.startsWith("file://", ignoreCase = true) -> Uri.parse(path).path?.let(::File)
            else -> File(path)
        } ?: return emptyList()
        if (!dir.isDirectory || !dir.canRead()) return emptyList()
        val children = dir.listFiles() ?: return emptyList()
        return children.asSequence()
            .filter { child ->
                isVisibleLocalChildName(child.name) &&
                    (child.isDirectory || !videosOnly || isVideoFile(child.name))
            }
            .map { child ->
                MediaEntry(
                    name = child.name,
                    path = Uri.fromFile(child).toString(),
                    isDirectory = child.isDirectory,
                    size = if (child.isDirectory) 0L else child.length(),
                    lastModified = child.lastModified(),
                )
            }
            .toList()
            .let(NaturalMediaNameComparator::sortEntriesDirectoriesFirst)
    }

    private fun listSafDirectory(path: String, videosOnly: Boolean): List<MediaEntry> {
        val parentUri = if (path.isEmpty()) treeUri else Uri.parse(path)
        val parentDocId = runCatching { DocumentsContract.getDocumentId(parentUri) }
            .recoverCatching { DocumentsContract.getTreeDocumentId(parentUri) }
            .getOrNull() ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val resolver = context.contentResolver
        val cursor = runCatching {
            resolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
        }.getOrNull() ?: return emptyList()

        return cursor.use { c ->
            val idIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (idIndex < 0) return@use emptyList()
            buildList {
                while (c.moveToNext()) {
                    val docId = c.getString(idIndex) ?: continue
                    val childName = if (nameIndex >= 0) c.getString(nameIndex) else null
                    if (!isVisibleLocalChildName(childName)) continue
                    val childType = if (mimeIndex >= 0) c.getString(mimeIndex) else null
                    val childIsDirectory = childType == DocumentsContract.Document.MIME_TYPE_DIR
                    if (videosOnly && !childIsDirectory && (childName == null || !isVideoFile(childName))) {
                        continue
                    }
                    add(
                        MediaEntry(
                            name = childName ?: "",
                            path = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId).toString(),
                            isDirectory = childIsDirectory,
                            size = if (childIsDirectory) 0L else c.longValueOrZero(sizeIndex),
                            lastModified = c.longValueOrZero(modifiedIndex),
                            mimeType = childType,
                        ),
                    )
                }
            }
        }.let(NaturalMediaNameComparator::sortEntriesDirectoriesFirst)
    }

    private fun Cursor.longValueOrZero(index: Int): Long =
        if (index < 0 || isNull(index)) 0L else getLong(index)

    override suspend fun readTextFile(path: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            if (isDirectFilesystem) {
                val file = File(Uri.parse(path).path ?: path)
                if (!file.isFile || !file.canRead()) null else file.inputStream().use { it.readUtf8TextLimited() }
            } else {
                context.contentResolver.openInputStream(Uri.parse(path))?.use { input ->
                    input.readUtf8TextLimited()
                }
            }
        }.getOrNull()
    }

    override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean =
        withContext(Dispatchers.IO) {
            val succeeded = runCatching {
                require(maxBytes >= 0L) { "Download limit cannot be negative" }
                dest.parentFile?.mkdirs()
                val input = if (isDirectFilesystem) {
                    val file = File(Uri.parse(path).path ?: path)
                    if (!file.isFile) return@runCatching false
                    file.inputStream()
                } else {
                    context.contentResolver.openInputStream(Uri.parse(path))
                        ?: return@runCatching false
                }
                input.use {
                    dest.outputStream().use { output ->
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        var total = 0L
                        while (true) {
                            val read = it.read(buffer)
                            if (read <= 0) break
                            if (total > maxBytes - read.toLong()) return@runCatching false
                            output.write(buffer, 0, read)
                            total += read
                        }
                    }
                }
                true
            }.getOrDefault(false)
            if (!succeeded) runCatching { dest.delete() }
            succeeded
        }

    override suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (isDirectFilesystem) {
                val file = File(Uri.parse(path).path ?: path)
                file.deleteRecursively()
            } else {
                DocumentFile.fromTreeUri(context, Uri.parse(path))?.delete() == true
            }
        }.getOrDefault(false)
    }

    override suspend fun loadFolderCover(
        folderPath: String,
        candidateNames: List<String>,
        maxBytes: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (candidateNames.isEmpty() || maxBytes <= 0) return@withContext null
        if (isDirectFilesystem) {
            val dir = when {
                folderPath.isEmpty() -> directRootDir
                folderPath.startsWith("file://", ignoreCase = true) -> Uri.parse(folderPath).path?.let(::File)
                else -> File(folderPath)
            } ?: return@withContext null
            if (!dir.isDirectory || !dir.canRead()) return@withContext null
            // 先按精确文件名 O(1) 探测，避免大目录 listFiles 开销
            for (name in candidateNames) {
                currentCoroutineContext().ensureActive()
                val direct = File(dir, name)
                if (direct.isFile && direct.canRead()) {
                    val len = direct.length()
                    if (len in 1L..maxBytes.toLong()) {
                        val bytes = runCatching { direct.inputStream().use { it.readBytesBounded(maxBytes) } }.getOrNull()
                        if (bytes != null) return@withContext bytes
                    }
                    continue
                }
            }
            // 回退大小写不敏感查找（兼容 Folder.JPG / POSTER.JPG）
            val children = dir.listFiles() ?: return@withContext null
            for (cand in candidateNames) {
                currentCoroutineContext().ensureActive()
                val matched = children.firstOrNull { it.isFile && it.canRead() && it.name.equals(cand, ignoreCase = true) }
                if (matched != null) {
                    val len = matched.length()
                    if (len !in 1L..maxBytes.toLong()) continue
                    val bytes = runCatching { matched.inputStream().use { it.readBytesBounded(maxBytes) } }.getOrNull()
                    if (bytes != null) return@withContext bytes
                }
            }
            null
        } else {
            val parentUri = if (folderPath.isEmpty()) treeUri else Uri.parse(folderPath)
            val parentDocId = runCatching { DocumentsContract.getDocumentId(parentUri) }
                .recoverCatching { DocumentsContract.getTreeDocumentId(parentUri) }
                .getOrNull() ?: return@withContext null
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val cursor = runCatching {
                context.contentResolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
            }.getOrNull() ?: return@withContext null
            val matchedByName = HashMap<String, Pair<Uri, Long>>()
            val targetLower = candidateNames.map { it.lowercase() }.toSet()
            cursor.use { c ->
                val idIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idIndex < 0 || nameIndex < 0) return@use
                while (c.moveToNext()) {
                    val name = c.getString(nameIndex) ?: continue
                    val lower = name.lowercase()
                    if (lower !in targetLower) continue
                    val mime = if (mimeIndex >= 0) c.getString(mimeIndex) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val docId = c.getString(idIndex) ?: continue
                    val size = c.longValueOrZero(sizeIndex)
                    matchedByName.putIfAbsent(lower, DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) to size)
                }
            }
            for (cand in candidateNames) {
                currentCoroutineContext().ensureActive()
                val hit = matchedByName[cand.lowercase()] ?: continue
                val (uri, size) = hit
                if (size > maxBytes.toLong()) continue
                val bytes = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytesBounded(maxBytes) }
                }.getOrNull()
                if (bytes != null) return@withContext bytes
            }
            null
        }
    }

    private fun InputStream.readBytesBounded(maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(32 * 1024)
        var total = 0
        while (true) {
            val read = read(buf)
            if (read <= 0) break
            if (total > maxBytes - read) return null
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    override fun close() = Unit

    private companion object {
        const val IO_BUFFER_BYTES = 64 * 1024

        val CHILD_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}

internal fun isVisibleLocalChildName(name: String?): Boolean =
    !name.isNullOrBlank() && !name.startsWith(".")
