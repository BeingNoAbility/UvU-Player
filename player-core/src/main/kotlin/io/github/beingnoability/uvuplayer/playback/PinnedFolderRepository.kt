package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** 跨源收藏目录模型（provider 无关，供内置与第三方 `MediaSourceProvider` 通用复用）。 */
data class PinnedFolder(
    val providerId: String,
    val sourceId: String,
    val folderPath: String,
    val displayName: String,
    val createdAt: Long,
)

interface PinnedFolderRepository {
    val changeVersion: StateFlow<Long>
    suspend fun listAll(): List<PinnedFolder>
    suspend fun isPinned(providerId: String, sourceId: String, folderPath: String): Boolean
    suspend fun pin(
        providerId: String,
        sourceId: String,
        folderPath: String,
        displayName: String,
        createdAt: Long = System.currentTimeMillis(),
    )
    suspend fun unpin(providerId: String, sourceId: String, folderPath: String)
    suspend fun deleteBySource(providerId: String, sourceId: String)
    suspend fun deleteAll()
}

class PinnedFolderRepositoryImpl internal constructor(
    private val databaseAccessor: DatabaseAccessor,
) : PinnedFolderRepository {

    private val _changeVersion = MutableStateFlow(0L)
    override val changeVersion: StateFlow<Long> = _changeVersion.asStateFlow()

    override suspend fun listAll(): List<PinnedFolder> = withContext(Dispatchers.IO) {
        databaseAccessor.withDatabase { db ->
            db.pinned_folderQueries.listAll().executeAsList().map { row ->
                PinnedFolder(
                    providerId = row.provider_id,
                    sourceId = row.source_id,
                    folderPath = row.folder_path,
                    displayName = row.display_name,
                    createdAt = row.created_at,
                )
            }
        }
    }

    override suspend fun isPinned(providerId: String, sourceId: String, folderPath: String): Boolean =
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.pinned_folderQueries.findByKey(providerId, sourceId, folderPath).executeAsOneOrNull() != null
            }
        }

    override suspend fun pin(
        providerId: String,
        sourceId: String,
        folderPath: String,
        displayName: String,
        createdAt: Long,
    ) {
        val ts = createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        val trimmedName = displayName.trim().ifBlank { folderPath.trimEnd('/').substringAfterLast('/').ifBlank { "/" } }
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.transaction {
                    db.pinned_folderQueries.upsertUpdate(
                        display_name = trimmedName,
                        created_at = ts,
                        provider_id = providerId,
                        source_id = sourceId,
                        folder_path = folderPath,
                    )
                    db.pinned_folderQueries.upsertInsertIfAbsent(
                        provider_id = providerId,
                        source_id = sourceId,
                        folder_path = folderPath,
                        display_name = trimmedName,
                        created_at = ts,
                    )
                }
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun unpin(providerId: String, sourceId: String, folderPath: String) {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.pinned_folderQueries.deleteByKey(providerId, sourceId, folderPath)
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun deleteBySource(providerId: String, sourceId: String) {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.pinned_folderQueries.deleteBySource(providerId, sourceId)
            }
        }
        _changeVersion.update { it + 1L }
    }

    override suspend fun deleteAll() {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.pinned_folderQueries.deleteAll()
            }
        }
        _changeVersion.update { it + 1L }
    }

    internal fun notifyExternalChange() {
        _changeVersion.update { it + 1L }
    }

    companion object {
        @Volatile
        private var instance: PinnedFolderRepositoryImpl? = null

        fun get(context: Context): PinnedFolderRepositoryImpl =
            instance ?: synchronized(this) {
                instance ?: PinnedFolderRepositoryImpl(UvuDatabaseProvider.accessor(context.applicationContext))
                    .also { instance = it }
            }

        internal fun notifyDatabaseSwitched() {
            instance?.notifyExternalChange()
        }
    }
}
