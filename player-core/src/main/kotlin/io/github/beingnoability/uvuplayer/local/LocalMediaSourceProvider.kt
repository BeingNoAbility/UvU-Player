package io.github.beingnoability.uvuplayer.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.documentfile.provider.DocumentFile
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.SafParcelFdByteSource
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingFileNameResolver
import io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleMatcher
import io.github.beingnoability.uvuplayer.core.media.StreamingPrefixHasher
import io.github.beingnoability.uvuplayer.core.media.copyExternalSubtitleTo
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.media.maxExternalSubtitleBytesFor
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import android.os.Build
import io.github.beingnoability.uvuplayer.ui.local.DirectLocalPathDialog
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.local.isStorageReadPermissionDeclared
import io.github.beingnoability.uvuplayer.ui.local.LocalBrowserScreen
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchDocumentTree
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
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
            val filePath = runCatching { URI(rawUriOrPath).path }.getOrNull()
                ?: Uri.parse(rawUriOrPath)?.path
                ?: rawUriOrPath.removePrefix("file://")
            return@withContext streamFile(File(filePath), offset, maxBytes, onChunk)
        }
        val resolver = context?.contentResolver ?: return@withContext null
        val uri = runCatching { Uri.parse(rawUriOrPath) }.getOrNull() ?: return@withContext null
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
                    } else null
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
        java.io.RandomAccessFile(file, "r").use { raf ->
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
            val parsed = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return@withContext emptyList()
            if (io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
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
            val parsed = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return@withContext emptyList()
            if (io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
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
            val canonicalTarget = if (target.startsWith("file://", ignoreCase = true)) {
                runCatching { URI(target).path }.getOrNull() ?: Uri.parse(target).path ?: target.removePrefix("file://")
            } else {
                target
            }
            val normalizedTarget = runCatching { File(canonicalTarget).canonicalPath }.getOrDefault(canonicalTarget)
            return@withContext Triple(entries, true, normalizedTarget)
        }
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { Uri.parse(target) }.getOrNull() ?: return@withContext null
            if (io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, parsed)) {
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
        val filePath = if (contentUri.startsWith("file://", ignoreCase = true)) {
            runCatching { URI(contentUri).path }.getOrNull()
                ?: Uri.parse(contentUri).path
                ?: contentUri.removePrefix("file://")
        } else {
            contentUri
        }
        val pkg = context?.packageName.orEmpty()
        val prefixes = context?.let {
            io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.collectPrivateDirPrefixes(it)
        }.orEmpty()
        val canonicalVideo = io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
            .validateLocalFilePath(filePath, pkg, prefixes) ?: return emptyList()
        val canonicalParent = canonicalVideo.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() }
            ?: return emptyList()
        val children = canonicalParent.listFiles() ?: return emptyList()
        return children.asSequence()
            .mapNotNull { cand ->
                val safe = io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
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
            val filePath = if (target.startsWith("file://", ignoreCase = true)) {
                runCatching { URI(target).path }.getOrNull()
                    ?: Uri.parse(target).path
                    ?: target.removePrefix("file://")
            } else {
                target
            }
            val pkg = context?.packageName.orEmpty()
            val prefixes = context?.let {
                io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.collectPrivateDirPrefixes(it)
            }.orEmpty()
            val file = if (enforceExternalFilePolicy) {
                io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
                    .validateLocalFilePath(filePath, pkg, prefixes) ?: return@withContext null
            } else {
                File(filePath)
            }
            val parent = file.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return@withContext null
            val stem = file.name.substringBeforeLast('.', missingDelimiterValue = file.name)
            if (stem.isBlank()) return@withContext null
            for (rawSuffix in suffixes) {
                val suffix = rawSuffix.trim().trimStart('.')
                if (suffix.isEmpty()) continue
                val cand = File(parent, "$stem.$suffix")
                val safeCand = if (enforceExternalFilePolicy) {
                    io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
                        .validateSiblingFile(cand, parent, pkg, prefixes) ?: continue
                } else {
                    cand
                }
                if (safeCand.isFile && safeCand.canRead() && safeCand.length() in 1L..maxBytes) {
                    val bytes = runCatching { safeCand.readBytes() }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty() && bytes.size.toLong() <= maxBytes) {
                        return@withContext SidecarFile(fileName = cand.name, matchedSuffix = suffix, bytes = bytes)
                    }
                }
            }
            return@withContext null
        }
        val appContext = context ?: return@withContext null
        if (enforceExternalFilePolicy) {
            val parsed = runCatching { Uri.parse(target) }.getOrNull() ?: return@withContext null
            if (io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.isSelfOwnedContentUri(appContext, parsed)) {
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
            val bytes = if (isDirectFiles) {
                runCatching {
                    val file = File(matched.path)
                    if (!file.isFile || !file.canRead()) return@runCatching null
                    file.inputStream().use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return@use null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }.getOrNull()
            } else {
                runCatching {
                    appContext.contentResolver.openInputStream(Uri.parse(matched.path))?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) return@use null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }.getOrNull()
            }
            if (bytes != null && bytes.isNotEmpty()) {
                return@withContext SidecarFile(fileName = matched.name, matchedSuffix = suffix, bytes = bytes)
            }
        }
        null
    }

    internal fun isDirectFileUri(raw: String): Boolean =
        raw.startsWith("file://", ignoreCase = true) || raw.startsWith("/")

    internal fun listDirectSiblingEntries(contentUri: String): List<MediaEntry> {
        val filePath = if (contentUri.startsWith("file://", ignoreCase = true)) {
            runCatching { URI(contentUri).path }.getOrNull()
                ?: Uri.parse(contentUri).path
                ?: contentUri.removePrefix("file://")
        } else {
            contentUri
        }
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
        val uri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return emptyList()
        val doc = DocumentFile.fromSingleUri(context, uri)
        val directParent = doc?.parentFile
        if (directParent != null) {
            return directParent.listFiles()
                .filter { it.isFile && !it.name.isNullOrBlank() }
                .map { MediaEntry(name = it.name!!, path = it.uri.toString(), isDirectory = false, size = it.length()) }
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
            val pfd = checkNotNull(context.contentResolver.openFileDescriptor(Uri.parse(uriStr), "r")) {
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
                context.contentResolver.openInputStream(Uri.parse(entry.path))?.use { input ->
                    dest.outputStream().use { output -> input.copyExternalSubtitleTo(output, maxBytes) }
                } != null
            }.getOrDefault(false)
        }
    }
}

