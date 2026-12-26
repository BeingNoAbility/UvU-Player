package io.github.beingnoability.uvuplayer.ext.comment.android

import android.content.Context
import com.sun.net.httpserver.HttpServer
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentAuthor
import io.github.beingnoability.uvuplayer.ext.comment.CommentGranularity
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentPage
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentReplyMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichTextNode
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.CommentTarget
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionPortraitCompanionHint
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommentHostAndThirdPartySourceTest {

    private class FakeStorage : Storage {
        val map = LinkedHashMap<String, Any?>()
        override suspend fun readSnapshot(): StorageSnapshot = StorageSnapshot(map.toMap())
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class FakeSecretStorage : SecretStorage {
        val map = LinkedHashMap<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class RealOkHttpProvider : ExtensionHttpClientProvider {
        private val clients = mutableListOf<HttpClient>()
        override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
            HttpClient(OkHttp) { this.followRedirects = followRedirects }.also { clients += it }
        override fun createOriginScopedTlsClient(
            insecureOriginUrls: Set<String>,
            followRedirects: Boolean,
            proxyUrl: String?,
        ): HttpClient = createStrictClient(followRedirects, proxyUrl)
        fun closeAll() = clients.forEach { it.close() }
    }

    private fun fakeContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    /**
     * Fake 第三方电影/整部评论源：
     * - `SUBJECT_ONLY` 粒度（无分集列表，直接拉作品评论）；
     * - `CURSOR_PAGED` 游标分页 + `LAZY_LOAD` 楼中楼声明 + `serverSideSort` 服务端排序；
     * - 声明自定义防盗链 Referer 策略，并在评论中夹带恶意内网头像 URL 供管道拦截校验。
     */
    private class FakeMovieCommentSource(
        override val sourceId: String = "fake_movie_reviews",
        override val defaultPriority: Int = 10,
    ) : CommentSource {
        var attributionCalls = 0
        var resolveEpisodesCalls = 0
        var fetchCommentsCalls = 0
        var lastHintsReceived: Map<String, String> = emptyMap()
        var lastFetchedTarget: CommentTarget? = null
        var lastFetchedSort: CommentSortOrder? = null
        var failManualSubjectId: String? = null

        override val displayName: LocalizedText = LocalizedText(en = "Fake Movie Reviews", zh = "仿真影评源")
        override val capabilities: CommentSourceCapabilities = CommentSourceCapabilities(
            granularity = CommentGranularity.SUBJECT_ONLY,
            paginationMode = CommentPaginationMode.CURSOR_PAGED,
            replyMode = CommentReplyMode.LAZY_LOAD,
            supportedSorts = setOf(CommentSortOrder.DEFAULT, CommentSortOrder.HOT, CommentSortOrder.TOP_RATED),
            serverSideSort = true,
            supportsDirectSubjectIdSearch = true,
            externalIdNamespaces = setOf("imdb", "tmdb"),
        )

        private val policy = object : CommentMediaPolicy {
            override fun evaluateImageUrl(url: String): CommentImageUrlDecision = CommentImageUrlDecision.AUTO_LOAD
            override fun requestHeaders(url: String): Map<String, String> = mapOf(
                "Referer" to "https://reviews.example.org/",
                "Authorization" to "Bearer secret-token",
            )
        }
        override val mediaPolicyFlow: StateFlow<CommentMediaPolicy> = MutableStateFlow<CommentMediaPolicy>(policy).asStateFlow()

        override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
            attributionCalls++
            lastHintsReceived = context.externalHints
            if (context.manualSubjectId != null && context.manualSubjectId == failManualSubjectId) {
                throw RuntimeException("simulated remote 503")
            }
            val subjId = context.manualSubjectId ?: "tt1234567"
            return CommentAttributionResult(
                sourceId = sourceId,
                subjectId = subjId,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = "Spirited Away",
                origin = if (context.manualSubjectId != null) CommentAttributionOrigin.MANUAL_OVERRIDE else CommentAttributionOrigin.CATALOG_SEARCH,
                publishedHints = mapOf(
                    StandardHintKeys.SERIES_TITLE to "AttemptedOverwriteTitle",
                    StandardHintKeys.externalId("imdb") to "tt1234567",
                ),
            )
        }

        override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = listOf(
            CommentSubjectCandidate(subjectId = "tt1234567", title = "Spirited Away", date = "2001"),
        )

        override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef> {
            resolveEpisodesCalls++
            return emptyList()
        }

        override suspend fun fetchComments(
            target: CommentTarget,
            sort: CommentSortOrder,
            cursor: String?,
            refresh: Boolean,
        ): CommentPage {
            fetchCommentsCalls++
            lastFetchedTarget = target
            lastFetchedSort = sort
            val maliciousAuthor = CommentAuthor(
                id = "u1",
                username = "critic",
                nickname = "Critic",
                avatarUrl = "https://127.0.0.1/ssrf-avatar.png",
            )
            return when (cursor) {
                null -> CommentPage(
                    threads = listOf(
                        CommentThread(
                            id = "t1-${sort.name}",
                            author = maliciousAuthor,
                            createdAtSeconds = 1_700_000_000L,
                            content = CommentRichText(listOf(CommentRichTextNode.Text("Page 1 (${sort.name})"))),
                            replies = emptyList(),
                            reactionCount = 99,
                        ),
                    ),
                    nextCursor = "cursor-page-2",
                    totalCount = 2,
                )
                "cursor-page-2" -> CommentPage(
                    threads = listOf(
                        CommentThread(
                            id = "t1-${sort.name}", // duplicate id to test deduplication
                            author = maliciousAuthor,
                            createdAtSeconds = 1_700_000_000L,
                            content = CommentRichText(listOf(CommentRichTextNode.Text("Duplicate"))),
                            replies = emptyList(),
                            reactionCount = 99,
                        ),
                        CommentThread(
                            id = "t2-${sort.name}",
                            author = maliciousAuthor,
                            createdAtSeconds = 1_700_000_100L,
                            content = CommentRichText(listOf(CommentRichTextNode.Text("Page 2 (${sort.name})"))),
                            replies = emptyList(),
                            reactionCount = 12,
                        ),
                    ),
                    nextCursor = null,
                    totalCount = 2,
                )
                else -> CommentPage(emptyList())
            }
        }
    }

    private class FakeSecondaryCommentSource : CommentSource {
        var attributionCalls = 0
        var fetchCalls = 0
        override val sourceId: String = "fake_secondary_forum"
        override val displayName: LocalizedText = LocalizedText(en = "Fake Forum", zh = "仿真论坛源")
        override val defaultPriority: Int = 50
        override val capabilities: CommentSourceCapabilities = CommentSourceCapabilities(
            granularity = CommentGranularity.SUBJECT_ONLY,
        )

        override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
            attributionCalls++
            return CommentAttributionResult(
                sourceId = sourceId,
                subjectId = "forum-42",
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = "Forum Topic",
                origin = CommentAttributionOrigin.CATALOG_SEARCH,
            )
        }

        override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()

        override suspend fun fetchComments(
            target: CommentTarget,
            sort: CommentSortOrder,
            cursor: String?,
            refresh: Boolean,
        ): CommentPage {
            fetchCalls++
            return CommentPage(
                threads = listOf(
                    CommentThread(
                        id = "f1",
                        author = CommentAuthor("a", "b", "ForumUser"),
                        createdAtSeconds = 1_700_000_000L,
                        content = CommentRichText(listOf(CommentRichTextNode.Text("From forum"))),
                        replies = emptyList(),
                        reactionCount = 1,
                    ),
                ),
            )
        }
    }

    @Test
    fun `SINGLE_ACTIVE movie source supports SUBJECT_ONLY, CURSOR_PAGED, serverSideSort, SignalBus non-overwrite, and domain MANUAL_EMPTY`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-cm-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = RealOkHttpProvider()
        try {
            val signalBus = DefaultSessionSignalBus()
            // Simulate Danmaku extension publishing a title hint first
            signalBus.publish("fake_danmaku", mapOf(StandardHintKeys.SERIES_TITLE to "DanmakuPublishedTitle"))

            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "webdav:s1:/Movies/Spirited.Away.2001.mkv",
                    fileName = "Spirited.Away.2001.mkv",
                    urlOrPath = "https://dav.example.com/Movies/Spirited.Away.2001.mkv",
                    stableRemoteKey = "webdav:s1:/Movies/Spirited.Away.2001.mkv",
                    sourceKind = ExtensionSourceKind.WEBDAV,
                    logicalPath = "Movies/Spirited.Away.2001.mkv",
                )
                override val signalBus: SessionSignalBus = signalBus
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            val movieSource = FakeMovieCommentSource()
            val forumSource = FakeSecondaryCommentSource()
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            val settingsStore = CommentExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = CommentBindingStore(InMemorySourceKeyValueStore())
            val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(movieSource, forumSource))
            val pipeline = SafeCommentImagePipeline(httpProvider)

            val ctrl = CommentSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                imagePipeline = pipeline,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                coldStartSignalWaitMs = 0L,
            )
            try {
                // 1. Trigger attribution on active movie source; verify SINGLE_ACTIVE (zero prefetch on forumSource)
                val attr = ctrl.ensureAttribution(waitForColdStartSignals = false)
                assertNotNull(attr)
                assertEquals("tt1234567", attr.subjectId)
                assertEquals(1, movieSource.attributionCalls)
                assertEquals(0, forumSource.attributionCalls)
                assertEquals(0, forumSource.fetchCalls)

                // Verify SignalBus passed danmaku hint in, AND comment source did NOT overwrite existing series_title key
                assertEquals("DanmakuPublishedTitle", movieSource.lastHintsReceived[StandardHintKeys.SERIES_TITLE])
                assertEquals("DanmakuPublishedTitle", signalBus.hints.value[StandardHintKeys.SERIES_TITLE])
                assertEquals("tt1234567", signalBus.hints.value[StandardHintKeys.externalId("imdb")])

                // 2. Activate UI state for SUBJECT_ONLY + CURSOR_PAGED + serverSideSort
                val uiState = ctrl.commentUiState!!
                uiState.configure(key = 1L, subject = "tt1234567", episodes = emptyList(), active = true)
                assertEquals(0, movieSource.resolveEpisodesCalls)
                assertEquals(CommentTarget.Subject("tt1234567"), movieSource.lastFetchedTarget)
                assertEquals(1, uiState.comments.size)
                assertTrue(uiState.hasMore)

                // Load page 2 via cursor (verifying deduplication of duplicate thread id)
                uiState.loadMore()
                assertEquals(2, uiState.comments.size)
                assertEquals(listOf("t1-DEFAULT", "t2-DEFAULT"), uiState.comments.map { it.id })
                assertFalse(uiState.hasMore)

                // Server-side sort triggers remote refetch with new sort order
                uiState.updateSortOrder(CommentSortOrder.HOT)
                assertEquals(CommentSortOrder.HOT, movieSource.lastFetchedSort)
                assertEquals(listOf("t1-HOT"), uiState.comments.map { it.id })

                // 3. Manual subject selection error is caught safely without crashing or losing current subject
                movieSource.failManualSubjectId = "tt_bad"
                ctrl.applyManualSubjectSelection(CommentSubjectCandidate(subjectId = "tt_bad", title = "Broken"))
                assertEquals("tt1234567", ctrl.attributionResult?.subjectId)

                // 4. Domain-level MANUAL_EMPTY blocks HTTP calls across source switches!
                ctrl.applyManualClear()
                assertTrue(ctrl.isManuallyCleared)
                ctrl.switchSource("fake_secondary_forum")
                assertEquals("fake_secondary_forum", ctrl.activeSource?.sourceId)
                assertTrue(ctrl.isManuallyCleared)
                assertEquals(0, forumSource.attributionCalls) // Tier-1 zero HTTP short-circuit!

                // 5. Resetting manual clear unlocks active source on-demand
                ctrl.resetManualClearAndRematch()
                assertFalse(ctrl.isManuallyCleared)
                assertEquals(1, forumSource.attributionCalls)
                assertEquals("forum-42", ctrl.attributionResult?.subjectId)
            } finally {
                ctrl.release()
                pipeline.close()
            }
        } finally {
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `low-confidence comment attribution stays silent with zero fetch, zero disk write, zero bus poison, no MANUAL_EMPTY, and exposes inline candidates`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-cm-lowconf").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = RealOkHttpProvider()
        try {
            val signalBus = DefaultSessionSignalBus()
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "local:/Videos/VID_20260101.mp4",
                    fileName = "VID_20260101.mp4",
                    urlOrPath = "/Videos/VID_20260101.mp4",
                    stableRemoteKey = "local:/Videos/VID_20260101.mp4",
                    sourceKind = ExtensionSourceKind.LOCAL,
                    logicalPath = "Videos/VID_20260101.mp4",
                )
                override val signalBus: SessionSignalBus = signalBus
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            var fetchCalls = 0
            val lowConfSource = object : CommentSource {
                override val sourceId: String = "low_conf_cm"
                override val displayName: LocalizedText = LocalizedText("LowConfCM", "低置信评论源")
                override val defaultPriority: Int = 5
                override val capabilities = CommentSourceCapabilities(granularity = CommentGranularity.SUBJECT_ONLY)

                override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
                    if (context.manualSubjectId != null) {
                        return CommentAttributionResult(
                            sourceId = sourceId,
                            subjectId = context.manualSubjectId,
                            episodeId = null,
                            episodeSort = null,
                            episodeTitle = null,
                            subjectTitle = "Confirmed Subject",
                            origin = CommentAttributionOrigin.MANUAL_OVERRIDE,
                            confidence = MatchConfidence.HIGH,
                            publishedHints = mapOf(StandardHintKeys.SERIES_TITLE to "Confirmed Subject"),
                        )
                    }
                    return CommentAttributionResult(
                        sourceId = sourceId,
                        subjectId = "999",
                        episodeId = null,
                        episodeSort = null,
                        episodeTitle = null,
                        subjectTitle = "Wrong Guess",
                        origin = CommentAttributionOrigin.CATALOG_SEARCH,
                        conflict = true,
                        confidence = MatchConfidence.LOW,
                        candidates = listOf(
                            CommentSubjectCandidate("999", "Candidate One", date = "2024"),
                            CommentSubjectCandidate("1000", "Candidate Two", date = "2025"),
                        ),
                        publishedHints = mapOf(StandardHintKeys.SERIES_TITLE to "PoisonGuess"),
                    )
                }

                override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()

                override suspend fun fetchComments(
                    target: CommentTarget,
                    sort: CommentSortOrder,
                    cursor: String?,
                    refresh: Boolean,
                ): CommentPage {
                    fetchCalls++
                    return CommentPage(emptyList())
                }
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            val settingsStore = CommentExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = CommentBindingStore(InMemorySourceKeyValueStore())
            val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(lowConfSource))
            val pipeline = SafeCommentImagePipeline(httpProvider)

            val ctrl = CommentSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                imagePipeline = pipeline,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                coldStartSignalWaitMs = 0L,
            )
            try {
                val res = ctrl.ensureAttribution(waitForColdStartSignals = false)
                assertNotNull(res)
                assertTrue(res.isLowConfidence)
                assertNull(res.subjectId)
                assertEquals(2, res.candidates.size)
                assertEquals(0, fetchCalls)
                assertFalse(ctrl.isManuallyCleared)
                assertFalse(bindingStore.isDomainExplicitlyEmpty(fakeSession.media.mediaKey))
                assertNull(bindingStore.load("low_conf_cm", fakeSession.media.mediaKey))
                assertTrue(signalBus.hints.value.isEmpty())

                // One-tap candidate selection binds & publishes high-confidence hint
                ctrl.applyManualSubjectSelection(res.candidates.first())
                assertEquals("999", ctrl.attributionResult?.subjectId)
                assertEquals("Confirmed Subject", signalBus.hints.value[StandardHintKeys.SERIES_TITLE])
                assertEquals("999", bindingStore.load("low_conf_cm", fakeSession.media.mediaKey)?.subjectId)
            } finally {
                ctrl.release()
                pipeline.close()
            }
        } finally {
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SafeCommentImagePipeline blocks all private and loopback SSRF URLs for both avatars and content images, and streams safe images with custom headers`() = runBlocking<Unit> {
        val httpProvider = RealOkHttpProvider()
        val strictPipeline = SafeCommentImagePipeline(httpProvider, allowLoopbackForTest = false)
        val allowAllPolicy = object : CommentMediaPolicy {
            override fun evaluateImageUrl(url: String): CommentImageUrlDecision = CommentImageUrlDecision.AUTO_LOAD
            override fun requestHeaders(url: String): Map<String, String> = mapOf(
                "Referer" to "https://reviews.example.org/",
                "Authorization" to "Bearer secret",
            )
        }
        try {
            val maliciousUrls = listOf(
                "https://127.0.0.1/avatar.png",
                "https://localhost/secret.png",
                "https://192.168.1.1/router.png",
                "https://10.0.0.1/internal.png",
                "https://100.64.0.5/cgnat.png",
                "https://[::1]/loopback.png",
                "https://[fc00::1]/ula.png",
                "http://public.example.com/downgrade.png",
            )
            for (url in maliciousUrls) {
                assertEquals(CommentImageUrlDecision.REJECT, strictPipeline.evaluateContentImagePolicy(url, allowAllPolicy), "evaluate $url")
                assertNull(strictPipeline.loadAvatar("src1", url, allowAllPolicy), "avatar SSRF blocked for $url")
                assertFailsWith<SafeCommentImageException>("content SSRF blocked for $url") {
                    strictPipeline.loadContentImage("src1", url, allowAllPolicy)
                }
            }

            // Test real streaming download + custom Referer header on local loopback server
            val receivedReferer = AtomicReference<String?>(null)
            val png1x1 = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            )
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/ok.png") { exchange ->
                receivedReferer.set(exchange.requestHeaders.getFirst("Referer"))
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, png1x1.size.toLong())
                exchange.responseBody.use { it.write(png1x1) }
            }
            server.createContext("/huge.png") { exchange ->
                exchange.responseHeaders.add("Content-Type", "image/png")
                val oversized = ByteArray(300 * 1024) { 0x42 }
                exchange.sendResponseHeaders(200, oversized.size.toLong())
                exchange.responseBody.use { it.write(oversized) }
            }
            server.start()
            val testPipeline = SafeCommentImagePipeline(httpProvider, allowLoopbackForTest = true)
            try {
                val base = "http://127.0.0.1:${server.address.port}"
                val bytes = testPipeline.loadContentImage("src1", "$base/ok.png", allowAllPolicy)
                assertTrue(bytes.contentEquals(png1x1))
                assertEquals("https://reviews.example.org/", receivedReferer.get())
                // Avatar maxBytes is 256 KiB, so 300 KiB must be rejected safely
                assertNull(testPipeline.loadAvatar("src1", "$base/huge.png", allowAllPolicy))
            } finally {
                testPipeline.close()
                server.stop(0)
            }
        } finally {
            strictPipeline.close()
            httpProvider.closeAll()
        }
    }

    @Test
    fun `persistHistory=false keeps comment auto, manual, and clear strictly in-memory with zero disk writes`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-cm-nohist").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = RealOkHttpProvider()
        try {
            val backingKv = InMemorySourceKeyValueStore()
            // Pre-populate a persisted MANUAL_EMPTY sentinel BEFORE incognito session starts to verify read+write isolation
            CommentBindingStore(backingKv).saveDomainExplicitEmpty("webdav:s1:/Private/SecretMovie.mkv")
            var writeCount = 0
            val kvStore = object : io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore by backingKv {
                override suspend fun putString(key: String, value: String) {
                    writeCount++
                    backingKv.putString(key, value)
                }
                override suspend fun remove(key: String) {
                    writeCount++
                    backingKv.remove(key)
                }
                override suspend fun edit(block: io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch.() -> Unit) {
                    writeCount++
                    backingKv.edit(block)
                }
            }
            val bindingStore = CommentBindingStore(kvStore)
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "webdav:s1:/Private/SecretMovie.mkv",
                    fileName = "SecretMovie.mkv",
                    urlOrPath = "https://dav.example.com/Private/SecretMovie.mkv",
                    stableRemoteKey = "webdav:s1:/Private/SecretMovie.mkv",
                    sourceKind = ExtensionSourceKind.WEBDAV,
                    logicalPath = "Private/SecretMovie.mkv",
                    persistHistory = false,
                )
                override val signalBus: SessionSignalBus = DefaultSessionSignalBus()
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }
            val movieSource = FakeMovieCommentSource()
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            val settingsStore = CommentExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(movieSource))
            val pipeline = SafeCommentImagePipeline(httpProvider)
            val ctrl = CommentSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                imagePipeline = pipeline,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                coldStartSignalWaitMs = 0L,
            )
            try {
                val attr = ctrl.ensureAttribution(waitForColdStartSignals = false)
                assertEquals("tt1234567", attr?.subjectId)
                assertEquals(0, writeCount, "auto attribution must not write disk when persistHistory=false")
                ctrl.applyManualSubjectSelection(CommentSubjectCandidate("tt7654321", "Picked"))
                assertEquals("tt7654321", ctrl.attributionResult?.subjectId)
                assertEquals(0, writeCount, "manual subject selection must not write disk when persistHistory=false")
                ctrl.applyManualClear()
                assertTrue(ctrl.isManuallyCleared)
                assertEquals(0, writeCount, "manual clear must not write disk when persistHistory=false")
                ctrl.resetManualClearAndRematch()
                assertFalse(ctrl.isManuallyCleared, "resetManualClearAndRematch must not deadlock on pre-existing disk MANUAL_EMPTY when persistHistory=false")
                assertEquals("tt1234567", ctrl.attributionResult?.subjectId)
                assertEquals(0, writeCount, "reset rematch must not write disk when persistHistory=false")
            } finally {
                ctrl.release()
                pipeline.close()
            }
        } finally {
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `host attribution hard timeout transitions to explicit terminal NONE state without syncVisibility loop and retryAttribution recovers`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-cm-timeout").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = RealOkHttpProvider()
        try {
            var shouldHang = true
            var resolveCalls = 0
            val flakySource = object : CommentSource {
                override val sourceId: String = "flaky_comments"
                override val displayName = LocalizedText("Flaky", "慢源")
                override val defaultPriority: Int = 5
                override val capabilities = CommentSourceCapabilities()
                override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
                    resolveCalls++
                    if (shouldHang) {
                        kotlinx.coroutines.delay(5_000L)
                    }
                    return CommentAttributionResult(
                        sourceId = sourceId,
                        subjectId = "subj_ok",
                        episodeId = "ep_1",
                        episodeSort = 1.0,
                        episodeTitle = "Ep 1",
                        subjectTitle = "Recovered Show",
                        origin = CommentAttributionOrigin.CATALOG_SEARCH,
                    )
                }
                override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()
                override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef> = emptyList()
                override suspend fun fetchComments(target: CommentTarget, sort: CommentSortOrder, cursor: String?, refresh: Boolean) = CommentPage(emptyList())
            }
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "local:/Anime/SlowShow_01.mkv",
                    fileName = "SlowShow_01.mkv",
                    urlOrPath = "/Anime/SlowShow_01.mkv",
                    sourceKind = ExtensionSourceKind.LOCAL,
                    logicalPath = "Anime/SlowShow_01.mkv",
                )
                override val signalBus: SessionSignalBus = DefaultSessionSignalBus()
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            val settingsStore = CommentExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(flakySource))
            val pipeline = SafeCommentImagePipeline(httpProvider)
            val ctrl = CommentSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = CommentBindingStore(InMemorySourceKeyValueStore()),
                sourceRegistry = registry,
                imagePipeline = pipeline,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Default,
                coldStartSignalWaitMs = 0L,
                attributionTimeoutMs = 100L,
            )
            try {
                val res = ctrl.ensureAttribution(waitForColdStartSignals = false)
                assertEquals(CommentAttributionOrigin.NONE, res?.origin)
                assertEquals(null, res?.subjectId)
                assertTrue(ctrl.commentConfigured, "UI must exit Identifying spinner after host timeout")
                assertTrue(ctrl.attributionTimedOut, "Timeout flag must surface retry prompt")
                assertEquals(CommentAttributionOrigin.NONE, ctrl.attributionResult?.origin)
                val callsAfterTimeout = resolveCalls

                // Toggling portrait collapse/expand must NOT re-trigger attribution because terminal result is non-null
                ctrl.restorePortraitCompanionCollapsed(true)
                ctrl.restorePortraitCompanionCollapsed(false)
                assertEquals(callsAfterTimeout, resolveCalls)

                // Explicit retry recovers cleanly when source stops hanging
                shouldHang = false
                ctrl.retryAttribution()
                assertFalse(ctrl.attributionTimedOut)
                assertEquals("subj_ok", ctrl.attributionResult?.subjectId)
                assertTrue(ctrl.commentConfigured)
            } finally {
                ctrl.release()
                pipeline.close()
            }
        } finally {
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `emits canonical ext-comment projection for schema validation`() {
        val outDir = File("build/spec-parity").apply { mkdirs() }
        val defaults = CommentExtensionSettings()
        val json = """
        {
          "extensionId": "${CommentPlayerExtension.EXTENSION_ID}",
          "schemaVersion": 1,
          "strategy": "SINGLE_ACTIVE",
          "defaults": {
            "featureEnabled": ${defaults.featureEnabled},
            "portraitCommentsDefaultExpanded": ${defaults.portraitCommentsDefaultExpanded}
          },
          "bindingIsolation": "COMPOSITE_SOURCE_MEDIA_KEY",
          "domainManualEmptySentinel": "$COMMENT_ALL_SOURCES_SENTINEL",
          "imagePipeline": {
            "httpsOnly": true,
            "ssrfProtection": true,
            "streamingChunkBytes": 16384
          }
        }
        """.trimIndent()
        File(outDir, "canonical-ext-comment-android.json").writeText(json, Charsets.UTF_8)
        assertTrue(File(outDir, "canonical-ext-comment-android.json").isFile)
    }

    @Test
    fun `CommentPlayerExtension initialPortraitCompanionHint mirrors hydration, TV, featureEnabled, and defaultExpanded`() = runBlocking {
        val dir = Files.createTempDirectory("uvu_comment_hint").toFile()
        val prevStore = CommentPlayerExtension.settingsStore
        val prevRegistry = CommentPlayerExtension.sourceRegistry
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = RealOkHttpProvider()
        try {
            val ext = CommentPlayerExtension()
            val fakeSource = FakeMovieCommentSource(sourceId = "hint-test")
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            val store = CommentExtensionSettingsStore(services.storage, scope)
            store.ensureLoaded()
            val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(fakeSource))

            // Unhydrated: settingsStore set without sourceRegistry must still return NONE
            CommentPlayerExtension.settingsStore = store
            CommentPlayerExtension.sourceRegistry = null
            assertEquals(ExtensionPortraitCompanionHint.NONE, ext.initialPortraitCompanionHint(isTvDevice = false))

            // Hydrated: TV always NONE; phone honors featureEnabled + portraitCommentsDefaultExpanded + active source
            CommentPlayerExtension.sourceRegistry = registry
            assertEquals(ExtensionPortraitCompanionHint.NONE, ext.initialPortraitCompanionHint(isTvDevice = true))
            assertEquals(ExtensionPortraitCompanionHint.EXPANDED, ext.initialPortraitCompanionHint(isTvDevice = false))

            store.update { it.copy(portraitCommentsDefaultExpanded = false) }
            assertEquals(ExtensionPortraitCompanionHint.COLLAPSED, ext.initialPortraitCompanionHint(isTvDevice = false))

            store.update { it.copy(featureEnabled = false, portraitCommentsDefaultExpanded = true) }
            assertEquals(ExtensionPortraitCompanionHint.NONE, ext.initialPortraitCompanionHint(isTvDevice = false))

            store.update { it.copy(featureEnabled = true, disabledSourceIds = setOf("hint-test")) }
            assertEquals(ExtensionPortraitCompanionHint.NONE, ext.initialPortraitCompanionHint(isTvDevice = false))
        } finally {
            CommentPlayerExtension.settingsStore = prevStore
            CommentPlayerExtension.sourceRegistry = prevRegistry
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
