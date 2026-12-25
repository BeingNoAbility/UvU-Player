package io.github.beingnoability.uvuplayer.local

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.github.beingnoability.uvuplayer.core.platform.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** SAF grant 的最小可测试适配面。生产实现只使用 read grant。 */
internal interface PersistableUriGrantAccess {
    fun hasReadGrant(uri: String): Boolean
    fun takeReadGrant(uri: String)
    fun releaseReadGrant(uri: String)
}

private class ContentResolverPersistableUriGrantAccess(
    context: Context,
) : PersistableUriGrantAccess {
    private val resolver = context.contentResolver

    override fun hasReadGrant(uri: String): Boolean = resolver.persistedUriPermissions.any {
        it.uri == uri.toUri() && it.isReadPermission
    }

    override fun takeReadGrant(uri: String) {
        resolver.takePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    override fun releaseReadGrant(uri: String) {
        resolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

private fun resolveSafTreeDisplayName(context: Context, uri: String): String {
    val treeUri = uri.toUri()
    return DocumentFile.fromTreeUri(context, treeUri)?.name
        ?: treeUri.lastPathSegment?.substringAfterLast('/')
        ?: treeUri.toString()
}

/**
 * Android 实现: 支持 SAF tree URI (content://) 与直接目录路径 (file:// 或 /storage/...) 兜底，
 * 适配无 DocumentsUI 的 Android TV 盒子。
 *
 * 所有目录读写与 SAF 持久化授权变更统一在进程级 [mutationMutex] 内串行执行，
 * 消除无锁读竞态，并在失败/取消时通过 [NonCancellable] 安全回滚本次取得的授权。
 */
class AndroidLocalDirectoryRepository internal constructor(
    private val storage: Storage,
    private val grantAccess: PersistableUriGrantAccess,
    private val displayNameResolver: (String) -> String,
    private val mutationMutex: Mutex = processMutationMutex,
) : LocalDirectoryRepository {

    constructor(
        storage: Storage,
        context: Context,
    ) : this(
        storage = storage,
        grantAccess = ContentResolverPersistableUriGrantAccess(context.applicationContext),
        displayNameResolver = { uri -> resolveSafTreeDisplayName(context.applicationContext, uri) },
    )

    private val key = "local_directories"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val listSerializer = ListSerializer(LocalDirectory.serializer())

    override suspend fun loadAll(): List<LocalDirectory> = withContext(Dispatchers.IO) {
        mutationMutex.withLock { loadAllLocked() }
    }

    private suspend fun loadAllLocked(): List<LocalDirectory> {
        val raw = storage.getString(key) ?: return emptyList()
        return runCatching { json.decodeFromString(listSerializer, raw) }
            .getOrDefault(emptyList())
    }

    override suspend fun add(uri: String): List<LocalDirectory> = withContext(Dispatchers.IO) {
        if (isDirectFilePath(uri)) {
            mutationMutex.withLock {
                val normalized = normalizeDirectPathUri(uri)
                val file = File(directFilePathFrom(normalized))
                val name = file.name.ifBlank { normalized }
                val current = loadAllLocked().toMutableList()
                if (current.none { it.uri == normalized }) {
                    current.add(LocalDirectory(uri = normalized, name = name))
                }
                val newList = current.toList()
                saveLocked(newList)
                newList
            }
        } else {
            mutationMutex.withLock {
                require(uri.isNotBlank()) { "LOCAL media library requires a non-blank SAF URI" }
                val alreadyGranted = grantAccess.hasReadGrant(uri)
                var grantedByThisCall = false
                if (!alreadyGranted) {
                    grantAccess.takeReadGrant(uri)
                    grantedByThisCall = true
                }
                try {
                    val name = displayNameResolver(uri)
                    val current = loadAllLocked().toMutableList()
                    if (current.none { it.uri == uri }) {
                        current.add(LocalDirectory(uri = uri, name = name))
                    }
                    val newList = current.toList()
                    saveLocked(newList)
                    newList
                } catch (error: Throwable) {
                    if (grantedByThisCall) {
                        withContext(NonCancellable) {
                            if (!hasReferenceLockedSafely(uri)) releaseSafely(uri)
                        }
                    }
                    throw error
                }
            }
        }
    }

    override suspend fun remove(uri: String): List<LocalDirectory> = withContext(Dispatchers.IO) {
        if (isDirectFilePath(uri)) {
            mutationMutex.withLock {
                val newList = loadAllLocked().filterNot { it.uri == uri }
                saveLocked(newList)
                newList
            }
        } else {
            mutationMutex.withLock {
                require(uri.isNotBlank()) { "LOCAL media library requires a non-blank SAF URI" }
                val result = try {
                    val newList = loadAllLocked().filterNot { it.uri == uri }
                    saveLocked(newList)
                    newList
                } catch (error: Throwable) {
                    releaseIfUnusedLocked(uri)
                    throw error
                }
                releaseIfUnusedLocked(uri)
                currentCoroutineContext().ensureActive()
                result
            }
        }
    }

    private suspend fun releaseIfUnusedLocked(uri: String) {
        withContext(NonCancellable) {
            val grantExists = try {
                grantAccess.hasReadGrant(uri)
            } catch (_: Exception) {
                false
            }
            if (grantExists && !hasReferenceLockedSafely(uri)) {
                releaseSafely(uri)
            }
        }
    }

    private suspend fun hasReferenceLockedSafely(uri: String): Boolean = try {
        loadAllLocked().any { it.uri == uri }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // 无法证明没有引用时保留 grant，宁可留下可回收授权也不破坏仍可用的本地目录。
        true
    }

    private fun releaseSafely(uri: String) {
        // release 是提交后的 best-effort 清理；失败不回滚已经提交的业务数据。
        runCatching { grantAccess.releaseReadGrant(uri) }
    }

    private suspend fun saveLocked(list: List<LocalDirectory>) {
        storage.putString(key, json.encodeToString(listSerializer, list))
    }

    companion object {
        // 进程级共享互斥锁：保护所有本地目录持久化与 SAF URI 授权状态，防止跨实例与无锁读竞态。
        private val processMutationMutex = Mutex()

        fun isDirectFilePath(uri: String): Boolean {
            val trimmed = uri.trim()
            return trimmed.startsWith("/") || trimmed.startsWith("file://", ignoreCase = true)
        }

        fun normalizeDirectPathUri(uri: String): String {
            val trimmed = uri.trim()
            return if (trimmed.startsWith("/")) Uri.fromFile(File(trimmed)).toString() else trimmed
        }

        fun directFilePathFrom(uri: String): String {
            val trimmed = uri.trim()
            return if (trimmed.startsWith("file://", ignoreCase = true)) {
                trimmed.toUri().path ?: trimmed.removePrefix("file://")
            } else {
                trimmed
            }
        }
    }
}
