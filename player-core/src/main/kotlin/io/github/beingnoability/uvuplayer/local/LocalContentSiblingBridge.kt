package io.github.beingnoability.uvuplayer.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.ui.local.hasStorageReadPermission
import java.io.File
import java.io.InputStream

/**
 * 应用中立、100% Google Play 合规的本地 `content://` 同目录桥接器：
 * - 零 `MANAGE_EXTERNAL_STORAGE`、零第三方文件管理器包名/Authority 硬编；
 * - 仅依 Android 平台标准（MediaStore `RELATIVE_PATH`/`DATA`、AOSP `externalstorage.documents` 单文档、
 *   以及通用存储卷路径尾段）推导候选本地路径；
 * - **三因子防混淆代理人强制核验**：① `ExternalUriSecurityPolicy` 私有目录黑名单；② `DISPLAY_NAME` 与 `SIZE` 一致；
 *   ③ **`contentResolver.openInputStream(uri)` 与目标文档/文件首 4 KiB 字节逐字节指纹一致**（`< 1ms`），
 *   物理证明调用方本就拥有该视频的可读权限，彻底封堵零权限恶意 App 伪报 `SIZE` 借 UvU 持久化 SAF Tree 窃读同目录私密文件；
 * - 优先桥接至 UvU 已持久化授权的 SAF Tree（`LocalDirectoryRepository`，Android 11–16 & Google Play 版完全可用），
 *   未命中时在具备直读权限的旧版 Android / TV 兜底安全父目录扫描。
 */
internal object LocalContentSiblingBridge {

    internal const val FINGERPRINT_BYTES = 4096
    internal const val MAX_MEDIASTORE_FINGERPRINT_CANDIDATES = 5
    internal const val MAX_MEDIASTORE_SIBLING_VIDEOS = 500
    private const val MAX_GENERIC_ALIAS_CANDIDATES = 3

    // AUDIT: 仅做只读前缀匹配解析外部 FileProvider URI 路径，绝不硬编码写入 /sdcard
    @android.annotation.SuppressLint("SdCardPath")
    private const val SDCARD_PREFIX = "/sdcard/"

    internal fun stripPrimaryStoragePrefix(normalized: String): String =
        normalized
            .removePrefix("/storage/emulated/0/")
            .removePrefix(SDCARD_PREFIX)

    internal data class CandidateVolumePath(
        val volumeId: String, // "primary" 或外置卷 UUID
        val relativePath: String, // 无首尾斜杠，例如 "Movies/Anime/ep01.mkv"
        val absolutePath: String, // 例如 "/storage/emulated/0/Movies/Anime/ep01.mkv"
    )

    internal sealed interface BridgedSiblingResult {
        data class SafTree(
            val entries: List<MediaEntry>,
            val matchedVideoDocumentUri: String,
        ) : BridgedSiblingResult

        data class DirectFiles(
            val entries: List<MediaEntry>,
            val canonicalVideoPath: String,
        ) : BridgedSiblingResult

        data class MediaStoreVideos(
            val entries: List<MediaEntry>,
            val matchedVideoContentUri: String,
        ) : BridgedSiblingResult
    }

    internal data class MediaStoreVideoCandidate(
        val rowId: Long,
        val contentUri: String,
        val displayName: String,
        val size: Long,
        val volumeName: String?,
        val relativePath: String?,
        val bucketId: String?,
    )