class LocalMediaSourceProvider(
    private val repositoryProvider: (Context) -> LocalDirectoryRepository = LocalDirectoryRepositoryProvider::get,
) : MediaSourceProvider {

    override val providerId: String = "LOCAL"
    override val displayName: String = "Local"
    override val defaultSourceKind: MediaSourceKind = MediaSourceKind.LOCAL
    override val supportedProviderIds: Set<String> = setOf("LOCAL", "CONTENT_URI")
    override val addChoices: List<AddSourceChoice> = listOf(
        AddSourceChoice(CHOICE_ADD_SAF, "Local Folder (System File Picker)"),
        AddSourceChoice(CHOICE_ADD_DIRECT, "Local / USB Folder Path (No System File Picker)"),
    )

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.player_source_local, displayName)

    override fun resolveAddChoices(context: Context): List<AddSourceChoice> = buildList {
        add(
            AddSourceChoice(
                CHOICE_ADD_SAF,
                context.localizedStringOrFallback(
                    R.string.player_source_local_choice_saf,
                    "Local Folder (System File Picker)",
                ),
            ),
        )
        val allowDirectEntry = Build.VERSION.SDK_INT < 33 ||
            isStorageReadPermissionDeclared(context) ||
            !hasOpenDocumentTreeHandler(context)
        if (allowDirectEntry) {
            add(
                AddSourceChoice(
                    CHOICE_ADD_DIRECT,
                    context.localizedStringOrFallback(
                        R.string.player_source_local_choice_direct,
                        "Local / USB Folder Path (No System File Picker)",
                    ),
                ),
            )
        }
    }

    override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean =
        mediaKey?.startsWith("local:") == true || contentUri != null

    override fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: MediaKeys.local(target.contentUri ?: target.recordUrl.ifBlank { target.url })

    override fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String): String? = null

    override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        if (!target.contentUri.isNullOrBlank()) ExtensionSourceKind.CONTENT_URI else ExtensionSourceKind.LOCAL

    override fun resolveLogicalPath(target: PreparedPlaybackTarget): String {
        val rawContentUri = target.contentUri?.takeIf { it.isNotBlank() }
        if (rawContentUri != null && rawContentUri.startsWith("content://", ignoreCase = true)) {
            val docSegment = rawContentUri.substringAfter("/document/", missingDelimiterValue = "")
                .ifEmpty { rawContentUri.substringAfter("/tree/", missingDelimiterValue = "") }
                .substringBefore('?')
                .substringBefore('#')
            if (docSegment.isNotEmpty()) {
                val decoded = decodeUrlComponentPreservingPlus(docSegment)
                val withoutVolume = if (':' in decoded) decoded.substringAfter(':') else decoded
                return withoutVolume.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
            }
        }
        val rawPath = target.recordUrl.ifBlank { target.url }
        val normalized = when {
            rawPath.startsWith("file://", ignoreCase = true) -> {
                val uriRawPath = runCatching { URI(rawPath).rawPath }.getOrNull() ?: rawPath.removePrefix("file://")
                decodeUrlComponentPreservingPlus(uriRawPath)
            }
            rawPath.startsWith("/") -> rawPath
            else -> return ""
        }
        return normalized
            .replace('\\', '/')
            .removePrefix("/storage/emulated/0/")
            .removePrefix("/sdcard/")
            .replace(Regex("/+"), "/")
            .trim('/')
    }

    override suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val canonicalUrl = request.url.ifBlank { request.contentUri.orEmpty() }
        check(canonicalUrl.isNotBlank()) {
            context.localizedStringOrFallback(
                R.string.player_err_local_invalid_url,
                "Invalid local playback URL",
            )
        }
        val resolvedProviderId = if (request.providerId == "CONTENT_URI") "CONTENT_URI" else providerId
        return PreparedPlaybackTarget(
            url = request.contentUri ?: canonicalUrl,
            recordUrl = canonicalUrl,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = resolvedProviderId,
            sourceKind = MediaSourceKind.LOCAL,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
        )
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val playUrl = request.contentUri ?: request.url
        val resolvedProviderId = if (request.providerId == "CONTENT_URI") "CONTENT_URI" else providerId
        return PreparedPlaybackTarget(
            url = playUrl,
            recordUrl = request.url,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = resolvedProviderId,
            sourceKind = MediaSourceKind.LOCAL,
            fileSizeBytes = request.fileSizeBytes,
        )
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = LocalMediaSourceSupport.streamMediaWindow(
        context = context,
        rawUriOrPath = media.contentUri ?: media.url,
        hintSize = media.fileSizeBytes,
        offset = offset,
        maxBytes = maxBytes,
        onChunk = onChunk,
    )

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? {
        val target = resolveLocalTarget(media.mediaKey, media.contentUri)
            ?: media.url.takeIf { it.isNotBlank() }
            ?: return null
        return LocalMediaSourceSupport.loadSiblingSidecar(
            context = context,
            target = target,
            videoTitle = media.title,
            suffixes = suffixes,
            maxBytes = maxBytes,
            enforceExternalFilePolicy = false,
        )
    }

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val target = resolveLocalTarget(mediaKey, contentUri) ?: return emptyList()
        return LocalMediaSourceSupport.listSiblingSubtitles(context, target, videoTitle, preference)
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val target = resolveLocalTarget(mediaKey, contentUri) ?: return emptyList()
        return LocalMediaSourceSupport.listAllSiblingSubtitles(context, target)
    }

    override suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = withContext(Dispatchers.IO) {
        val target = resolveLocalTarget(media.mediaKey, media.contentUri)
            ?: media.url.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val isDirect = LocalMediaSourceSupport.isDirectFileUri(target)
        val rawEntries = if (isDirect) {
            LocalMediaSourceSupport.listDirectSiblingEntries(target)
        } else {
            // 单文件不可枚举的 SAF content:// 自动返回空列表并安全返回 null
            LocalMediaSourceSupport.listSafSiblingEntries(context.applicationContext, target)
        }.filter { !it.isDirectory && isVideoFile(it.name) }
        if (rawEntries.size <= 1) return@withContext null

        val settingsRepo = SettingsRepositoryProvider.get(context.applicationContext)
        settingsRepo.awaitLoaded()
        val sorted = WebDavFileSorter.sortInBackground(rawEntries, settingsRepo.state.value.browser.sortPreset)
        val currentIdx = sorted.indexOfFirst { entry ->
            if (isDirect) {
                val targetPath = if (target.startsWith("file://", ignoreCase = true)) {
                    runCatching { URI(target).path }.getOrNull() ?: Uri.parse(target).path ?: target.removePrefix("file://")
                } else {
                    target
                }
                entry.path == targetPath
            } else {
                entry.path == target
            }
        }.let { idx ->
            if (idx >= 0) idx else sorted.indexOfFirst { it.name == media.title }
        }
        if (currentIdx !in sorted.indices) return@withContext null
        val items = sorted.map { entry ->
            PlayableMedia(
                url = entry.path,
                title = entry.name,
                sourceKind = MediaSourceKind.LOCAL,
                providerId = if (isDirect) providerId else "CONTENT_URI",
                contentUri = if (isDirect) null else entry.path,
                mediaKey = MediaKeys.local(entry.path),
                fileSizeBytes = entry.size.takeIf { it > 0L },
            )
        }
        PlaybackQueue(items = items, currentIndex = currentIdx)
    }

    private fun resolveLocalTarget(mediaKey: String?, contentUri: String?): String? {
        if (!contentUri.isNullOrBlank()) return contentUri
        if (mediaKey != null && mediaKey.startsWith("local:")) {
            return mediaKey.removePrefix("local:").takeIf { it.isNotBlank() }
        }
        return null
    }

    override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> {
        val repo = repositoryProvider(context.applicationContext)
        return repo.loadAll().map { dir ->
            MediaSourceEntryItem(
                providerId = providerId,
                id = dir.uri,
                name = dir.name,
                subtitle = dir.uri,
                isDirectory = true,
            )
        }
    }

    override suspend fun removeItem(context: Context, itemId: String) {
        repositoryProvider(context.applicationContext).remove(itemId)
    }

    @Composable
    override fun AddChoiceFlow(
        choiceId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val uiContext = LocalContext.current
        val context = uiContext.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val scope = rememberCoroutineScope()
        val directReasonText = stringResource(R.string.player_source_local_direct_reason)
        val noDocumentsUiText = stringResource(R.string.player_source_local_no_documents_ui)
        var directPathReason by remember(choiceId) {
            mutableStateOf(
                if (choiceId == CHOICE_ADD_DIRECT) {
                    directReasonText
                } else {
                    null
                },
            )
        }
        var safLaunched by remember(choiceId) { mutableStateOf(false) }

        fun addUri(uri: String) {
            scope.launch {
                runSuspendCatching { repo.add(uri) }.fold(
                    onSuccess = {
                        onItemsUpdated()
                        onDismiss()
                    },
                    onFailure = {
                        onError(
                            uiContext.localizedStringOrFallback(
                                R.string.player_err_local_add_failed,
                                "Failed to add local folder",
                            ),
                        )
                        onDismiss()
                    },
                )
            }
        }

        val pickLocalTreeLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { treeUri: Uri? ->
            if (treeUri != null) {
                addUri(treeUri.toString())
            } else if (directPathReason == null) {
                onDismiss()
            }
        }

        if (choiceId == CHOICE_ADD_SAF && !safLaunched && directPathReason == null) {
            LaunchedEffect(choiceId) {
                safLaunched = true
                safeLaunchDocumentTree(
                    launcher = pickLocalTreeLauncher,
                    onUnavailable = {
                        directPathReason = noDocumentsUiText
                    },
                )
            }
        }

        directPathReason?.let { reason ->
            DirectLocalPathDialog(
                reasonMessage = reason,
                onConfirmPath = { path ->
                    directPathReason = null
                    addUri(path)
                },
                onDismiss = {
                    directPathReason = null
                    onDismiss()
                },
                onSwitchToSaf = {
                    directPathReason = null
                    safeLaunchDocumentTree(
                        launcher = pickLocalTreeLauncher,
                        onUnavailable = {
                            directPathReason = noDocumentsUiText
                        },
                    )
                },
            )
        }
    }

    @Composable
    override fun BrowserContent(
        itemId: String,
        initialPath: String?,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val playbackRepo = remember(context) { PlaybackRecordRepositoryImpl.get(context) }
        LocalBrowserScreen(
            onPlay = onPlay,
            repository = repo,
            playbackRepository = playbackRepo,
            initialUri = itemId,
            initialPath = initialPath,
            onExit = onExit,
        )
    }

    companion object {
        const val CHOICE_ADD_SAF = "add_local_saf"
        const val CHOICE_ADD_DIRECT = "add_local_direct"
    }
}
