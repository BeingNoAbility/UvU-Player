package io.github.beingnoability.uvuplayer.ui.browser

import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderCoverEngineTest {

    private val validJpegBytes = ByteArray(24) { idx ->
        when (idx) {
            0 -> 0xFF.toByte()
            1 -> 0xD8.toByte()
            2 -> 0xFF.toByte()
            3 -> 0xE0.toByte()
            else -> 0x11
        }
    }

    private val validPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val validWebpBytes = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        0x24, 0x00, 0x00, 0x00,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
        'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), ' '.code.toByte(),
    )

    private class FakeCoverMediaSource(
        override val kind: MediaSourceKind,
        private val responder: suspend (folderPath: String, candidateNames: List<String>, maxBytes: Int) -> ByteArray?,
    ) : MediaSource {
        override val displayName: String = "Fake $kind"
        override suspend fun listFolder(path: String): List<MediaEntry> = emptyList()
        override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia = error("unused")
        override suspend fun testConnection(): Boolean = true
        override suspend fun loadFolderCover(
            folderPath: String,
            candidateNames: List<String>,
            maxBytes: Int,
        ): ByteArray? = responder(folderPath, candidateNames, maxBytes)
        override fun close() = Unit
    }

    @Test
    fun `magic byte validator accepts JPEG PNG WebP and rejects HTML text and truncated payloads`() {
        assertTrue(isSupportedCoverImageBytes(validJpegBytes))
        assertTrue(isSupportedCoverImageBytes(validPngBytes))
        assertTrue(isSupportedCoverImageBytes(validWebpBytes))
        assertFalse(isSupportedCoverImageBytes("<html><body>404</body></html>".toByteArray()))
        assertFalse(isSupportedCoverImageBytes("RIFF1234AVI ".toByteArray()))
        assertFalse(isSupportedCoverImageBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertFalse(isSupportedCoverImageBytes(ByteArray(0)))
    }

    @Test
    fun `rejects oversized payload and spoofed bytes, caches 404 persistently for 24h, and stores hashed filenames`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-cover-test").toFile()
        try {
            val now = 1_700_000_000_000L
            val mem = ConcurrentHashMap<String, String>()
            val calls = AtomicInteger(0)
            val engine = FolderCoverEngine<String>(
                cacheDir = dir,
                memoryGet = { mem[it] },
                memoryPut = { k, v -> mem[k] = v },
                memoryClear = { mem.clear() },
                decodeAndNormalize = { raw -> "img:${raw.size}" to raw },
                decodeDiskCached = { raw -> "disk:${raw.size}" },
                nowMs = { now },
                negativeCacheFlushDebounceMs = 0L,
                maxRawBytes = 1024,
            )

            // 1. Oversized (> maxRawBytes) rejected
            val oversizedSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                calls.incrementAndGet()
                ByteArray(2048) { idx -> if (idx < 3) validJpegBytes[idx] else 0x22 }
            }
            assertNull(engine.loadFolderCover("k:oversized", oversizedSource, "/SecretAnime/Oversized"))
            assertEquals(1, calls.get())

            // 2. Spoofed HTML bytes rejected and negatively cached
            val htmlSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                calls.incrementAndGet()
                "<html>Not Found</html>".toByteArray()
            }
            assertNull(engine.loadFolderCover("k:spoofed", htmlSource, "/SecretAnime/Spoofed"))
            assertEquals(2, calls.get())
            // Repeat call hits 24h negative cache -> 0 extra network probe!
            assertNull(engine.loadFolderCover("k:spoofed", htmlSource, "/SecretAnime/Spoofed"))
            assertEquals(2, calls.get())

            // Persist negative cache & reload in fresh engine instance -> still blocked within 24h
            engine.flushNegativeCacheNowForTest()
            val reloaded = FolderCoverEngine<String>(
                cacheDir = dir,
                memoryGet = { null },
                memoryPut = { _, _ -> },
                memoryClear = {},
                decodeAndNormalize = { raw -> "img:${raw.size}" to raw },
                decodeDiskCached = { raw -> "disk:${raw.size}" },
                nowMs = { now + 1_000L },
                negativeCacheFlushDebounceMs = 0L,
                maxRawBytes = 1024,
            )
            assertNull(reloaded.loadFolderCover("k:spoofed", htmlSource, "/SecretAnime/Spoofed"))
            assertEquals(2, calls.get())

            // Clear negative cache for key (pull-to-refresh) -> allows re-probe
            reloaded.clearNegativeCacheForKeys(listOf("k:spoofed"))
            val goodSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, cands, _ ->
                assertEquals(listOf("folder.jpg", "poster.jpg"), cands)
                calls.incrementAndGet()
                validJpegBytes
            }
            assertEquals("img:${validJpegBytes.size}", reloaded.loadFolderCover("k:spoofed", goodSource, "/SecretPrivateAnimeName"))
            assertEquals(3, calls.get())

            // Disk cache filenames must only be SHA-256 hex, NEVER leaking folder names!
            val diskNames = dir.listFiles()?.map { it.name }.orEmpty()
            assertTrue(diskNames.none { it.contains("Secret", ignoreCase = true) })
            assertTrue(diskNames.any { it.endsWith(".jpg") && it.removeSuffix(".jpg").length == 64 })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `enforces SMB concurrency 1, HTTP concurrency 2, and cancelActiveProbes aborts without negative caching`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-cover-conc").toFile()
        try {
            val engine = FolderCoverEngine<String>(
                cacheDir = dir,
                memoryGet = { null },
                memoryPut = { _, _ -> },
                memoryClear = {},
                decodeAndNormalize = { raw -> "img:${raw.size}" to raw },
                decodeDiskCached = { raw -> "disk:${raw.size}" },
                negativeCacheFlushDebounceMs = 0L,
            )

            // 1. SMB concurrency cap == 1
            val smbActive = AtomicInteger(0)
            val smbMax = AtomicInteger(0)
            val smbSource = FakeCoverMediaSource(MediaSourceKind.SMB) { _, _, _ ->
                val cur = smbActive.incrementAndGet()
                smbMax.accumulateAndGet(cur, ::maxOf)
                delay(40L)
                smbActive.decrementAndGet()
                validJpegBytes
            }
            (1..5).map { i ->
                async(Dispatchers.IO) { engine.loadFolderCover("smb:$i", smbSource, "/dir$i") }
            }.awaitAll()
            assertEquals(1, smbMax.get(), "SMB probe concurrency must never exceed 1")

            // 2. HTTP/WebDAV concurrency cap == 2
            val httpActive = AtomicInteger(0)
            val httpMax = AtomicInteger(0)
            val httpSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                val cur = httpActive.incrementAndGet()
                httpMax.accumulateAndGet(cur, ::maxOf)
                delay(40L)
                httpActive.decrementAndGet()
                validJpegBytes
            }
            (1..6).map { i ->
                async(Dispatchers.IO) { engine.loadFolderCover("http:$i", httpSource, "/hdir$i") }
            }.awaitAll()
            assertTrue(httpMax.get() in 1..2, "HTTP probe concurrency must be capped at 2 (got ${httpMax.get()})")

            // 3. cancelActiveProbes aborts in-flight probe without poisoning negative cache
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<ByteArray?>()
            val blockingSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                entered.complete(Unit)
                gate.await()
            }
            val inFlightJob = async(Dispatchers.IO) {
                engine.loadFolderCover("cancel:key", blockingSource, "/blocking")
            }
            entered.await()
            engine.cancelActiveProbes()
            assertNull(inFlightJob.await())

            // Re-probing the cancelled key must NOT be negatively cached!
            val fastSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ -> validPngBytes }
            val recovered = engine.loadFolderCover("cancel:key", fastSource, "/blocking")
            assertNotNull(recovered)

            // 4. Transient network error (IOException / 429 / 5xx) must NOT write 24h negative cache!
            val transientAttempts = AtomicInteger(0)
            val flakySource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                if (transientAttempts.incrementAndGet() == 1) {
                    throw java.io.IOException("simulated HTTP 429")
                }
                validJpegBytes
            }
            assertNull(engine.loadFolderCover("flaky:key", flakySource, "/flaky"))
            assertEquals(1, transientAttempts.get())
            assertNotNull(engine.loadFolderCover("flaky:key", flakySource, "/flaky"))
            assertEquals(2, transientAttempts.get())

            // 5. Leader cancellation must NOT fail an active peer waiter waiting on the same key
            // Repeat across 25 tight rounds to catch races between created.cancel() and inFlight.remove().
            repeat(25) { round ->
                val leaderEntered = CompletableDeferred<Unit>()
                val leaderHold = CompletableDeferred<ByteArray?>()
                val probeCalls = AtomicInteger(0)
                val peerSource = FakeCoverMediaSource(MediaSourceKind.WEBDAV) { _, _, _ ->
                    if (probeCalls.incrementAndGet() == 1) {
                        leaderEntered.complete(Unit)
                        leaderHold.await()
                    } else {
                        validPngBytes
                    }
                }
                val key = "peer:key:$round"
                val leaderJob = async(Dispatchers.IO) { engine.loadFolderCover(key, peerSource, "/peer/$round") }
                leaderEntered.await()
                val waiterJob = async(Dispatchers.IO) { engine.loadFolderCover(key, peerSource, "/peer/$round") }
                delay(5L)
                leaderJob.cancel()
                val waiterResult = waiterJob.await()
                assertNotNull(waiterResult, "Active peer waiter must take over probe when leader cancels (round=$round)")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