    /**
     * 对非 `/tree/` 的本地 `content://` URI 执行三因子防混淆代理人核验并枚举同目录文件。
     */
    suspend fun resolveVerifiedSiblings(
        context: Context,
        rawContentUri: String,
        repositoryProvider: (Context) -> LocalDirectoryRepository = LocalDirectoryRepositoryProvider::get,
        storagePermissionChecker: (Context) -> Boolean = ::hasStorageReadPermission,
    ): BridgedSiblingResult? {
        val uri = runCatching { rawContentUri.toUri() }.getOrNull() ?: return null
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        if (ExternalUriSecurityPolicy.isSelfOwnedContentUri(context, uri)) return null

        val (displayName, expectedSize) = queryDisplayNameAndSize(context, uri)
        if (displayName.isBlank() || expectedSize <= 0L) return null

        // 提前读取一次调用方授权 URI 的首 4 KiB 字节指纹（位于 candidates 之前，保障不透明 ID URI 可降级至 MediaStore 被动发现）
        val callerFingerprint = readFirstBytes(
            openStream = { context.contentResolver.openInputStream(uri) },
            maxBytes = FINGERPRINT_BYTES,
        ) ?: return null

        val candidates = collectCandidateVolumePaths(context, uri, displayName)
        val pkg = context.packageName
        val privatePrefixes = ExternalUriSecurityPolicy.collectPrivateDirPrefixes(context)

        if (candidates.isNotEmpty()) {
            // 1. 优先桥接至 UvU 已持久化授权的 SAF Tree（Android 11–16 & Play 纯净版均可用）
            val persistedDirs = runSuspendCatching { repositoryProvider(context.applicationContext).loadAll() }
                .getOrDefault(emptyList())
            for (cand in candidates) {
                if (ExternalUriSecurityPolicy.isForbiddenPrivatePath(cand.absolutePath, pkg, privatePrefixes)) continue
                val safBridged = tryBridgeViaPersistedSafTree(
                    context = context,
                    candidate = cand,
                    persistedDirs = persistedDirs,
                    expectedName = displayName,
                    expectedSize = expectedSize,
                    callerFingerprint = callerFingerprint,
                )
                if (safBridged != null) return safBridged
            }

            // 2. 兜底：旧版 Android / TV 已获本地直读权限时走三因子核验 + 安全父目录扫描
            for (cand in candidates) {
                val directBridged = tryBridgeViaDirectFile(
                    candidate = cand,
                    packageName = pkg,
                    privatePrefixes = privatePrefixes,
                    expectedName = displayName,
                    expectedSize = expectedSize,
                    callerFingerprint = callerFingerprint,
                )
                if (directBridged != null) return directBridged
            }
        }

        // 3. 被动 MediaStore.Video.Media 同目录发现（仅在已有存储读权限时静默生效，零主动弹权，Play 变体自动跳过）
        return tryBridgeViaMediaStoreVideos(
            context = context,
            packageName = pkg,
            privatePrefixes = privatePrefixes,
            expectedName = displayName,
            expectedSize = expectedSize,
            callerFingerprint = callerFingerprint,
            storagePermissionChecker = storagePermissionChecker,
        )
    }

    /** 纯 JVM 可测试：执行三因子核验（安全路径 + 名称与体积一致 + 首 4 KiB 字节逐字节一致）。 */
    internal fun verifyDirectFileThreeFactor(
        rawPath: String,
        packageName: String,
        privateDirPrefixes: List<String>,
        expectedName: String,
        expectedSize: Long,
        callerFingerprint: ByteArray,
    ): File? {
        if (expectedName.isBlank() || expectedSize <= 0L || callerFingerprint.isEmpty()) return null
        val canonical = ExternalUriSecurityPolicy.validateLocalFilePath(rawPath, packageName, privateDirPrefixes)
            ?: return null
        if (!canonical.canRead()) return null
        if (!canonical.name.equals(expectedName, ignoreCase = true)) return null
        if (canonical.length() != expectedSize) return null
        val targetFingerprint = readFirstBytes(
            openStream = { canonical.inputStream() },
            maxBytes = FINGERPRINT_BYTES,
        ) ?: return null
        if (!targetFingerprint.contentEquals(callerFingerprint)) return null
        return canonical
    }

