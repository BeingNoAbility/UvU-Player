package io.github.beingnoability.uvuplayer.bangumi

import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.plugin.internal.InMemoryPluginKeyValueStorage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneBangumiAttributionResolverTest {
    @Test
    fun `弹弹片名加集号经Bangumi搜索唯一归因并持久化缓存`() = runBlocking {
        val catalog = FakeCatalog(
            searchResults = listOf(
                BangumiCandidate(400602L, "葬送的芙莉莲", "Sousou no Frieren", "2023-09-29", 2, 28, setOf(BangumiCandidateSource.TITLE_SEARCH)),
                BangumiCandidate(500001L, "葬送的芙莉莲 漫画", type = 1, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            ),
        )
        val comments = FakeComments(listOf(BangumiEpisodeRef(1670640L, 0, 5.0, 5.0, "死者的幻影", 42)))
        val storage = InMemoryPluginKeyValueStorage()
        val resolver = StandaloneBangumiAttributionResolver(
            catalog = catalog,
            commentProvider = comments,
            cacheRepository = BangumiAttributionCacheRepository(storage),
        )

        val first = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "local:frieren-05",
                fileName = "[LoliHouse] 葬送的芙莉莲 S01E05.mkv",
                dandanAnimeTitle = "葬送的芙莉莲",
                episodeHint = 5,
            ),
        )

        assertEquals(400602L, first.subjectId)
        assertEquals(1670640L, first.episodeId)
        assertEquals(BangumiAttributionSource.DANDAN_BRIDGE, first.source)
        assertFalse(first.conflict)

        val second = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "local:frieren-05",
                fileName = "[LoliHouse] 葬送的芙莉莲 S01E05.mkv",
            ),
        )
        assertEquals(400602L, second.subjectId)
        assertEquals(BangumiAttributionSource.LOCAL_CACHE, second.source)
        assertEquals(1, catalog.searchCount, "命中插件本地缓存后不得重复搜 Bangumi")
    }

    @Test
    fun `多季候选按显式季标精准消歧且不误选第一季`() = runBlocking {
        val catalog = FakeCatalog(
            searchResults = listOf(
                BangumiCandidate(227263L, "碧蓝之海", type = 2, episodeCount = 12, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                BangumiCandidate(511999L, "碧蓝之海 第二季", type = 2, episodeCount = 12, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            ),
        )
        val resolver = StandaloneBangumiAttributionResolver(catalog)

        val result = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "smb:gb-s2e3",
                fileName = "Grand.Blue.S02E03.mkv",
                dandanAnimeTitle = "碧蓝之海 第二季",
            ),
        )

        assertEquals(511999L, result.subjectId)
        assertFalse(result.conflict)
    }

    @Test
    fun `多候选歧义时标记conflict并支持手动覆盖优先于自动写入`() = runBlocking {
        val catalog = FakeCatalog(
            searchResults = listOf(
                BangumiCandidate(1001L, "某动画 TV", type = 2, episodeCount = 12, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                BangumiCandidate(1002L, "某动画 Remake", type = 2, episodeCount = 12, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            ),
            subjects = mapOf(
                1002L to BangumiCandidate(1002L, "某动画 Remake", type = 2, episodeCount = 12, sources = setOf(BangumiCandidateSource.ID_LOOKUP)),
            ),
        )
        val cache = BangumiAttributionCacheRepository(InMemoryPluginKeyValueStorage())
        val resolver = StandaloneBangumiAttributionResolver(catalog, cacheRepository = cache)

        val ambiguous = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "dav:ambiguous",
                fileName = "某动画 S01E01.mkv",
            ),
        )
        assertTrue(ambiguous.conflict)
        assertEquals(2, ambiguous.candidates.size)
        assertNull(cache.load("dav:ambiguous"), "冲突结果不得写入自动确认缓存")

        val manual = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "dav:ambiguous",
                fileName = "某动画 S01E01.mkv",
                manualSubjectId = 1002L,
            ),
        )
        assertEquals(1002L, manual.subjectId)
        assertEquals(BangumiAttributionSource.MANUAL_OVERRIDE, manual.source)
        assertFalse(manual.conflict)

        cache.save("dav:ambiguous", 1001L, "某动画 TV", manual = false)
        assertEquals(1002L, cache.load("dav:ambiguous")?.subjectId, "自动归因不得覆盖已保存的手动选择")
    }

    @Test
    fun `external metadata overrides auto cache but yields to manual binding and stays non-manual in cache`() = runBlocking {
        val cache = BangumiAttributionCacheRepository(io.github.beingnoability.uvuplayer.plugin.internal.InMemoryPluginKeyValueStorage())
        val catalog = FakeCatalog(
            subjects = mapOf(
                1001L to BangumiCandidate(
                    subjectId = 1001L,
                    title = "自动缓存番剧",
                    type = 2,
                    sources = setOf(BangumiCandidateSource.ID_LOOKUP),
                ),
                2002L to BangumiCandidate(
                    subjectId = 2002L,
                    title = "外部元数据番剧",
                    type = 2,
                    sources = setOf(BangumiCandidateSource.EXT_LINKER),
                ),
                3003L to BangumiCandidate(
                    subjectId = 3003L,
                    title = "用户手动绑定番剧",
                    type = 2,
                    sources = setOf(BangumiCandidateSource.ID_LOOKUP),
                ),
            ),
        )
        val comments = FakeComments(emptyList())
        val resolver = StandaloneBangumiAttributionResolver(
            catalog = catalog,
            commentProvider = comments,
            cacheRepository = cache,
        )

        // 1. Seed automatic non-manual cache (subject 1001)
        cache.save("ext:item1", 1001L, "自动缓存番剧", manual = false)

        // 2. External metadata (subject 2002) beats non-manual auto cache (1001)
        val fromExternal = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "ext:item1",
                fileName = "episode01.mkv",
                externalSubjectId = 2002L,
            ),
        )
        assertEquals(2002L, fromExternal.subjectId)
        assertEquals(BangumiAttributionSource.EXTERNAL_METADATA, fromExternal.source)
        assertFalse(fromExternal.conflict)

        // 3. External metadata must NOT poison cache as manual = true
        val cachedAfterExternal = cache.load("ext:item1")
        assertTrue(cachedAfterExternal == null || !cachedAfterExternal.manual, "外部元数据归因不得写入 manual=true")

        // 4. Explicit manual binding (3003) overrides external metadata (2002)
        val manual = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "ext:item1",
                fileName = "episode01.mkv",
                manualSubjectId = 3003L,
                externalSubjectId = 2002L,
            ),
        )
        assertEquals(3003L, manual.subjectId)
        assertEquals(BangumiAttributionSource.MANUAL_OVERRIDE, manual.source)
        assertTrue(cache.load("ext:item1")?.manual == true)

        // 5. Subsequent resolution with persisted manual cache STILL beats externalSubjectId (2002)
        val persistedManual = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "ext:item1",
                fileName = "episode01.mkv",
                externalSubjectId = 2002L,
            ),
        )
        assertEquals(3003L, persistedManual.subjectId)
        assertEquals(BangumiAttributionSource.LOCAL_CACHE, persistedManual.source)
    }

    private class FakeCatalog(
        private val searchResults: List<BangumiCandidate> = emptyList(),
        private val subjects: Map<Long, BangumiCandidate> = emptyMap(),
    ) : BangumiCatalog {
        var searchCount = 0
            private set

        override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> {
            searchCount++
            return searchResults
        }

        override suspend fun getSubject(subjectId: Long): BangumiCandidate? =
            subjects[subjectId] ?: searchResults.firstOrNull { it.subjectId == subjectId }
    }

    private class FakeComments(private val episodes: List<BangumiEpisodeRef>) : BangumiCommentProviderContract {
        override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean): List<BangumiEpisodeRef> = episodes
        override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean): List<BangumiEpisodeCommentThread> =
            emptyList()

        override suspend fun clear() = Unit
    }
}
