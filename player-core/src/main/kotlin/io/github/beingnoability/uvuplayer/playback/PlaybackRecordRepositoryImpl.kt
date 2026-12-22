package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * 纯净播放记录仓库 SQLDelight 实现（uvu_pure.db）。
 * 通过 [DatabaseAccessor] 每次读写在 ReentrantReadWriteLock 读锁下获取活句柄，
 * 避免 switchLocation 迁移关闭旧驱动后仓库单例持有失效句柄。
 */
class PlaybackRecordRepositoryImpl internal constructor(
    private val databaseAccessor: DatabaseAccessor,
    private val progressWriter: PlaybackProgressWriter? = null,
) : PlaybackRecordRepository {
    private val mutableChangeVersion = MutableStateFlow(0L)
    override val changeVersion = mutableChangeVersion.asStateFlow()

    private fun notifyChanged() {
        mutableChangeVersion.update { it + 1L }
    }

    internal fun notifyDatabaseSwitchedInstance() {
        notifyChanged()
    }

    override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord? {
        progressWriter?.flush()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.playbackQueries.getByMediaKey(mediaKey).executeAsOneOrNull()
            }
        }
    }

    override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> {
        if (mediaKeys.isEmpty()) return emptyMap()
        progressWriter?.flush()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val queries = db.playbackQueries
                mediaKeys.chunked(500).flatMap { batch ->
                    queries.getByMediaKeys(batch).executeAsList()
                }.associateBy { it.media_key }
            }
        }
    }

    override suspend fun finishPlayback(
        mediaKey: String,
        positionMs: Long,
        durationMs: Long,
        watchProgress: Double,
        isCompleted: Long,
        lastPlayedAt: Long,
    ) {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val queries = db.playbackQueries
                queries.transaction {
                    queries.finishPlayback(
                        position_ms = positionMs,
                        duration_ms = durationMs,
                        watch_progress = watchProgress,
                        is_completed = isCompleted,
                        last_played_at = lastPlayedAt,
                        media_key = mediaKey,
                    )
                    afterCommit(::notifyChanged)
                }
            }
        }
    }

    override suspend fun upsert(record: PlaybackRecord) {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val queries = db.playbackQueries
                queries.transaction {
                    queries.upsertUpdateIfNewer(
                        source_kind = record.source_kind,
                        url = record.url,
                        content_uri = record.content_uri,
                        title = record.title,
                        position_ms = record.position_ms,
                        duration_ms = record.duration_ms,
                        watch_progress = record.watch_progress,
                        is_completed = record.is_completed,
                        last_played_at = record.last_played_at,
                        media_key = record.media_key,
                    )
                    queries.upsertInsertIfAbsent(
                        media_key = record.media_key,
                        source_kind = record.source_kind,
                        url = record.url,
                        content_uri = record.content_uri,
                        title = record.title,
                        position_ms = record.position_ms,
                        duration_ms = record.duration_ms,
                        watch_progress = record.watch_progress,
                        is_completed = record.is_completed,
                        last_played_at = record.last_played_at,
                    )
                    afterCommit(::notifyChanged)
                }
            }
        }
    }

    override suspend fun upsertAll(records: List<PlaybackRecord>) {
        if (records.isEmpty()) return
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val queries = db.playbackQueries
                queries.transaction {
                    for (record in records) {
                        queries.upsertUpdateIfNewer(
                            source_kind = record.source_kind,
                            url = record.url,
                            content_uri = record.content_uri,
                            title = record.title,
                            position_ms = record.position_ms,
                            duration_ms = record.duration_ms,
                            watch_progress = record.watch_progress,
                            is_completed = record.is_completed,
                            last_played_at = record.last_played_at,
                            media_key = record.media_key,
                        )
                        queries.upsertInsertIfAbsent(
                            media_key = record.media_key,
                            source_kind = record.source_kind,
                            url = record.url,
                            content_uri = record.content_uri,
                            title = record.title,
                            position_ms = record.position_ms,
                            duration_ms = record.duration_ms,
                            watch_progress = record.watch_progress,
                            is_completed = record.is_completed,
                            last_played_at = record.last_played_at,
                        )
                    }
                    afterCommit(::notifyChanged)
                }
            }
        }
    }

    override suspend fun updatePosition(
        mediaKey: String,
        positionMs: Long,
        watchProgress: Double,
        lastPlayedAt: Long,
    ) {
        withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                val queries = db.playbackQueries
                queries.transaction {
                    queries.updatePosition(
                        position_ms = positionMs,
                        watch_progress = watchProgress,
                        last_played_at = lastPlayedAt,
                        media_key = mediaKey,
                    )
                    afterCommit(::notifyChanged)
                }
            }
        }
    }

    override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> {
        progressWriter?.flush()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.playbackQueries.listPage(limit, offset).executeAsList()
            }
        }
    }

    override suspend fun listAll(): List<PlaybackRecord> {
        progressWriter?.flush()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.playbackQueries.listAll().executeAsList()
            }
        }
    }

    private suspend fun runDeleteBarrier(deleteOp: (PlaybackQueries) -> Unit) {
        val action: suspend () -> Unit = {
            withContext(Dispatchers.IO) {
                databaseAccessor.withDatabase { db ->
                    val queries = db.playbackQueries
                    queries.transaction {
                        deleteOp(queries)
                        afterCommit(::notifyChanged)
                    }
                }
            }
        }
        if (progressWriter != null) progressWriter.runBarrier(action) else action()
    }

    override suspend fun deleteByKey(mediaKey: String) = runDeleteBarrier { it.deleteByKey(mediaKey) }

    override suspend fun deleteByPrefix(prefix: String) = runDeleteBarrier { it.deleteByPrefix("$prefix%") }

    override suspend fun deleteAll() = runDeleteBarrier { it.deleteAll() }

    override suspend fun count(): Long {
        progressWriter?.flush()
        return withContext(Dispatchers.IO) {
            databaseAccessor.withDatabase { db ->
                db.playbackQueries.countAll().executeAsOne()
            }
        }
    }

    companion object {
        @Volatile
        private var instance: PlaybackRecordRepositoryImpl? = null

        fun get(context: Context): PlaybackRecordRepositoryImpl =
            instance ?: synchronized(this) {
                val appContext = context.applicationContext
                instance ?: PlaybackRecordRepositoryImpl(
                    databaseAccessor = UvuDatabaseProvider.accessor(appContext),
                    progressWriter = PlaybackProgressWriter.default,
                ).also { instance = it }
            }

        fun forDatabase(
            database: UvuPureDatabase,
            progressWriter: PlaybackProgressWriter? = null,
        ): PlaybackRecordRepositoryImpl =
            PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(database), progressWriter)

        internal fun forAccessor(
            accessor: DatabaseAccessor,
            progressWriter: PlaybackProgressWriter? = null,
        ): PlaybackRecordRepositoryImpl =
            PlaybackRecordRepositoryImpl(accessor, progressWriter)

        internal fun notifyDatabaseSwitched() {
            instance?.notifyChanged()
        }
    }
}
