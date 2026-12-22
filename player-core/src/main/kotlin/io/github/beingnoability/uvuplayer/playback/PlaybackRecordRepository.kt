package io.github.beingnoability.uvuplayer.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val NoPlaybackChanges = MutableStateFlow(0L)

/**
 * 纯净播放记录仓库接口（仅维护历史记录与续播进度，已剥离刮削三元组与同步版本机制）。
 */
interface PlaybackRecordRepository {
    val changeVersion: StateFlow<Long>
        get() = NoPlaybackChanges

    suspend fun getByMediaKey(mediaKey: String): PlaybackRecord?

    suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord>

    suspend fun upsert(record: PlaybackRecord)

    suspend fun upsertAll(records: List<PlaybackRecord>) {
        records.forEach { upsert(it) }
    }

    suspend fun finishPlayback(
        mediaKey: String,
        positionMs: Long,
        durationMs: Long,
        watchProgress: Double,
        isCompleted: Long,
        lastPlayedAt: Long,
    )

    suspend fun updatePosition(
        mediaKey: String,
        positionMs: Long,
        watchProgress: Double,
        lastPlayedAt: Long,
    )

    suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord>

    suspend fun listAll(): List<PlaybackRecord>

    suspend fun deleteByKey(mediaKey: String)

    suspend fun deleteByPrefix(prefix: String)

    suspend fun deleteAll()

    suspend fun count(): Long
}
