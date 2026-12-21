package io.github.beingnoability.uvuplayer.ui.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract 8: PlaybackTempFileSession 每会话目录、原子写入计数、延迟删除与递归统计清理测试。
 */
class PlaybackTempFileSessionTest {

    @Test
    fun `files live inside play_session dir and closeSession deletes immediately when no active writers`(): Unit = runBlocking {
        val root = Files.createTempDirectory("uvu-playback-temp-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val unrelated = File(root, "system-ca-bundle.pem").apply { writeBytes(ByteArray(128)) }
            val session = PlaybackTempFileSession(root, sessionId = 42L, cleanupScope = scope)
            assertTrue(session.sessionDirName in PlaybackTempFileSession.activeSessionDirNames)

            val lease1 = session.newFile("sub_import", "SRT")
            lease1.file.writeBytes(ByteArray(100))
            assertEquals(session.sessionDir, lease1.file.parentFile)
            assertEquals("sub_import_0.srt", lease1.file.name)
            assertEquals(1L, session.activeWriterCount())
            lease1.close()

            val lease2 = session.newFile("sub_auto", "../ASS")
            lease2.file.writeBytes(ByteArray(250))
            assertEquals("sub_auto_1.ass", lease2.file.name)
            lease2.close()
            assertEquals(0L, session.activeWriterCount())

            assertEquals(350L, PlaybackTempFileSession.totalCacheBytes(root))

            val cleanupJob = session.closeSession()
            assertNotNull(cleanupJob)
            cleanupJob.join()

            assertFalse(session.sessionDir.exists())
            assertFalse(session.sessionDirName in PlaybackTempFileSession.activeSessionDirNames)
            assertTrue(unrelated.exists(), "Unrelated cache files must never be touched")
            assertEquals(0L, PlaybackTempFileSession.totalCacheBytes(root))
            assertFailsWith<IllegalStateException> { session.newFile("sub_auto", "srt") }
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `active writer defers deletion until final lease closes and clearInactiveCache skips active sessions`() = runBlocking {
        val root = Files.createTempDirectory("uvu-playback-late-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // Stale orphaned session from previous crashed process + legacy scattered temp file + unrelated file
            val orphanedDir = File(root, "play_session_oldcrash").apply { mkdirs() }
            File(orphanedDir, "sub_auto_0.srt").writeBytes(ByteArray(400))
            val legacyTemp = File(root, "sub_import_legacy_0.ass").apply { writeBytes(ByteArray(200)) }
            val unrelated = File(root, "system-ca-bundle.pem").apply { writeBytes(ByteArray(999)) }

            val activeSession = PlaybackTempFileSession(root, sessionId = 99L, cleanupScope = scope)
            val slowLease = activeSession.newFile("sub_auto", "srt")
            slowLease.file.writeBytes(ByteArray(300))

            // totalCacheBytes recursively sums active + orphaned + legacy temp files, excluding unrelated files
            assertEquals(900L, PlaybackTempFileSession.totalCacheBytes(root))

            // Close session while slow writer is still active -> deletion deferred, directory stays protected!
            assertNull(activeSession.closeSession())
            assertTrue(activeSession.sessionDir.exists())
            assertTrue(activeSession.sessionDirName in PlaybackTempFileSession.activeSessionDirNames)

            // clearInactiveCache cleans orphanedDir + legacyTemp while SKIPPING activeSession!
            PlaybackTempFileSession.clearInactiveCache(root)
            assertFalse(orphanedDir.exists())
            assertFalse(legacyTemp.exists())
            assertTrue(unrelated.exists())
            assertTrue(activeSession.sessionDir.exists(), "Active session dir must be skipped by clearInactiveCache")
            assertEquals(300L, PlaybackTempFileSession.totalCacheBytes(root))

            // Final lease closes (idempotent on double close) -> triggers async deletion exactly once!
            slowLease.close()
            slowLease.close()
            val lateJob = requireNotNull(activeSession.cleanupJobOrNull())
            lateJob.join()

            assertFalse(activeSession.sessionDir.exists())
            assertFalse(activeSession.sessionDirName in PlaybackTempFileSession.activeSessionDirNames)
            assertEquals(0L, PlaybackTempFileSession.totalCacheBytes(root))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun `concurrent writers racing with closeSession never leak directory or throw imbalance`() = runBlocking {
        val root = Files.createTempDirectory("uvu-playback-race-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            repeat(20) { round ->
                val session = PlaybackTempFileSession(root, sessionId = 10_000L + round, cleanupScope = scope)
                val startGate = CountDownLatch(1)
                val workers = (0 until 4).map { idx ->
                    Thread {
                        startGate.await(5, TimeUnit.SECONDS)
                        repeat(10) {
                            val lease = runCatching { session.newFile("sub_auto_$idx", "srt") }.getOrNull()
                            if (lease != null) {
                                try {
                                    lease.file.writeText("subtitle-$idx")
                                } finally {
                                    lease.close()
                                }
                            }
                        }
                    }.apply { start() }
                }
                val closer = Thread {
                    startGate.await(5, TimeUnit.SECONDS)
                    Thread.yield()
                    session.closeSession()
                }.apply { start() }

                startGate.countDown()
                workers.forEach { it.join(5_000) }
                closer.join(5_000)

                session.cleanupJobOrNull()?.join()
                assertFalse(session.sessionDir.exists(), "Session dir must be cleaned after all writers exit (round=$round)")
                assertFalse(session.sessionDirName in PlaybackTempFileSession.activeSessionDirNames)
            }
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
