package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerFinalizationTest {

    @Test
    fun `本地最终写抛异常必须向上传播以便记录日志而不是静默吞错`() {
        val failingRepo = object : PlaybackRecordRepository {
            override val changeVersion: StateFlow<Long> = MutableStateFlow(0L)
            override suspend fun upsert(record: PlaybackRecord) = error("disk full")
            override suspend fun finishPlayback(
                mediaKey: String,
                positionMs: Long,
                durationMs: Long,
                watchProgress: Double,
                isCompleted: Long,
                lastPlayedAt: Long,
            ) = error("disk full")
            override suspend fun updatePosition(
                mediaKey: String,
                positionMs: Long,
                watchProgress: Double,
                lastPlayedAt: Long,
            ) = error("disk full")
            override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord? = null
            override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> = emptyMap()
            override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> = emptyList()
            override suspend fun listAll(): List<PlaybackRecord> = emptyList()
            override suspend fun deleteByKey(mediaKey: String) = Unit
            override suspend fun deleteByPrefix(prefix: String) = Unit
            override suspend fun deleteAll() = Unit
            override suspend fun count(): Long = 0L
        }
        val episode = ActiveEpisodeSnapshot(
            recordKey = "local:/video.mkv",
            providerId = "LOCAL",
            mediaIdentityUrl = "file:///video.mkv",
            contentUri = null,
            recordTitle = "video.mkv",
            lastValidPositionMs = 30_000L,
            lastValidDurationMs = 120_000L,
        )

        val err = assertFailsWith<IllegalStateException> {
            runBlocking {
                persistEpisodePlaybackProgress(
                    episode = episode,
                    positionMs = 30_000L,
                    durationMs = 120_000L,
                    eof = false,
                    recordRepo = failingRepo,
                )
            }
        }
        assertEquals("disk full", err.message)
    }

    @Test
    fun `最终写取消必须继续向上传播`() {
        val cancellingRepo = object : PlaybackRecordRepository {
            override val changeVersion: StateFlow<Long> = MutableStateFlow(0L)
            override suspend fun upsert(record: PlaybackRecord) = throw CancellationException("cancel")
            override suspend fun finishPlayback(
                mediaKey: String,
                positionMs: Long,
                durationMs: Long,
                watchProgress: Double,
                isCompleted: Long,
                lastPlayedAt: Long,
            ) = throw CancellationException("cancel")
            override suspend fun updatePosition(
                mediaKey: String,
                positionMs: Long,
                watchProgress: Double,
                lastPlayedAt: Long,
            ) = throw CancellationException("cancel")
            override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord? = null
            override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> = emptyMap()
            override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> = emptyList()
            override suspend fun listAll(): List<PlaybackRecord> = emptyList()
            override suspend fun deleteByKey(mediaKey: String) = Unit
            override suspend fun deleteByPrefix(prefix: String) = Unit
            override suspend fun deleteAll() = Unit
            override suspend fun count(): Long = 0L
        }
        val episode = ActiveEpisodeSnapshot(
            recordKey = "local:/video.mkv",
            providerId = "LOCAL",
            mediaIdentityUrl = "file:///video.mkv",
            contentUri = null,
            recordTitle = "video.mkv",
            lastValidPositionMs = 30_000L,
            lastValidDurationMs = 120_000L,
        )

        assertFailsWith<CancellationException> {
            runBlocking {
                persistEpisodePlaybackProgress(
                    episode = episode,
                    positionMs = 30_000L,
                    durationMs = 120_000L,
                    eof = false,
                    recordRepo = cancellingRepo,
                )
            }
        }
    }

    @Test
    fun `空标题回退文件名时剥离敏感查询参数`() {
        val title = resolvePlaybackRecordTitle(
            playTitle = "",
            playUrl = "https://dav.example.test/anime/S01E01.mkv?token=secret-query",
        )

        assertEquals("S01E01.mkv", title)
    }

    @Test
    fun `只有观察到正位置才执行本地最终写`() {
        assertFalse(shouldPersistFinalPlayback(finalPos = 0L))
        assertTrue(shouldPersistFinalPlayback(finalPos = 45_000L))
    }
}
