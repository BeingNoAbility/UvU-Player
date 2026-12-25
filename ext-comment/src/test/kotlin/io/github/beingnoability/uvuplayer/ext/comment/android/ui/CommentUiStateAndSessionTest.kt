package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import android.content.Context
import android.content.ContextWrapper
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionContext
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionOrigin
import io.github.beingnoability.uvuplayer.ext.comment.CommentAttributionResult
import io.github.beingnoability.uvuplayer.ext.comment.CommentAuthor
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.CommentGranularity
import io.github.beingnoability.uvuplayer.ext.comment.CommentPage
import io.github.beingnoability.uvuplayer.ext.comment.CommentPaginationMode
import io.github.beingnoability.uvuplayer.ext.comment.CommentReply
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichTextNode
import io.github.beingnoability.uvuplayer.ext.comment.CommentSortOrder
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.comment.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.ext.comment.CommentTarget
import io.github.beingnoability.uvuplayer.ext.comment.CommentTextStyle
import io.github.beingnoability.uvuplayer.ext.comment.CommentThread
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentBindingStore
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentEpisodeBinding
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentExtensionSettingsStore
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentPlayerExtension
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentSessionController
import io.github.beingnoability.uvuplayer.ext.comment.android.CommentSourceRegistry
import io.github.beingnoability.uvuplayer.ext.comment.android.SafeCommentImagePipeline
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.StandardHintKeys
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommentUiStateAndSessionTest {

    private val defaultAuthor = CommentAuthor(id = "u1", username = "alice", nickname = "Alice")

    private fun thread(
        id: String,
        text: String = "Comment $id",
        createdAtSeconds: Long = 1_700_000_000L,
        reactionCount: Int = 0,
        replies: List<CommentReply> = emptyList(),
        richText: CommentRichText = CommentRichText(listOf(CommentRichTextNode.Text(text))),
    ): CommentThread = CommentThread(
        id = id,
        author = defaultAuthor,
        createdAtSeconds = createdAtSeconds,
        content = richText,
        replies = replies,
        reactionCount = reactionCount,
    )

    private fun reply(
        id: String,
        richText: CommentRichText = CommentRichText(listOf(CommentRichTextNode.Text("Reply $id"))),
    ): CommentReply = CommentReply(
        id = id,
        author = defaultAuthor,
        createdAtSeconds = 1_700_000_010L,
        content = richText,
    )

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class FakeStorage : Storage {
        private val map = LinkedHashMap<String, Any?>()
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
        private val map = LinkedHashMap<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class StubHttpClientProvider : ExtensionHttpClientProvider {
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

    private class SpyKeyValueStore(private val delegate: InMemorySourceKeyValueStore) : SourceKeyValueStore {
        var readCount: Int = 0
            private set
        var writeCount: Int = 0
            private set

        override suspend fun getString(key: String, default: String?): String? {
            readCount++
            return delegate.getString(key, default)
        }

        override suspend fun putString(key: String, value: String) {
            writeCount++
            delegate.putString(key, value)
        }

        override suspend fun remove(key: String) {
            writeCount++
            delegate.remove(key)
        }

        override suspend fun edit(block: SourceKeyValueBatch.() -> Unit) {
            writeCount++
            delegate.edit(block)
        }
    }

    private class ControllableCommentSource(
        override val sourceId: String = "ctrl_source",
        override val defaultPriority: Int = 10,
        override val capabilities: CommentSourceCapabilities = CommentSourceCapabilities(
            granularity = CommentGranularity.SUBJECT_ONLY,
            paginationMode = CommentPaginationMode.CURSOR_PAGED,
            serverSideSort = true,
        ),
        var onResolveAttribution: suspend (CommentAttributionContext) -> CommentAttributionResult = { ctx ->
            CommentAttributionResult(
                sourceId = sourceId,
                subjectId = ctx.manualSubjectId ?: "subj-default",
                episodeId = "ep-1",
                episodeSort = 1.0,
                episodeTitle = "Ep 1",
                subjectTitle = "Default Subject",
                origin = if (ctx.manualSubjectId != null) {
                    CommentAttributionOrigin.MANUAL_OVERRIDE
                } else {
                    CommentAttributionOrigin.CATALOG_SEARCH
                },
                confidence = MatchConfidence.HIGH,
                publishedHints = mapOf(StandardHintKeys.SERIES_TITLE to "Default Subject"),
            )
        },
        var onResolveEpisodes: suspend (subjectId: String, refresh: Boolean) -> List<CommentEpisodeRef> = { _, _ ->
            emptyList()
        },
        var onFetchComments: suspend (
            target: CommentTarget,
            sort: CommentSortOrder,
            cursor: String?,
            refresh: Boolean,
        ) -> CommentPage = { _, _, _, _ -> CommentPage(emptyList()) },
    ) : CommentSource {
        var attributionCalls: Int = 0
        var resolveEpisodesCalls: Int = 0
        var fetchCalls: Int = 0
        var resetHealthCalls: Int = 0

        override val displayName: LocalizedText = LocalizedText(en = "Source $sourceId", zh = "源 $sourceId")

        override suspend fun resolveAttribution(context: CommentAttributionContext): CommentAttributionResult {
            attributionCalls++
            return onResolveAttribution(context)
        }

        override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()

        override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> {
            resolveEpisodesCalls++
            return onResolveEpisodes(subjectId, refresh)
        }

        override suspend fun fetchComments(
            target: CommentTarget,
            sort: CommentSortOrder,
            cursor: String?,
            refresh: Boolean,
        ): CommentPage {
            fetchCalls++
            return onFetchComments(target, sort, cursor, refresh)
        }

        override suspend fun resetTransientHealth() {
            resetHealthCalls++
        }
    }

    private fun fakeSession(
        mediaKey: String = "webdav:s1:/Anime/Frieren/Season 1/Frieren.S01E01.mkv",
        fileName: String = "Frieren.S01E01.mkv",
        logicalPath: String = "Anime/Frieren/Season 1/Frieren.S01E01.mkv",
        persistHistory: Boolean = true,
        signalBus: SessionSignalBus = DefaultSessionSignalBus(),
    ): ExtensionPlayerSession = object : ExtensionPlayerSession {
        override val context: Context = fakeContext()
        override val media: MediaPlaybackContext = MediaPlaybackContext(
            mediaKey = mediaKey,
            fileName = fileName,
            urlOrPath = "https://dav.example.com/$logicalPath",
            stableRemoteKey = mediaKey,
            sourceKind = ExtensionSourceKind.WEBDAV,
            logicalPath = logicalPath,
            persistHistory = persistHistory,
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

    private fun createControllerFixture(
        sources: List<CommentSource>,
        session: ExtensionPlayerSession = fakeSession(),
        kvStore: SourceKeyValueStore = InMemorySourceKeyValueStore(),
    ): ControllerFixture {
        val dir = Files.createTempDirectory("uvu-cm-unit").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val httpProvider = StubHttpClientProvider()
        val services = ExtensionHostServices(
            appContext = fakeContext(),
            storage = FakeStorage(),
            secretStorage = FakeSecretStorage(),
            appFilesDir = dir,
            httpClientProvider = httpProvider,
        )
        val settingsStore = CommentExtensionSettingsStore(services.storage, scope)
        runBlocking { settingsStore.ensureLoaded() }
        val bindingStore = CommentBindingStore(kvStore)
        val registry = CommentSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = sources)
        val pipeline = SafeCommentImagePipeline(httpProvider)
        val controller = CommentSessionController(
            session = session,
            settingsStore = settingsStore,
            bindingStore = bindingStore,
            sourceRegistry = registry,
            imagePipeline = pipeline,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            coldStartSignalWaitMs = 0L,
        )
        return ControllerFixture(
            dir = dir,
            scope = scope,
            httpProvider = httpProvider,
            bindingStore = bindingStore,
            pipeline = pipeline,
            controller = controller,
        )
    }

    private class ControllerFixture(
        val dir: File,
        val scope: CoroutineScope,
        val httpProvider: StubHttpClientProvider,
        val bindingStore: CommentBindingStore,
        val pipeline: SafeCommentImagePipeline,
        val controller: CommentSessionController,
    ) {
        fun close() {
            controller.release()
            pipeline.close()
            httpProvider.closeAll()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    // ---- CommentUiState concurrency epoch invalidation, pagination, sorting, and helpers ----

    @Test
    fun `CommentUiState rapid configure invalidates stale in-flight fetches with zero dirty writes`() = runBlocking<Unit> {
        val gateS1 = CompletableDeferred<CommentPage>()
        val gateS2 = CompletableDeferred<CommentPage>()
        val source = ControllableCommentSource(
            onFetchComments = { target, _, _, _ ->
                when (target) {
                    is CommentTarget.Subject -> when (target.subjectId) {
                        "S1" -> withContext(NonCancellable) { gateS1.await() }
                        "S2" -> gateS2.await()
                        else -> CommentPage(emptyList())
                    }
                    else -> CommentPage(emptyList())
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(key = 1L, subject = "S1", episodes = emptyList(), active = true)
            assertTrue(uiState.commentsLoading)

            // Reconfigure rapidly to S2 before S1 completes
            uiState.configure(key = 2L, subject = "S2", episodes = emptyList(), active = true)
            assertEquals("S2", uiState.subjectId)
            assertTrue(uiState.commentsLoading)

            gateS2.complete(CommentPage(listOf(thread("s2-1")), nextCursor = "s2-next", totalCount = 10))
            assertFalse(uiState.commentsLoading)
            assertEquals(listOf("s2-1"), uiState.comments.map { it.id })
            assertEquals("s2-next", uiState.nextCursor)
            assertEquals(10, uiState.totalCount)

            // Late-arriving stale S1 result must be strictly rejected
            gateS1.complete(CommentPage(listOf(thread("stale-s1")), nextCursor = "stale-cursor", totalCount = 999))
            assertEquals(listOf("s2-1"), uiState.comments.map { it.id })
            assertEquals("s2-next", uiState.nextCursor)
            assertEquals(10, uiState.totalCount)
            assertNull(uiState.loadError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState selectRemoteEpisode cancels stale episode fetch and rejects late stale results`() = runBlocking<Unit> {
        val gateEp1 = CompletableDeferred<CommentPage>()
        val gateEp2 = CompletableDeferred<CommentPage>()
        val ep1 = CommentEpisodeRef(id = "ep-1", isSpecial = false, sort = 1.0, episodeNumber = 1.0, title = "Ep 1", commentCount = 5)
        val ep2 = CommentEpisodeRef(id = "ep-2", isSpecial = false, sort = 2.0, episodeNumber = 2.0, title = "Ep 2", commentCount = 8)
        val source = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(
                granularity = CommentGranularity.EPISODE,
                paginationMode = CommentPaginationMode.ALL_AT_ONCE,
            ),
            onResolveEpisodes = { _, _ -> listOf(ep1, ep2) },
            onFetchComments = { target, _, _, _ ->
                val epTarget = assertIs<CommentTarget.Episode>(target)
                when (epTarget.episodeId) {
                    "ep-1" -> withContext(NonCancellable) { gateEp1.await() }
                    "ep-2" -> gateEp2.await()
                    else -> CommentPage(emptyList())
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(
                key = 1L,
                subject = "SUBJ",
                episodes = listOf(LocalCommentEpisode(id = 1L, number = 1L, title = null)),
                active = true,
                preferredEpisodeId = 1L,
            )
            assertTrue(uiState.commentsLoading)

            uiState.selectRemoteEpisode(ep2)
            assertEquals(2L, uiState.selectedLocalEpisodeId)
            assertEquals(ep2, uiState.currentMappedEpisode())

            gateEp2.complete(CommentPage(listOf(thread("ep2-ok"))))
            assertEquals(listOf("ep2-ok"), uiState.comments.map { it.id })
            assertFalse(uiState.commentsLoading)

            gateEp1.complete(CommentPage(listOf(thread("stale-ep1"))))
            assertEquals(listOf("ep2-ok"), uiState.comments.map { it.id })
            assertNull(uiState.loadError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState updateSortOrder invalidates stale server-side sort fetch and preserves local sort without refetch`() = runBlocking<Unit> {
        val gateDefault = CompletableDeferred<CommentPage>()
        val gateHot = CompletableDeferred<CommentPage>()
        val serverSortSource = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(
                granularity = CommentGranularity.SUBJECT_ONLY,
                paginationMode = CommentPaginationMode.CURSOR_PAGED,
                serverSideSort = true,
            ),
            onFetchComments = { _, sort, _, _ ->
                when (sort) {
                    CommentSortOrder.DEFAULT -> withContext(NonCancellable) { gateDefault.await() }
                    CommentSortOrder.HOT -> gateHot.await()
                    else -> CommentPage(emptyList())
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(serverSortSource, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(key = 1L, subject = "S1", episodes = emptyList(), active = true)
            assertTrue(uiState.commentsLoading)

            uiState.updateSortOrder(CommentSortOrder.HOT)
            assertEquals(CommentSortOrder.HOT, uiState.sortOrder)
            gateHot.complete(CommentPage(listOf(thread("hot-1"))))
            assertEquals(listOf("hot-1"), uiState.comments.map { it.id })

            gateDefault.complete(CommentPage(listOf(thread("stale-default"))))
            assertEquals(listOf("hot-1"), uiState.comments.map { it.id })

            // Local-sort source must not refetch remotely and resets visibleCount to COMMENT_BATCH_SIZE
            val localThreads = (1..25).map { idx ->
                thread(id = "t$idx", createdAtSeconds = idx.toLong(), reactionCount = idx)
            }
            val localSource = ControllableCommentSource(
                capabilities = CommentSourceCapabilities(
                    granularity = CommentGranularity.SUBJECT_ONLY,
                    paginationMode = CommentPaginationMode.ALL_AT_ONCE,
                    serverSideSort = false,
                ),
                onFetchComments = { _, _, _, _ -> CommentPage(localThreads) },
            )
            val localState = CommentUiState(localSource, scope, ioDispatcher = Dispatchers.Unconfined)
            localState.configure(key = 1L, subject = "S2", episodes = emptyList(), active = true)
            assertEquals(1, localSource.fetchCalls)
            localState.loadMore()
            assertEquals(25, localState.visibleCount)

            localState.updateSortOrder(CommentSortOrder.HOT)
            assertEquals(1, localSource.fetchCalls)
            assertEquals(COMMENT_BATCH_SIZE, localState.visibleCount)
            assertEquals("t25", localState.visibleComments.first().id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState deactivate cancels in-flight episode index and comment fetches with zero late writes`() = runBlocking<Unit> {
        val gateIndex = CompletableDeferred<List<CommentEpisodeRef>>()
        val epSource = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(granularity = CommentGranularity.EPISODE),
            onResolveEpisodes = { _, _ -> withContext(NonCancellable) { gateIndex.await() } },
        )
        val gateComments = CompletableDeferred<CommentPage>()
        val subjSource = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(granularity = CommentGranularity.SUBJECT_ONLY),
            onFetchComments = { _, _, _, _ -> withContext(NonCancellable) { gateComments.await() } },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val epState = CommentUiState(epSource, scope, ioDispatcher = Dispatchers.Unconfined)
            epState.configure(
                key = 1L,
                subject = "S1",
                episodes = listOf(LocalCommentEpisode(1L, 1L, null)),
                active = true,
            )
            assertTrue(epState.episodeIndexLoading)
            epState.deactivate()
            assertFalse(epState.episodeIndexLoading)

            gateIndex.complete(listOf(CommentEpisodeRef("ep-1", false, 1.0, 1.0, "Ep 1", 2)))
            assertTrue(epState.episodeRefs.isEmpty())
            assertEquals(0, epSource.fetchCalls)

            val subjState = CommentUiState(subjSource, scope, ioDispatcher = Dispatchers.Unconfined)
            subjState.configure(key = 1L, subject = "S2", episodes = emptyList(), active = true)
            assertTrue(subjState.commentsLoading)
            subjState.deactivate()
            assertFalse(subjState.commentsLoading)

            gateComments.complete(CommentPage(listOf(thread("late-drop"))))
            assertTrue(subjState.comments.isEmpty())
            assertNull(subjState.loadError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState loadMore deduplicates cursor pages and debounces concurrent loadMore calls`() = runBlocking<Unit> {
        val page2Gate = CompletableDeferred<CommentPage>()
        val requestedCursors = mutableListOf<String?>()
        val source = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(
                granularity = CommentGranularity.SUBJECT_ONLY,
                paginationMode = CommentPaginationMode.CURSOR_PAGED,
            ),
            onFetchComments = { _, _, cursor, _ ->
                requestedCursors += cursor
                when (cursor) {
                    null -> CommentPage(
                        threads = listOf(thread("t1"), thread("t2")),
                        nextCursor = "cursor-2",
                        totalCount = 4,
                    )
                    "cursor-2" -> page2Gate.await()
                    else -> CommentPage(emptyList())
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(key = 1L, subject = "S1", episodes = emptyList(), active = true)
            assertEquals(listOf("t1", "t2"), uiState.comments.map { it.id })
            assertTrue(uiState.hasMore)

            // First loadMore starts in-flight request; second concurrent call must be debounced
            uiState.loadMore()
            assertTrue(uiState.loadingMore)
            uiState.loadMore()
            uiState.loadMore()
            assertEquals(listOf(null, "cursor-2"), requestedCursors)

            // Complete page 2 with duplicate "t2" plus new threads "t3", "t4"
            page2Gate.complete(
                CommentPage(
                    threads = listOf(thread("t2"), thread("t3"), thread("t4")),
                    nextCursor = null,
                    totalCount = 4,
                ),
            )
            assertFalse(uiState.loadingMore)
            assertEquals(listOf("t1", "t2", "t3", "t4"), uiState.comments.map { it.id })
            assertEquals(4, uiState.visibleComments.size)
            assertFalse(uiState.hasMore)

            // Further loadMore calls when nextCursor is null must be no-ops
            uiState.loadMore()
            assertEquals(2, source.fetchCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState ALL_AT_ONCE pagination slices batches locally without extra fetches`() = runBlocking<Unit> {
        val allThreads = (1..45).map { idx -> thread("c$idx") }
        val source = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(
                granularity = CommentGranularity.SUBJECT_ONLY,
                paginationMode = CommentPaginationMode.ALL_AT_ONCE,
            ),
            onFetchComments = { _, _, _, _ -> CommentPage(allThreads, totalCount = allThreads.size) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(key = 1L, subject = "S1", episodes = emptyList(), active = true)
            assertEquals(COMMENT_BATCH_SIZE, uiState.visibleCount)
            assertEquals(COMMENT_BATCH_SIZE, uiState.visibleComments.size)
            assertTrue(uiState.hasMore)

            uiState.loadMore()
            assertEquals(40, uiState.visibleCount)
            assertTrue(uiState.hasMore)

            uiState.loadMore()
            assertEquals(45, uiState.visibleCount)
            assertFalse(uiState.hasMore)
            assertEquals(1, source.fetchCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState BOTH granularity falls back to subject target when episode index is empty and handles refresh errors`() = runBlocking<Unit> {
        var failNext = false
        var lastTarget: CommentTarget? = null
        val source = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(
                granularity = CommentGranularity.BOTH,
                paginationMode = CommentPaginationMode.ALL_AT_ONCE,
            ),
            onResolveEpisodes = { _, _ ->
                if (failNext) throw IllegalStateException("episode index 503")
                emptyList()
            },
            onFetchComments = { target, _, _, _ ->
                lastTarget = target
                CommentPage(listOf(thread("subj-thread")))
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(
                key = 1L,
                subject = "SUBJ-BOTH",
                episodes = listOf(LocalCommentEpisode(1L, 1L, null)),
                active = true,
            )
            assertTrue(uiState.isSubjectLevelMode)
            assertEquals(CommentTarget.Subject("SUBJ-BOTH"), lastTarget)
            assertEquals(listOf("subj-thread"), uiState.comments.map { it.id })

            failNext = true
            uiState.refresh()
            assertEquals(1, source.resetHealthCalls)
            assertEquals(CommentLoadFailureKind.EPISODE_INDEX, uiState.loadErrorKind)
            assertEquals("episode index 503", uiState.loadErrorRawDetail)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CommentUiState mappingFor applies episode offset and direct remoteEpisodeId override`() = runBlocking<Unit> {
        val ep1 = CommentEpisodeRef("r1", false, 1.0, 1.0, "Ep 1", 1)
        val ep2 = CommentEpisodeRef("r2", false, 2.0, 2.0, "Ep 2", 2)
        val source = ControllableCommentSource(
            capabilities = CommentSourceCapabilities(granularity = CommentGranularity.EPISODE),
            onResolveEpisodes = { _, _ -> listOf(ep1, ep2) },
            onFetchComments = { _, _, _, _ -> CommentPage(listOf(thread("ep-c1"))) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val uiState = CommentUiState(source, scope, ioDispatcher = Dispatchers.Unconfined)
            uiState.configure(
                key = 14L,
                subject = "S2",
                episodes = listOf(LocalCommentEpisode(id = 14L, number = 14L, title = null)),
                active = true,
                preferredEpisodeId = 14L,
                episodeOffset = -12L,
            )
            assertEquals(ep2, uiState.currentMappedEpisode())

            val directMapped = uiState.mappingFor(LocalCommentEpisode(id = 99L, number = 99L, title = null, remoteEpisodeId = "r1"))
            val mapped = assertIs<CommentEpisodeMapping.Mapped>(directMapped)
            assertEquals("r1", mapped.episode.id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `sortCommentsLocally orders HOT TOP_RATED and LATEST deterministically while preserving DEFAULT`() {
        val c1 = thread(id = "c1", createdAtSeconds = 100L, reactionCount = 10, replies = listOf(reply("r1")))
        val c2 = thread(id = "c2", createdAtSeconds = 300L, reactionCount = 10, replies = listOf(reply("r2"), reply("r3")))
        val c3 = thread(id = "c3", createdAtSeconds = 200L, reactionCount = 10, replies = listOf(reply("r4"), reply("r5")))
        val c4 = thread(id = "c4", createdAtSeconds = 50L, reactionCount = 25, replies = emptyList())
        val original = listOf(c1, c2, c3, c4)

        assertEquals(listOf("c1", "c2", "c3", "c4"), sortCommentsLocally(original, CommentSortOrder.DEFAULT).map { it.id })
        // HOT/TOP_RATED: reactionCount desc -> replies.size desc -> createdAtSeconds desc
        assertEquals(listOf("c4", "c2", "c3", "c1"), sortCommentsLocally(original, CommentSortOrder.HOT).map { it.id })
        assertEquals(listOf("c4", "c2", "c3", "c1"), sortCommentsLocally(original, CommentSortOrder.TOP_RATED).map { it.id })
        // LATEST: createdAtSeconds desc
        assertEquals(listOf("c2", "c3", "c1", "c4"), sortCommentsLocally(original, CommentSortOrder.LATEST).map { it.id })
    }

    @Test
    fun `shouldAutoLoadComments triggers strictly at threshold boundary and ignores empty or negative indices`() {
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = -1, totalItemsCount = 10))
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = 0, totalItemsCount = 0))
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = 5, totalItemsCount = 10))
        assertTrue(shouldAutoLoadComments(lastVisibleIndex = 10 - COMMENT_AUTO_LOAD_THRESHOLD, totalItemsCount = 10))
        assertTrue(shouldAutoLoadComments(lastVisibleIndex = 9, totalItemsCount = 10))
        assertTrue(shouldAutoLoadComments(lastVisibleIndex = 0, totalItemsCount = 2))
    }

    @Test
    fun `richTextHasInteractiveElement and commentThreadHasInteractiveChildren classify collapsible spoilers images and replies`() {
        val plain200 = CommentRichText(listOf(CommentRichTextNode.Text("a".repeat(200))))
        val plain201 = CommentRichText(listOf(CommentRichTextNode.Text("a".repeat(201))))
        val withSpoiler = CommentRichText(
            listOf(CommentRichTextNode.Styled(CommentTextStyle.SPOILER, listOf(CommentRichTextNode.Text("x")))),
        )
        val withValidImage = CommentRichText(
            listOf(CommentRichTextNode.ImagePlaceholder("https://cdn.example.com/a.png")),
        )
        val withNullImage = CommentRichText(
            listOf(CommentRichTextNode.ImagePlaceholder(null)),
        )

        assertFalse(richTextHasInteractiveElement(plain200))
        assertTrue(richTextHasInteractiveElement(plain201))
        assertTrue(richTextHasInteractiveElement(withSpoiler))
        assertTrue(richTextHasInteractiveElement(withValidImage))
        assertFalse(richTextHasInteractiveElement(withNullImage))

        val plainReplies3 = (1..COLLAPSED_REPLY_COUNT).map { reply("r$it") }
        val plainReplies4 = (1..(COLLAPSED_REPLY_COUNT + 1)).map { reply("r$it") }

        assertFalse(commentThreadHasInteractiveChildren(thread("t1", richText = plain200, replies = plainReplies3)))
        assertTrue(commentThreadHasInteractiveChildren(thread("t2", richText = plain200, replies = plainReplies4)))
        assertTrue(commentThreadHasInteractiveChildren(thread("t3", richText = withSpoiler, replies = emptyList())))
        assertTrue(
            commentThreadHasInteractiveChildren(
                thread("t4", richText = plain200, replies = listOf(reply("r1", richText = withValidImage))),
            ),
        )
        // Interactive reply excluded from visibleReplies slice when total replies <= COLLAPSED_REPLY_COUNT
        val hiddenSpoilerReply = reply("r2", richText = withSpoiler)
        assertFalse(
            commentThreadHasInteractiveChildren(
                thread = thread("t5", richText = plain200, replies = listOf(reply("r1"), hiddenSpoilerReply)),
                visibleReplies = listOf(reply("r1")),
            ),
        )
    }

    // ---- CommentSessionController & CommentPlayerExtension state machine, isolation, and anti-poisoning ----

    @Test
    fun `CommentSessionController switchSource resets state enforces SINGLE_ACTIVE and rejects stale attribution from previous source`() = runBlocking<Unit> {
        val gateA = CompletableDeferred<CommentAttributionResult>()
        val sourceA = ControllableCommentSource(
            sourceId = "source_a",
            defaultPriority = 10,
            onResolveAttribution = {
                withContext(NonCancellable) { gateA.await() }
            },
        )
        val sourceB = ControllableCommentSource(
            sourceId = "source_b",
            defaultPriority = 20,
            onResolveAttribution = {
                CommentAttributionResult(
                    sourceId = "source_b",
                    subjectId = "b-subject",
                    episodeId = "b-ep-1",
                    episodeSort = 1.0,
                    episodeTitle = "B Ep 1",
                    subjectTitle = "Source B Title",
                    origin = CommentAttributionOrigin.CATALOG_SEARCH,
                    confidence = MatchConfidence.HIGH,
                    publishedHints = mapOf(StandardHintKeys.SERIES_TITLE to "Source B Title"),
                )
            },
        )
        val signalBus = DefaultSessionSignalBus()
        val fixture = createControllerFixture(
            sources = listOf(sourceA, sourceB),
            session = fakeSession(signalBus = signalBus),
        )
        try {
            val ctrl = fixture.controller
            assertEquals("source_a", ctrl.activeSource?.sourceId)
            val uiStateBeforeSwitch = assertNotNull(ctrl.commentUiState)

            // Start attribution on source_a (suspended on gateA); source_b must remain untouched
            val staleJob = async(Dispatchers.Unconfined) { ctrl.ensureAttribution(waitForColdStartSignals = false) }
            assertEquals(1, sourceA.attributionCalls)
            assertEquals(0, sourceB.attributionCalls)

            // Switch to source_b while source_a is still in-flight
            ctrl.switchSource("source_b")
            assertEquals("source_b", ctrl.activeSource?.sourceId)
            assertEquals("b-subject", ctrl.attributionResult?.subjectId)
            assertEquals(1, sourceB.attributionCalls)
            assertTrue(ctrl.commentUiState !== uiStateBeforeSwitch)

            // Switching to same source or unknown source must be a no-op
            ctrl.switchSource("source_b")
            ctrl.switchSource("unknown_source")
            assertEquals(1, sourceB.attributionCalls)
            assertEquals("source_b", ctrl.activeSource?.sourceId)

            // Complete stale source_a attribution; must NOT overwrite source_b state or poison signalBus
            gateA.complete(
                CommentAttributionResult(
                    sourceId = "source_a",
                    subjectId = "stale-a-subject",
                    episodeId = null,
                    episodeSort = null,
                    episodeTitle = null,
                    subjectTitle = "Stale A",
                    origin = CommentAttributionOrigin.CATALOG_SEARCH,
                    confidence = MatchConfidence.HIGH,
                    publishedHints = mapOf(StandardHintKeys.externalId("stale") to "bad"),
                ),
            )
            staleJob.await()
            assertEquals("b-subject", ctrl.attributionResult?.subjectId)
            assertEquals("Source B Title", signalBus.hints.value[StandardHintKeys.SERIES_TITLE])
            assertNull(signalBus.hints.value[StandardHintKeys.externalId("stale")])
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `CommentSessionController applyManualClear blocks re-matching across sources until resetManualClearAndRematch restores it`() = runBlocking<Unit> {
        val sourceA = ControllableCommentSource(sourceId = "src_alpha", defaultPriority = 10)
        val sourceB = ControllableCommentSource(
            sourceId = "src_beta",
            defaultPriority = 20,
            onResolveAttribution = {
                CommentAttributionResult(
                    sourceId = "src_beta",
                    subjectId = "beta-42",
                    episodeId = null,
                    episodeSort = null,
                    episodeTitle = null,
                    subjectTitle = "Beta Show",
                    origin = CommentAttributionOrigin.CATALOG_SEARCH,
                )
            },
        )
        val session = fakeSession()
        val fixture = createControllerFixture(sources = listOf(sourceA, sourceB), session = session)
        try {
            val ctrl = fixture.controller
            val initial = assertNotNull(ctrl.ensureAttribution(waitForColdStartSignals = false))
            assertEquals("subj-default", initial.subjectId)
            assertEquals(1, sourceA.attributionCalls)

            // Explicit manual clear persists domain-level MANUAL_EMPTY sentinel
            ctrl.applyManualClear()
            assertTrue(ctrl.isManuallyCleared)
            assertEquals(CommentAttributionOrigin.MANUAL_EMPTY, ctrl.attributionResult?.origin)
            assertTrue(fixture.bindingStore.isDomainExplicitlyEmpty(session.media.mediaKey))

            // Re-running ensureAttribution or retryAttribution MUST short-circuit with zero remote calls
            val afterClear = assertNotNull(ctrl.ensureAttribution(waitForColdStartSignals = false))
            assertTrue(afterClear.isExplicitlyEmpty)
            assertEquals(1, sourceA.attributionCalls)

            ctrl.retryAttribution()
            assertTrue(ctrl.isManuallyCleared)
            assertEquals(1, sourceA.attributionCalls)

            // Switching to another source MUST also short-circuit via domain MANUAL_EMPTY sentinel
            ctrl.switchSource("src_beta")
            assertEquals("src_beta", ctrl.activeSource?.sourceId)
            assertTrue(ctrl.isManuallyCleared)
            assertEquals(0, sourceB.attributionCalls)

            // Resetting manual clear unlocks active source, resets transient health, and rematches cleanly
            ctrl.resetManualClearAndRematch()
            assertFalse(ctrl.isManuallyCleared)
            assertFalse(fixture.bindingStore.isDomainExplicitlyEmpty(session.media.mediaKey))
            assertEquals(1, sourceB.resetHealthCalls)
            assertEquals(1, sourceB.attributionCalls)
            assertEquals("beta-42", ctrl.attributionResult?.subjectId)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `CommentSessionController persistHistory false enforces zero disk reads and zero disk writes across full lifecycle`() = runBlocking<Unit> {
        val mediaKey = "webdav:s1:/Private/IncognitoShow.S01E01.mkv"
        val backingKv = InMemorySourceKeyValueStore()
        val preSeedStore = CommentBindingStore(backingKv)
        preSeedStore.saveDomainExplicitEmpty(mediaKey)
        preSeedStore.save(
            sourceId = "incognito_src",
            mediaCacheKey = mediaKey,
            binding = CommentEpisodeBinding(
                sourceId = "incognito_src",
                subjectId = "disk-cached-subject",
                subjectTitle = "Disk Cached",
                manual = true,
                updatedAtMs = 1_700_000_000_000L,
            ),
        )
        // Re-save domain sentinel so both sentinel and binding exist on disk before incognito session starts
        preSeedStore.saveDomainExplicitEmpty(mediaKey)

        val spyKv = SpyKeyValueStore(backingKv)
        val source = ControllableCommentSource(sourceId = "incognito_src", defaultPriority = 10)
        val session = fakeSession(
            mediaKey = mediaKey,
            fileName = "IncognitoShow.S01E01.mkv",
            logicalPath = "Private/IncognitoShow.S01E01.mkv",
            persistHistory = false,
        )
        val fixture = createControllerFixture(sources = listOf(source), session = session, kvStore = spyKv)
        try {
            val ctrl = fixture.controller
            val auto = assertNotNull(ctrl.ensureAttribution(waitForColdStartSignals = false))
            assertEquals("subj-default", auto.subjectId)
            assertEquals(0, spyKv.readCount)
            assertEquals(0, spyKv.writeCount)

            ctrl.applyManualSubjectSelection(CommentSubjectCandidate("manual-99", "Manual Pick"))
            assertEquals("manual-99", ctrl.attributionResult?.subjectId)
            assertEquals(0, spyKv.readCount)
            assertEquals(0, spyKv.writeCount)

            ctrl.applyManualClear()
            assertTrue(ctrl.isManuallyCleared)
            assertEquals(0, spyKv.readCount)
            assertEquals(0, spyKv.writeCount)

            ctrl.resetManualClearAndRematch()
            assertFalse(ctrl.isManuallyCleared)
            assertEquals("subj-default", ctrl.attributionResult?.subjectId)
            assertEquals(0, spyKv.readCount)
            assertEquals(0, spyKv.writeCount)

            // Pre-existing persisted disk state remains completely untouched
            assertTrue(preSeedStore.isDomainExplicitlyEmpty(mediaKey))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `CommentSessionController low-confidence attribution stays silent and never broadcasts to SessionSignalBus`() = runBlocking<Unit> {
        val mediaKey = "local:/Anime/AmbiguousShow/01.mkv"
        var emitLowConfidence = true
        val source = ControllableCommentSource(
            sourceId = "ambiguous_src",
            defaultPriority = 10,
            onResolveAttribution = {
                if (emitLowConfidence) {
                    CommentAttributionResult(
                        sourceId = "ambiguous_src",
                        subjectId = "guessed-777",
                        episodeId = "guessed-ep-1",
                        episodeSort = 1.0,
                        episodeTitle = "Guessed Ep 1",
                        subjectTitle = "Guessed Title",
                        origin = CommentAttributionOrigin.CATALOG_SEARCH,
                        conflict = false,
                        confidence = MatchConfidence.LOW,
                        candidates = listOf(
                            CommentSubjectCandidate("777", "Candidate A"),
                            CommentSubjectCandidate("888", "Candidate B"),
                        ),
                        publishedHints = mapOf(
                            StandardHintKeys.SERIES_TITLE to "LowConfidencePoison",
                            StandardHintKeys.externalId("bgm") to "777",
                        ),
                    )
                } else {
                    CommentAttributionResult(
                        sourceId = "ambiguous_src",
                        subjectId = "verified-777",
                        episodeId = "verified-ep-1",
                        episodeSort = 1.0,
                        episodeTitle = "Verified Ep 1",
                        subjectTitle = "Verified Title",
                        origin = CommentAttributionOrigin.CATALOG_SEARCH,
                        conflict = false,
                        confidence = MatchConfidence.HIGH,
                        publishedHints = mapOf(
                            StandardHintKeys.SERIES_TITLE to "Verified Title",
                            StandardHintKeys.externalId("bgm") to "777",
                        ),
                    )
                }
            },
        )
        val signalBus = DefaultSessionSignalBus()
        val session = fakeSession(
            mediaKey = mediaKey,
            fileName = "01.mkv",
            logicalPath = "Anime/AmbiguousShow/01.mkv",
            signalBus = signalBus,
        )
        val fixture = createControllerFixture(sources = listOf(source), session = session)
        try {
            val ctrl = fixture.controller
            val muted = assertNotNull(ctrl.ensureAttribution(waitForColdStartSignals = false))
            assertTrue(muted.isLowConfidence)
            assertNull(muted.subjectId)
            assertNull(muted.episodeId)
            assertNull(muted.episodeSort)
            assertNull(muted.subjectTitle)
            assertTrue(muted.publishedHints.isEmpty())
            assertEquals(2, muted.candidates.size)
            assertTrue(signalBus.hints.value.isEmpty())
            assertNull(fixture.bindingStore.load("ambiguous_src", mediaKey))
            assertFalse(fixture.bindingStore.isDomainExplicitlyEmpty(mediaKey))
            assertFalse(ctrl.isManuallyCleared)
            assertEquals(0, source.fetchCalls)

            // Contrast: once high-confidence attribution succeeds, hints ARE published and binding IS persisted
            emitLowConfidence = false
            ctrl.retryAttribution()
            val verified = assertNotNull(ctrl.attributionResult)
            assertFalse(verified.isLowConfidence)
            assertEquals("verified-777", verified.subjectId)
            assertEquals("Verified Title", signalBus.hints.value[StandardHintKeys.SERIES_TITLE])
            assertEquals("777", signalBus.hints.value[StandardHintKeys.externalId("bgm")])
            assertEquals("verified-777", fixture.bindingStore.load("ambiguous_src", mediaKey)?.subjectId)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `CommentSessionController deduplicates concurrent in-flight ensureAttribution calls on same epoch`() = runBlocking<Unit> {
        val gate = CompletableDeferred<CommentAttributionResult>()
        val source = ControllableCommentSource(
            sourceId = "dedup_src",
            defaultPriority = 10,
            onResolveAttribution = { gate.await() },
        )
        val fixture = createControllerFixture(sources = listOf(source))
        try {
            val ctrl = fixture.controller
            val caller1 = async(Dispatchers.Unconfined) { ctrl.ensureAttribution(waitForColdStartSignals = false) }
            val caller2 = async(Dispatchers.Unconfined) { ctrl.ensureAttribution(waitForColdStartSignals = false) }
            assertEquals(1, source.attributionCalls)

            gate.complete(
                CommentAttributionResult(
                    sourceId = "dedup_src",
                    subjectId = "shared-100",
                    episodeId = null,
                    episodeSort = null,
                    episodeTitle = null,
                    subjectTitle = "Shared",
                    origin = CommentAttributionOrigin.CATALOG_SEARCH,
                ),
            )
            val res1 = assertNotNull(caller1.await())
            val res2 = assertNotNull(caller2.await())
            assertEquals("shared-100", res1.subjectId)
            assertEquals("shared-100", res2.subjectId)
            assertEquals(1, source.attributionCalls)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `CommentPlayerExtension guards uninitialized session creation initializes and round-trips backup and cache buckets`() = runBlocking<Unit> {
        val prevHost = CommentPlayerExtension.hostServices
        val prevSettings = CommentPlayerExtension.settingsStore
        val prevKv = CommentPlayerExtension.cacheKvFile
        val prevBindings = CommentPlayerExtension.bindingStore
        val prevRegistry = CommentPlayerExtension.sourceRegistry
        val prevPipeline = CommentPlayerExtension.imagePipeline

        CommentPlayerExtension.hostServices = null
        CommentPlayerExtension.settingsStore = null
        CommentPlayerExtension.cacheKvFile = null
        CommentPlayerExtension.bindingStore = null
        CommentPlayerExtension.sourceRegistry = null
        CommentPlayerExtension.imagePipeline = null

        val dir = Files.createTempDirectory("uvu-cm-ext-test").toFile()
        val httpProvider = StubHttpClientProvider()
        try {
            val ext = CommentPlayerExtension()
            assertEquals(CommentPlayerExtension.EXTENSION_ID, ext.id)
            assertEquals("Comments", ext.displayName)
            assertEquals("Comments", ext.shortDisplayName)
            assertEquals(20, ext.priority)
            assertNull(ext.exportBackupData(includeSecrets = false))
            assertFailsWith<IllegalArgumentException> {
                ext.createSession(fakeSession())
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = httpProvider,
            )
            ext.initialize(services)

            val bindingStore = assertNotNull(CommentPlayerExtension.bindingStore)
            bindingStore.save(
                sourceId = "backup_src",
                mediaCacheKey = "local:/Anime/Show/01.mkv",
                binding = CommentEpisodeBinding(
                    sourceId = "backup_src",
                    subjectId = "subj-555",
                    subjectTitle = "Show",
                    manual = true,
                    updatedAtMs = 1_700_000_000_000L,
                ),
            )

            val exported = assertNotNull(ext.exportBackupData(includeSecrets = false))
            assertTrue(exported.opaquePayloadJson.orEmpty().contains("subj-555"))

            val buckets = ext.storageCacheBuckets(fakeContext())
            assertEquals(1, buckets.size)
            assertEquals("comment_cache", buckets.single().id)
            assertTrue(buckets.single().computeSizeBytes() > 0L)

            buckets.single().clear()
            assertNull(bindingStore.load("backup_src", "local:/Anime/Show/01.mkv"))

            ext.importBackupData(exported, includeSecrets = false)
            assertEquals("subj-555", bindingStore.load("backup_src", "local:/Anime/Show/01.mkv")?.subjectId)
        } finally {
            CommentPlayerExtension.imagePipeline?.close()
            httpProvider.closeAll()
            CommentPlayerExtension.hostServices = prevHost
            CommentPlayerExtension.settingsStore = prevSettings
            CommentPlayerExtension.cacheKvFile = prevKv
            CommentPlayerExtension.bindingStore = prevBindings
            CommentPlayerExtension.sourceRegistry = prevRegistry
            CommentPlayerExtension.imagePipeline = prevPipeline
            dir.deleteRecursively()
        }
    }
}
