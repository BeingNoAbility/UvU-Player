package io.github.beingnoability.uvuplayer.playback

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UvuDatabaseSwitchConcurrencyTest {

    private val passThroughCipher = object : CredentialCipher {
        override fun isProtected(value: String): Boolean = value.startsWith("enc:")
        override fun protect(purpose: String, plaintext: String): String = "enc:$plaintext"
        override fun unprotect(purpose: String, protectedValue: String): String = protectedValue.removePrefix("enc:")
    }

    private fun openFileDb(file: File): Pair<JdbcSqliteDriver, UvuPureDatabase> {
        file.parentFile?.mkdirs()
        val existed = file.exists() && file.length() > 0L
        val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        if (!existed) {
            UvuPureDatabase.Schema.create(driver)
        }
        return driver to UvuPureDatabase(driver)
    }

    @Test
    fun `concurrent reads and writes survive switchLocation migration without closed driver errors and bump changeVersion`() = runBlocking {
        val tempRoot = Files.createTempDirectory("uvu-db-switch-").toFile()
        val controller = ManagedDatabaseSwitchController()
        try {
            val location = AtomicReference(DatabaseLocationStore.INTERNAL)
            fun fileFor(loc: String): File = File(tempRoot, if (loc == DatabaseLocationStore.INTERNAL) "internal/uvu_pure.db" else "external/uvu_pure.db")

            val accessor = object : DatabaseAccessor {
                override fun <T> withDatabase(block: (UvuPureDatabase) -> T): T =
                    controller.withDatabase(
                        openDatabase = { openFileDb(fileFor(location.get())) },
                        block = block,
                    )
            }
            val playbackRepo = PlaybackRecordRepositoryImpl.forAccessor(accessor)
            val smbRepo = SmbConnectionRepository(accessor, passThroughCipher)
            val webDavRepo = WebDavConnectionRepository(accessor, passThroughCipher)

            // Seed data in INTERNAL
            playbackRepo.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = "webdav:c1:/ep1.mkv",
                    source_kind = "WEBDAV",
                    url = "https://nas.example.test/ep1.mkv",
                    content_uri = null,
                    title = "ep1.mkv",
                    position_ms = 10_000L,
                    duration_ms = 60_000L,
                    watch_progress = 0.16,
                    is_completed = 0L,
                    last_played_at = nextPlaybackWriteTimestamp(),
                ),
            )
            smbRepo.add(
                SmbConnection(
                    id = "smb1",
                    name = "NAS",
                    host = "192.168.1.10",
                    port = 445,
                    share = "anime",
                    username = "tester",
                    password = "secret",
                ),
            )
            webDavRepo.add(
                WebDavConnection(
                    id = "dav1",
                    name = "DAV",
                    baseUrl = "https://dav.example.test/media",
                    username = "u",
                    password = "p",
                ),
            )

            val errors = CopyOnWriteArrayList<Throwable>()
            val stopWorkers = AtomicBoolean(false)
            val started = CountDownLatch(3)

            val workers = List(3) { workerId ->
                thread(isDaemon = true) {
                    started.countDown()
                    var iter = 0
                    while (!stopWorkers.get()) {
                        try {
                            runBlocking {
                                playbackRepo.updatePosition(
                                    mediaKey = "webdav:c1:/ep1.mkv",
                                    positionMs = 10_000L + workerId * 100L + iter,
                                    watchProgress = 0.25,
                                    lastPlayedAt = nextPlaybackWriteTimestamp(),
                                )
                                playbackRepo.getByMediaKey("webdav:c1:/ep1.mkv")
                                smbRepo.loadAll()
                                webDavRepo.loadAll()
                            }
                        } catch (t: Throwable) {
                            errors += t
                        }
                        iter++
                    }
                }
            }

            assertTrue(started.await(3, TimeUnit.SECONDS))
            Thread.sleep(50)

            val versionBeforeSwitch = playbackRepo.changeVersion.value
            val dbVersionBefore = controller.databaseVersion.value

            // Switch INTERNAL -> EXTERNAL while 3 worker threads are hammering all 3 repositories
            val switched1 = controller.switchLocation(
                currentLocation = { location.get() },
                targetLocation = DatabaseLocationStore.EXTERNAL,
                databaseFileFor = ::fileFor,
                verifyFile = { f -> assertTrue(f.length() > 0L) },
                commitLocation = { loc -> location.set(loc); true },
                openDatabase = { openFileDb(fileFor(location.get())) },
                onSwitched = { playbackRepo.notifyDatabaseSwitchedInstance() },
            )
            assertTrue(switched1)
            assertEquals(dbVersionBefore + 1L, controller.databaseVersion.value)
            assertTrue(playbackRepo.changeVersion.value > versionBeforeSwitch)

            Thread.sleep(50)
            stopWorkers.set(true)
            workers.forEach { it.join(3_000) }

            assertTrue(errors.isEmpty(), "expected zero concurrency errors, got: ${errors.map { it.stackTraceToString() }}")
            assertEquals(1, smbRepo.loadAll().size)
            assertEquals(1, webDavRepo.loadAll().size)
            assertEquals("ep1.mkv", playbackRepo.getByMediaKey("webdav:c1:/ep1.mkv")?.title)
            assertTrue(fileFor(DatabaseLocationStore.EXTERNAL).exists())
        } finally {
            controller.closeForTest()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `switchLocation handles non-existent source database file under writeLock and bumps versions`() = runBlocking {
        val tempRoot = Files.createTempDirectory("uvu-db-empty-switch-").toFile()
        val controller = ManagedDatabaseSwitchController()
        try {
            val location = AtomicReference(DatabaseLocationStore.INTERNAL)
            fun fileFor(loc: String): File = File(tempRoot, if (loc == DatabaseLocationStore.INTERNAL) "internal/uvu_pure.db" else "external/uvu_pure.db")

            val accessor = object : DatabaseAccessor {
                override fun <T> withDatabase(block: (UvuPureDatabase) -> T): T =
                    controller.withDatabase(
                        openDatabase = { openFileDb(fileFor(location.get())) },
                        block = block,
                    )
            }
            val playbackRepo = PlaybackRecordRepositoryImpl.forAccessor(accessor)
            // Note: DB has never been opened yet, so internal/uvu_pure.db does NOT exist!
            val beforeChange = playbackRepo.changeVersion.value

            val switched = controller.switchLocation(
                currentLocation = { location.get() },
                targetLocation = DatabaseLocationStore.EXTERNAL,
                databaseFileFor = ::fileFor,
                verifyFile = { _ -> },
                commitLocation = { loc -> location.set(loc); true },
                openDatabase = { openFileDb(fileFor(location.get())) },
                onSwitched = { playbackRepo.notifyDatabaseSwitchedInstance() },
            )
            assertTrue(switched)
            assertEquals(DatabaseLocationStore.EXTERNAL, location.get())
            assertEquals(1L, controller.databaseVersion.value)
            assertEquals(beforeChange + 1L, playbackRepo.changeVersion.value)

            // Subsequent writes land directly in EXTERNAL database
            playbackRepo.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = "local:/test.mkv",
                    source_kind = "LOCAL",
                    url = "/test.mkv",
                    content_uri = null,
                    title = "test.mkv",
                    position_ms = 5_000L,
                    duration_ms = 50_000L,
                    watch_progress = 0.1,
                    is_completed = 0L,
                    last_played_at = nextPlaybackWriteTimestamp(),
                ),
            )
            assertEquals(1L, playbackRepo.count())
            assertTrue(fileFor(DatabaseLocationStore.EXTERNAL).exists())
        } finally {
            controller.closeForTest()
            tempRoot.deleteRecursively()
        }
    }
}
