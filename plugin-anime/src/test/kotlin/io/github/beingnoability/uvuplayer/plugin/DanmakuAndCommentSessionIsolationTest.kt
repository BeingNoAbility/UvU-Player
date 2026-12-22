package io.github.beingnoability.uvuplayer.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionRequest
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageLoader
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.comment.contract.CommentThread
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuAutoMatchRequest
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuBackendMatchOutcome
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuEpisodeCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuManualSelection
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuMatchedEpisode
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSourceBackend
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.plugin.internal.InMemoryPluginKeyValueStorage
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DanmakuAndCommentSessionIsolationTest {

    private class FakeStorage : Storage {
        private val map = linkedMapOf<String, Any>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class FakeSecretStorage : SecretStorage {
        private val map = linkedMapOf<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private val dummyHttpProvider = object : ExtensionHttpClientProvider {
        override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
            throw UnsupportedOperationException("mock backend does not use network")
        override fun createOriginScopedTlsClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyUrl: String?): HttpClient =
            throw UnsupportedOperationException("mock backend does not use network")
        override fun evictOriginByUrl(url: String?) = Unit
    }

    private fun testSession(media: MediaPlaybackContext): ExtensionPlayerSession {
        val dummyContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        return object : ExtensionPlayerSession {
            override val context: Context = dummyContext
            override val media: MediaPlaybackContext = media
            override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
            override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
            override val seekEvents: Flow<Long> = emptyFlow()
            override val isTvDevice: Boolean = true
            override fun seekTo(targetPositionMs: Long) = Unit
            override fun showToast(message: String) = Unit
            override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) = Unit
        }
    }

    @Test
    fun `danmaku manual clear persists on local file without hash blocks auto-match and restores cleanly on reset`() = runBlocking {
        val kv = InMemoryPluginKeyValueStorage()
        val matchRepo = ManualMatchCacheRepository(kv)
        val index = AnimePluginMediaKeyIndex(kv)
        val settingsStore = AnimePluginSettingsStore(FakeStorage(), FakeSecretStorage(), this)
        settingsStore.ensureLoaded()

        // Local file with stableRemoteKey = null and computePrefixMd5AndSize = { null } -> tests mediaKey fallback!
        val media = MediaPlaybackContext(
            mediaKey = "local:/sdcard/Movies/HomeVideo_01.mkv",
            fileName = "HomeVideo_01.mkv",
            urlOrPath = "/sdcard/Movies/HomeVideo_01.mkv",
            stableRemoteKey = null,
            sourceKind = ExtensionSourceKind.LOCAL,
            computePrefixMd5AndSize = { null },
        )
        val session = testSession(media)

        var autoMatchCalls = 0
        val mockBackend = object : DanmakuSourceBackend {
            override val providerId: String = "mock.dm"
            override val displayName: String = "MockDM"
            override suspend fun autoMatch(request: DanmakuAutoMatchRequest): DanmakuBackendMatchOutcome {
                autoMatchCalls++
                return DanmakuBackendMatchOutcome(
                    matched = DanmakuMatchedEpisode(
                        providerId = providerId,
                        episodeId = "ep:1",
                        seriesId = "s:1",
                        seriesTitle = "Wrong Auto Anime",
                        episodeTitle = "Ep 1",
                        matchMethod = DanmakuMatchMethod.FILENAME_SEARCH,
                    ),
                )
            }

            override suspend fun fetchDanmaku(episodeId: String): Result<List<DanmakuEntry>> =
                Result.success(listOf(DanmakuEntry(2.0, DanmakuMode.SCROLL, 0xFFFFFF, "dm-$episodeId", DanmakuSource.CUSTOM)))

            override suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>> = Result.success(emptyList())
            override suspend fun listEpisodes(seriesId: String): Result<List<DanmakuEpisodeCandidate>> = Result.success(emptyList())
        }

        val feature = DanmakuSessionFeature(
            session = session,
            identity = EpisodeIdentityCoordinator(session),
            settingsStore = settingsStore,
            manualMatchRepo = matchRepo,
            mediaKeyIndex = index,
            httpClientProvider = dummyHttpProvider,
            scope = this,
            onStateChanged = {},
            backendFactory = { mockBackend },
            mainDispatcher = Dispatchers.Unconfined,
        )

        // 1. Initial auto-match succeeds
        val first = feature.runSidecarAndAutoMatch(settingsStore.state.value, mockBackend)
        assertTrue(first.matched)
        assertEquals(1, feature.entries.size)
        assertEquals(1, autoMatchCalls)

        // 2. User sets explicit empty -> entries cleared, ClearedByUser status, persisted under mediaKey fallback
        feature.applyManualClear()
        assertTrue(feature.entries.isEmpty())
        assertIs<DanmakuMatchStatus.ClearedByUser>(feature.matchStatus)
        assertTrue(feature.isManuallyCleared)
        assertTrue(feature.isLockedByHighConfidence)

        // 3. New session opening the same local file immediately short-circuits with ZERO autoMatch calls!
        val reopened = DanmakuSessionFeature(
            session = session,
            identity = EpisodeIdentityCoordinator(session),
            settingsStore = settingsStore,
            manualMatchRepo = matchRepo,
            mediaKeyIndex = index,
            httpClientProvider = dummyHttpProvider,
            scope = this,
            onStateChanged = {},
            backendFactory = { mockBackend },
            mainDispatcher = Dispatchers.Unconfined,
        )
        val second = reopened.runSidecarAndAutoMatch(settingsStore.state.value, mockBackend)
        assertFalse(second.matched)
        assertTrue(second.suppressedByManualEmpty)
        assertIs<DanmakuMatchStatus.ClearedByUser>(reopened.matchStatus)
        assertEquals(1, autoMatchCalls, "reopened explicitly-empty episode must not call backend autoMatch")

        // 4. Reset auto-match clears explicit empty and re-runs auto-match cleanly
        reopened.resetManualClearAndRematch()
        assertEquals(2, autoMatchCalls)
        assertIs<DanmakuMatchStatus.Matched>(reopened.matchStatus)
        assertEquals(1, reopened.entries.size)

        // 5. Manual selection replaces explicit empty cleanly
        reopened.applyManualClear()
        assertTrue(reopened.isManuallyCleared)
        reopened.applyManualMatchSelection(
            mockBackend,
            DanmakuManualSelection("mock.dm", "ep:99", "s:99", "Right Anime", "Ep 99", "99"),
        )
        assertFalse(reopened.isManuallyCleared)
        assertEquals("dm-ep:99", reopened.entries.single().text)
    }

    @Test
    fun `comment session manual clear persists MANUAL_EMPTY without touching danmaku and resets cleanly`() = runBlocking {
        val kv = InMemoryPluginKeyValueStorage()
        val attrRepo = BangumiAttributionCacheRepository(kv)
        val index = AnimePluginMediaKeyIndex(kv)
        val settingsStore = AnimePluginSettingsStore(FakeStorage(), FakeSecretStorage(), this)
        settingsStore.ensureLoaded()

        val media = MediaPlaybackContext(
            mediaKey = "smb:c1:/Movies/Clip.mkv",
            fileName = "Clip.mkv",
            urlOrPath = "smb://host/share/Clip.mkv",
            stableRemoteKey = "smb:c1:/Movies/Clip.mkv",
            sourceKind = ExtensionSourceKind.SMB,
        )
        val session = testSession(media)

        val clearedKeys = mutableSetOf<String>()
        var resolveCalls = 0
        val mockCommentBackend = object : CommentSourceBackend {
            override val providerId: String = "mock.comments"
            override val displayName: String = "MockComments"
            override suspend fun resolveAttribution(request: CommentAttributionRequest): CommentAttributionResult {
                resolveCalls++
                if (request.cacheKey in clearedKeys) {
                    return CommentAttributionResult(
                        providerId = providerId,
                        subjectId = null,
                        episodeId = null,
                        episodeSort = null,
                        episodeTitle = null,
                        subjectTitle = null,
                        source = CommentAttributionSource.MANUAL_EMPTY,
                        conflict = false,
                        candidates = emptyList(),
                    )
                }
                return CommentAttributionResult(
                    providerId = providerId,
                    subjectId = "subj:1",
                    episodeId = "ep:1",
                    episodeSort = 1.0,
                    episodeTitle = "Ep 1",
                    subjectTitle = "Wrong Comment Subject",
                    source = CommentAttributionSource.CATALOG_SEARCH,
                    conflict = false,
                    candidates = emptyList(),
                )
            }

            override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()
            override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> = emptyList()
            override suspend fun getEpisodeComments(episodeId: String, refresh: Boolean): List<CommentThread> = emptyList()
            override suspend fun saveManualEpisodeSelection(cacheKey: String, subjectId: String, subjectTitle: String, episode: CommentEpisodeRef) = Unit
            override suspend fun saveExplicitEmpty(cacheKey: String, folderCacheKey: String?) { clearedKeys += cacheKey }
            override suspend fun clearManualOverride(cacheKey: String) { clearedKeys -= cacheKey }
            override suspend fun clearMemoryCache() = Unit
        }
        val dummyImageLoader = object : CommentImageLoader {
            override suspend fun loadAvatar(url: String, allowCustomTls: Boolean): ByteArray? = null
            override suspend fun loadContentImage(url: String, allowedHosts: Set<String>, allowCustomTls: Boolean): ByteArray = ByteArray(0)
        }

        val commentFeature = CommentSessionFeature(
            session = session,
            identity = EpisodeIdentityCoordinator(session),
            settingsStore = settingsStore,
            attributionCacheRepo = attrRepo,
            mediaKeyIndex = index,
            httpClientProvider = dummyHttpProvider,
            scope = this,
            isInitialPipelineStarted = { true },
            externalHintsProvider = { emptyMap() },
            onOpenSubjectPicker = {},
            onStateChanged = {},
            backendFactory = { mockCommentBackend to dummyImageLoader },
        )

        val initial = commentFeature.ensureAttribution()
        assertEquals("subj:1", initial?.subjectId)
        assertFalse(commentFeature.isManuallyCleared)

        commentFeature.applyManualClear()
        assertTrue(commentFeature.isManuallyCleared)
        assertNull(commentFeature.attributionResult?.subjectId)
        assertEquals(CommentAttributionSource.MANUAL_EMPTY, commentFeature.attributionResult?.source)

        commentFeature.resetManualClearAndRematch()
        assertFalse(commentFeature.isManuallyCleared)
        assertEquals("subj:1", commentFeature.attributionResult?.subjectId)
        assertEquals(2, resolveCalls)
    }
}
