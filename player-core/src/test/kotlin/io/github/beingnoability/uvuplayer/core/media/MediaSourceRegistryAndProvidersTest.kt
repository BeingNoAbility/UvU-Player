package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.MpvDetachedFdAccess
import io.github.beingnoability.uvuplayer.core.player.MpvLoadTargetCoordinator
import io.github.beingnoability.uvuplayer.core.player.MpvRemoteFdAccessSession
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSearchScope
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTarget
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTimeout
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.smb.SmbConnectionStore
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackLocator
import io.github.beingnoability.uvuplayer.ui.recent.RecentRecordLaunchResult
import io.github.beingnoability.uvuplayer.ui.recent.prepareRecentRecordLaunch
import io.github.beingnoability.uvuplayer.ui.recent.resolveSourceBadgePresentation
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionStore
import io.github.beingnoability.uvuplayer.webdav.WebDavMediaSourceProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaSourceRegistryAndProvidersTest {

    @Test
    fun `MediaSourceRegistry 默认注册四大内置源且对未知插件返回 null`() {
        val registry = MediaSourceRegistryStore()
        assertNotNull(registry.find("WEBDAV"))
        assertNotNull(registry.find("SMB"))
        assertNotNull(registry.find("LOCAL"))
        assertNotNull(registry.find("CONTENT_URI"))
        assertNotNull(registry.find("EXTERNAL"))
        assertNull(registry.find("EMBY_UNINSTALLED"))

        assertEquals(setOf("content", "smbfd"), registry.registeredRemoteFdSchemes())
    }

    @Test
    fun `MediaSourceRegistry 注册第三方 remoteFdScheme 后 MpvLoadTargetCoordinator 自动放行`() {
        val registry = MediaSourceRegistryStore()
        val pluginProvider = object : MediaSourceProvider {
            override val providerId: String = "PLUGIN_FS"
            override val displayName: String = "插件盘"
            override val remoteFdScheme: String = "pluginfd"
            override suspend fun preparePlayback(context: Context, request: PlaybackPrepareRequest): PreparedPlaybackTarget =
                error("not used")
        }
        registry.register(pluginProvider)
        val schemes = registry.registeredRemoteFdSchemes()
        assertTrue("pluginfd" in schemes)

        val opened = mutableListOf<String>()
        val closed = mutableListOf<Int>()
        val session = object : MpvRemoteFdAccessSession {
            override fun openReadOnly(url: String): Int? = if (url.startsWith("pluginfd://")) 77 else null
            override fun close() = Unit
        }
        val coordinator = MpvLoadTargetCoordinator(
            fdAccess = object : MpvDetachedFdAccess {
                override fun openReadOnly(contentUrl: String): Int {
                    opened += contentUrl
                    return requireNotNull(session.openReadOnly(contentUrl))
                }
                override fun close(fd: Int) {
                    closed += fd
                }
            },
            registeredFdSchemes = schemes,
        )

        var targetPassedToMpv = ""
        coordinator.load("pluginfd://srv1/video.mkv") { targetPassedToMpv = it }
        assertEquals("fdclose://77", targetPassedToMpv)
        assertEquals(listOf("pluginfd://srv1/video.mkv"), opened)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `WebDavSettingsStore 兼容读取并写回原 12 项 webdav DataStore 键名`() = runBlocking {
        val storage = InMemoryStorage()
        storage.putString(WebDavSettingsStore.KEY_DEFAULT_DIRECTORY, "/Anime/")
        storage.putString(WebDavSettingsStore.KEY_SORT_PRESET, WebDavSortPreset.SIZE_DESC.value)
        storage.putBoolean(WebDavSettingsStore.KEY_SHOW_BREADCRUMB, false)
        storage.putBoolean(WebDavSettingsStore.KEY_AUTO_ENTER_SEASON_FOLDER, true)
        storage.putString(WebDavSettingsStore.KEY_SEASON_FOLDER_PATTERN, "S*")
        storage.putBoolean(WebDavSettingsStore.KEY_ENABLE_SEARCH, false)
        storage.putString(WebDavSettingsStore.KEY_SEARCH_SCOPE, WebDavSearchScope.GLOBAL.value)
        storage.putInt(WebDavSettingsStore.KEY_SEARCH_DEPTH_LIMIT, 6)
        storage.putString(WebDavSettingsStore.KEY_SEARCH_TARGETS, "video")
        storage.putInt(WebDavSettingsStore.KEY_SEARCH_TIMEOUT, WebDavSearchTimeout.SECONDS_60.seconds)
        storage.putInt(WebDavSettingsStore.KEY_SEARCH_REQUEST_INTERVAL, 250)
        storage.putInt(WebDavSettingsStore.KEY_SEARCH_MAX_RESULTS, 1000)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WebDavSettingsStore(storage, scope)
            store.awaitLoaded()
            val loaded = store.state.value
            assertEquals("/Anime/", loaded.webdavDefaultDirectory)
            assertEquals(WebDavSortPreset.SIZE_DESC, loaded.webdavSortPreset)
            assertFalse(loaded.webdavShowBreadcrumb)
            assertTrue(loaded.webdavAutoEnterSeasonFolder)
            assertEquals("S*", loaded.webdavSeasonFolderPattern)
            assertFalse(loaded.webdavEnableSearch)
            assertEquals(WebDavSearchScope.GLOBAL, loaded.webdavSearchScope)
            assertEquals(6, loaded.webdavSearchDepthLimit)
            assertEquals(setOf(WebDavSearchTarget.VIDEO), loaded.webdavSearchTargets)
            assertEquals(WebDavSearchTimeout.SECONDS_60, loaded.webdavSearchTimeout)
            assertEquals(250, loaded.webdavSearchRequestInterval)
            assertEquals(1000, loaded.webdavSearchMaxResults)

            store.update { it.copy(webdavDefaultDirectory = "/Movies/", webdavShowBreadcrumb = true) }
            assertEquals("/Movies/", storage.getString(WebDavSettingsStore.KEY_DEFAULT_DIRECTORY))
            assertTrue(storage.getBoolean(WebDavSettingsStore.KEY_SHOW_BREADCRUMB))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `RecentPlayScreen 对未知 providerId 展示插件未安装提示且不误标为外部源`() = runBlocking {
        val registry = MediaSourceRegistryStore()
        val missingBadge = resolveSourceBadgePresentation("EMBY", registry::find)
        assertTrue(missingBadge.providerMissing)
        assertTrue(missingBadge.label.contains("未安装"))
        assertFalse(missingBadge.label.contains("外部"))

        val externalBadge = resolveSourceBadgePresentation("EXTERNAL", registry::find)
        assertFalse(externalBadge.providerMissing)
        assertEquals("外部", externalBadge.label)

        val record = PlaybackRecord(
            id = 1L,
            media_key = "emby:srv1:item99",
            source_kind = "EMBY",
            url = "https://emby.example.test/Videos/99/stream",
            content_uri = null,
            title = "Ep 01",
            position_ms = 12_000L,
            duration_ms = 1_200_000L,
            watch_progress = 0.01,
            is_completed = 0L,
            last_played_at = 1_000L,
        )
        val result = prepareRecentRecordLaunch(record, registry) { _, _ ->
            error("未知 provider 不应被调用")
        }
        val unavailable = assertIs<RecentRecordLaunchResult.Unavailable>(result)
        assertTrue(unavailable.message.contains("来源插件未安装"))
        assertTrue(unavailable.message.contains("EMBY"))
    }

    @Test
    fun `WebDavMediaSourceProvider 准备播放保留同源连接回退并拒绝跨源匹配`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/dav") { exchange ->
                exchange.sendResponseHeaders(206, 0L)
                exchange.responseBody.close()
            }
            start()
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/dav"
            val cipher = FakeCipher()
            val store = InMemoryWebDavStore()
            val repo = WebDavConnectionRepository(store, cipher)
            repo.add(
                WebDavConnection(
                    id = "new-conn",
                    name = "NAS",
                    baseUrl = baseUrl,
                    username = "u1",
                    password = "secret",
                ),
                allowCleartext = true,
            )
            val provider = WebDavMediaSourceProvider()

            // 即使旧 mediaKey 的 connId 已不存在，同源 baseUrl 连接仍能成功回退
            val ok = provider.preparePlaybackWithRepository(
                repo,
                PlaybackPrepareRequest(
                    url = "$baseUrl/Anime/01.mkv",
                    providerId = "WEBDAV",
                    mediaKey = "webdav:deleted-old-id:/Anime/01.mkv",
                    title = "01.mkv",
                ),
            )
            assertEquals("$baseUrl/Anime/01.mkv", ok.url)
            assertTrue(ok.headers["Authorization"]?.startsWith("Basic ") == true)
            assertEquals("WEBDAV", ok.providerId)
            assertEquals(HttpRedirectPolicy.DENY, ok.httpRedirectPolicy)

            // 跨源 URL（不同主机/端口）即使挂着新 connId 也必须被拒绝
            assertFailsWith<IllegalStateException> {
                provider.preparePlaybackWithRepository(
                    repo,
                    PlaybackPrepareRequest(
                        url = "https://evil.attacker.test/dav/Anime/01.mkv",
                        providerId = "WEBDAV",
                        mediaKey = "webdav:new-conn:/Anime/01.mkv",
                    ),
                )
            }
            Unit
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `OpenList 302 签名链经 validateRecentLaunch 零网络预校验与单次探测零401 且同源脏记录自动自愈`() = runBlocking {
        val davHits = java.util.concurrent.atomic.AtomicInteger(0)
        val signedHits = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/openlist/dav") { exchange ->
                davHits.incrementAndGet()
                val path = exchange.requestURI.rawPath.removePrefix("/openlist/dav")
                exchange.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${address.port}/openlist/p$path?sign=fresh-token-123",
                )
                exchange.sendResponseHeaders(302, -1L)
                exchange.close()
            }
            createContext("/openlist/p") { exchange ->
                signedHits.incrementAndGet()
                val query = exchange.requestURI.rawQuery.orEmpty()
                if (query.contains("sign=fresh-token-123")) {
                    exchange.sendResponseHeaders(206, 0L)
                } else {
                    exchange.sendResponseHeaders(401, -1L)
                }
                exchange.responseBody.close()
            }
            start()
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/openlist/dav"
            val canonicalUrl = "$baseUrl/Anime/01.mkv"
            val dirtySignedUrl = "http://127.0.0.1:${server.address.port}/openlist/p/Anime/01.mkv?sign=expired"
            val mediaKey = "webdav:ol1:/openlist/dav/Anime/01.mkv"

            val repo = WebDavConnectionRepository(InMemoryWebDavStore(), FakeCipher())
            repo.add(
                WebDavConnection(
                    id = "ol1",
                    name = "OpenList",
                    baseUrl = baseUrl,
                    username = "agent",
                    password = "pw",
                ),
                allowCleartext = true,
            )
            val provider = WebDavMediaSourceProvider()

            // 1. 从「继续观看」点击启动：validateRecentLaunch 必须 0 次网络请求并返回规范 URL
            val record = PlaybackRecord(
                id = 1L,
                media_key = mediaKey,
                source_kind = "WEBDAV",
                url = canonicalUrl,
                content_uri = null,
                title = "01.mkv",
                position_ms = 60_000L,
                duration_ms = 1_440_000L,
                watch_progress = 0.04,
                is_completed = 0L,
                last_played_at = 1_000L,
            )
            val launchResult = prepareRecentRecordLaunch(record) { _, req ->
                provider.validateRecentLaunchWithRepository(repo, req)
            }
            val ready = assertIs<RecentRecordLaunchResult.Ready>(launchResult)
            assertEquals(canonicalUrl, ready.media.url)
            assertEquals(0, davHits.get(), "validateRecentLaunch 不应发起任何网络探测")
            assertEquals(0, signedHits.get())

            // 2. 进入播放器后 EpisodeLoader 唯一一次调用 preparePlayback -> 仅 1 次 /dav 302 探测
            val prepared = provider.preparePlaybackWithRepository(
                repo,
                PlaybackPrepareRequest(
                    url = ready.media.url,
                    providerId = "WEBDAV",
                    mediaKey = ready.media.mediaKey,
                    title = ready.media.title,
                ),
            )
            assertEquals(1, davHits.get())
            assertTrue(prepared.url.contains("/openlist/p/Anime/01.mkv?sign=fresh-token-123"))
            assertEquals(canonicalUrl, prepared.recordUrl)

            // 3. 历史脏记录（同源但带过期 ?sign= 与 /openlist/p 路径）自动按 mediaKey 自愈回规范路径
            val healedLaunch = provider.validateRecentLaunchWithRepository(
                repo,
                PlaybackPrepareRequest(
                    url = dirtySignedUrl,
                    providerId = "WEBDAV",
                    mediaKey = mediaKey,
                ),
            )
            assertEquals(canonicalUrl, healedLaunch.url)
            assertEquals(canonicalUrl, healedLaunch.recordUrl)
            assertEquals(1, davHits.get(), "自愈预校验仍不发网络请求")

            val healedPrepare = provider.preparePlaybackWithRepository(
                repo,
                PlaybackPrepareRequest(
                    url = dirtySignedUrl,
                    providerId = "WEBDAV",
                    mediaKey = mediaKey,
                ),
            )
            assertEquals(2, davHits.get())
            assertEquals(canonicalUrl, healedPrepare.recordUrl)
            assertTrue(healedPrepare.url.contains("sign=fresh-token-123"))

            // 4. 跨源脏记录即使 mediaKey 指向有效 connId 也必须严格拒绝，严禁自愈放行
            assertFailsWith<IllegalStateException> {
                provider.validateRecentLaunchWithRepository(
                    repo,
                    PlaybackPrepareRequest(
                        url = "http://evil.example.test/openlist/p/Anime/01.mkv?sign=steal",
                        providerId = "WEBDAV",
                        mediaKey = mediaKey,
                    ),
                )
            }

            // 5. 失效连接在启动预校验阶段返回 Unavailable，调用方据此跳过从头播放进度清零
            repo.remove("ol1")
            val brokenLaunch = prepareRecentRecordLaunch(record) { _, req ->
                provider.validateRecentLaunchWithRepository(repo, req)
            }
            assertIs<RecentRecordLaunchResult.Unavailable>(brokenLaunch)
            Unit
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `SmbMediaSourceProvider 支持 SMB 同目录外挂字幕排序下载与 SiblingSubtitleLoader 委托`() = runBlocking {
        val cipher = FakeCipher()
        val smbStore = InMemorySmbStore()
        val smbRepo = SmbConnectionRepository(smbStore, cipher)
        smbRepo.add(
            SmbConnection(
                id = "smb1",
                name = "Home NAS",
                host = "192.168.1.10",
                port = 445,
                share = "Anime",
                username = "u",
                password = "p",
            ),
        )

        var listedDir = ""
        val subtitleFiles = mapOf(
            "Show/Ep01.sc.ass" to "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,简体字幕",
            "Show/Ep01.tc.ass" to "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,繁體字幕",
            "Show/Ep01.srt" to "1\n00:00:01,000 --> 00:00:03,000\nExact",
            "Show/Other.srt" to "1\n00:00:01,000 --> 00:00:03,000\nOther",
        )
        val smbProvider = SmbMediaSourceProvider(
            testRepository = smbRepo,
            sourceFactory = { _ ->
                object : MediaSource {
                    override val kind: MediaSourceKind = MediaSourceKind.SMB
                    override val displayName: String = "FakeSMB"
                    override suspend fun listFolder(path: String): List<MediaEntry> = emptyList()
                    override suspend fun listFolderAll(path: String): List<MediaEntry> {
                        listedDir = path
                        return listOf(
                            MediaEntry("Ep01.mkv", "Show/Ep01.mkv", isDirectory = false),
                            MediaEntry("Ep01.srt", "Show/Ep01.srt", isDirectory = false),
                            MediaEntry("Ep01.tc.ass", "Show/Ep01.tc.ass", isDirectory = false),
                            MediaEntry("Ep01.sc.ass", "Show/Ep01.sc.ass", isDirectory = false),
                            MediaEntry("Other.srt", "Show/Other.srt", isDirectory = false),
                            MediaEntry("SubDir", "Show/SubDir", isDirectory = true),
                        )
                    }
                    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia = error("unused")
                    override suspend fun testConnection(): Boolean = true
                    override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean {
                        val content = subtitleFiles[path] ?: return false
                        dest.writeText(content)
                        return true
                    }
                    override fun close() = Unit
                }
            },
        )

        val autoSc = smbProvider.listSiblingSubtitlesWithRepo(
            repo = smbRepo,
            mediaKey = "smb:smb1:Show/Ep01.mkv",
            videoTitle = "Ep01.mkv",
            preference = "sc",
        )
        assertEquals("Show", listedDir)
        assertEquals(listOf("Ep01.sc.ass", "Ep01.tc.ass", "Ep01.srt"), autoSc.map { it.displayName })

        val registry = MediaSourceRegistryStore { listOf(smbProvider) }
        val loader = SiblingSubtitleLoader(context = null, registry = registry)
        val viaLoaderAll = loader.listAllSubtitles(mediaKey = "smb:smb1:Show/Ep01.mkv", contentUri = null)
        assertEquals(
            listOf("Ep01.sc.ass", "Ep01.srt", "Ep01.tc.ass", "Other.srt"),
            viaLoaderAll.map { it.displayName },
        )

        val dir = Files.createTempDirectory("uvu-smb-sub-test").toFile()
        try {
            val outFile = File(dir, "picked.ass")
            assertTrue(autoSc.first().fetch(outFile))
            assertTrue(outFile.readText().contains("简体字幕"))
        } finally {
            dir.deleteRecursively()
        }

        // 根目录斜杠前缀 "smb:smb1:/Ep01.mkv" 应规范化为空父目录以列取共享根
        listedDir = "UNSET"
        smbProvider.listSiblingSubtitlesWithRepo(
            repo = smbRepo,
            mediaKey = "smb:smb1:/Ep01.mkv",
            videoTitle = "Ep01.mkv",
            preference = "none",
        )
        assertEquals("", listedDir)
    }

    @Test
    fun `MediaSourceProvider 默认与实现方法完整承载 recordKey stableRemoteKey 错误映射与设置图标`() {
        val registry = MediaSourceRegistryStore()
        val webdav = assertNotNull(registry.find("WEBDAV"))
        val smb = assertNotNull(registry.find("SMB"))
        val local = assertNotNull(registry.find("LOCAL"))
        val external = assertNotNull(registry.find("EXTERNAL"))

        val webdavTarget = PreparedPlaybackTarget(
            url = "https://dav.example.test/Anime/01.mkv",
            recordUrl = "https://dav.example.test/Anime/01.mkv",
            providerId = "WEBDAV",
            sourceKind = MediaSourceKind.WEBDAV,
        )
        assertEquals("https://dav.example.test/Anime/01.mkv", webdav.resolveRecordKey(webdavTarget))
        assertEquals("https://dav.example.test/Anime/01.mkv", webdav.stableRemoteKey(webdavTarget))
        assertEquals(MediaSourceKind.WEBDAV, webdav.defaultSourceKind)
        assertTrue(webdav.settingsIcon != smb.settingsIcon)

        val smbTarget = PreparedPlaybackTarget(
            url = "smbfd://c1/Anime/01.mkv",
            recordUrl = "smbfd://c1/Anime/01.mkv",
            mediaKey = "smb:c1:Anime/01.mkv",
            providerId = "SMB",
            sourceKind = MediaSourceKind.SMB,
        )
        assertEquals("smb:c1:Anime/01.mkv", smb.resolveRecordKey(smbTarget))
        assertEquals("smb:c1:Anime/01.mkv", smb.stableRemoteKey(smbTarget))
        val smbCredErr = smb.formatPlaybackError("SMB 凭据不可用，请重新输入密码")
        assertNotNull(smbCredErr)
        assertEquals("SMB 凭据不可用", smbCredErr.first)

        val localTarget = PreparedPlaybackTarget(
            url = "content://doc/1",
            recordUrl = "content://doc/1",
            contentUri = "content://doc/1",
            providerId = "LOCAL",
            sourceKind = MediaSourceKind.LOCAL,
        )
        assertEquals(MediaKeys.local("content://doc/1"), local.resolveRecordKey(localTarget))
        assertNull(local.stableRemoteKey(localTarget))

        val extTarget = PreparedPlaybackTarget(
            url = "https://stream.example.test/v.mp4",
            providerId = "EXTERNAL",
            sourceKind = MediaSourceKind.EXTERNAL,
        )
        assertEquals(MediaKeys.external("https://stream.example.test/v.mp4"), external.resolveRecordKey(extTarget))
        assertEquals("https://stream.example.test/v.mp4", external.stableRemoteKey(extTarget))
    }

    private class InMemoryStorage : Storage {
        private val map = ConcurrentHashMap<String, Any?>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class FakeCipher : CredentialCipher {
        override fun protect(purpose: String, plaintext: String): String =
            PROTECTED_CREDENTIAL_PREFIX + Base64.getEncoder().encodeToString("$purpose|$plaintext".toByteArray())
        override fun unprotect(purpose: String, protectedValue: String): String {
            val decoded = String(Base64.getDecoder().decode(protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)))
            return decoded.substringAfter('|')
        }
    }

    private class InMemoryWebDavStore : WebDavConnectionStore {
        private var items: List<WebDavConnection> = emptyList()
        override suspend fun loadAll(): List<WebDavConnection> = items
        override suspend fun replaceAll(connections: List<WebDavConnection>) { items = connections }
    }

    private class InMemorySmbStore : SmbConnectionStore {
        private var items: List<SmbConnection> = emptyList()
        override suspend fun loadAll(): List<SmbConnection> = items
        override suspend fun replaceAll(connections: List<SmbConnection>) { items = connections }
    }

    @Test
    fun `resolveLogicalPath strips host credentials and query while preserving plus sign across WebDAV SMB and Local`() {
        val webdav = WebDavMediaSourceProvider()
        val davLogical = webdav.resolveLogicalPath(
            PreparedPlaybackTarget(
                url = "https://user:pass@nas.example.test:8443/openlist/p/EVA/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/01.mkv?sign=abc",
                recordUrl = "https://nas.example.test:8443/openlist/dav/EVA/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/01.mkv",
                mediaKey = "webdav:c1:/openlist/dav/EVA/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/01.mkv",
                providerId = "WEBDAV",
            ),
        )
        assertEquals("openlist/dav/EVA/1.旧TV+剧场版/01.mkv", davLogical)

        val smb = SmbMediaSourceProvider()
        val smbUrl = SmbPlaybackLocator("smb-1", "动画/鬼灭之刃/4.第三季 游郭篇/34.mkv").toUrl()
        val smbLogical = smb.resolveLogicalPath(
            PreparedPlaybackTarget(
                url = smbUrl,
                recordUrl = smbUrl,
                providerId = "SMB",
                remoteFdContext = SmbConnection(
                    id = "smb-1",
                    name = "NAS",
                    host = "10.0.0.5",
                    share = "Media",
                    username = "u",
                    password = "p",
                ),
            ),
        )
        assertEquals("Media/动画/鬼灭之刃/4.第三季 游郭篇/34.mkv", smbLogical)

        val local = LocalMediaSourceProvider()
        val safLogical = local.resolveLogicalPath(
            PreparedPlaybackTarget(
                url = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2F1.%E6%97%A7TV%2B%E5%89%A7%E5%9C%BA%E7%89%88%2F01.mkv",
                contentUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2F1.%E6%97%A7TV%2B%E5%89%A7%E5%9C%BA%E7%89%88%2F01.mkv",
                providerId = "LOCAL",
            ),
        )
        assertEquals("Movies/1.旧TV+剧场版/01.mkv", safLogical)

        val directLogical = local.resolveLogicalPath(
            PreparedPlaybackTarget(
                url = "file:///storage/emulated/0/Anime/1.%E6%97%A7TV+%E5%89%A7%E5%9C%BA%E7%89%88/01.mkv",
                providerId = "LOCAL",
            ),
        )
        assertEquals("Anime/1.旧TV+剧场版/01.mkv", directLogical)
    }
}
