package io.github.beingnoability.uvuplayer.comment.contract

import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidateSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiCatalog
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionRequest
import io.github.beingnoability.uvuplayer.bangumi.StandaloneBangumiAttributionResolver
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentBackend
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuAutoMatchRequest
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuBackendMatchOutcome
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuEpisodeCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuMatchedEpisode
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.danmaku.contract.DanmakuSourceBackend
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.FolderDanmakuBinding
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.plugin.internal.InMemoryPluginKeyValueStorage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformDecouplingAndEmptyOverrideTest {

    @Test
    fun `danmaku explicit empty persists permanently resists auto overwrite and allows manual override or reset`() = runBlocking {
        var now = 1_000L
        val storage = InMemoryPluginKeyValueStorage()
        val repo = ManualMatchCacheRepository(storage, nowMillis = { now })

        // 1. User marks episode explicitly empty
        repo.saveExplicitEmpty("ep-key-1", providerId = "dandanplay")
        val loaded = repo.load("ep-key-1")
        assertNotNull(loaded)
        assertTrue(loaded.explicitlyEmpty)
        assertTrue(loaded.isManual)
        assertNull(loaded.expiresAt)

        // 2. Auto-match attempt cannot overwrite explicit empty, even after 60 days
        now += 60L * 24L * 3600L * 1000L
        repo.save(
            "ep-key-1",
            ManualMatchCacheEntry(
                episodeId = "999",
                seriesId = "100",
                seriesTitle = "Wrong Auto Match",
                episodeTitle = "Ep 1",
                updatedAt = now,
                matchMethod = DanmakuMatchMethod.FILENAME_SEARCH.name,
            ),
        )
        val afterAuto = repo.load("ep-key-1")
        assertNotNull(afterAuto)
        assertTrue(afterAuto.explicitlyEmpty)
        assertEquals("", afterAuto.episodeId)

        // 3. Explicit manual selection replaces explicit empty
        repo.save(
            "ep-key-1",
            ManualMatchCacheEntry(
                episodeId = "bili:cid_777",
                seriesId = "bili:BV1xx",
                seriesTitle = "Manual Pick",
                episodeTitle = "EP 01",
                updatedAt = now + 100L,
                providerId = "bilibili",
                matchMethod = DanmakuMatchMethod.MANUAL.name,
            ),
        )
        val afterManual = repo.load("ep-key-1")
        assertNotNull(afterManual)
        assertFalse(afterManual.explicitlyEmpty)
        assertEquals("bili:cid_777", afterManual.episodeId)
        assertEquals("bilibili", afterManual.providerId)

        // 4. Clearing removes entry completely so auto-match can run again
        repo.clear("ep-key-1")
        assertNull(repo.load("ep-key-1"))
    }

    @Test
    fun `comment explicit empty short-circuits Tier-1 with zero HTTP calls and preserves manual folder cache`() = runBlocking {
        val storage = InMemoryPluginKeyValueStorage()
        val cacheRepo = BangumiAttributionCacheRepository(storage)
        var catalogCalls = 0
        val catalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> {
                catalogCalls++
                return listOf(BangumiCandidate(42L, "Should Never Be Called", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)))
            }

            override suspend fun getSubject(subjectId: Long): BangumiCandidate? {
                catalogCalls++
                return BangumiCandidate(subjectId, "Subject $subjectId", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
            }
        }
        val comments = object : BangumiCommentProviderContract {
            override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean): List<BangumiEpisodeRef> = emptyList()
            override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean): List<BangumiEpisodeCommentThread> = emptyList()
            override suspend fun clear() {}
        }

        // Seed both an auto folder cache and a manual folder cache
        cacheRepo.saveFolder("folder:auto", subjectId = 100L, animeTitle = "Auto Folder", manual = false)
        cacheRepo.saveFolder("folder:manual", subjectId = 200L, animeTitle = "Manual Folder", manual = true)

        val backend = BangumiCommentBackend(
            catalog = catalog,
            commentProvider = comments,
            cacheRepository = cacheRepo,
        )

        // Save explicit empty on episode with auto folder -> clears auto folder, writes MANUAL_EMPTY
        backend.saveExplicitEmpty(cacheKey = "ep:home-video", folderCacheKey = "folder:auto")
        assertNull(cacheRepo.loadFolder("folder:auto"))

        // Save explicit empty on another episode sharing a manual folder -> preserves manual folder!
        backend.saveExplicitEmpty(cacheKey = "ep:bonus-clip", folderCacheKey = "folder:manual")
        assertNotNull(cacheRepo.loadFolder("folder:manual"))

        // Resolve with externalSubjectId + folder + dandan URL hint -> STILL returns MANUAL_EMPTY with ZERO HTTP calls!
        val result = backend.resolveAttribution(
            CommentAttributionRequest(
                cacheKey = "ep:bonus-clip",
                fileName = "My Show - 01.mkv",
                externalIds = mapOf("bangumi" to "99999"),
                externalHints = mapOf("bangumi_url" to "https://bgm.tv/subject/88888", "series_title" to "Some Anime"),
                folderCacheKey = "folder:manual",
            ),
        )
        assertEquals(CommentAttributionSource.MANUAL_EMPTY, result.source)
        assertTrue(result.isExplicitlyEmpty)
        assertNull(result.subjectId)
        assertEquals(0, catalogCalls, "MANUAL_EMPTY must short-circuit with zero remote requests")

        // Also check StandaloneBangumiAttributionResolver directly returns BangumiAttributionSource.MANUAL_EMPTY
        val direct = StandaloneBangumiAttributionResolver(catalog, comments, cacheRepo).resolve(
            StandaloneAttributionRequest(
                cacheKey = "ep:bonus-clip",
                fileName = "My Show - 01.mkv",
                externalSubjectId = 99999L,
                dandanBangumiUrl = "https://bgm.tv/subject/88888",
            ),
        )
        assertEquals(BangumiAttributionSource.MANUAL_EMPTY, direct.source)
        assertNull(direct.subjectId)
        assertEquals(0, catalogCalls)

        // Resetting manual override restores catalog lookup
        backend.clearManualOverride("ep:bonus-clip")
        val afterReset = backend.resolveAttribution(
            CommentAttributionRequest(
                cacheKey = "ep:bonus-clip",
                fileName = "My Show - 01.mkv",
                externalIds = mapOf("bangumi" to "555"),
            ),
        )
        assertEquals("555", afterReset.subjectId)
        assertEquals(CommentAttributionSource.EXTERNAL_METADATA, afterReset.source)
        assertTrue(catalogCalls > 0)
    }

    @Test
    fun `third-party non-numeric DanmakuSourceBackend and CommentSourceBackend work with zero Dandanplay or Bangumi coupling`() = runBlocking {
        // Custom 3rd-party Danmaku backend using string BV/cid IDs
        val customDanmaku = object : DanmakuSourceBackend {
            override val providerId: String = "custom.bili"
            override val displayName: String = "Custom Bili"
            override suspend fun autoMatch(request: DanmakuAutoMatchRequest): DanmakuBackendMatchOutcome =
                DanmakuBackendMatchOutcome(
                    matched = DanmakuMatchedEpisode(
                        providerId = providerId,
                        episodeId = "cid:abc_01",
                        seriesId = "bv:BV1TEST",
                        seriesTitle = "Indie Short",
                        episodeTitle = "Part 1",
                        matchMethod = DanmakuMatchMethod.FILENAME_SEARCH,
                    ),
                )

            override suspend fun matchFromFolderBinding(
                binding: FolderDanmakuBinding,
                request: DanmakuAutoMatchRequest,
            ): DanmakuBackendMatchOutcome = DanmakuBackendMatchOutcome()

            override suspend fun fetchDanmaku(episodeId: String): Result<List<DanmakuEntry>> =
                Result.success(
                    listOf(
                        DanmakuEntry(1.5, DanmakuMode.SCROLL, 0xFFFFFF, "hello $episodeId", DanmakuSource.CUSTOM),
                    ),
                )

            override suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>> =
                Result.success(listOf(DanmakuSeriesCandidate("bv:BV1TEST", "Indie Short", "Web")))

            override suspend fun listEpisodes(seriesId: String): Result<List<DanmakuEpisodeCandidate>> =
                Result.success(listOf(DanmakuEpisodeCandidate("cid:abc_01", "1", "Part 1")))
        }

        // Custom 3rd-party Comment backend using string slugs
        val emptyKeys = mutableSetOf<String>()
        val customComments = object : CommentSourceBackend {
            override val providerId: String = "custom.douban"
            override val displayName: String = "Douban"

            override suspend fun resolveAttribution(request: CommentAttributionRequest): CommentAttributionResult {
                if (request.cacheKey in emptyKeys) {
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
                    subjectId = "douban:subj_indie",
                    episodeId = "douban:ep_1",
                    episodeSort = 1.0,
                    episodeTitle = "Ep 1",
                    subjectTitle = "Indie Short",
                    source = CommentAttributionSource.CATALOG_SEARCH,
                    conflict = false,
                    candidates = listOf(CommentSubjectCandidate("douban:subj_indie", "Indie Short")),
                )
            }

            override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> =
                listOf(CommentSubjectCandidate("douban:subj_indie", "Indie Short"))

            override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> =
                listOf(CommentEpisodeRef("douban:ep_1", isSpecial = false, sort = 1.0, episodeNumber = 1.0, title = "Ep 1", commentCount = 1))

            override suspend fun getEpisodeComments(episodeId: String, refresh: Boolean): List<CommentThread> =
                listOf(
                    CommentThread(
                        id = "c:1",
                        author = CommentAuthor("u:1", "alice", "Alice"),
                        createdAtSeconds = 1_700_000_000L,
                        content = CommentRichText(listOf(CommentRichTextNode.Text("Great short!"))),
                        replies = emptyList(),
                        reactionCount = 7,
                    ),
                )

            override suspend fun saveManualEpisodeSelection(
                cacheKey: String,
                subjectId: String,
                subjectTitle: String,
                episode: CommentEpisodeRef,
            ) {}

            override suspend fun saveExplicitEmpty(cacheKey: String, folderCacheKey: String?) {
                emptyKeys += cacheKey
            }

            override suspend fun clearManualOverride(cacheKey: String) {
                emptyKeys -= cacheKey
            }

            override suspend fun clearMemoryCache() {}
        }

        val dmOutcome = customDanmaku.autoMatch(DanmakuAutoMatchRequest(fileName = "Indie Short 01.mkv", urlOrPath = "/a/b"))
        assertEquals("cid:abc_01", dmOutcome.matched?.episodeId)
        assertEquals("hello cid:abc_01", customDanmaku.fetchDanmaku("cid:abc_01").getOrThrow().single().text)

        val cmAttr = customComments.resolveAttribution(CommentAttributionRequest(cacheKey = "k1", fileName = "Indie Short 01.mkv"))
        assertEquals("douban:subj_indie", cmAttr.subjectId)
        assertEquals("Alice", customComments.getEpisodeComments("douban:ep_1").single().author.displayName)

        customComments.saveExplicitEmpty("k1", null)
        assertTrue(customComments.resolveAttribution(CommentAttributionRequest(cacheKey = "k1", fileName = "Indie Short 01.mkv")).isExplicitlyEmpty)
    }
}
