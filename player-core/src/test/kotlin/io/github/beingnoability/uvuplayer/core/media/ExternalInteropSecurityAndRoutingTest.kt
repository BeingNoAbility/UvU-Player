package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.media3.ContainerProbeResult
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.ui.player.PlaybackProgressCoordinator
import io.github.beingnoability.uvuplayer.ui.player.PreparedEpisodeInfo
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

class ExternalInteropSecurityAndRoutingTest {

    @After
    fun tearDown() {
        ExternalLaunchSessionRegistry.clearAllForTesting()
    }

    @Test
    fun `ExternalUriSecurityPolicy blocks private app dirs, system dirs, and symlink escape`() {
        val pkg = "io.github.beingnoability.uvuplayer"
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/data/data/$pkg/databases/uvu.db", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/data/user/0/$pkg/files/secret", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/data/user_de/0/$pkg/shared_prefs/a.xml", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/storage/emulated/0/Android/data/$pkg/files/uvu.db", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/storage/1234-5678/Android/obb/$pkg/main.obb", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/proc/self/environ", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/sys/class/net", pkg))
        assertTrue(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/dev/urandom", pkg))
        assertFalse(ExternalUriSecurityPolicy.isForbiddenPrivatePath("/storage/emulated/0/Movies/ep01.mkv", pkg))

        val rootDir = Files.createTempDirectory("uvu_sec_test").toFile()
        try {
            val mediaDir = File(rootDir, "movies").apply { mkdirs() }
            val privateDir = File(rootDir, "private_app").apply { mkdirs() }
            val videoFile = File(mediaDir, "ep01.mkv").apply { writeText("video") }
            val safeSub = File(mediaDir, "ep01.ass").apply { writeText("sub") }
            val secretFile = File(privateDir, "uvu.db").apply { writeText("secret") }
            val symlinkEscape = File(mediaDir, "ep01.srt")
            Files.createSymbolicLink(symlinkEscape.toPath(), secretFile.toPath())

            val privatePrefixes = listOf(privateDir.canonicalPath)
            assertNotNull(ExternalUriSecurityPolicy.validateLocalFilePath(videoFile.path, pkg, privatePrefixes))
            assertNull(ExternalUriSecurityPolicy.validateLocalFilePath(secretFile.path, pkg, privatePrefixes))
            assertNull(ExternalUriSecurityPolicy.validateLocalFilePath(symlinkEscape.path, pkg, privatePrefixes))

            val canonicalParent = mediaDir.canonicalFile
            assertNotNull(ExternalUriSecurityPolicy.validateSiblingFile(safeSub, canonicalParent, pkg, privatePrefixes))
            assertNull(ExternalUriSecurityPolicy.validateSiblingFile(symlinkEscape, canonicalParent, pkg, privatePrefixes))
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `ExternalUriSecurityPolicy strips url secrets and verifies same-origin tuple`() {
        val raw = "https://alice:s3cr3t@cdn.example.com:8443/anime/Season%201/ep01.mkv?token=abc&sign=xyz#t=10"
        assertEquals(
            "https://cdn.example.com:8443/anime/Season%201/ep01.mkv",
            ExternalUriSecurityPolicy.stripUrlSecrets(raw),
        )
        assertEquals(
            "anime/Season 1/ep01.mkv",
            ExternalUriSecurityPolicy.extractExternalLogicalPath(raw),
        )
        assertTrue(
            ExternalUriSecurityPolicy.sameOriginSchemeHostPort(
                "https://Example.COM:443/a.m3u8",
                "davs://example.com/b.srt",
            ),
        )
        assertFalse(
            ExternalUriSecurityPolicy.sameOriginSchemeHostPort(
                "https://example.com/a.m3u8",
                "http://example.com/b.srt",
            ),
        )
        assertFalse(
            ExternalUriSecurityPolicy.sameOriginSchemeHostPort(
                "https://example.com:443/a.m3u8",
                "https://example.com:8443/b.srt",
            ),
        )
    }

    @Test
    fun `ExternalHeaderSanitizer enforces allowlist, denylist, CRLF protection, and size limits`() {
        val parsed = ExternalHeaderSanitizer.parseAlternatingArray(
            arrayOf(
                "User-Agent", "TestAgent/1.0",
                "Referer", "https://origin.example/",
                "X-Emby-Token", "tok123",
                "Host", "evil.example",
                "Range", "bytes=0-1",
                "Proxy-Authorization", "Basic xxx",
                "Cookie", "a=1\r\nInjected: bad",
                "Authorization", "Bearer ok_token",
                "Custom-Not-X", "ignored",
            ),
        )
        assertEquals("TestAgent/1.0", parsed["User-Agent"])
        assertEquals("https://origin.example/", parsed["Referer"])
        assertEquals("tok123", parsed["X-Emby-Token"])
        assertEquals("Bearer ok_token", parsed["Authorization"])
        assertFalse(parsed.containsKey("Host"))
        assertFalse(parsed.containsKey("Range"))
        assertFalse(parsed.containsKey("Proxy-Authorization"))
        assertFalse(parsed.containsKey("Cookie"))
        assertFalse(parsed.containsKey("Custom-Not-X"))

        // Enforces 32-header cap
        val many = (1..40).associate { "X-Header-$it" to "v$it" }
        assertEquals(ExternalHeaderSanitizer.MAX_HEADERS, ExternalHeaderSanitizer.sanitize(many).size)
    }

    @Test
    fun `DirectNetworkUriParser parses smb, webdav, and http-auth links and prevents path-prefix spoofing`() {
        val smb = DirectNetworkUriParser.parse("smb://WORKGROUP;bob:p%40ss@NAS.LOCAL:445/Media/Anime/ep01.mkv")
            as ParsedDirectNetworkUri.Smb
        assertEquals("WORKGROUP", smb.domain)
        assertEquals("bob", smb.username)
        assertEquals("p@ss", smb.password)
        assertEquals("Media", smb.share)
        assertEquals("Anime/ep01.mkv", smb.relativePath)
        assertEquals("smb://NAS.LOCAL/Media/Anime/ep01.mkv", smb.sanitizedUrl)
        assertTrue(smb.hasInlineCredentials)

        // Blocks traversal & encoded slash
        assertNull(DirectNetworkUriParser.parse("smb://nas.local/Media/../secret/file.mkv"))
        assertNull(DirectNetworkUriParser.parse("webdavs://nas.local/dav%2F..%2Fadmin/file.mkv"))

        // Saved SMB matching ignores share case & rejects URLs with inline credentials
        val savedSmb = SmbConnection(
            id = "smb-1", name = "Home NAS", host = "nas.local", port = 445,
            share = "media", username = "u", password = "p",
        )
        assertNull(DirectNetworkUriParser.matchSavedSmbConnection(smb, listOf(savedSmb)))
        val smbNoCreds = DirectNetworkUriParser.parse("smb://NAS.local/MEDIA/ep02.mkv") as ParsedDirectNetworkUri.Smb
        assertEquals("smb-1", DirectNetworkUriParser.matchSavedSmbConnection(smbNoCreds, listOf(savedSmb))?.id)

        // Saved WebDAV matching enforces strict directory boundary (/dav must NOT match /dav2)
        val savedDav = WebDavConnection(
            id = "wd-1", name = "OpenList", baseUrl = "https://nas.example/dav",
            username = "u", password = "p",
        )
        val davSpoof = DirectNetworkUriParser.parse("webdavs://nas.example/dav2/ep01.mkv") as ParsedDirectNetworkUri.WebDavOrHttpAuth
        assertNull(DirectNetworkUriParser.matchSavedWebDavConnection(davSpoof, listOf(savedDav)))

        val davValid = DirectNetworkUriParser.parse("davs://NAS.EXAMPLE:443/dav/Anime/ep01.mkv") as ParsedDirectNetworkUri.WebDavOrHttpAuth
        assertEquals("wd-1", DirectNetworkUriParser.matchSavedWebDavConnection(davValid, listOf(savedDav))?.id)

        // HTTP Basic inline credentials extracted to memory header and stripped from playbackUrl
        val httpAuth = DirectNetworkUriParser.parse("https://user:pass@files.example/v/ep01.mkv?sig=1")
            as ParsedDirectNetworkUri.WebDavOrHttpAuth
        assertEquals("https://files.example/v/ep01.mkv?sig=1", httpAuth.playbackUrl)
        assertEquals("https://files.example/v/ep01.mkv", httpAuth.sanitizedUrl)
        assertTrue(httpAuth.authorizationHeader?.startsWith("Basic ") == true)

        // Unencoded brackets, spaces, pipes, and Unicode in external URLs must parse cleanly
        val unencodedHttp = DirectNetworkUriParser.parse("https://cdn.example/Anime/[TestGroup] 番剧 01 | 1080p.mkv?token=1")
            as ParsedDirectNetworkUri.WebDavOrHttpAuth
        assertEquals("[TestGroup] 番剧 01 | 1080p.mkv", unencodedHttp.fileName)
        assertTrue(unencodedHttp.playbackUrl.startsWith("https://cdn.example/Anime/%5BTestGroup%5D%20"))
        assertTrue(unencodedHttp.playbackUrl.endsWith("?token=1"))

        val unencodedSmb = DirectNetworkUriParser.parse("smb://nas.local/Media/[Group] Show 01.mkv")
            as ParsedDirectNetworkUri.Smb
        assertEquals("[Group] Show 01.mkv", unencodedSmb.relativePath)
    }

    @Test
    fun `ExternalLaunchSessionRegistry isolates ephemeral SMB by token and distinguishes query-differentiated episodes`() {
        val adminConn = SmbConnection(
            id = "e1", name = "share", host = "nas.local", share = "share",
            username = "admin", password = "secret",
        )
        val guestConn = SmbConnection(
            id = "e2", name = "share", host = "nas.local", share = "share",
            username = "", password = "",
        )
        val url = "smb://nas.local/share/ep01.mkv"
        val tokenAdmin = ExternalLaunchSessionRegistry.register(
            mainOriginUrl = url,
            ephemeralDirectSource = EphemeralDirectSource.Smb(adminConn, "ep01.mkv", url),
        )
        val tokenGuest = ExternalLaunchSessionRegistry.register(
            mainOriginUrl = url,
            ephemeralDirectSource = EphemeralDirectSource.Smb(guestConn, "ep01.mkv", url),
        )
        assertEquals("admin", ExternalLaunchSessionRegistry.getEphemeralSmb(tokenAdmin, url)?.connection?.username)
        assertEquals("", ExternalLaunchSessionRegistry.getEphemeralSmb(tokenGuest, url)?.connection?.username)
        assertNull(ExternalLaunchSessionRegistry.getEphemeralSmb("wrong-token", url))

        val ep1Token = ExternalLaunchSessionRegistry.register(mainOriginUrl = "https://host.example/stream?id=101")
        val ep1Session = ExternalLaunchSessionRegistry.get(ep1Token)!!
        assertTrue(ep1Session.matchesMainItem("https://host.example/stream?id=101"))
        assertFalse(ep1Session.matchesMainItem("https://host.example/stream?id=102"))
    }

    @Test
    fun `ExternalLaunchSessionRegistry enforces LRU eviction, temp cleanup, and same-origin headers`() {
        val dirs = (1..5).map { Files.createTempDirectory("uvu_sess_$it").toFile() }
        try {
            val tokens = dirs.mapIndexed { idx, dir ->
                ExternalLaunchSessionRegistry.register(
                    mainOriginUrl = "https://cdn.example/video_$idx.mp4",
                    headers = mapOf("Referer" to "https://ref.example/"),
                    tempStagingDir = dir,
                )
            }
            // Eldest session #0 was evicted when #4 (5th) was added; its staging dir was deleted
            assertNull(ExternalLaunchSessionRegistry.get(tokens[0]))
            assertFalse(dirs[0].exists())

            val latest = ExternalLaunchSessionRegistry.get(tokens[4])!!
            assertEquals("https://ref.example/", latest.headersForUrl("https://cdn.example/sub.srt")["Referer"])
            assertTrue(latest.headersForUrl("https://other-cdn.example/sub.srt").isEmpty())

            ExternalLaunchSessionRegistry.release(tokens[4])
            assertFalse(dirs[4].exists())
        } finally {
            dirs.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun `PlaybackEngineRouter routes HLS and DASH directly to Media3`() {
        val hls = PlaybackEngineRouter.decide(
            preference = EnginePreference.AUTO,
            probe = ContainerProbeResult(),
            hdrCaps = DisplayHdrCapabilities(),
            displayName = "Episode 1",
            urlOrPath = "https://stream.example/live/master.m3u8?token=abc",
        )
        assertEquals(PlaybackEngineKind.MEDIA3, hls.engineKind)
        assertTrue(PlaybackEngineRouter.isAdaptiveStreamingMedia("https://stream.example/manifest.mpd?foo=1"))
    }

    @Test
    fun `PlaybackProgressCoordinator gives external from_start and short explicit position priority over local history`() = runBlocking {
        val fakeRepo = object : PlaybackRecordRepository {
            override suspend fun listAll(): List<PlaybackRecord> = emptyList()
            override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord = PlaybackRecord(
                id = 1L, media_key = mediaKey, source_kind = "EXTERNAL", url = "https://a.example/ep1.mp4",
                content_uri = null, title = "ep1", position_ms = 120_000L, duration_ms = 1_400_000L,
                watch_progress = 0.08, is_completed = 0L, last_played_at = 1L,
            )
            override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> = emptyMap()
            override suspend fun upsert(record: PlaybackRecord) {}
            override suspend fun updatePosition(mediaKey: String, positionMs: Long, watchProgress: Double, lastPlayedAt: Long) {}
            override suspend fun finishPlayback(mediaKey: String, positionMs: Long, durationMs: Long, watchProgress: Double, isCompleted: Long, lastPlayedAt: Long) {}
            override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> = emptyList()
            override suspend fun deleteByKey(mediaKey: String) {}
            override suspend fun deleteByPrefix(prefix: String) {}
            override suspend fun deleteAll() {}
            override suspend fun count(): Long = 1L
        }
        val coordinator = PlaybackProgressCoordinator(fakeRepo)
        val prepared = PreparedEpisodeInfo(
            playUrl = "https://a.example/ep1.mp4",
            recordUrl = "https://a.example/ep1.mp4",
            recordKey = "ext:https://a.example/ep1.mp4",
            recordTitle = "ep1",
            playTitle = "ep1",
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = null,
            mediaKey = "ext:https://a.example/ep1.mp4",
            sourceKind = MediaSourceKind.EXTERNAL,
            providerId = "EXTERNAL",
            fileSizeBytes = null,
            metadataBag = null,
            initialPositionMs = 0L,
        )
        // from_start=true -> explicitResumeMs = 0L -> must NOT resume from local 120_000L
        assertNull(coordinator.readResumePositionMs(prepared, explicitResumeMs = 0L))
        // Explicit position <= 5s -> must NOT be dropped by >5_000L guard and must beat local 120_000L
        assertEquals(2_000L, coordinator.readResumePositionMs(prepared, explicitResumeMs = 2_000L))
        // No explicit position -> falls back to local history when recordHistoryEnabled = true
        assertEquals(120_000L, coordinator.readResumePositionMs(prepared, explicitResumeMs = null))
    }
}
