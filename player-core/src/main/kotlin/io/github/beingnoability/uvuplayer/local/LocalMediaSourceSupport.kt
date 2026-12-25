package io.github.beingnoability.uvuplayer.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.SiblingFileNameResolver
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.StreamingPrefixHasher
import io.github.beingnoability.uvuplayer.core.media.copyExternalSubtitleTo
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI

internal object LocalMediaSourceSupport {
    suspend fun streamMediaWindow(
        context: Context?,
        rawUriOrPath: String,
        hintSize: Long?,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        if (rawUriOrPath.startsWith("/")) {
            return@withContext streamFile(File(rawUriOrPath), offset, maxBytes, onChunk)
        }
        if (rawUriOrPath.startsWith("file://", ignoreCase = true)) {
            val filePath = extractDirectFilePath(rawUriOrPath)
            return@withContext streamFile(File(filePath), offset, maxBytes, onChunk)
        }
        val resolver = context?.contentResolver ?: return@withContext null
        val uri = runCatching { rawUriOrPath.toUri() }.getOrNull() ?: return@withContext null
        val totalSize = hintSize?.takeIf { it > 0L }
            ?: runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    afd.length.takeIf { it > 0L }
                }
            }.getOrNull()
            ?: runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) {
                        cursor.getLong(idx).takeIf { it > 0L }
                    } else {
                        null
                    }
                }
            }.getOrNull()

        val startOffset = if (offset < 0L) {
            val sz = totalSize ?: return@withContext null
            (sz + offset).coerceAtLeast(0L)
        } else {
            offset
        }
        resolver.openInputStream(uri)?.use { input ->
            val read = StreamingPrefixHasher.streamInputStream(input, startOffset, maxBytes, onChunk)
            if (read <= 0L) return@withContext null
            return@withContext MediaWindowReadResult(bytesRead = read, totalSizeBytes = totalSize)
        }
        null
    }

    private suspend fun streamFile(
        file: File,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? {
        if (!file.isFile || !file.canRead()) return null
        RandomAccessFile(file, "r").use { raf ->
            val (read, totalSize) = StreamingPrefixHasher.streamRandomAccessFile(raf, offset, maxBytes, onChunk)
                ?: return null
            return MediaWindowReadResult(bytesRead = read, totalSizeBytes = totalSize)
        }
    }

    suspend fun listSiblingSubtitles(
        context: Context?,
        contentUri: String,
        videoTitle: String,
        preference: String,
        enforceExternalFilePolicy: Boolean = false,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        val effectiveTitle = SiblingFileNameResolver.resolveSiblingFileName(
            playUrl = contentUri,
            contentUri = contentUri.takeIf { it.startsWith("content://", ignoreCase = true) },
            fallbackTitle = videoTitle,
            contentResolver = context?.contentResolver,
        ).ifBlank { videoTitle }
        if (isDirectFileUri(contentUri)) {
            val entries = if (enforceExternalFilePolicy) {
                listDirectSiblingEntriesSafe(context, contentUri)
            } else {
                listDirectSiblingEntries(contentUri)
            }
            return@withContext SiblingSubtitleMatcher.automaticCandidates(entries, effectiveTitle, preference)
                .map { entry -> directFileCandidate(entry, entries) }
        }
        val appContext = context ?: return@withContext emptyList()
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { contentUri.toUri() }.getOrNull() ?: return@withContext emptyList()
            if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
                return@withContext emptyList()
            }
        }
        val safEntries = listSafSiblingEntries(appContext, contentUri)
        if (safEntries.isNotEmpty()) {
            return@withContext SiblingSubtitleMatcher.automaticCandidates(safEntries, effectiveTitle, preference)
                .map { entry -> safCandidate(appContext, entry, safEntries) }
        }
        // 非 `/tree/` 的本地 content://（MediaStore / 单文档 SAF / FileProvider）：经三因子防混淆代理人核验桥接
        when (val bridged = LocalContentSiblingBridge.resolveVerifiedSiblings(appContext, contentUri)) {
            is LocalContentSiblingBridge.BridgedSiblingResult.SafTree ->
                SiblingSubtitleMatcher.automaticCandidates(bridged.entries, effectiveTitle, preference)
                    .map { entry -> safCandidate(appContext, entry, bridged.entries) }
            is LocalContentSiblingBridge.BridgedSiblingResult.DirectFiles ->
                SiblingSubtitleMatcher.automaticCandidates(bridged.entries, effectiveTitle, preference)
                    .map { entry -> directFileCandidate(entry, bridged.entries) }
            null -> emptyList()
        }
    }

    suspend fun listAllSiblingSubtitles(
        context: Context?,
        contentUri: String,
        enforceExternalFilePolicy: Boolean = false,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        if (isDirectFileUri(contentUri)) {
            val entries = if (enforceExternalFilePolicy) {
                listDirectSiblingEntriesSafe(context, contentUri)
            } else {
                listDirectSiblingEntries(contentUri)
            }
            return@withContext SiblingSubtitleMatcher.allSubtitles(entries)
                .map { entry -> directFileCandidate(entry, entries) }
        }
        val appContext = context ?: return@withContext emptyList()
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { contentUri.toUri() }.getOrNull() ?: return@withContext emptyList()
            if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
                return@withContext emptyList()
            }
        }
        val safEntries = listSafSiblingEntries(appContext, contentUri)
        if (safEntries.isNotEmpty()) {
            return@withContext SiblingSubtitleMatcher.allSubtitles(safEntries)
                .map { entry -> safCandidate(appContext, entry, safEntries) }
        }
        when (val bridged = LocalContentSiblingBridge.resolveVerifiedSiblings(appContext, contentUri)) {
            is LocalContentSiblingBridge.BridgedSiblingResult.SafTree ->
                SiblingSubtitleMatcher.allSubtitles(bridged.entries)
                    .map { entry -> safCandidate(appContext, entry, bridged.entries) }
            is LocalContentSiblingBridge.BridgedSiblingResult.DirectFiles ->
                SiblingSubtitleMatcher.allSubtitles(bridged.entries)
                    .map { entry -> directFileCandidate(entry, bridged.entries) }
            null -> emptyList()
        }
    }

    /** 枚举可验证本地目录内的同目录视频（供 `LOCAL` 与 `EXTERNAL` 共享异步同目录队列补全）。 */
    suspend fun resolveSiblingVideosForQueue(
        context: Context,
        target: String,
        enforceExternalFilePolicy: Boolean,
    ): Triple<List<MediaEntry>, Boolean, String>? = withContext(Dispatchers.IO) {
        if (isDirectFileUri(target)) {
            val entries = (if (enforceExternalFilePolicy) {
                listDirectSiblingEntriesSafe(context, target)
            } else {
                listDirectSiblingEntries(target)
            }).filter { !it.isDirectory && isVideoFile(it.name) }
            if (entries.size <= 1) return@withContext null
            val canonicalTarget = extractDirectFilePath(target)
            val normalizedTarget = runCatching { File(canonicalTarget).canonicalPath }.getOrDefault(canonicalTarget)
            return@withContext Triple(entries, true, normalizedTarget)
        }
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { target.toUri() }.getOrNull() ?: return@withContext null
            if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, parsed)) {
                return@withContext null
            }
        }
        val safEntries = listSafSiblingEntries(context, target).filter { !it.isDirectory && isVideoFile(it.name) }
        if (safEntries.size > 1) {
            return@withContext Triple(safEntries, false, target)
        }
        when (val bridged = LocalContentSiblingBridge.resolveVerifiedSiblings(context, target)) {
            is LocalContentSiblingBridge.BridgedSiblingResult.SafTree -> {
                val vids = bridged.entries.filter { !it.isDirectory && isVideoFile(it.name) }
                if (vids.size > 1) Triple(vids, false, bridged.matchedVideoDocumentUri) else null
            }
            is LocalContentSiblingBridge.BridgedSiblingResult.DirectFiles -> {
                val vids = bridged.entries.filter { !it.isDirectory && isVideoFile(it.name) }
                if (vids.size > 1) Triple(vids, true, bridged.canonicalVideoPath) else null
            }
            null -> null
        }
    }

    internal fun listDirectSiblingEntriesSafe(context: Context?, contentUri: String): List<MediaEntry> {
        val filePath = extractDirectFilePath(contentUri)
        val pkg = context?.packageName.orEmpty()
        val prefixes = context?.let { ExternalUriSecurityPolicy.collectPrivateDirPrefixes(it) }.orEmpty()
        val canonicalVideo = ExternalUriSecurityPolicy
            .validateLocalFilePath(filePath, pkg, prefixes) ?: return emptyList()
        val canonicalParent = canonicalVideo.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() }
            ?: return emptyList()
        val children = canonicalParent.listFiles() ?: return emptyList()
        return children.asSequence()
            .mapNotNull { cand ->
                val safe = ExternalUriSecurityPolicy
                    .validateSiblingFile(cand, canonicalParent, pkg, prefixes) ?: return@mapNotNull null
                if (!safe.canRead()) return@mapNotNull null
                MediaEntry(
                    name = cand.name,
                    path = safe.path,
                    isDirectory = false,
                    size = safe.length(),
                    lastModified = safe.lastModified(),
                )
            }
            .toList()
    }

    suspend fun loadSiblingSidecar(
        context: Context?,
        target: String,
        videoTitle: String,
        suffixes: List<String>,
        maxBytes: Long,
        enforceExternalFilePolicy: Boolean = false,
    ): SidecarFile? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L || suffixes.isEmpty() || target.isBlank()) return@withContext null
        if (isDirectFileUri(target)) {
            return@withContext loadDirectSiblingSidecar(
                context = context,
                target = target,
                suffixes = suffixes,
                maxBytes = maxBytes,
                enforceExternalFilePolicy = enforceExternalFilePolicy,
            )
        }
        val appContext = context ?: return@withContext null
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { target.toUri() }.getOrNull() ?: return@withContext null
            if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
                return@withContext null
            }
        }
        val videoName = SiblingFileNameResolver.resolveSiblingFileName(
            playUrl = target,
            contentUri = target.takeIf { it.startsWith("content://", ignoreCase = true) },
            fallbackTitle = videoTitle,
            contentResolver = appContext.contentResolver,
        ).ifBlank { videoTitle.ifBlank { target.substringAfterLast('/') } }
        val stem = videoName.substringBeforeLast('.', missingDelimiterValue = videoName)
        if (stem.isBlank()) return@withContext null
        val safSiblings = listSafSiblingEntries(appContext, target)
        val (siblings, isDirectFiles) = if (safSiblings.isNotEmpty()) {
            safSiblings to false
        } else {
            when (val bridged = LocalContentSiblingBridge.resolveVerifiedSiblings(appContext, target)) {
                is LocalContentSiblingBridge.BridgedSiblingResult.SafTree -> bridged.entries to false
                is LocalContentSiblingBridge.BridgedSiblingResult.DirectFiles -> bridged.entries to true
                null -> return@withContext null
            }
        }
        if (siblings.isEmpty()) return@withContext null
        for (rawSuffix in suffixes) {
            val suffix = rawSuffix.trim().trimStart('.')
            if (suffix.isEmpty()) continue
            val wantedName = "$stem.$suffix"
            val matched = siblings.firstOrNull { it.name.equals(wantedName, ignoreCase = true) } ?: continue
            if (matched.size > maxBytes) continue
            val bytes = readMatchedSiblingBytes(appContext, matched.path, isDirectFiles, maxBytes)
            if (bytes != null && bytes.isNotEmpty()) {
                return@withContext SidecarFile(fileName = matched.name, matchedSuffix = suffix, bytes = bytes)
            }
        }
        null
    }

    private fun loadDirectSiblingSidecar(
        context: Context?,
        target: String,
        suffixes: List<String>,
        maxBytes: Long,
        enforceExternalFilePolicy: Boolean,
    ): SidecarFile? {
        val filePath = extractDirectFilePath(target)
        val pkg = context?.packageName.orEmpty()
        val prefixes = context?.let { ExternalUriSecurityPolicy.collectPrivateDirPrefixes(it) }.orEmpty()
        val file = if (enforceExternalFilePolicy) {
            ExternalUriSecurityPolicy.validateLocalFilePath(filePath, pkg, prefixes) ?: return null
        } else {
            File(filePath)
        }
        val parent = file.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return null
        val stem = file.name.substringBeforeLast('.', missingDelimiterValue = file.name)
        if (stem.isBlank()) return null
        for (rawSuffix in suffixes) {
            val suffix = rawSuffix.trim().trimStart('.')
            if (suffix.isEmpty()) continue
            val cand = File(parent, "$stem.$suffix")
            val safeCand = if (enforceExternalFilePolicy) {
                ExternalUriSecurityPolicy.validateSiblingFile(cand, parent, pkg, prefixes) ?: continue
            } else {
                cand
            }
            if (safeCand.isFile && safeCand.canRead() && safeCand.length() in 1L..maxBytes) {
                val bytes = runCatching { safeCand.readBytes() }.getOrNull()
                if (bytes != null && bytes.isNotEmpty() && bytes.size.toLong() <= maxBytes) {
                    return SidecarFile(fileName = cand.name, matchedSuffix = suffix, bytes = bytes)
                }
            }
        }
        return null
    }

    private suspend fun readMatchedSiblingBytes(
        appContext: Context,
        path: String,
        isDirectFiles: Boolean,
        maxBytes: Long,
    ): ByteArray? = runSuspendCatching {
        if (isDirectFiles) {
            val file = File(path)
            if (!file.isFile || !file.canRead()) return@runSuspendCatching null
            file.inputStream().use { input -> readBoundedStream(input, maxBytes) }
        } else {
            appContext.contentResolver.openInputStream(path.toUri())?.use { input ->
                readBoundedStream(input, maxBytes)
            }
        }
    }.getOrNull()

    private suspend fun readBoundedStream(input: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun isDirectFileUri(raw: String): Boolean =
        raw.startsWith("file://", ignoreCase = true) || raw.startsWith("/")

    private fun extractDirectFilePath(raw: String): String =
        if (raw.startsWith("file://", ignoreCase = true)) {
            runCatching { URI(raw).path }.getOrNull()
                ?: raw.toUri().path
                ?: raw.removePrefix("file://")
        } else {
            raw
        }

    internal fun listDirectSiblingEntries(contentUri: String): List<MediaEntry> {
        val filePath = extractDirectFilePath(contentUri)
        val parent = File(filePath).parentFile ?: return emptyList()
        val children = parent.listFiles() ?: return emptyList()
        return children.asSequence()
            .filter { it.isFile && it.canRead() }
            .map {
                MediaEntry(
                    name = it.name,
                    path = it.absolutePath,
                    isDirectory = false,
                    size = it.length(),
                    lastModified = it.lastModified(),
                )
            }
            .toList()
    }

    internal fun listSafSiblingEntries(context: Context, contentUri: String): List<MediaEntry> {
        val uri = runCatching { contentUri.toUri() }.getOrNull() ?: return emptyList()
        val doc = DocumentFile.fromSingleUri(context, uri)
        val directParent = doc?.parentFile
        if (directParent != null) {
            return directParent.listFiles().mapNotNull { file ->
                val name = file.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!file.isFile) return@mapNotNull null
                MediaEntry(name = name, path = file.uri.toString(), isDirectory = false, size = file.length())
            }
        }
        // SingleDocumentFile.getParentFile() 恒返回 null；若为 SAF Tree 文档 URI，则按 parentDocId 直接查询同目录兄弟文件。
        val parentDocId = resolveSafParentDocumentId(uri) ?: return emptyList()
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(uri, parentDocId)
        }.getOrNull() ?: return emptyList()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val results = mutableListOf<MediaEntry>()
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    if (idIdx < 0 || nameIdx < 0) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val childId = cursor.getString(idIdx)?.takeIf { it.isNotBlank() } ?: continue
                    val name = cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: continue
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(uri, childId)
                    results += MediaEntry(name = name, path = childUri.toString(), isDirectory = false, size = size)
                }
            }
        }
        return results
    }

    private fun resolveSafParentDocumentId(uri: Uri): String? {
        if (!DocumentsContract.isTreeUri(uri)) return null
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        if (docId == treeDocId) return null
        val lastSlash = docId.lastIndexOf('/')
        if (lastSlash > 0) {
            return docId.substring(0, lastSlash)
        }
        val colonIdx = docId.indexOf(':')
        if (colonIdx >= 0 && colonIdx + 1 < docId.length) {
            return docId.substring(0, colonIdx + 1)
        }
        return treeDocId
    }

    private fun directFileCandidate(entry: MediaEntry, allEntries: List<MediaEntry>): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, entry.name)
        return SiblingSubtitleCandidate(
            displayName = entry.name,
            byteSourceFactory = { LocalFileByteSource(File(entry.path)) },
            companionByteSourceFactory = companion?.let { c -> { LocalFileByteSource(File(c.path)) } },
        ) { dest ->
            val maxBytes = maxExternalSubtitleBytesFor(entry.name)
            runSuspendCatching {
                File(entry.path).inputStream().use { input ->
                    dest.outputStream().use { output -> input.copyExternalSubtitleTo(output, maxBytes) }
                }
                true
            }.getOrDefault(false)
        }
    }

    private fun safCandidate(context: Context, entry: MediaEntry, allEntries: List<MediaEntry>): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, entry.name)
        fun safSource(uriStr: String, size: Long): () -> MediaByteSource = {
            val pfd = checkNotNull(context.contentResolver.openFileDescriptor(uriStr.toUri(), "r")) {
                context.localizedStringOrFallback(
                    R.string.player_err_saf_open_subtitle,
                    "Unable to open SAF subtitle file",
                )
            }
            SafParcelFdByteSource(pfd, if (size > 0L) size else pfd.statSize)
        }
        return SiblingSubtitleCandidate(
            displayName = entry.name,
            byteSourceFactory = safSource(entry.path, entry.size),
            companionByteSourceFactory = companion?.let { safSource(it.path, it.size) },
        ) { dest ->
            val maxBytes = maxExternalSubtitleBytesFor(entry.name)
            runSuspendCatching {
                context.contentResolver.openInputStream(entry.path.toUri())?.use { input ->
                    dest.outputStream().use { output -> input.copyExternalSubtitleTo(output, maxBytes) }
                } != null
            }.getOrDefault(false)
        }
    }
}
