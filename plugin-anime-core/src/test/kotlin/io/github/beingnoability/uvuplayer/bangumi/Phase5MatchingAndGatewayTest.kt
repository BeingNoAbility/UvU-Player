package io.github.beingnoability.uvuplayer.bangumi

import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayProxyConfig
import io.github.beingnoability.uvuplayer.domain.MediaFormHint
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase5MatchingAndGatewayTest {

    @Test
    fun `XOR-0x37 obfuscated UnU-Gateway configs decode cleanly and scope image auth headers to gateway origin`() {
        val dandanUrl = DandanplayProxyConfig.proxyUrl()
        val bgmApi = BangumiGatewayConfig.apiBaseUrl()
        val bgmImg = BangumiGatewayConfig.imageBaseUrl()
        val key = BangumiGatewayConfig.apiKey()

        assertTrue(dandanUrl.startsWith("https://") && dandanUrl.endsWith("/dandan"))
        assertTrue(bgmApi.startsWith("https://") && bgmApi.endsWith("/bgm"))
        assertTrue(bgmImg.startsWith("https://") && bgmImg.endsWith("/bgm/i"))
        assertEquals(key, DandanplayProxyConfig.apiKey())
        assertTrue(key.length >= 32)

        val gwHeaders = gatewayImageAuthHeaders("$bgmImg/pic/user/s/1.jpg")
        assertEquals(key, gwHeaders["X-API-Key"])
        assertEquals(BangumiGatewayConfig.userAgent(), gwHeaders["User-Agent"])
        assertEquals(BangumiGatewayConfig.userAgent(), DandanplayProxyConfig.userAgent())
        assertTrue(BangumiGatewayConfig.userAgent().startsWith("UnU-Player/"))

        // Official & third-party origins MUST NOT receive X-API-Key
        assertTrue(gatewayImageAuthHeaders("https://lain.bgm.tv/pic/user/s/1.jpg").isEmpty())
        assertTrue(gatewayImageAuthHeaders("https://evil.example.test/bgm/i/1.jpg").isEmpty())
    }

    @Test
    fun `BangumiGatewayRequestGate enforces 275ms spacing, 429 fast-fail, and dual 5-min circuit breakers`() = runBlocking {
        var nowMs = 1_000L
        val sleeps = mutableListOf<Long>()
        BangumiGatewayRequestGate.resetForTest(
            newClock = { nowMs },
            newSleeper = { ms ->
                sleeps += ms
                nowMs += ms
            },
        )
        try {
            BangumiGatewayRequestGate.awaitRequestSlot()
            assertEquals(emptyList(), sleeps)

            // Immediate second call sleeps 275ms (pacingDeadline)
            BangumiGatewayRequestGate.awaitRequestSlot()
            assertEquals(listOf(275L), sleeps)

            // 429 with Retry-After=5 sets rateLimitDeadline -> fast-fail immediately without sleeping!
            BangumiGatewayRequestGate.recordRateLimit(5L)
            var thrown: BangumiRateLimitException? = null
            try {
                BangumiGatewayRequestGate.awaitRequestSlot()
            } catch (e: BangumiRateLimitException) {
                thrown = e
            }
            assertTrue(thrown != null && thrown.retryAfterSeconds == 5L, "429 must fast-fail without sleeping")
            assertEquals(listOf(275L), sleeps)
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "5s 429 alone must not trip 5-min circuit")

            // Severe 429 (>=15s) opens gatewayCircuitOpenUntil for 5 minutes
            BangumiGatewayRequestGate.recordRateLimit(20L)
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // Advance 5 minutes -> gateway circuit closes cleanly
            nowMs += BangumiGatewayRequestGate.CIRCUIT_OPEN_MS + 1L
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // 2 consecutive 5xx/failures trip gateway circuit breaker
            assertFalse(BangumiGatewayRequestGate.recordGatewayFailure())
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())
            assertTrue(BangumiGatewayRequestGate.recordGatewayFailure())
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // Independent officialBridgeCooldownUntil opens on bridge failure and expires after 5 min
            assertFalse(BangumiGatewayRequestGate.isOfficialBridgeOnCooldown())
            BangumiGatewayRequestGate.recordOfficialBridgeFailure()
            assertTrue(BangumiGatewayRequestGate.isOfficialBridgeOnCooldown())
            nowMs += BangumiGatewayRequestGate.CIRCUIT_OPEN_MS + 1L
            assertFalse(BangumiGatewayRequestGate.isOfficialBridgeOnCooldown())
        } finally {
            BangumiGatewayRequestGate.resetForTest()
        }
    }

    @Test
    fun `BangumiAttributionCacheRepository expires auto entries after TTL while preserving manual overrides`() = runBlocking {
        var nowMs = 1_700_000_000_000L
        val repo = BangumiAttributionCacheRepository(nowMillis = { nowMs })
        repo.save("auto-short", 101L, "新番A", manual = false, subjectType = 2, ttlMillis = BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS)
        repo.save("manual-keep", 202L, "手动番", manual = true, subjectType = 2)

        assertEquals(101L, repo.load("auto-short")?.subjectId)
        assertEquals(202L, repo.load("manual-keep")?.subjectId)

        nowMs += BangumiAttributionCacheRepository.SHORT_AUTO_TTL_MS + 1_000L
        assertNull(repo.load("auto-short"), "24h auto-cache entry must expire")
        assertEquals(202L, repo.load("manual-keep")?.subjectId, "manual entry must never expire")
    }

    @Test
    fun `extractBangumiSubjectIdFromUrl parses bgm tv bangumi tv and chii in subject links`() {
        assertEquals(400602L, extractBangumiSubjectIdFromUrl("https://bangumi.tv/subject/400602"))
        assertEquals(328609L, extractBangumiSubjectIdFromUrl("https://bgm.tv/subject/328609/"))
        assertEquals(12345L, extractBangumiSubjectIdFromUrl("http://chii.in/subject/12345"))
        assertNull(extractBangumiSubjectIdFromUrl("https://example.com/subject/12345"))
        assertNull(extractBangumiSubjectIdFromUrl(""))
    }

    @Test
    fun `StandaloneResolver bridges bangumiUrl directly, walks sequel graph in OFFICIAL mode, and skips it in GATEWAY mode`() = runBlocking {
        var relatedCalls = 0
        val episodesBySubject = mapOf(
            100L to (1..22).map { BangumiEpisodeRef(id = 1000L + it, type = 0, sort = it.toDouble(), episodeNumber = it.toDouble(), title = "Ep$it", commentCount = 1) },
            200L to (1..22).map { BangumiEpisodeRef(id = 2000L + it, type = 0, sort = (22 + it).toDouble(), episodeNumber = it.toDouble(), title = "S2Ep$it", commentCount = 1) },
        )
        val comments = object : BangumiCommentProviderContract {
            override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean) = episodesBySubject[subjectId].orEmpty()
            override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean): List<BangumiEpisodeCommentThread> = emptyList()
            override suspend fun clear() {}
        }

        fun makeCatalog(supportsRelated: Boolean) = object : BangumiCatalog {
            override val supportsRelatedSubjects: Boolean = supportsRelated
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = listOf(
                BangumiCandidate(subjectId = 100L, title = "3月的狮子", type = 2, episodeCount = 22, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            )
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = when (subjectId) {
                100L -> BangumiCandidate(subjectId = 100L, title = "3月的狮子", type = 2, episodeCount = 22, platform = "TV", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                200L -> BangumiCandidate(subjectId = 200L, title = "3月的狮子 第二季", type = 2, episodeCount = 22, platform = "TV", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                400602L -> BangumiCandidate(subjectId = 400602L, title = "葬送的芙莉莲", type = 2, episodeCount = 28, platform = "TV", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                else -> null
            }
            override suspend fun getRelatedSubjects(subjectId: Long): List<BangumiRelatedSubject> {
                relatedCalls++
                return if (subjectId == 100L) {
                    listOf(BangumiRelatedSubject(id = 200L, type = 2, name = "3-gatsu no Lion 2nd Season", nameCn = "3月的狮子 第二季", relation = "续集"))
                } else emptyList()
            }
        }

        // 1. Dandanplay bangumiUrl direct bridge
        val officialResolver = StandaloneBangumiAttributionResolver(makeCatalog(true), comments)
        val bridged = officialResolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "k-bridge",
                fileName = "01.mkv",
                dandanBangumiUrl = "https://bangumi.tv/subject/400602",
                episodeHint = 1,
            ),
        )
        assertEquals(400602L, bridged.subjectId)
        assertEquals(BangumiAttributionSource.DANDAN_BRIDGE, bridged.source)
        assertFalse(bridged.conflict)

        // 2. OFFICIAL mode: merged multi-season ep 24 overflows S1 (22 eps) -> walks sequel graph to S2 (epId 2002, sort=24)!
        relatedCalls = 0
        val walked = officialResolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "k-overflow",
                fileName = "24.mkv",
                signals = MediaIdentityParser.parse("24.mkv", "动画/3月的狮子/24.mkv", listOf("01.mkv", "24.mkv")),
            ),
        )
        assertEquals(200L, walked.subjectId)
        assertEquals(2002L, walked.episodeId)
        assertTrue(relatedCalls >= 1)

        // 3. GATEWAY mode: gracefully skips getRelatedSubjects (0 calls!)
        relatedCalls = 0
        val gwResolver = StandaloneBangumiAttributionResolver(makeCatalog(false), comments)
        val gwRes = gwResolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "k-gw",
                fileName = "24.mkv",
                signals = MediaIdentityParser.parse("24.mkv", "动画/3月的狮子/24.mkv", listOf("01.mkv", "24.mkv")),
            ),
        )
        assertEquals(100L, gwRes.subjectId)
        assertEquals(0, relatedCalls, "GATEWAY mode must skip /v0/subjects/{id}/subjects")
    }

    @Test
    fun `FolderConsensusCache blocks mediaForm conflict and heterogeneous folders`() = runBlocking {
        val repo = BangumiAttributionCacheRepository()
        val folderKey = buildScopedFolderCacheKey("WEBDAV:c1", "动画/EVA/1.旧TV+剧场版")!!
        repo.saveFolder(
            folderCacheKey = folderKey,
            subjectId = 265L,
            animeTitle = "新世纪福音战士",
            mediaForm = io.github.beingnoability.uvuplayer.domain.MediaFormHint.TV,
        )

        var searchCount = 0
        val catalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> {
                searchCount++
                return listOf(
                    BangumiCandidate(subjectId = 6049L, title = "新世纪福音战士剧场版 Air/真心为你", type = 2, episodeCount = 1, platform = "剧场版", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                )
            }
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = null
        }
        val resolver = StandaloneBangumiAttributionResolver(catalog, null, null, repo)

        // Playing movie inside TV-cached folder MUST bypass TV folder cache!
        val movieSignals = MediaIdentityParser.parse(
            fileName = "新世纪福音战士剧场版 Air 真心为你.mkv",
            logicalPath = "动画/EVA/1.旧TV+剧场版/新世纪福音战士剧场版 Air 真心为你.mkv",
            siblingFileNames = listOf("01.mkv", "02.mkv", "新世纪福音战士剧场版 Air 真心为你.mkv"),
        )
        val movieRes = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "k-eva-movie",
                fileName = movieSignals.fileName,
                signals = movieSignals,
                folderCacheKey = folderKey,
            ),
        )
        assertEquals(6049L, movieRes.subjectId)
        assertTrue(searchCount >= 1, "Movie inside TV-cached folder must bypass folder cache and search")

        // Playing bare TV episode 02.mkv hits TV folder cache with 0 catalog searches!
        searchCount = 0
        val tvSignals = MediaIdentityParser.parse(
            fileName = "02.mkv",
            logicalPath = "动画/EVA/1.旧TV+剧场版/02.mkv",
            siblingFileNames = listOf("01.mkv", "02.mkv", "03.mkv"),
        )
        val tvRes = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "k-eva-ep2",
                fileName = "02.mkv",
                signals = tvSignals,
                folderCacheKey = folderKey,
            ),
        )
        assertEquals(265L, tvRes.subjectId)
        assertEquals(0, searchCount, "Bare TV episode should hit folder cache directly")
    }

    @Test
    fun `disambiguation filters unrelated season-1 noise and strips bare S01E01 from search queries`() {
        val signals = MediaIdentityParser.parse(
            fileName = "S01E01.mkv",
            logicalPath = "电视剧/半泽直树/第一季/S01E01.mkv",
            siblingFileNames = listOf("S01E01.mkv", "S01E02.mkv"),
        )
        assertEquals("半泽直树", signals.seriesRoot)
        assertFalse(signals.queryCandidates.any { it.equals("S01E01", ignoreCase = true) }, "Bare S01E01 must not leak into queryCandidates: ${signals.queryCandidates}")

        val candidates = listOf(
            BangumiCandidate(subjectId = 73955L, title = "半泽直树", type = 6, platform = "日剧", ratingTotal = 3458, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            BangumiCandidate(subjectId = 108596L, title = "半泽直树2", type = 6, platform = "日剧", ratingTotal = 1854, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            BangumiCandidate(subjectId = 3898L, title = "好汉两个半 第一季", type = 6, platform = "美剧", ratingTotal = 120, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
        )
        val sel = StandaloneBangumiAttributionResolver.disambiguateCandidates(
            candidates = candidates,
            queryTitle = "半泽直树",
            targetSeason = 1,
            episodeNumber = 1,
            signals = signals,
            allowedTypes = listOf(6),
        )
        assertEquals(73955L, sel.chosen?.subjectId)
        assertFalse(sel.conflict)
    }

    @Test
    fun `FolderConsensusCache hits Romaji fansub next episode in Chinese folder while blocking same-script conflict`() = runBlocking {
        val repo = BangumiAttributionCacheRepository()
        val siblings = listOf(
            "[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 34 [WebRip 1080p].mkv",
            "[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 35 [WebRip 1080p].mkv",
            "[BeanSub&FZSD&LoliHouse] Kimetsu no Yaiba - 36 [WebRip 1080p].mkv",
        )
        var searchCalls = 0
        val catalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> {
                searchCalls++
                return listOf(
                    BangumiCandidate(
                        subjectId = 328195L,
                        title = "鬼灭之刃 游郭篇",
                        originalTitle = "鬼滅の刃 遊郭編",
                        type = 2,
                        episodeCount = 11,
                        platform = "TV",
                        ratingTotal = 8000,
                        sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                    ),
                )
            }
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = null
        }
        val provider = object : BangumiCommentProviderContract {
            override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean): List<BangumiEpisodeRef> =
                (1..11).map { i -> BangumiEpisodeRef(id = 1000L + i, type = 0, sort = (26 + i).toDouble(), episodeNumber = i.toDouble(), title = "Ep $i", commentCount = 50) }
            override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean) = emptyList<io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread>()
            override suspend fun clear() {}
        }
        val resolver = StandaloneBangumiAttributionResolver(catalog, provider, null, repo)

        val ep34Signals = MediaIdentityParser.parse(
            fileName = siblings[0],
            logicalPath = "动画/鬼灭之刃/4.第三季 游郭篇/${siblings[0]}",
            siblingFileNames = siblings,
        )
        val folderKey = buildScopedFolderCacheKey("WEBDAV:c1", ep34Signals.normalizedParentDir)!!
        val res34 = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "ep34",
                fileName = ep34Signals.fileName,
                signals = ep34Signals,
                folderCacheKey = folderKey,
            ),
        )
        assertEquals(328195L, res34.subjectId)
        assertEquals(1008L, res34.episodeId)
        assertTrue(searchCalls >= 1)

        // Switching to Episode 35 (Romaji filename in Chinese folder) MUST hit folder consensus with 0 Bangumi searches!
        searchCalls = 0
        val ep35Signals = MediaIdentityParser.parse(
            fileName = siblings[1],
            logicalPath = "动画/鬼灭之刃/4.第三季 游郭篇/${siblings[1]}",
            siblingFileNames = siblings,
        )
        val res35 = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "ep35",
                fileName = ep35Signals.fileName,
                signals = ep35Signals,
                folderCacheKey = folderKey,
            ),
        )
        assertEquals(328195L, res35.subjectId)
        assertEquals(1009L, res35.episodeId)
        assertEquals(BangumiAttributionSource.LOCAL_CACHE, res35.source)
        assertEquals(0, searchCalls, "Romaji fansub Ep 35 in Chinese folder must hit FolderConsensusCache")

        // Same-script unrelated Chinese title in the same folder still bypasses folder consensus!
        val alienSignals = MediaIdentityParser.parse(
            fileName = "完全无关的中文番剧 - 01.mkv",
            logicalPath = "动画/鬼灭之刃/4.第三季 游郭篇/完全无关的中文番剧 - 01.mkv",
            siblingFileNames = siblings,
        )
        resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "alien",
                fileName = alienSignals.fileName,
                signals = alienSignals,
                folderCacheKey = folderKey,
            ),
        )
        assertTrue(searchCalls >= 1, "Same-script conflicting Chinese title must bypass folder consensus")
    }

    @Test
    fun `Tier 5 bangumiUrl bridge rejects anime type=2 for REAL drama directory and falls through to type=6`() = runBlocking {
        val signals = MediaIdentityParser.parse(
            fileName = "Three.Body.S01E01.2023.2160p.DV.mp4",
            logicalPath = "电视剧/三体 (2023)/Three.Body.S01E01.2023.2160p.DV.mp4",
            siblingFileNames = listOf("Three.Body.S01E01.2023.2160p.DV.mp4", "Three.Body.S01E02.2023.2160p.DV.mp4"),
        )
        var searchedTypes: List<Int> = emptyList()
        val officialCatalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = emptyList()
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> {
                searchedTypes = types
                return if (6 in types) {
                    listOf(
                        BangumiCandidate(
                            subjectId = 136633L,
                            title = "三体",
                            date = null,
                            type = 6,
                            platform = "其他",
                            ratingTotal = 3,
                            sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                        ),
                        BangumiCandidate(
                            subjectId = 499428L,
                            title = "三体",
                            date = null,
                            type = 6,
                            platform = "电影",
                            ratingTotal = 2,
                            sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                        ),
                        BangumiCandidate(
                            subjectId = 388982L,
                            title = "三体",
                            date = "2023-01-15",
                            type = 6,
                            episodeCount = 30,
                            platform = "华语剧",
                            ratingTotal = 1223,
                            sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                        ),
                    )
                } else emptyList()
            }
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? =
                if (subjectId == 309311L) {
                    BangumiCandidate(subjectId = 309311L, title = "三体", type = 2, platform = "WEB", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                } else null
        }
        val officialResolver = StandaloneBangumiAttributionResolver(officialCatalog, null, null, BangumiAttributionCacheRepository())
        val officialRes = officialResolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "three-body-official",
                fileName = signals.fileName,
                dandanAnimeTitle = "三体",
                dandanBangumiUrl = "https://bangumi.tv/subject/309311",
                signals = signals,
            ),
        )
        assertEquals(listOf(6), searchedTypes)
        assertEquals(388982L, officialRes.subjectId, "REAL drama must reject type=2 anime bridge and match type=6 华语剧")
        assertFalse(officialRes.conflict, "华语剧 2023 must beat 其他/电影 decisively with conflict=false")

        // In GATEWAY mode (search returns empty for type=6), must NOT wrongly bind to type=2 animation!
        val gatewayCatalog = object : BangumiCatalog {
            override val supportsRelatedSubjects: Boolean = false
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = emptyList()
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> = emptyList()
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? =
                if (subjectId == 309311L) {
                    BangumiCandidate(subjectId = 309311L, title = "三体", type = 2, platform = "WEB", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                } else null
        }
        val gatewayResolver = StandaloneBangumiAttributionResolver(gatewayCatalog, null, null, BangumiAttributionCacheRepository())
        val gatewayRes = gatewayResolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "three-body-gw",
                fileName = signals.fileName,
                dandanAnimeTitle = "三体",
                dandanBangumiUrl = "https://bangumi.tv/subject/309311",
                signals = signals,
            ),
        )
        assertEquals(null, gatewayRes.subjectId, "GATEWAY mode must reject mismatched type=2 bridge for REAL drama")

        // When getSubject returns null (e.g., book/404/network failure) under strict REAL directory, bridge must NOT fail open
        val nullSubjectCatalog = object : BangumiCatalog {
            override val supportsRelatedSubjects: Boolean = false
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = emptyList()
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> = emptyList()
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = null
        }
        val nullSubjectRes = StandaloneBangumiAttributionResolver(nullSubjectCatalog, null, null, BangumiAttributionCacheRepository()).resolve(
            StandaloneAttributionRequest(
                cacheKey = "three-body-null-subj",
                fileName = signals.fileName,
                dandanAnimeTitle = "三体",
                dandanBangumiUrl = "https://bangumi.tv/subject/309311",
                signals = signals,
            ),
        )
        assertEquals(null, nullSubjectRes.subjectId, "Strict REAL directory must reject unverified bridge when getSubject returns null")
    }

    @Test
    fun `legacy untyped type=2 auto-cache self-heals for REAL drama while preserving manual overrides and backfilling valid type=6`() = runBlocking {
        val signals = MediaIdentityParser.parse(
            fileName = "[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
            logicalPath = "openlist/dav/电视剧/三体/[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
            siblingFileNames = listOf(
                "[三体].Three.Body.2023.S01E01.2160p.WEB-DL.HEVC.mp4",
                "[三体].Three.Body.2023.S01E02.2160p.WEB-DL.HEVC.mp4",
            ),
        )
        val folderKey = buildScopedFolderCacheKey("WEBDAV", signals.normalizedParentDir)!!
        var getSubjectCalls = 0
        val catalog = object : BangumiCatalog {
            override val supportsRelatedSubjects: Boolean = false
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = emptyList()
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> = emptyList()
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? {
                getSubjectCalls++
                return when (subjectId) {
                    309311L -> BangumiCandidate(subjectId = 309311L, title = "三体", type = 2, platform = "WEB", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                    388982L -> BangumiCandidate(subjectId = 388982L, title = "三体", type = 6, platform = "华语剧", sources = setOf(BangumiCandidateSource.ID_LOOKUP))
                    else -> null
                }
            }
        }

        // 1) Poisoned legacy untyped auto-cache (both episode & folder pointing to type=2 animation 309311) must self-heal & evict
        val cache = BangumiAttributionCacheRepository()
        cache.save("three-body-s01e01", 309311L, "三体", manual = false) // legacy: subjectType = null
        cache.saveFolder(folderKey, 309311L, "三体", MediaFormHint.TV, sampleFileTitle = "三体", manual = false)
        val resolver = StandaloneBangumiAttributionResolver(catalog, null, null, cache)
        val res = resolver.resolve(
            StandaloneAttributionRequest(
                cacheKey = "three-body-s01e01",
                fileName = signals.fileName,
                signals = signals,
                folderCacheKey = folderKey,
            ),
        )
        assertEquals(null, res.subjectId, "Poisoned legacy type=2 auto-cache must be evicted in REAL directory")
        assertEquals(null, cache.load("three-body-s01e01"), "Episode auto-cache row must be cleared on mismatch")
        assertEquals(null, cache.loadFolder(folderKey), "Folder auto-cache row must be cleared on mismatch")

        // 2) Valid legacy untyped type=6 auto-cache backfills subjectType=6 once, then serves 0-HTTP on subsequent loads
        getSubjectCalls = 0
        cache.save("three-body-valid", 388982L, "三体", manual = false)
        val firstValid = resolver.resolve(
            StandaloneAttributionRequest(cacheKey = "three-body-valid", fileName = signals.fileName, signals = signals),
        )
        assertEquals(388982L, firstValid.subjectId)
        assertEquals(1, getSubjectCalls)
        assertEquals(6, cache.load("three-body-valid")?.subjectType, "Verified type=6 must be backfilled")

        getSubjectCalls = 0
        val secondValid = resolver.resolve(
            StandaloneAttributionRequest(cacheKey = "three-body-valid", fileName = signals.fileName, signals = signals),
        )
        assertEquals(388982L, secondValid.subjectId)
        assertEquals(0, getSubjectCalls, "Backfilled type=6 cache must hit with 0 HTTP calls")

        // 3) Explicit manual override (even if type=2) must ALWAYS be honored
        getSubjectCalls = 0
        cache.save("three-body-manual", 309311L, "三体", manual = true)
        val manualRes = resolver.resolve(
            StandaloneAttributionRequest(cacheKey = "three-body-manual", fileName = signals.fileName, signals = signals),
        )
        assertEquals(309311L, manualRes.subjectId, "Manual override must never be auto-evicted")
        assertEquals(0, getSubjectCalls)
    }

    @Test
    fun `DanmakuMatcher strictOffset rejects out-of-range folder binding offset without raw episode fallback`() {
        val matcher = io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatcher(
            io.github.beingnoability.uvuplayer.danmaku.source.DandanplayApi(),
        )
        val episodes = (1..12).map { n ->
            io.github.beingnoability.uvuplayer.danmaku.source.DandanplayEpisode(
                episodeId = 5000L + n,
                episodeTitle = "第${n}话",
                episodeNumber = n.toString(),
            )
        }
        // In-range with offset=12: episode 15 -> 15 - 12 = 3
        val hit = matcher.locateEpisode(
            episodes = episodes,
            fileName = "Ep15.mkv",
            episodeHint = 15,
            bangumiEpisodeOffset = 12L,
            allowFileNameFallback = false,
            strictOffset = true,
        )
        assertEquals(5003L, hit?.episodeId)

        // Out-of-range low (5 - 12 <= 0): strictOffset MUST return null instead of snapping to ep 5!
        val lowMiss = matcher.locateEpisode(
            episodes = episodes,
            fileName = "Ep05.mkv",
            episodeHint = 5,
            bangumiEpisodeOffset = 12L,
            allowFileNameFallback = false,
            strictOffset = true,
        )
        assertNull(lowMiss, "strictOffset=true must not fall back to raw episodeHint=5 when offset subtraction <= 0")

        // Out-of-range high (25 - 12 = 13 > 12): strictOffset MUST return null!
        val highMiss = matcher.locateEpisode(
            episodes = episodes,
            fileName = "Ep25.mkv",
            episodeHint = 25,
            bangumiEpisodeOffset = 12L,
            allowFileNameFallback = false,
            strictOffset = true,
        )
        assertNull(highMiss, "strictOffset=true must not fall back when offset-adjusted episode is missing")
    }

    @Test
    fun `Part and Cour CJK extraction avoids false positives in ordinary titles and parses avant-cour variants`() {
        assertNull(MediaIdentityParser.parse("我的前半生 S01E01.mkv", "电视剧/我的前半生/S01E01.mkv").partHint)
        assertEquals(1, MediaIdentityParser.parse("进击的巨人 完结篇 前篇.mkv").partHint)
        assertEquals(2, MediaIdentityParser.parse("进击的巨人 完结篇 後編.mkv").partHint)
        assertEquals(2, MediaIdentityParser.parse("某番 第2クール 01.mkv").partHint)
        assertEquals(1, MediaIdentityParser.parse("某番 (前半) 01.mkv").partHint)
    }

    @Test
    fun `BangumiCommentProvider propagates usedOfficialFallbackFlow reactively from per-request payload`() = runBlocking {
        var fallbackFlag = true
        val transport = object : io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentTransport {
            override suspend fun getEpisodes(subjectId: Long, limit: Int, offset: Int) =
                io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodesDto(emptyList(), 0)
            override suspend fun getEpisodeComments(episodeId: Long) = emptyList<io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentDto>()
            override suspend fun getEpisodeCommentsWithSource(episodeId: Long) =
                io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentsPayload(
                    comments = emptyList(),
                    usedOfficialFallback = fallbackFlag,
                )
        }
        val provider = io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProvider(api = transport)
        assertFalse(provider.usedOfficialFallbackFlow.value)

        provider.getEpisodeComments(episodeId = 1001L, refresh = true)
        assertTrue(provider.usedOfficialFallbackFlow.value)

        fallbackFlag = false
        provider.getEpisodeComments(episodeId = 1002L, refresh = true)
        assertFalse(provider.usedOfficialFallbackFlow.value)

        val rl = BangumiRateLimitException(retryAfterSeconds = 12L)
        assertEquals(12L, rl.retryAfterSeconds)
        assertTrue(rl.message?.contains("12") == true)
    }
}
