package io.github.beingnoability.uvuplayer.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPlaybackHostAndParserTest {

    @After
    fun tearDown() {
        ActivePlayerHostCoordinator.resetForTesting()
    }

    @Test
    fun `ActivePlayerHostCoordinator serially preempts previous host and awaits multi-hop releases`() = runBlocking {
        val host1Release = CompletableDeferred<Unit>()
        var host1Preempted = false
        val host1 = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> {
                host1Preempted = true
                return host1Release
            }
        }
        val host2 = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> = CompletableDeferred(Unit)
        }

        ActivePlayerHostCoordinator.claimHost(host1)
        assertFalse(host1Preempted)

        ActivePlayerHostCoordinator.claimHost(host2)
        assertTrue(host1Preempted)

        var awaitFinished = false
        val waiter = async {
            ActivePlayerHostCoordinator.awaitPreviousRelease(timeoutMs = 2_000L)
            awaitFinished = true
        }
        delay(60)
        assertFalse(awaitFinished)

        host1Release.complete(Unit)
        waiter.await()
        assertTrue(awaitFinished)

        // Late releaseHost from old host1 must NOT clear newer host2
        var host2Preempted = false
        val host2Tracked = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> {
                host2Preempted = true
                return CompletableDeferred(Unit)
            }
        }
        val host3 = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> = CompletableDeferred(Unit)
        }
        ActivePlayerHostCoordinator.claimHost(host2Tracked)
        ActivePlayerHostCoordinator.releaseHost(host1.hostId)
        ActivePlayerHostCoordinator.claimHost(host3)
        assertTrue(host2Preempted)

        // Verify A -> B -> C rapid preemption waits for BOTH A and B releases
        val relA = CompletableDeferred<Unit>()
        val relB = CompletableDeferred<Unit>()
        val hostA = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> = relA
        }
        val hostB = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> = relB
        }
        val hostC = object : ManagedPlayerHost {
            override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()
            override fun preemptForNewHost(): Deferred<Unit> = CompletableDeferred(Unit)
        }
        ActivePlayerHostCoordinator.claimHost(hostA)
        ActivePlayerHostCoordinator.claimHost(hostB)
        ActivePlayerHostCoordinator.claimHost(hostC)
        var multiDone = false
        val multiWaiter = async {
            ActivePlayerHostCoordinator.awaitPreviousRelease(timeoutMs = 2_000L)
            multiDone = true
        }
        relB.complete(Unit)
        delay(50)
        assertFalse(multiDone) // Still waiting for hostA!
        relA.complete(Unit)
        multiWaiter.await()
        assertTrue(multiDone)
    }

    @Test
    fun `extractSharedUrlString accepts valid network media URLs and rejects plain text or local schemes`() {
        assertEquals(
            "https://cdn.example.com/anime/ep01.m3u8?token=1",
            ExternalPlaybackIntentParser.extractSharedUrlString("Watch this: https://cdn.example.com/anime/ep01.m3u8?token=1."),
        )
        assertEquals(
            "smb://nas.local/Media/ep01.mkv",
            ExternalPlaybackIntentParser.extractSharedUrlString("smb://nas.local/Media/ep01.mkv"),
        )
        assertEquals(
            "webdavs://nas.example/dav/ep01.mkv",
            ExternalPlaybackIntentParser.extractSharedUrlString("webdavs://nas.example/dav/ep01.mkv"),
        )
        assertEquals(
            "https://cdn.example.com/anime/[SubGroup]Show01.mkv",
            ExternalPlaybackIntentParser.extractSharedUrlString("https://cdn.example.com/anime/[SubGroup]Show01.mkv"),
        )
        assertNull(ExternalPlaybackIntentParser.extractSharedUrlString("Hello world without any link"))
        assertNull(ExternalPlaybackIntentParser.extractSharedUrlString("file:///data/user/0/pkg/databases/uvu.db"))
        assertNull(ExternalPlaybackIntentParser.extractSharedUrlString("content://pkg.fileprovider/diag_exports/a.zip"))
    }

    @Test
    fun `resolveSubtitleDisplayNameAndExtension decouples dotted labels from real subtitle extensions`() {
        assertEquals(
            "Chs.Eng" to "ass",
            ExternalPlaybackIntentParser.resolveSubtitleDisplayNameAndExtension(
                explicitLabel = "Chs.Eng",
                explicitFileName = "ep01.ass",
                fallbackName = "stream_sub",
                index = 0,
            ),
        )
        assertEquals(
            "Simplified Chinese" to "srt",
            ExternalPlaybackIntentParser.resolveSubtitleDisplayNameAndExtension(
                explicitLabel = "Simplified Chinese",
                explicitFileName = null,
                fallbackName = "movie.chs.srt",
                index = 1,
            ),
        )
        assertEquals(
            "Chs.Eng" to null,
            ExternalPlaybackIntentParser.resolveSubtitleDisplayNameAndExtension(
                explicitLabel = "Chs.Eng",
                explicitFileName = null,
                fallbackName = "opaque_sub_id",
                index = 2,
            ),
        )
        assertEquals(
            "subtitle_1.srt" to null,
            ExternalPlaybackIntentParser.resolveSubtitleDisplayNameAndExtension(
                explicitLabel = null,
                explicitFileName = null,
                fallbackName = "",
                index = 0,
            ),
        )
    }
}
