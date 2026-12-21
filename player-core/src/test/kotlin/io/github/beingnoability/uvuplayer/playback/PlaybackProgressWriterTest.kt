package io.github.beingnoability.uvuplayer.playback

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.ui.player.ActiveEpisodeSnapshot
import io.github.beingnoability.uvuplayer.ui.player.PlaybackProgressCoordinator
import io.github.beingnoability.uvuplayer.ui.player.PreparedEpisodeInfo
import io.github.beingnoability.uvuplayer.ui.player.persistEpisodePlaybackProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract 7: PlaybackProgressWriter flush() 屏障与删除防复活契约测试。
 */
class PlaybackProgressWriterTest {

    private fun newDbRepo(writer: PlaybackProgressWriter): PlaybackRecordRepositoryImpl {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        return PlaybackRecordRepositoryImpl.forDatabase(UvuPureDatabase(driver), writer)
    }

    @Test
    fun `fast exit followed immediately by reopen reads own writes via flush barrier`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = PlaybackProgressWriter(scope)
        val repo = newDbRepo(writer)
        val writeStarted = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)

        val key = "webdav:c1:/anime/ep01.mkv"
        val ep = ActiveEpisodeSnapshot(
            recordKey = key,
            providerId = "WEBDAV",
            mediaIdentityUrl = "https://nas.example.test/anime/ep01.mkv",
            contentUri = null,
            recordTitle = "EP 01",
            lastValidPositionMs = 15_000L,
            lastValidDurationMs = 1_440_000L,
        )

        // Simulate slow onCleared() final write enqueued non-blockingly
        assertTrue(
            writer.enqueueWrite("退出保存播放记录") {
                writeStarted.countDown()
                allowWriteFinish.await(5, TimeUnit.SECONDS)
                persistEpisodePlaybackProgress(ep, 15_000L, 1_440_000L, eof = false, recordRepo = repo)
            },
        )
        assertTrue(writeStarted.await(5, TimeUnit.SECONDS))

        // Session 2 reopens immediately (< 10ms) and asks PlaybackProgressCoordinator for resume position
        val coordinator2 = PlaybackProgressCoordinator(repo, writer)
        val prepared = PreparedEpisodeInfo(
            playUrl = ep.mediaIdentityUrl,
            recordUrl = ep.mediaIdentityUrl,
            recordKey = key,
            recordTitle = ep.recordTitle,
            playTitle = ep.recordTitle,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = null,
            mediaKey = key,
            sourceKind = MediaSourceKind.WEBDAV,
            providerId = "WEBDAV",
            fileSizeBytes = null,
            metadataBag = null,
            initialPositionMs = 0L,
        )

        val releaseThread = Thread {
            Thread.sleep(60)
            allowWriteFinish.countDown()
        }.apply { start() }

        val resumedMs = coordinator2.readResumePositionMs(prepared)
        releaseThread.join(5_000)

        assertEquals(15_000L, resumedMs, "Reopen must observe 15s saved by previous session's onCleared write")
        writer.closeAndJoin()
        scope.cancel()
    }

    @Test
    fun `deleteByKey, deleteByPrefix, and deleteAll barrier prevents queued exit write from resurrecting deleted history`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = PlaybackProgressWriter(scope)
        val repo = newDbRepo(writer)

        val key1 = "smb:s1:/anime/ep01.mkv"
        val key2 = "smb:s1:/anime/ep02.mkv"
        val key3 = "local:/movies/ep03.mkv"

        // 1) Enqueue slow exit write for key1, then immediately deleteByKey(key1)
        writer.enqueueWrite("slow-exit-1") {
            delay(80)
            repo.upsert(sampleRecord(key1, 25_000L))
        }
        repo.deleteByKey(key1)
        assertNull(repo.getByMediaKey(key1), "Queued exit write must finish BEFORE deleteByKey, never resurrecting key1")

        // 2) Enqueue slow exit write for key2, then immediately deleteByPrefix("smb:s1:")
        writer.enqueueWrite("slow-exit-2") {
            delay(80)
            repo.upsert(sampleRecord(key2, 35_000L))
        }
        repo.deleteByPrefix("smb:s1:")
        assertNull(repo.getByMediaKey(key2), "deleteByPrefix barrier must prevent resurrection")

        // 3) Enqueue slow exit write for key3, then immediately deleteAll()
        writer.enqueueWrite("slow-exit-3") {
            delay(80)
            repo.upsert(sampleRecord(key3, 45_000L))
        }
        repo.deleteAll()
        assertTrue(repo.listAll().isEmpty(), "deleteAll barrier must prevent resurrection")

        writer.closeAndJoin()
        scope.cancel()
    }

    @Test
    fun `throwing write does not crash consumer coroutine and subsequent writes flush cleanly`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = PlaybackProgressWriter(scope)
        val repo = newDbRepo(writer)

        writer.enqueueWrite("failing-write") {
            error("disk full")
        }
        writer.enqueueWrite("good-write") {
            repo.upsert(sampleRecord("local:/ok.mkv", 12_000L))
        }
        writer.flush()

        val saved = repo.getByMediaKey("local:/ok.mkv")
        assertNotNull(saved)
        assertEquals(12_000L, saved.position_ms)

        writer.closeAndJoin()
        scope.cancel()
    }

    @Test
    fun `synchronous exit submission before delayed onStop and onCleared preserves RYOW and blocks late resurrection`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = PlaybackProgressWriter(scope)
        val repo = newDbRepo(writer)
        val coordinator1 = PlaybackProgressCoordinator(repo, writer)
        val key = "smb:s1:/Gate2Show/Gate2Show - 02.mp4"
        val ep = ActiveEpisodeSnapshot(
            recordKey = key,
            providerId = "SMB",
            mediaIdentityUrl = "smbfd://s1/Gate2Show/Gate2Show - 02.mp4",
            contentUri = null,
            recordTitle = "Gate2Show - 02.mp4",
            lastValidPositionMs = 15_000L,
            lastValidDurationMs = 30_000L,
        )
        coordinator1.activateEpisode(ep)

        // 1) Simulate PlayerActivity.finish() calling submitFinalOnCleared synchronously BEFORE MainActivity resumes
        coordinator1.submitFinalOnCleared(ep, 15_000L, 30_000L, finalEof = false, logger = null)

        // 2) Immediate (<1ms) reopen reads own writes (15s), BEFORE delayed ON_STOP / onCleared ever fire!
        val coordinator2 = PlaybackProgressCoordinator(repo, writer)
        val prepared = PreparedEpisodeInfo(
            playUrl = ep.mediaIdentityUrl,
            recordUrl = ep.mediaIdentityUrl,
            recordKey = key,
            recordTitle = ep.recordTitle,
            playTitle = ep.recordTitle,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.DENY,
            contentUri = null,
            mediaKey = key,
            sourceKind = MediaSourceKind.SMB,
            providerId = "SMB",
            fileSizeBytes = null,
            metadataBag = null,
            initialPositionMs = 0L,
        )
        assertEquals(15_000L, coordinator2.readResumePositionMs(prepared))

        // 3) User immediately deletes record from Recent Plays, then old finishing Activity's delayed ON_STOP & onCleared fire
        repo.deleteByKey(key)
        coordinator1.persistOnLifecycleStop(15_000L, 30_000L, eof = false, logger = null)
        coordinator1.submitFinalOnCleared(ep, 15_000L, 30_000L, finalEof = false, logger = null)
        writer.flush()

        assertNull(repo.getByMediaKey(key), "Delayed ON_STOP / onCleared after finish() must NOT resurrect deleted history")

        writer.closeAndJoin()
        scope.cancel()
    }

    private fun sampleRecord(mediaKey: String, posMs: Long): PlaybackRecord = PlaybackRecord(
        id = 0L,
        media_key = mediaKey,
        source_kind = "LOCAL",
        url = "file:///sample.mkv",
        content_uri = null,
        title = "sample.mkv",
        position_ms = posMs,
        duration_ms = 120_000L,
        watch_progress = posMs / 120_000.0,
        is_completed = 0L,
        last_played_at = nextPlaybackWriteTimestamp(),
    )
}
