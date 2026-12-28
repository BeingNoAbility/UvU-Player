package io.github.beingnoability.uvuplayer.app

import io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun `parseRawQueueUriStringWith preserves hash and query in bare POSIX paths and still obeys file security`() {
        val tempRoot = Files.createTempDirectory("uvu_raw_queue_uri_test").toFile()
        try {
            val mediaDir = File(tempRoot, "Movies").apply { mkdirs() }
            val privateDir = File(tempRoot, "PrivateApp").apply { mkdirs() }
            val specialFile = File(mediaDir, "ep#1?v=2.mkv").apply { writeText("video") }
            val privateFile = File(privateDir, "secret#1.mkv").apply { writeText("secret") }

            val parsedBare = ExternalIntentAuxiliaryParser.parseRawQueueUriStringWith(
                raw = "  ${specialFile.path}  ",
                fromFile = { file -> "FILE:${file.path}" },
                fromUriString = { "URI:$it" },
            )
            assertEquals("FILE:${specialFile.path}", parsedBare)

            val validated = ExternalUriSecurityPolicy.validateLocalFilePath(
                rawPath = specialFile.path,
                packageName = "io.github.beingnoability.uvuplayer",
                privateDirPrefixes = listOf(privateDir.canonicalPath),
            )
            assertNotNull(validated)
            assertEquals("ep#1?v=2.mkv", requireNotNull(validated).name)

            assertNull(
                ExternalUriSecurityPolicy.validateLocalFilePath(
                    rawPath = privateFile.path,
                    packageName = "io.github.beingnoability.uvuplayer",
                    privateDirPrefixes = listOf(privateDir.canonicalPath),
                ),
            )

            val parsedHttp = ExternalIntentAuxiliaryParser.parseRawQueueUriStringWith(
                raw = "https://cdn.example.com/anime/ep01.mkv?id=101#frag",
                fromFile = { file -> "FILE:${file.path}" },
                fromUriString = { "URI:$it" },
            )
            assertEquals("URI:https://cdn.example.com/anime/ep01.mkv?id=101#frag", parsedHttp)
            assertNull(
                ExternalIntentAuxiliaryParser.parseRawQueueUriStringWith(
                    raw = "   ",
                    fromFile = { file -> "FILE:${file.path}" },
                    fromUriString = { "URI:$it" },
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `shouldAllowQueueContentUri enforces zero-IO extra permission while preserving main URI and ClipData`() {
        val mainContent = "content://org.example.filemgr/doc/primary%3AMovies%2Fep01.mkv"
        val mainVariant = "content://org.example.filemgr/doc/primary%3aMovies%2fep01.mkv"
        val siblingContent = "content://org.example.filemgr/doc/primary%3AMovies%2Fep02.mkv"

        // Main URI is always allowed even when fromExtras=true and canRead=false
        var readChecks = 0
        assertTrue(
            ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = mainVariant,
                uri = mainVariant,
                fromExtras = true,
                mainUrl = mainContent,
                mainContentUri = mainContent,
                isSelfOwned = { false },
                canRead = {
                    readChecks++
                    false
                },
            ),
        )
        assertEquals(0, readChecks)

        // Unreadable non-main content:// from extras is skipped via canRead check
        assertFalse(
            ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = siblingContent,
                uri = siblingContent,
                fromExtras = true,
                mainUrl = mainContent,
                mainContentUri = mainContent,
                isSelfOwned = { false },
                canRead = {
                    readChecks++
                    false
                },
            ),
        )
        assertEquals(1, readChecks)

        // Readable non-main content:// from extras is allowed
        assertTrue(
            ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = siblingContent,
                uri = siblingContent,
                fromExtras = true,
                mainUrl = mainContent,
                mainContentUri = mainContent,
                isSelfOwned = { false },
                canRead = { true },
            ),
        )

        // Non-main content:// from ClipData is allowed without extra permission check
        assertTrue(
            ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = siblingContent,
                uri = siblingContent,
                fromExtras = false,
                mainUrl = mainContent,
                mainContentUri = mainContent,
                isSelfOwned = { false },
                canRead = { false },
            ),
        )

        // Self-owned content:// is always rejected
        assertFalse(
            ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = mainContent,
                uri = mainContent,
                fromExtras = false,
                mainUrl = mainContent,
                mainContentUri = mainContent,
                isSelfOwned = { true },
                canRead = { true },
            ),
        )
    }

    @Test
    fun `isSameExternalMediaUri normalizes percent hex case and storage aliases without losing query`() {
        assertTrue(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = "content://com.android.externalstorage.documents/document/primary%3aMovies%2fep01.mkv",
                candContentUri = "content://com.android.externalstorage.documents/document/primary%3aMovies%2fep01.mkv",
                mainUrl = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fep01.mkv",
                mainContentUri = "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fep01.mkv",
            ),
        )

        val legacySdcardPath = listOf("", "sdcard", "Movies", "ep01.mkv").joinToString("/")
        assertTrue(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = legacySdcardPath,
                candContentUri = null,
                mainUrl = "/storage/emulated/0/Movies/ep01.mkv",
                mainContentUri = null,
            ),
        )
        assertTrue(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = "file://$legacySdcardPath",
                candContentUri = null,
                mainUrl = "file:///storage/emulated/0/Movies/ep01.mkv",
                mainContentUri = null,
            ),
        )

        assertTrue(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = "https://cdn.example.com/a%2fb/ep01.mkv?id=101",
                candContentUri = null,
                mainUrl = "https://cdn.example.com/a%2Fb/ep01.mkv?id=101",
                mainContentUri = null,
            ),
        )
        assertFalse(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = "https://cdn.example.com/stream/video?id=101",
                candContentUri = null,
                mainUrl = "https://cdn.example.com/stream/video?id=102",
                mainContentUri = null,
            ),
        )
        assertFalse(
            ExternalIntentAuxiliaryParser.isSameExternalMediaUri(
                candUrl = "https://cdn.example.com/stream/video?token=%2f",
                candContentUri = null,
                mainUrl = "https://cdn.example.com/stream/video?token=%2F",
                mainContentUri = null,
            ),
        )
    }

    @Test
    fun `buildValidatedExternalQueue handles multi-key fallback, unreadable filtering, and safe video_list index`() {
        fun sampleMedia(url: String, title: String, contentUri: String? = null) = PlayableMedia(
            url = url,
            title = title,
            sourceKind = MediaSourceKind.EXTERNAL,
            providerId = ExternalMediaSourceProvider.PROVIDER_ID,
            contentUri = contentUri,
            mediaKey = "external:$url",
        )

        val mainContent = "content://org.any.mgr/doc/1"
        val mainMedia = sampleMedia(mainContent, "ep01.mkv", contentUri = mainContent)

        // 1. Unreadable video_list leaves <= 1 item and returns null when ClipData is empty
        val strippedToNull = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to listOf(mainContent, "content://org.any.mgr/doc/unreadable"),
                ExternalQueueSource.PLAYLIST to emptyList(),
                ExternalQueueSource.ANDROID_PLAYLIST to emptyList(),
                ExternalQueueSource.CLIP_DATA to emptyList(),
            ),
            mainMedia = mainMedia,
            mainOriginUrl = mainContent,
            videoListIndex = null,
        ) { source, raw, _, allowMatch ->
            val allowed = ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = raw,
                uri = raw,
                fromExtras = source != ExternalQueueSource.CLIP_DATA,
                mainUrl = mainMedia.url,
                mainContentUri = mainMedia.contentUri,
                isSelfOwned = { false },
                canRead = { !it.contains("unreadable") },
            )
            if (!allowed) return@buildValidatedExternalQueue null
            val isMain = allowMatch && ExternalIntentAuxiliaryParser.isSameExternalMediaUri(raw, raw, mainMedia.url, mainMedia.contentUri)
            ResolvedQueueCandidate(sampleMedia(raw, "ep", raw), isMain, null, "ep")
        }
        assertNull(strippedToNull)

        // 2. Unreadable video_list falls back to ClipData videos when valid
        val clipFallback = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to listOf(mainContent, "content://org.any.mgr/doc/unreadable"),
                ExternalQueueSource.PLAYLIST to emptyList(),
                ExternalQueueSource.ANDROID_PLAYLIST to emptyList(),
                ExternalQueueSource.CLIP_DATA to listOf(mainContent, "content://org.any.mgr/doc/2"),
            ),
            mainMedia = mainMedia,
            mainOriginUrl = mainContent,
            videoListIndex = null,
        ) { source, raw, idx, allowMatch ->
            val allowed = ExternalIntentAuxiliaryParser.shouldAllowQueueContentUri(
                rawUriString = raw,
                uri = raw,
                fromExtras = source != ExternalQueueSource.CLIP_DATA,
                mainUrl = mainMedia.url,
                mainContentUri = mainMedia.contentUri,
                isSelfOwned = { false },
                canRead = { !it.contains("unreadable") },
            )
            if (!allowed) return@buildValidatedExternalQueue null
            val isMain = allowMatch && ExternalIntentAuxiliaryParser.isSameExternalMediaUri(raw, raw, mainMedia.url, mainMedia.contentUri)
            ResolvedQueueCandidate(sampleMedia(raw, "clip_${idx + 1}.mkv", raw), isMain, null, "clip_${idx + 1}.mkv")
        }
        assertNotNull(clipFallback)
        val clipQueue = requireNotNull(clipFallback)
        assertEquals(2, clipQueue.items.size)
        assertEquals(0, clipQueue.currentIndex)

        // 3. playlist takes priority over android.intent.extra.PLAYLIST and ignores video_list.index
        val mirrorEp02 = sampleMedia("https://mirror-b.example.com/ep02.mkv", "ep02.mkv")
        val playlistPriorityQueue = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to emptyList(),
                ExternalQueueSource.PLAYLIST to listOf("https://cdn.example.com/ep01.mkv", "https://cdn.example.com/ep02.mkv"),
                ExternalQueueSource.ANDROID_PLAYLIST to listOf("https://cdn.example.com/ep98.mkv", "https://cdn.example.com/ep99.mkv"),
                ExternalQueueSource.CLIP_DATA to emptyList(),
            ),
            mainMedia = mirrorEp02,
            mainOriginUrl = mirrorEp02.url,
            videoListIndex = 1,
        ) { _, raw, _, _ ->
            val name = raw.substringAfterLast('/')
            ResolvedQueueCandidate(sampleMedia(raw, name), isMain = false, displayName = null, fileName = name)
        }
        assertNotNull(playlistPriorityQueue)
        val playlistQueue = requireNotNull(playlistPriorityQueue)
        assertEquals(3, playlistQueue.items.size)
        assertEquals(0, playlistQueue.currentIndex)
        assertEquals("https://cdn.example.com/ep01.mkv", playlistQueue.items[1].url)

        // 3b. android.intent.extra.PLAYLIST is used when video_list and playlist are empty
        val androidPlaylistQueue = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to emptyList(),
                ExternalQueueSource.PLAYLIST to emptyList(),
                ExternalQueueSource.ANDROID_PLAYLIST to listOf("https://cdn.example.com/ep01.mkv", "https://cdn.example.com/ep02.mkv"),
                ExternalQueueSource.CLIP_DATA to emptyList(),
            ),
            mainMedia = sampleMedia("https://cdn.example.com/ep02.mkv", "ep02.mkv"),
            mainOriginUrl = "https://cdn.example.com/ep02.mkv",
            videoListIndex = 0,
        ) { _, raw, _, allowMatch ->
            val name = raw.substringAfterLast('/')
            val isMain = allowMatch && raw == "https://cdn.example.com/ep02.mkv"
            ResolvedQueueCandidate(sampleMedia(raw, name), isMain, null, name)
        }
        assertNotNull(androidPlaylistQueue)
        val androidQueue = requireNotNull(androidPlaylistQueue)
        assertEquals(1, androidQueue.currentIndex)
        assertEquals(2, androidQueue.items.size)

        // 4. video_list.index anchors via rawIndex -> filteredIndex mapping ONLY when filename matches
        val mirrorMain = sampleMedia("https://mirror-b.example.com/ep03.mkv", "ep03.mkv")
        val anchoredByIndex = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to listOf(
                    "https://mirror-a.example.com/ep01.mkv",
                    "SKIP_ME",
                    "https://mirror-a.example.com/EP03.MKV",
                ),
            ),
            mainMedia = mirrorMain,
            mainOriginUrl = mirrorMain.url,
            videoListIndex = 2,
        ) { _, raw, _, _ ->
            if (raw == "SKIP_ME") return@buildValidatedExternalQueue null
            val name = raw.substringAfterLast('/')
            ResolvedQueueCandidate(sampleMedia(raw, name), isMain = false, displayName = null, fileName = name)
        }
        assertNotNull(anchoredByIndex)
        val anchored = requireNotNull(anchoredByIndex)
        assertEquals(2, anchored.items.size)
        assertEquals(1, anchored.currentIndex)
        assertEquals(mirrorMain.url, anchored.items[1].url)

        // 5. Mismatching video_list.index MUST NOT silently switch playback to another episode
        val rejectedMismatch = ExternalIntentAuxiliaryParser.buildValidatedExternalQueue(
            sources = listOf(
                ExternalQueueSource.VIDEO_LIST to listOf(
                    "https://mirror-a.example.com/ep01.mkv",
                    "https://mirror-a.example.com/ep05.mkv",
                ),
            ),
            mainMedia = mirrorMain,
            mainOriginUrl = mirrorMain.url,
            videoListIndex = 1,
        ) { _, raw, _, _ ->
            val name = raw.substringAfterLast('/')
            ResolvedQueueCandidate(sampleMedia(raw, name), isMain = false, displayName = null, fileName = name)
        }
        assertNotNull(rejectedMismatch)
        val safeQueue = requireNotNull(rejectedMismatch)
        assertEquals(3, safeQueue.items.size)
        assertEquals(0, safeQueue.currentIndex)
        assertEquals(mirrorMain.url, safeQueue.items[0].url)
    }

    @Test
    fun `formatExternalIntentDiagSummary emits counts and safe keys without leaking URI, path, query, title, host, or headers`() {
        val extraKeys = buildList {
            add("video_list")
            add("android.intent.extra.PLAYLIST")
            add("subs.name")
            add("https://secret.host.invalid/video.mkv?token=supersecret")
            add("/storage/emulated/0/PrivateMovie.mkv")
            add("Authorization=Bearer xyz999")
            add("title=SecretShowName")
            for (i in 1..25) {
                add("extra_key_${i.toString().padStart(2, '0')}")
            }
        }
        val summary = ExternalIntentAuxiliaryParser.formatExternalIntentDiagSummary(
            ExternalIntentDiagSnapshot(
                action = "android.intent.action.VIEW",
                scheme = "content",
                extraKeys = extraKeys,
                videoListCount = 3,
                playlistCount = 2,
                clipVideoCount = 4,
                clipTotalCount = 6,
                resolvedQueueSize = 3,
            ),
        )

        assertTrue(summary.contains("action=android.intent.action.VIEW"))
        assertTrue(summary.contains("scheme=content"))
        assertTrue(summary.contains("android.intent.extra.PLAYLIST"))
        assertTrue(summary.contains("counts(video_list=3, playlist=2, clip_video=4, clip_total=6, resolved_queue=3)"))
        assertTrue(summary.contains("more]"))

        val forbiddenLeaks = listOf(
            "secret.host",
            "supersecret",
            "PrivateMovie",
            "Bearer",
            "xyz999",
            "SecretShowName",
            "video.mkv",
            "/storage/",
            "https://",
            "?",
        )
        for (leak in forbiddenLeaks) {
            assertFalse("Summary leaked forbidden token '$leak': $summary", summary.contains(leak))
        }
    }
}