    /** 纯 JVM 可测试：从通用 URI 路径段推导候选存储卷路径（零第三方包名/Authority 硬编）。 */
    internal fun extractCandidatesFromGenericUriPath(
        authority: String?,
        rawUriPath: String?,
        displayName: String,
        primaryRoot: String = "/storage/emulated/0",
    ): List<CandidateVolumePath> {
        if (rawUriPath.isNullOrBlank()) return emptyList()
        val decoded = decodeUrlComponentPreservingPlus(rawUriPath).replace('\\', '/')
        if ('\u0000' in decoded || hasTraversalSegment(decoded)) return emptyList()

        val results = LinkedHashSet<CandidateVolumePath>()
        val cleanPrimaryRoot = primaryRoot.trimEnd('/')

        // 1. AOSP externalstorage.documents 单文档 URI（例如 /document/primary:Movies/ep01.mkv 或 /document/XXXX-XXXX:Movies/ep01.mkv）
        if (authority.equals("com.android.externalstorage.documents", ignoreCase = true)) {
            val docId = decoded.substringAfter("/document/", missingDelimiterValue = "")
            parseExternalStorageDocId(docId, cleanPrimaryRoot)?.let { results += it }
        }

        // 2. 路径中显式包含标准 Android 存储卷前缀（/storage/emulated/0/...、/emulated/0/...、/sdcard/...、/storage/<UUID>/...）
        val lower = decoded.lowercase()
        val emulatedIdx = lower.indexOf("/storage/emulated/0/")
        if (emulatedIdx >= 0) {
            val rel = decoded.substring(emulatedIdx + "/storage/emulated/0/".length).trim('/')
            buildSafeCandidate("primary", rel, "$cleanPrimaryRoot/$rel")?.let { results += it }
        }
        val shortEmulatedIdx = lower.indexOf("/emulated/0/")
        if (shortEmulatedIdx >= 0) {
            val rel = decoded.substring(shortEmulatedIdx + "/emulated/0/".length).trim('/')
            buildSafeCandidate("primary", rel, "$cleanPrimaryRoot/$rel")?.let { results += it }
        }
        val sdcardIdx = lower.indexOf(SDCARD_PREFIX)
        if (sdcardIdx >= 0) {
            val rel = decoded.substring(sdcardIdx + SDCARD_PREFIX.length).trim('/')
            buildSafeCandidate("primary", rel, "$cleanPrimaryRoot/$rel")?.let { results += it }
        }
        val storageMatch = EXTERNAL_VOLUME_PATH_REGEX.find(decoded)
        if (storageMatch != null) {
            val volId = storageMatch.groupValues[1]
            val rel = storageMatch.groupValues[2].trim('/')
            if (!volId.equals("emulated", ignoreCase = true) && !volId.equals("self", ignoreCase = true)) {
                buildSafeCandidate(volId, rel, "/storage/$volId/$rel")?.let { results += it }
            }
        }

        // 3. 通用 FileProvider 路径尾段（剥离首 1..2 段别名并保底 0 段直映，最多添加 3 个通用别名候选）
        val segments = decoded.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size >= 2 && segments.last().equals(displayName, ignoreCase = true)) {
            var genericAdded = 0
            for (dropCount in intArrayOf(1, 2, 0)) {
                if (genericAdded >= MAX_GENERIC_ALIAS_CANDIDATES) break
                if (segments.size <= dropCount) continue
                val withoutAlias = segments.drop(dropCount).joinToString("/")
                val cand = buildSafeCandidate("primary", withoutAlias, "$cleanPrimaryRoot/$withoutAlias")
                if (cand != null && results.add(cand)) {
                    genericAdded++
                }
            }
        }
        return results.toList()
    }

    /** 纯 JVM 可测试：校验 MediaStore `RELATIVE_PATH` 位于非根、非私有、无路径穿越的常规共享媒体目录（放行 `Download/`、`Movies/`）。 */
    internal fun isSafeMediaStoreRelativeDir(
        rawRelativeDir: String?,
        packageName: String = "",
        privateDirPrefixes: List<String> = emptyList(),
        primaryRoot: String = "/storage/emulated/0",
        volumeName: String? = null,
    ): Boolean {
        if (rawRelativeDir.isNullOrBlank()) return false
        if ('\u0000' in rawRelativeDir || '\\' in rawRelativeDir) return false
        val normalized = rawRelativeDir.trim().trim('/')
        if (normalized.isEmpty() || hasTraversalSegment(normalized)) return false
        val lower = normalized.lowercase()
        if (lower == "android/data" || lower.startsWith("android/data/")) return false
        if (lower == "android/obb" || lower.startsWith("android/obb/")) return false
        if (lower == "android/media" || lower.startsWith("android/media/")) return false
        val cleanRoot = primaryRoot.trimEnd('/')
        val absDir = if (
            volumeName.isNullOrBlank() ||
            volumeName.equals("external_primary", ignoreCase = true) ||
            volumeName.equals("primary", ignoreCase = true)
        ) {
            "$cleanRoot/$normalized"
        } else {
            if (hasTraversalSegment(volumeName) || '/' in volumeName || '\\' in volumeName) return false
            "/storage/$volumeName/$normalized"
        }
        return !ExternalUriSecurityPolicy.isForbiddenPrivatePath(absDir, packageName, privateDirPrefixes)
    }

    /** 纯 JVM 可测试：在 Android 8/9（API < Q）由 `_data` 绝对路径推导 `(volumeName, parentRelativeDir)`；根目录、穿越或存储卷外返 `null to null`。 */
    internal fun deriveRelativeDirFromLegacyPath(
        dataPath: String?,
        primaryRoot: String = "/storage/emulated/0",
    ): Pair<String?, String?> {
        if (dataPath.isNullOrBlank()) return null to null
        if ('\u0000' in dataPath || '\\' in dataPath || hasTraversalSegment(dataPath)) return null to null
        val normalized = dataPath.trim()
        val cleanPrimaryRoot = primaryRoot.trimEnd('/')
        val (vol, relFile) = when {
            normalized.startsWith("$cleanPrimaryRoot/") ->
                "external_primary" to normalized.removePrefix("$cleanPrimaryRoot/").trim('/')
            else -> {
                val match = EXTERNAL_VOLUME_PATH_REGEX.find(normalized) ?: return null to null
                if (match.range.first != 0) return null to null
                val volId = match.groupValues[1]
                if (volId.equals("emulated", ignoreCase = true) || volId.equals("self", ignoreCase = true)) {
                    return null to null
                }
                volId to match.groupValues[2].trim('/')
            }
        }
        val slashIdx = relFile.lastIndexOf('/')
        if (slashIdx <= 0) return null to null
        val parentDir = relFile.substring(0, slashIdx).trim('/')
        if (parentDir.isEmpty() || hasTraversalSegment(parentDir)) return null to null
        return vol to "$parentDir/"
    }

    /** 纯 JVM 可测试：在至多 5 个 MediaStore 候选中校验名称、体积、目录安全与 4 KiB 字节指纹。 */
    internal fun findVerifiedMediaStoreCandidate(
        candidates: Sequence<MediaStoreVideoCandidate>,
        expectedName: String,
        expectedSize: Long,
        callerFingerprint: ByteArray,
        packageName: String = "",
        privatePrefixes: List<String> = emptyList(),
        primaryRoot: String = "/storage/emulated/0",
        openCandidateStream: (MediaStoreVideoCandidate) -> InputStream?,
    ): MediaStoreVideoCandidate? {
        if (expectedName.isBlank() || expectedSize <= 0L || callerFingerprint.isEmpty()) return null
        var inspected = 0
        for (cand in candidates) {
            if (inspected >= MAX_MEDIASTORE_FINGERPRINT_CANDIDATES) break
            inspected++
            if (!cand.displayName.equals(expectedName, ignoreCase = true)) continue
            if (cand.size != expectedSize) continue
            if (!isSafeMediaStoreRelativeDir(
                    rawRelativeDir = cand.relativePath,
                    packageName = packageName,
                    privateDirPrefixes = privatePrefixes,
                    primaryRoot = primaryRoot,
                    volumeName = cand.volumeName,
                )
            ) {
                continue
            }
            val targetFingerprint = readFirstBytes(
                openStream = { openCandidateStream(cand) },
                maxBytes = FINGERPRINT_BYTES,
            ) ?: continue
            if (targetFingerprint.contentEquals(callerFingerprint)) return cand
        }
        return null
    }

    /** 纯 JVM 可测试：判断候选 `(volumeId, relativePath)` 是否落在某个已授权 SAF Tree 内，并返回对应 `documentId` 与 `parentDocumentId`。 */
    internal fun matchCandidateInsideSafTree(
        treeDocId: String,
        candidate: CandidateVolumePath,
    ): Pair<String, String>? {
        val colonIdx = treeDocId.indexOf(':')
        if (colonIdx <= 0) return null
        val treeVol = treeDocId.substring(0, colonIdx)
        if (!treeVol.equals(candidate.volumeId, ignoreCase = true)) return null
        val treeRel = treeDocId.substring(colonIdx + 1).trim('/')
        val candRel = candidate.relativePath.trim('/')
        if (candRel.isEmpty() || hasTraversalSegment(candRel)) return null

        val inTree = if (treeRel.isEmpty()) {
            true
        } else {
            candRel.startsWith("$treeRel/")
        }
        if (!inTree) return null

        val targetDocId = "$treeVol:$candRel"
        val parentRel = candRel.substringBeforeLast('/', missingDelimiterValue = "")
        val parentDocId = "$treeVol:$parentRel"
        return targetDocId to parentDocId
    }

    private fun tryBridgeViaPersistedSafTree(
        context: Context,
        candidate: CandidateVolumePath,
        persistedDirs: List<LocalDirectory>,
        expectedName: String,
        expectedSize: Long,
        callerFingerprint: ByteArray,
    ): BridgedSiblingResult.SafTree? {
        for (dir in persistedDirs) {
            if (!dir.uri.startsWith("content://", ignoreCase = true)) continue
            val treeUri = runCatching { dir.uri.toUri() }.getOrNull() ?: continue
            if (!DocumentsContract.isTreeUri(treeUri)) continue
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
            val (targetDocId, parentDocId) = matchCandidateInsideSafTree(treeDocId, candidate) ?: continue

            val targetDocUri = runCatching {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDocId)
            }.getOrNull() ?: continue

            // 三因子核验：名称 + 体积 + 首 4 KiB 字节指纹一致
            val (docName, docSize) = queryDisplayNameAndSize(context, targetDocUri)
            if (!docName.equals(expectedName, ignoreCase = true) || docSize != expectedSize) continue
            val docFingerprint = readFirstBytes(
                openStream = { context.contentResolver.openInputStream(targetDocUri) },
                maxBytes = FINGERPRINT_BYTES,
            ) ?: continue
            if (!docFingerprint.contentEquals(callerFingerprint)) continue

            // 通过三因子核验！枚举同目录所有兄弟文档
            val childrenUri = runCatching {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            }.getOrNull() ?: continue
            val entries = querySafChildren(context, treeUri, childrenUri)
            if (entries.isNotEmpty()) {
                return BridgedSiblingResult.SafTree(
                    entries = entries,
                    matchedVideoDocumentUri = targetDocUri.toString(),
                )
            }
        }
        return null
    }

    private fun tryBridgeViaDirectFile(
        candidate: CandidateVolumePath,
        packageName: String,
        privatePrefixes: List<String>,
        expectedName: String,
        expectedSize: Long,
        callerFingerprint: ByteArray,
    ): BridgedSiblingResult.DirectFiles? {
        val verifiedVideo = verifyDirectFileThreeFactor(
            rawPath = candidate.absolutePath,
            packageName = packageName,
            privateDirPrefixes = privatePrefixes,
            expectedName = expectedName,
            expectedSize = expectedSize,
            callerFingerprint = callerFingerprint,
        ) ?: return null

        val canonicalParent = verifiedVideo.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() }
            ?: return null
        val children = canonicalParent.listFiles() ?: return null
        val entries = children.asSequence()
            .mapNotNull { cand ->
                val safe = ExternalUriSecurityPolicy.validateSiblingFile(cand, canonicalParent, packageName, privatePrefixes)
                    ?: return@mapNotNull null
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
        return BridgedSiblingResult.DirectFiles(
            entries = entries,
            canonicalVideoPath = verifiedVideo.path,
        )
    }

    private fun tryBridgeViaMediaStoreVideos(
        context: Context,
        packageName: String,
        privatePrefixes: List<String>,
        expectedName: String,
        expectedSize: Long,
        callerFingerprint: ByteArray,
        storagePermissionChecker: (Context) -> Boolean,
    ): BridgedSiblingResult.MediaStoreVideos? {
        if (!storagePermissionChecker(context)) return null
        val primaryRoot = runCatching { Environment.getExternalStorageDirectory().absolutePath }
            .getOrDefault("/storage/emulated/0")
            .trimEnd('/')
        val candidates = queryMediaStoreVideoCandidates(context, expectedName, expectedSize, primaryRoot)
        if (candidates.isEmpty()) return null
        val verified = findVerifiedMediaStoreCandidate(
            candidates = candidates.asSequence(),
            expectedName = expectedName,
            expectedSize = expectedSize,
            callerFingerprint = callerFingerprint,
            packageName = packageName,
            privatePrefixes = privatePrefixes,
            primaryRoot = primaryRoot,
            openCandidateStream = { cand ->
                context.contentResolver.openInputStream(cand.contentUri.toUri())
            },
        ) ?: return null
        val siblings = queryMediaStoreSiblingVideos(context, verified, packageName, privatePrefixes, primaryRoot)
        if (siblings.size <= 1) return null
        return BridgedSiblingResult.MediaStoreVideos(
            entries = siblings,
            matchedVideoContentUri = verified.contentUri,
        )
    }

    private fun queryMediaStoreVideoCandidates(
        context: Context,
        displayName: String,
        expectedSize: Long,
        primaryRoot: String,
    ): List<MediaStoreVideoCandidate> {
        val bucketCol = mediaStoreBucketIdColumn()
        val projection = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.SIZE)
            add(bucketCol)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.VOLUME_NAME)
                add(MediaStore.Video.Media.RELATIVE_PATH)
            } else {
                add(LEGACY_MEDIASTORE_DATA_COLUMN)
            }
        }.toTypedArray()
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} = ? AND ${MediaStore.Video.Media.SIZE} = ?"
        val selectionArgs = arrayOf(displayName, expectedSize.toString())
        val out = ArrayList<MediaStoreVideoCandidate>(MAX_MEDIASTORE_FINGERPRINT_CANDIDATES)
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Video.Media._ID} ASC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val bucketIdx = cursor.getColumnIndex(bucketCol)
                val volIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.VOLUME_NAME)
                } else {
                    -1
                }
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val dataIdx = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(LEGACY_MEDIASTORE_DATA_COLUMN)
                } else {
                    -1
                }
                while (out.size < MAX_MEDIASTORE_FINGERPRINT_CANDIDATES && cursor.moveToNext()) {
                    if (idIdx < 0 || nameIdx < 0 || sizeIdx < 0) break
                    val rowId = if (!cursor.isNull(idIdx)) cursor.getLong(idIdx) else -1L
                    if (rowId < 0L) continue
                    val rowName = if (!cursor.isNull(nameIdx)) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val rowSize = if (!cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                    if (rowName.isEmpty() || rowSize <= 0L) continue
                    val rowBucket = if (bucketIdx >= 0 && !cursor.isNull(bucketIdx)) {
                        cursor.getString(bucketIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                    val (rowVol, rowRel) = extractMediaStoreRowVolumeAndDir(cursor, volIdx, relIdx, dataIdx, primaryRoot)
                    if (rowRel == null) continue
                    val rowUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, rowId)
                    out += MediaStoreVideoCandidate(
                        rowId = rowId,
                        contentUri = rowUri.toString(),
                        displayName = rowName,
                        size = rowSize,
                        volumeName = rowVol,
                        relativePath = rowRel,
                        bucketId = rowBucket,
                    )
                }
            }
        }
        return out
    }

    private fun queryMediaStoreSiblingVideos(
        context: Context,
        verified: MediaStoreVideoCandidate,
        packageName: String,
        privatePrefixes: List<String>,
        primaryRoot: String,
    ): List<MediaEntry> {
        val (selection, selectionArgs) = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !verified.volumeName.isNullOrBlank() &&
                !verified.relativePath.isNullOrBlank() ->
                "${MediaStore.Video.Media.VOLUME_NAME} = ? AND ${MediaStore.Video.Media.RELATIVE_PATH} = ?" to
                    arrayOf(verified.volumeName, verified.relativePath)
            !verified.bucketId.isNullOrBlank() ->
                "${mediaStoreBucketIdColumn()} = ?" to arrayOf(verified.bucketId)
            else -> return emptyList()
        }
        val projection = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.SIZE)
            add(MediaStore.Video.Media.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.VOLUME_NAME)
                add(MediaStore.Video.Media.RELATIVE_PATH)
            } else {
                add(LEGACY_MEDIASTORE_DATA_COLUMN)
            }
        }.toTypedArray()
        val entries = ArrayList<MediaEntry>()
        var seenMatched = false
        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val volIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.VOLUME_NAME)
                } else {
                    -1
                }
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val dataIdx = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(LEGACY_MEDIASTORE_DATA_COLUMN)
                } else {
                    -1
                }
                while (entries.size < MAX_MEDIASTORE_SIBLING_VIDEOS && cursor.moveToNext()) {
                    if (idIdx < 0 || nameIdx < 0) break
                    val childId = if (!cursor.isNull(idIdx)) cursor.getLong(idIdx) else -1L
                    if (childId < 0L) continue
                    val name = if (!cursor.isNull(nameIdx)) cursor.getString(nameIdx).orEmpty().trim() else ""
                    if (name.isEmpty()) continue
                    val (volName, relDir) = extractMediaStoreRowVolumeAndDir(cursor, volIdx, relIdx, dataIdx, primaryRoot)
                    if (!isSafeMediaStoreRelativeDir(relDir, packageName, privatePrefixes, primaryRoot, volName)) {
                        continue
                    }
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                    val dateModSec = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx).coerceAtLeast(0L) else 0L
                    val childUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, childId).toString()
                    if (childUri == verified.contentUri) seenMatched = true
                    entries += MediaEntry(
                        name = name,
                        path = childUri,
                        isDirectory = false,
                        size = size,
                        lastModified = dateModSec * 1000L,
                    )
                }
            }
        }
        if (!seenMatched && entries.isNotEmpty()) {
            if (entries.size >= MAX_MEDIASTORE_SIBLING_VIDEOS) {
                entries.removeAt(entries.lastIndex)
            }
            entries += MediaEntry(
                name = verified.displayName,
                path = verified.contentUri,
                isDirectory = false,
                size = verified.size.coerceAtLeast(0L),
            )
        }
        return entries
    }

    private fun extractMediaStoreRowVolumeAndDir(
        cursor: android.database.Cursor,
        volIdx: Int,
        relIdx: Int,
        dataIdx: Int,
        primaryRoot: String,
    ): Pair<String?, String?> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val vol = if (volIdx >= 0 && !cursor.isNull(volIdx)) {
            cursor.getString(volIdx)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val rel = if (relIdx >= 0 && !cursor.isNull(relIdx)) cursor.getString(relIdx) else null
        vol to rel
    } else {
        val dataPath = if (dataIdx >= 0 && !cursor.isNull(dataIdx)) cursor.getString(dataIdx) else null
        deriveRelativeDirFromLegacyPath(dataPath, primaryRoot)
    }

    private const val LEGACY_MEDIASTORE_DATA_COLUMN = "_data"

    private fun mediaStoreBucketIdColumn(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.BUCKET_ID
        } else {
            "bucket_id"
        }

    private fun collectCandidateVolumePaths(
        context: Context,
        uri: Uri,
        displayName: String,
    ): List<CandidateVolumePath> {
        val primaryRoot = runCatching { Environment.getExternalStorageDirectory().absolutePath }
            .getOrDefault("/storage/emulated/0")
            .trimEnd('/')
        val results = LinkedHashSet<CandidateVolumePath>()

        // 1. MediaStore 标准列查询（RELATIVE_PATH + VOLUME_NAME 或 _DATA）
        if (uri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true)) {
            queryMediaStoreCandidate(context, uri, displayName, primaryRoot)?.let { results += it }
        }

        // 2. 通用 URI 路径段解析（含 AOSP externalstorage.documents 与任意 FileProvider）
        results += extractCandidatesFromGenericUriPath(
            authority = uri.authority,
            rawUriPath = uri.path,
            displayName = displayName,
            primaryRoot = primaryRoot,
        )
        return results.toList()
    }

    private fun queryMediaStoreCandidate(
        context: Context,
        uri: Uri,
        displayName: String,
        primaryRoot: String,
    ): CandidateVolumePath? = runCatching {
        val cols = buildList {
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.MediaColumns.RELATIVE_PATH)
                add(MediaStore.MediaColumns.VOLUME_NAME)
            }
            @Suppress("DEPRECATION")
            add(MediaStore.MediaColumns.DATA)
        }.toTypedArray()

        context.contentResolver.query(uri, cols, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val volIdx = cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                val relDir = if (relIdx >= 0 && !cursor.isNull(relIdx)) cursor.getString(relIdx) else null
                val volRaw = if (volIdx >= 0 && !cursor.isNull(volIdx)) cursor.getString(volIdx) else null
                if (!relDir.isNullOrBlank()) {
                    val cleanRel = "${relDir.trim('/')}/$displayName".trim('/')
                    val volId = if (volRaw.isNullOrBlank() || volRaw.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY, ignoreCase = true)) {
                        "primary"
                    } else {
                        volRaw
                    }
                    val abs = if (volId == "primary") "$primaryRoot/$cleanRel" else "/storage/$volId/$cleanRel"
                    buildSafeCandidate(volId, cleanRel, abs)?.let { return@use it }
                }
            }
            @Suppress("DEPRECATION")
            val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
            val dataPath = if (dataIdx >= 0 && !cursor.isNull(dataIdx)) cursor.getString(dataIdx) else null
            if (!dataPath.isNullOrBlank()) {
                val normalized = dataPath.replace('\\', '/')
                if (normalized.startsWith("$primaryRoot/")) {
                    val rel = normalized.removePrefix("$primaryRoot/").trim('/')
                    return@use buildSafeCandidate("primary", rel, normalized)
                }
                val extMatch = EXTERNAL_VOLUME_PATH_REGEX.find(normalized)
                if (extMatch != null) {
                    val volId = extMatch.groupValues[1]
                    val rel = extMatch.groupValues[2].trim('/')
                    return@use buildSafeCandidate(volId, rel, normalized)
                }
            }
            null
        }
    }.getOrNull()

    private fun parseExternalStorageDocId(docId: String, primaryRoot: String): CandidateVolumePath? {
        val colonIdx = docId.indexOf(':')
        if (colonIdx <= 0 || colonIdx >= docId.lastIndex) return null
        val volId = docId.substring(0, colonIdx).trim()
        val rel = docId.substring(colonIdx + 1).trim('/')
        if (volId.isEmpty() || rel.isEmpty()) return null
        val abs = if (volId.equals("primary", ignoreCase = true)) {
            "$primaryRoot/$rel"
        } else {
            "/storage/$volId/$rel"
        }
        return buildSafeCandidate(if (volId.equals("primary", ignoreCase = true)) "primary" else volId, rel, abs)
    }

    private fun buildSafeCandidate(volumeId: String, relativePath: String, absolutePath: String): CandidateVolumePath? {
        val cleanRel = relativePath.trim('/')
        if (cleanRel.isEmpty() || hasTraversalSegment(cleanRel)) return null
        if ('\u0000' in absolutePath || hasTraversalSegment(absolutePath)) return null
        return CandidateVolumePath(volumeId = volumeId, relativePath = cleanRel, absolutePath = absolutePath)
    }

    private fun hasTraversalSegment(path: String): Boolean {
        val lower = path.lowercase()
        if ("%2f" in lower || "%5c" in lower || "%00" in lower || '\\' in path) return true
        return path.split('/').any { it == ".." }
    }

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = ""
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx).orEmpty().trim()
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (size <= 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
        }
        if (name.isBlank()) {
            name = uri.lastPathSegment?.let(::decodeUrlComponentPreservingPlus)?.substringAfterLast('/')?.substringAfterLast(':').orEmpty().trim()
        }
        return name to size
    }

    private fun querySafChildren(context: Context, treeUri: Uri, childrenUri: Uri): List<MediaEntry> {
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
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    results += MediaEntry(name = name, path = childUri.toString(), isDirectory = false, size = size)
                }
            }
        }
        return results
    }

    internal fun readFirstBytes(openStream: () -> InputStream?, maxBytes: Int): ByteArray? = runCatching {
        openStream()?.use { ins ->
            val buf = ByteArray(maxBytes)
            var offset = 0
            while (offset < maxBytes) {
                val n = ins.read(buf, offset, maxBytes - offset)
                if (n <= 0) break
                offset += n
            }
            if (offset <= 0) null else buf.copyOf(offset)
        }
    }.getOrNull()

    private val EXTERNAL_VOLUME_PATH_REGEX = Regex("""/storage/([A-Za-z0-9_-]+)/(.+)""")
}
