package io.github.beingnoability.uvuplayer.source.bangumi

import com.sun.net.httpserver.HttpServer
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BangumiFailoverAndTimeoutTest {

    @BeforeTest
    fun resetBefore() {
        BangumiGatewayRequestGate.resetForTest()
    }

    @AfterTest
    fun resetAfter() {
        BangumiGatewayRequestGate.resetForTest()
    }

    @Test
    fun `cfdanban gateway timeout triggers inline official fallback without leaking Bearer token and immediately opens circuit`() = runBlocking<Unit> {
        val nowMs = AtomicLong(10_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val gatewayCalls = AtomicInteger(0)
        val officialCalls = AtomicInteger(0)
        val officialSawAuth = AtomicBoolean(false)
        var gatewayAuthHeader: String? = null

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/v0/search/subjects") { ex ->
                gatewayCalls.incrementAndGet()
                gatewayAuthHeader = ex.requestHeaders.getFirst("Authorization")
                Thread.sleep(2_500)
                val body = """{"data":[]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/official/v0/search/subjects") { ex ->
                officialCalls.incrementAndGet()
                if (ex.requestHeaders.containsKey("Authorization") || ex.requestHeaders.containsKey("X-API-Key")) {
                    officialSawAuth.set(true)
                }
                val body = """{"data":[{"id":400602,"type":2,"name":"葬送のフリーレン","name_cn":"葬送的芙莉莲","date":"2023-09-29","eps":28,"platform":"TV"}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val gw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "test-gw-key",
                isBuiltinGateway = true,
                requestTimeoutMs = 600L,
            )
            val catalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/bgm",
                gatewayTransport = gw,
                officialFallbackBaseUrl = "$base/official",
                requestTimeoutMs = 2_000L,
            )

            val r1 = catalog.search("芙莉莲")
            assertEquals(1, r1.size)
            assertEquals(400602L, r1.single().subjectId)
            assertEquals("Bearer test-gw-key", gatewayAuthHeader)
            assertEquals(1, gatewayCalls.get())
            assertEquals(1, officialCalls.get())
            assertFalse(officialSawAuth.get(), "Bearer token must NEVER leak to official fallback")
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Confirmed gateway degradation must open circuit immediately")

            val r2 = catalog.search("芙莉莲2")
            assertEquals(1, r2.size)
            assertEquals(1, gatewayCalls.get(), "Circuit-open query must not hit stalled gateway again")
            assertEquals(2, officialCalls.get())
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `when both gateway and official time out, single timeout does not lock gateway circuit and double-dead fails fast`() = runBlocking<Unit> {
        val nowMs = AtomicLong(20_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val gatewayCalls = AtomicInteger(0)
        val officialCalls = AtomicInteger(0)

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/v0/search/subjects") { ex ->
                gatewayCalls.incrementAndGet()
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/official/v0/search/subjects") { ex ->
                officialCalls.incrementAndGet()
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val gw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "test-gw-key",
                isBuiltinGateway = true,
                requestTimeoutMs = 600L,
            )
            val catalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/bgm",
                gatewayTransport = gw,
                officialFallbackBaseUrl = "$base/official",
                requestTimeoutMs = 600L,
            )

            assertFailsWith<BangumiRequestTimeoutException> {
                catalog.search("test1")
            }
            assertEquals(1, gatewayCalls.get())
            assertEquals(1, officialCalls.get())
            assertTrue(BangumiGatewayRequestGate.isOfficialFallbackOnCooldown())
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Single timeout when official is also dead must not lock mainland users into official")

            assertFailsWith<BangumiBothPathsUnavailableException> {
                catalog.search("test2")
            }
            assertEquals(2, gatewayCalls.get())
            assertEquals(1, officialCalls.get(), "Official cooldown must block redundant blackhole attempt")
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            assertFailsWith<BangumiBothPathsUnavailableException> {
                catalog.search("test3")
            }
            assertEquals(2, gatewayCalls.get(), "Fail-fast must make zero gateway HTTP calls within 15s double-dead window")
            assertEquals(1, officialCalls.get(), "Fail-fast must make zero official HTTP calls when official is on cooldown")

            nowMs.addAndGet(BangumiGatewayRequestGate.DOUBLE_DEAD_PROBE_INTERVAL_MS + 1L)
            assertEquals(GatewayRoutePermit.HALF_OPEN_PROBE, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
            assertEquals(GatewayRoutePermit.OPEN_SKIP, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
            BangumiGatewayRequestGate.releaseHalfOpenProbe()
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `X-Cache header classifies MISS and BYPASS as DYNAMIC_ORIGIN while HIT and missing header stay conservatively EDGE_CACHED`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        assertEquals(GatewayRouteHealth.DYNAMIC_ORIGIN, resolveGatewayRouteHealth("MISS"))
        assertEquals(GatewayRouteHealth.DYNAMIC_ORIGIN, resolveGatewayRouteHealth("BYPASS"))
        assertEquals(GatewayRouteHealth.DYNAMIC_ORIGIN, resolveGatewayRouteHealth(" miss "))
        assertEquals(GatewayRouteHealth.EDGE_CACHED, resolveGatewayRouteHealth("HIT"))
        assertEquals(GatewayRouteHealth.EDGE_CACHED, resolveGatewayRouteHealth(null))
        assertEquals(GatewayRouteHealth.EDGE_CACHED, resolveGatewayRouteHealth(""))

        // 1st dynamic failure -> threshold=2 not reached yet
        assertFalse(BangumiGatewayRequestGate.recordGatewayFailure())
        assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())

        // Edge-cached hit MUST NOT reset consecutiveGatewayFailures
        BangumiGatewayRequestGate.recordGatewaySuccess(routeHealth = GatewayRouteHealth.EDGE_CACHED)

        // 2nd dynamic failure MUST open 90s circuit (proving edge cache did not reset counter)
        assertTrue(BangumiGatewayRequestGate.recordGatewayFailure())
        assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())
        assertEquals(GatewayRoutePermit.OPEN_SKIP, BangumiGatewayRequestGate.acquireGatewayRoutePermit())

        // Advance past 90s backoff -> Half-Open allows EXACTLY 1 probe, concurrent callers get OPEN_SKIP
        nowMs.addAndGet(90_001L)
        assertEquals(GatewayRoutePermit.HALF_OPEN_PROBE, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
        assertEquals(GatewayRoutePermit.OPEN_SKIP, BangumiGatewayRequestGate.acquireGatewayRoutePermit())

        // Edge-cached Half-Open probe success MUST release probe WITHOUT closing dynamic-origin circuit
        BangumiGatewayRequestGate.recordGatewaySuccess(routeHealth = GatewayRouteHealth.EDGE_CACHED, wasHalfOpenProbe = true)
        assertEquals(GatewayRoutePermit.HALF_OPEN_PROBE, BangumiGatewayRequestGate.acquireGatewayRoutePermit(), "EDGE_CACHED probe must not falsely close circuit for dynamic origin")

        // Probe failure escalates cooldown to 180s
        assertTrue(BangumiGatewayRequestGate.recordGatewayFailure(wasHalfOpenProbe = true))
        nowMs.addAndGet(100_000L)
        assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Second strike must hold 180s backoff")
        nowMs.addAndGet(80_001L)
        assertEquals(GatewayRoutePermit.HALF_OPEN_PROBE, BangumiGatewayRequestGate.acquireGatewayRoutePermit())

        // Dynamic origin probe success closes circuit and resets strike count
        BangumiGatewayRequestGate.recordGatewaySuccess(routeHealth = GatewayRouteHealth.DYNAMIC_ORIGIN, wasHalfOpenProbe = true)
        assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())
        assertEquals(GatewayRoutePermit.CLOSED_ALLOW, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
    }

    @Test
    fun `cfdanban gateway routes type 6 real-action, sequel graph, 401 split, 502 upstream failover, and 429 Retry-After cleanly`() = runBlocking<Unit> {
        val nowMs = AtomicLong(30_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val officialCalls = AtomicInteger(0)
        var gwSearchStatus = 200
        var gwXCacheHeader: String? = "MISS"
        var capturedSearchBody: String? = null

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-cfdanban-bgm").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/v0/search/subjects") { ex ->
                capturedSearchBody = ex.requestBody.readBytes().decodeToString()
                val status = gwSearchStatus
                ex.responseHeaders.add("Content-Type", "application/json")
                gwXCacheHeader?.let { ex.responseHeaders.add("X-Cache", it) }
                val body = when (status) {
                    200 -> """{"data":[{"id":555001,"type":6,"name":"Live Drama","name_cn":"日剧样例","date":"2025-01-10","eps":10,"platform":"TV"}]}"""
                    401 -> """{"error":{"code":"invalid_api_key","message":"Invalid gateway API key"}}"""
                    429 -> """{"error":{"code":"gateway_rate_limited","retryAfterSeconds":5}}"""
                    else -> """{"error":{"code":"upstream_auth_failed","message":"Upstream rejected"}}"""
                }.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(status, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/bgm/v0/subjects/555001/subjects") { ex ->
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.responseHeaders.add("X-Cache", "MISS")
                val body = """[{"id":555002,"type":6,"name":"Live Drama S2","name_cn":"日剧样例 第二季","relation":"续集","date":"2026-01-10"}]""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/bgm/p1/episodes/901/comments") { ex ->
                ex.responseHeaders.add("Content-Type", "application/json")
                val body = """{"error":{"code":"gateway_rate_limited","retryAfterSeconds":5}}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(429, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/official/v0/search/subjects") { ex ->
                officialCalls.incrementAndGet()
                val body = """{"data":[{"id":400602,"type":2,"name":"Frieren","name_cn":"葬送的芙莉莲"}]}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")

            // 1. Built-in cfdanban natively supports type=6 and /v0/subjects/:id/subjects directly through gateway
            val builtinGw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "builtin_key",
                isBuiltinGateway = true,
                requestTimeoutMs = 2_000L,
            )
            val builtinCatalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/bgm",
                gatewayTransport = builtinGw,
                officialFallbackBaseUrl = "$base/official",
                requestTimeoutMs = 2_000L,
            )
            val realAction = builtinCatalog.search("日剧样例", limit = 10, types = listOf(6))
            assertEquals(1, realAction.size)
            assertEquals(555001L, realAction.single().subjectId)
            assertTrue(capturedSearchBody.orEmpty().contains(""""type":[6]"""))
            val related = builtinCatalog.getRelatedSubjects(555001L)
            assertEquals(1, related.size)
            assertEquals(555002L, related.single().id)
            assertEquals(0, officialCalls.get())

            // 2. Built-in gateway receiving 502 (upstream_auth_failed from cfdanban) fails over to official
            gwSearchStatus = 502
            val after502 = builtinCatalog.search("芙莉莲")
            assertEquals(400602L, after502.single().subjectId)
            assertEquals(1, officialCalls.get())
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // 3. Built-in gateway receiving 401 (revoked key) immediately opens circuit and falls back to official
            BangumiGatewayRequestGate.resetHealthState(clearRateLimit = true)
            gwSearchStatus = 401
            val after401 = builtinCatalog.search("芙莉莲")
            assertEquals(400602L, after401.single().subjectId)
            assertEquals(2, officialCalls.get())
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // 4. Custom cfdanban gateway receiving 401 NEVER falls back to official and fails fast with 401
            BangumiGatewayRequestGate.resetHealthState(clearRateLimit = true)
            val customGw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "wrong_custom_key",
                isBuiltinGateway = false,
                requestTimeoutMs = 2_000L,
            )
            val customCatalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/bgm",
                gatewayTransport = customGw,
                officialFallbackBaseUrl = "$base/official",
                requestTimeoutMs = 2_000L,
            )
            val custom401 = assertFailsWith<BangumiApiException> { customCatalog.search("芙莉莲") }
            assertEquals(401, custom401.statusCode)
            assertEquals(2, officialCalls.get(), "Custom gateway 401 must NEVER fall back to official")

            // 5. BangumiCommentApi parses 429 retryAfterSeconds from JSON body on standard p1 route
            val customCommentApi = BangumiCommentApi(
                httpClient = http,
                officialBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                gatewayTransport = customGw,
                allowNextEpisodesFallback = false,
            )
            val comment429 = assertFailsWith<BangumiCommentApiException> {
                customCommentApi.getEpisodeComments(901L)
            }
            assertEquals(429, comment429.statusCode)
            assertEquals(5L, comment429.retryAfterSeconds)

            // 6. Missing X-Cache header is conservatively treated as EDGE_CACHED (does not wipe 1st failure count)
            BangumiGatewayRequestGate.resetHealthState(clearRateLimit = true)
            assertFalse(BangumiGatewayRequestGate.recordGatewayFailure())
            gwSearchStatus = 200
            gwXCacheHeader = null
            builtinCatalog.search("日剧样例", limit = 10, types = listOf(6))
            assertTrue(BangumiGatewayRequestGate.recordGatewayFailure(), "Missing X-Cache must not clear dynamic failure count")
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `outer coroutine cancellation propagates cleanly without recording false gateway failure and custom mirror never falls back`() = runBlocking<Unit> {
        val nowMs = AtomicLong(50_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/v0/search/subjects") { ex ->
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/custom/v0/search/subjects") { ex ->
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val gw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "k",
                isBuiltinGateway = true,
                requestTimeoutMs = 5_000L,
            )
            val job = launch(Dispatchers.IO) {
                gw.searchSubjects("test", 5, listOf(2))
            }
            delay(80)
            job.cancel()
            job.join()
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Outer cancellation must not trip gateway circuit")

            val customCatalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/custom",
                gatewayTransport = null,
                requestTimeoutMs = 400L,
            )
            assertFailsWith<BangumiRequestTimeoutException> {
                customCatalog.search("custom-test")
            }
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `attribution resolver soft time budget stops remaining queries immediately once ambiguous candidates are gathered`() = runBlocking<Unit> {
        val nowMs = AtomicLong(0L)
        var searchCalls = 0
        val fakeCatalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = search(keyword, limit, listOf(2))
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> {
                searchCalls++
                nowMs.addAndGet(13_000L)
                return listOf(
                    BangumiCandidate(subjectId = 101L, title = "飙马野郎 JOJO的奇妙冒险 第一赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                    BangumiCandidate(subjectId = 102L, title = "飙马野郎 JOJO的奇妙冒险 第二&第三赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                    BangumiCandidate(subjectId = 103L, title = "飙马野郎 JOJO的奇妙冒险 第四-第六赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                )
            }
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = null
        }
        val resolver = StandaloneBangumiAttributionResolver(
            catalog = fakeCatalog,
            monotonicClockMs = { nowMs.get() },
            softTimeBudgetMs = 12_000L,
            hardTimeBudgetMs = 16_000L,
        )
        val signals = MediaIdentityParser.parse(
            fileName = "Steel Ball Run - 01.mkv",
            logicalPath = "Anime/飙马野郎 JOJO的奇妙冒险/Steel Ball Run - 01.mkv",
        )
        assertTrue(signals.queryCandidates.size >= 2, "Expected multiple query candidates for soft-budget test")
        val res = resolver.resolve(
            StandaloneAttributionRequest(
                fileName = "Steel Ball Run - 01.mkv",
                signals = signals,
            ),
        )
        assertEquals(1, searchCalls, "Soft time budget must stop Query 2/3 once ambiguous candidates are already collected")
        assertTrue(res.subjectConflict)
        assertEquals(3, res.candidates.size)
        assertNotNull(res.candidates.firstOrNull { it.subjectId == 101L })
    }

    @Test
    fun `attribution resolver bounds in-flight Query 2 to remaining hard budget so gathered candidates are never lost to host timeout`() = runBlocking<Unit> {
        val nowMs = AtomicLong(0L)
        var searchCalls = 0
        val fakeCatalog = object : BangumiCatalog {
            override suspend fun search(keyword: String, limit: Int): List<BangumiCandidate> = search(keyword, limit, listOf(2))
            override suspend fun search(keyword: String, limit: Int, types: List<Int>): List<BangumiCandidate> {
                searchCalls++
                if (searchCalls == 1) {
                    nowMs.addAndGet(11_000L)
                    return listOf(
                        BangumiCandidate(subjectId = 101L, title = "飙马野郎 JOJO的奇妙冒险 第一赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                        BangumiCandidate(subjectId = 102L, title = "飙马野郎 JOJO的奇妙冒险 第二&第三赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                        BangumiCandidate(subjectId = 103L, title = "飙马野郎 JOJO的奇妙冒险 第四-第六赛段", type = 2, platform = "TV", sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
                    )
                }
                delay(5_000L)
                return emptyList()
            }
            override suspend fun getSubject(subjectId: Long): BangumiCandidate? = null
        }
        val resolver = StandaloneBangumiAttributionResolver(
            catalog = fakeCatalog,
            monotonicClockMs = { nowMs.get() },
            softTimeBudgetMs = 12_000L,
            hardTimeBudgetMs = 11_200L,
        )
        val signals = MediaIdentityParser.parse(
            fileName = "Steel Ball Run - 01.mkv",
            logicalPath = "Anime/飙马野郎 JOJO的奇妙冒险/Steel Ball Run - 01.mkv",
        )
        val res = resolver.resolve(
            StandaloneAttributionRequest(
                fileName = "Steel Ball Run - 01.mkv",
                signals = signals,
            ),
        )
        assertEquals(2, searchCalls)
        assertTrue(res.subjectConflict)
        assertEquals(3, res.candidates.size, "Query 1 candidates must be preserved when Query 2 exceeds remaining hard budget")
    }

    @Test
    fun `when gateway and api v0 episodes time out, BangumiCommentApi fails over to next p1 episodes, sets v0 cooldown, and maps S1 and S2 episodes without ep field`() = runBlocking<Unit> {
        val nowMs = AtomicLong(100_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val gwCalls = AtomicInteger(0)
        val v0Calls = AtomicInteger(0)
        val nextCalls = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-next-ep").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/v0/episodes") { ex ->
                gwCalls.incrementAndGet()
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/v0/v0/episodes") { ex ->
                v0Calls.incrementAndGet()
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/next/subjects/656083/episodes") { ex ->
                nextCalls.incrementAndGet()
                val body = """{"total":2,"data":[{"id":1743347,"subjectID":656083,"type":0,"sort":1,"name":"指輪","nameCN":"戒指","comment":24},{"id":1743348,"subjectID":656083,"type":0,"sort":2,"name":"雪女","nameCN":"雪女","comment":10}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val gw = BangumiGatewayTransport(
                httpClient = http,
                apiBaseUrl = "$base/bgm",
                nextBaseUrl = "$base/bgm/p1",
                apiKey = "k",
                isBuiltinGateway = true,
                requestTimeoutMs = 500L,
            )
            val api = BangumiCommentApi(
                httpClient = http,
                officialBaseUrl = "$base/v0",
                nextBaseUrl = "$base/next",
                gatewayTransport = gw,
                fallbackOfficialApiUrl = "$base/v0",
                fallbackOfficialNextUrl = "$base/next",
                requestTimeoutMs = 500L,
                allowNextEpisodesFallback = true,
            )

            val first = api.getEpisodes(656083L, 200, 0)
            assertEquals(2, first.data.size)
            assertEquals(1743347L, first.data[0].id)
            assertEquals(656083L, first.data[0].subject_id)
            assertEquals("戒指", first.data[0].name_cn)
            assertEquals(1, gwCalls.get())
            assertEquals(1, v0Calls.get())
            assertEquals(1, nextCalls.get())
            assertTrue(BangumiGatewayRequestGate.isOfficialV0OnCooldown())
            assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            val second = api.getEpisodes(656083L, 200, 0)
            assertEquals(2, second.data.size)
            assertEquals(1, gwCalls.get())
            assertEquals(1, v0Calls.get())
            assertEquals(2, nextCalls.get())

            val refsS1 = first.data.map { it.toRef() }
            val mappedS1 = mapBangumiEpisode(localEpisodeNumber = 1L, remoteEpisodes = refsS1)
            assertTrue(mappedS1 is BangumiEpisodeMapping.Mapped && mappedS1.episode.id == 1743347L)

            val refsS2 = listOf(
                BangumiEpisodeRef(id = 709766L, type = 0, sort = 26.0, episodeNumber = null, title = "兽之巨人", commentCount = 50),
                BangumiEpisodeRef(id = 709767L, type = 0, sort = 27.0, episodeNumber = null, title = "我回来了", commentCount = 40),
            )
            val mappedS2Relative = mapBangumiEpisode(localEpisodeNumber = 1L, remoteEpisodes = refsS2)
            assertTrue(mappedS2Relative is BangumiEpisodeMapping.Mapped && mappedS2Relative.episode.id == 709766L)
            val mappedS2Absolute = mapBangumiEpisode(localEpisodeNumber = 27L, remoteEpisodes = refsS2)
            assertTrue(mappedS2Absolute is BangumiEpisodeMapping.Mapped && mappedS2Absolute.episode.id == 709767L)

            BangumiGatewayRequestGate.resetHealthState(clearRateLimit = false)
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())
            assertFalse(BangumiGatewayRequestGate.isOfficialFallbackOnCooldown())
            assertFalse(BangumiGatewayRequestGate.isOfficialV0OnCooldown())
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `when api v0 search times out, BangumiCatalogApi falls back to next p1 search and parses metadata fields`() = runBlocking<Unit> {
        val nowMs = AtomicLong(200_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        val v0SearchCalls = AtomicInteger(0)
        val nextSearchCalls = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-next-search").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/v0/v0/search/subjects") { ex ->
                v0SearchCalls.incrementAndGet()
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/next/search/subjects") { ex ->
                nextSearchCalls.incrementAndGet()
                val body = """{"data":[{"id":656083,"type":2,"name":"人付き合いが苦手な未亡人の雪女さんと呪いの指輪","nameCN":"不擅交际的未亡人雪女与诅咒戒指","info":"9话 / 2026年10月4日 / TV","platform":{"type":"TV","typeCN":"TV"},"rating":{"total":606}}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val catalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = "$base/v0",
                gatewayTransport = null,
                requestTimeoutMs = 500L,
                nextApiFallbackBaseUrl = "$base/next",
            )
            val found = catalog.search("不擅交际的未亡人雪女与诅咒戒指")
            assertEquals(1, found.size)
            val c = found.single()
            assertEquals(656083L, c.subjectId)
            assertEquals("不擅交际的未亡人雪女与诅咒戒指", c.title)
            assertEquals("2026-10-04", c.date)
            assertEquals(9, c.episodeCount)
            assertEquals("TV", c.platform)
            assertEquals(606, c.ratingTotal)
            assertEquals(1, v0SearchCalls.get())
            assertEquals(1, nextSearchCalls.get())
            assertTrue(BangumiGatewayRequestGate.isOfficialV0OnCooldown())

            val found2 = catalog.search("雪女")
            assertEquals(1, found2.size)
            assertEquals(1, v0SearchCalls.get())
            assertEquals(2, nextSearchCalls.get())
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `severe rate limit opens gateway circuit and skips gateway route while mild rate limit keeps circuit closed`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        BangumiGatewayRequestGate.recordRateLimit(retryAfterSeconds = 14L)
        assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Mild 429 must not open gateway circuit")
        assertEquals(GatewayRoutePermit.CLOSED_ALLOW, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
        assertFailsWith<BangumiRateLimitException> {
            BangumiGatewayRequestGate.awaitRequestSlot()
        }

        nowMs.addAndGet(15_000L)
        BangumiGatewayRequestGate.recordRateLimit(retryAfterSeconds = 15L)
        assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen(), "Severe 429 must open gateway circuit immediately")
        assertEquals(
            GatewayRoutePermit.OPEN_SKIP,
            BangumiGatewayRequestGate.acquireGatewayRoutePermit(),
            "Subsequent requests must skip gateway while severe rate-limit circuit is open",
        )
    }

    @Test
    fun `releasing an abandoned half-open gateway probe clears the in-flight lock so a subsequent caller can probe`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        BangumiGatewayRequestGate.resetForTest(newClock = { nowMs.get() }, newSleeper = { ms -> nowMs.addAndGet(ms) })

        assertFalse(BangumiGatewayRequestGate.recordGatewayFailure())
        assertTrue(BangumiGatewayRequestGate.recordGatewayFailure())
        assertTrue(BangumiGatewayRequestGate.isGatewayCircuitOpen())

        nowMs.addAndGet(BangumiGatewayRequestGate.GATEWAY_BACKOFF_SCHEDULE_MS[0] + 1L)
        assertEquals(GatewayRoutePermit.HALF_OPEN_PROBE, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
        assertEquals(
            GatewayRoutePermit.OPEN_SKIP,
            BangumiGatewayRequestGate.acquireGatewayRoutePermit(),
            "Concurrent caller must skip while half-open probe is in flight",
        )

        BangumiGatewayRequestGate.releaseHalfOpenProbe()
        assertEquals(
            GatewayRoutePermit.HALF_OPEN_PROBE,
            BangumiGatewayRequestGate.acquireGatewayRoutePermit(),
            "Releasing an unfinished half-open probe must allow the next caller to probe",
        )
        assertEquals(GatewayRoutePermit.OPEN_SKIP, BangumiGatewayRequestGate.acquireGatewayRoutePermit())

        BangumiGatewayRequestGate.recordGatewaySuccess(
            routeHealth = GatewayRouteHealth.DYNAMIC_ORIGIN,
            wasHalfOpenProbe = true,
        )
        assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())
        assertEquals(GatewayRoutePermit.CLOSED_ALLOW, BangumiGatewayRequestGate.acquireGatewayRoutePermit())
    }

    @Test
    fun `attribution resolver enforces strict 8-request HTTP budget across multi-hop sequel chain and episode fetches`() = runBlocking<Unit> {
        val apiRequests = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-budget-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/v0/") { ex ->
                apiRequests.incrementAndGet()
                val path = ex.requestURI.path
                val query = ex.requestURI.query.orEmpty()
                val body = when (path) {
                    "/v0/search/subjects" ->
                        """{"data":[{"id":1001,"type":2,"name":"星辰物语","name_cn":"星辰物语","date":"2020-04-01","eps":12,"platform":"TV","rating":{"total":5000}}]}"""
                    "/v0/subjects/1001/subjects" ->
                        """[{"id":1002,"type":2,"name":"星辰物语 第二季","name_cn":"星辰物语 第二季","relation":"续集","date":"2021-04-01"}]"""
                    "/v0/subjects/1002" ->
                        """{"id":1002,"type":2,"name":"星辰物语 第二季","name_cn":"星辰物语 第二季","date":"2021-04-01","eps":12,"platform":"TV"}"""
                    "/v0/subjects/1002/subjects" ->
                        """[{"id":1003,"type":2,"name":"星辰物语 第三季","name_cn":"星辰物语 第三季","relation":"续集","date":"2022-04-01"}]"""
                    "/v0/subjects/1003" ->
                        """{"id":1003,"type":2,"name":"星辰物语 第三季","name_cn":"星辰物语 第三季","date":"2022-04-01","eps":12,"platform":"TV"}"""
                    "/v0/subjects/1003/subjects" ->
                        """[{"id":1004,"type":2,"name":"星辰物语 第四季","name_cn":"星辰物语 第四季","relation":"续集","date":"2023-04-01"}]"""
                    "/v0/subjects/1004" ->
                        """{"id":1004,"type":2,"name":"星辰物语 第四季","name_cn":"星辰物语 第四季","date":"2023-04-01","eps":12,"platform":"TV"}"""
                    "/v0/subjects/1004/subjects" ->
                        """[{"id":1005,"type":2,"name":"星辰物语 第五季","name_cn":"星辰物语 第五季","relation":"续集","date":"2024-04-01"}]"""
                    "/v0/subjects/1005" ->
                        """{"id":1005,"type":2,"name":"星辰物语 第五季","name_cn":"星辰物语 第五季","date":"2024-04-01","eps":12,"platform":"TV"}"""
                    "/v0/episodes" -> {
                        val sid = Regex("""subject_id=(\d+)""").find(query)?.groupValues?.get(1) ?: "1005"
                        """{"total":1,"data":[{"id":9001,"subject_id":$sid,"type":0,"sort":1,"ep":1,"name":"Start","name_cn":"启程","comment":5}]}"""
                    }
                    else -> """{"data":[]}"""
                }.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")
            val catalog = BangumiCatalogApi(
                httpClient = http,
                baseUrl = base,
                gatewayTransport = null,
                requestTimeoutMs = 2_000L,
            )
            val commentApi = BangumiCommentApi(
                httpClient = http,
                officialBaseUrl = base,
                nextBaseUrl = "$base/next",
                gatewayTransport = null,
                requestTimeoutMs = 2_000L,
            )
            val commentProvider = BangumiCommentProvider(api = commentApi)
            val resolver = StandaloneBangumiAttributionResolver(
                catalog = catalog,
                commentProvider = commentProvider,
            )
            val result = resolver.resolve(
                StandaloneAttributionRequest(
                    fileName = "星辰物语 S05E01.mkv",
                    episodeHint = 1,
                    seasonHint = 5,
                    signals = null,
                ),
            )
            assertEquals(1005L, result.subjectId, "Sequel walk must reach season 5 subject within budget")
            assertTrue(
                apiRequests.get() <= 8,
                "Resolver must strictly cap outbound HTTP requests at 8, but made ${apiRequests.get()}",
            )
            assertEquals(8, apiRequests.get(), "Expected search + 4-hop sequel walk to hit the exact 8-request cap")
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }
}
