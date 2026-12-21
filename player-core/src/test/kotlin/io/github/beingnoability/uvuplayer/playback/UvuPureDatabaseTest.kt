package io.github.beingnoability.uvuplayer.playback

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UvuPureDatabaseTest {

    private fun openInMemory(): UvuPureDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        return UvuPureDatabase(driver)
    }

    @Test
    fun `UvuPureDatabase contains only pure tables without legacy scraping or sync tables`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)

        val tables = mutableSetOf<String>()
        driver.executeQuery(
            identifier = null,
            sql = "SELECT name FROM sqlite_master WHERE type='table'",
            mapper = { cursor ->
                while (cursor.next().value) {
                    cursor.getString(0)?.let { tables.add(it) }
                }
                app.cash.sqldelight.db.QueryResult.Value(Unit)
            },
            parameters = 0,
        )

        assertTrue("PlaybackRecord" in tables)
        assertTrue("WebDavConnectionEntity" in tables)
        assertTrue("SmbConnectionEntity" in tables)
        assertTrue("EpisodeProgress" !in tables)
        assertTrue("PlaybackRecordTombstone" !in tables)
        assertTrue("PlaybackSyncState" !in tables)
        assertTrue("ScrapedShow" !in tables)
    }

    @Test
    fun `PlaybackRecordRepositoryImpl upsert updatePosition finishPlayback and delete behave deterministically`() = runBlocking {
        val db = openInMemory()
        val repo = PlaybackRecordRepositoryImpl.forDatabase(db)

        repo.upsert(
            PlaybackRecord(
                id = 0L,
                media_key = "local:content://test/ep1.mkv",
                source_kind = "LOCAL",
                url = "content://test/ep1.mkv",
                content_uri = "content://test/ep1.mkv",
                title = "ep1.mkv",
                position_ms = 12_000L,
                duration_ms = 120_000L,
                watch_progress = 0.1,
                is_completed = 0L,
                last_played_at = 1000L,
            ),
        )
        assertEquals(1L, repo.count())

        // Stale timestamp must not overwrite newer progress
        repo.updatePosition("local:content://test/ep1.mkv", 5_000L, 0.04, 999L)
        assertEquals(12_000L, repo.getByMediaKey("local:content://test/ep1.mkv")?.position_ms)

        repo.updatePosition("local:content://test/ep1.mkv", 48_000L, 0.4, 2000L)
        assertEquals(48_000L, repo.getByMediaKey("local:content://test/ep1.mkv")?.position_ms)

        repo.finishPlayback("local:content://test/ep1.mkv", 120_000L, 120_000L, 1.0, 1L, 3000L)
        assertEquals(1L, repo.getByMediaKey("local:content://test/ep1.mkv")?.is_completed)

        repo.deleteByKey("local:content://test/ep1.mkv")
        assertNull(repo.getByMediaKey("local:content://test/ep1.mkv"))
        assertEquals(0L, repo.count())
    }
}
