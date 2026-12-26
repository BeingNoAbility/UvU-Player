package io.github.beingnoability.uvuplayer.source.dandanplay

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

class DandanplayTimeoutAndBudgetTest {

    @BeforeTest
    fun resetBefore() {
        DandanplaySourceCircuitGate.resetForTest()
    }

    @AfterTest
    fun resetAfter() {
        DandanplaySourceCircuitGate.resetForTest()
    }

    @Test
    fun `DandanplayApi enforces coroutine request timeout, opens short circuit after 2 timeouts, and recovers via Half-Open single probe`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })

        val calls = AtomicInteger(0)
        var shouldStall = true
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/api/v2/search/anime") { ex ->
                calls.incrementAndGet()
                if (shouldStall) {
                    Thread.sleep(2_500)
                }
                val body = """{"animes":[{"animeId":1001,"animeTitle":"葬送的芙莉莲"}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/api/v2/match") { ex ->
                Thread.sleep(1_200)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            http.get("$baseUrl/warmup")
            val api = DandanplayApi(
                httpClient = http,
                appId = "test",
                appSecret = "secret",
                baseUrl = baseUrl,
                requestTimeoutMs = 600L,
            )

            // 1st timeout -> throws DandanplayTimeoutException (not CancellationException), circuit still closed
            assertFailsWith<DandanplayTimeoutException> {
                api.searchAnime("frieren")
            }
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))

            // 2nd timeout -> opens 60s circuit
            assertFailsWith<DandanplayTimeoutException> {
                api.searchAnime("frieren")
            }
            assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            assertEquals(2, calls.get())

            // 3rd call while open -> fast-fail with 0 HTTP calls
            assertFailsWith<DandanplayCircuitOpenException> {
                api.searchAnime("frieren")
            }
            assertEquals(2, calls.get(), "Circuit-open call must fail fast without hitting network")

            // Advance past 60s -> Half-Open single probe succeeds and closes circuit
            nowMs.addAndGet(60_001L)
            shouldStall = false
            val recovered = api.searchAnime("frieren")
            assertEquals(1, recovered.animes.size)
            assertEquals(1001L, recovered.animes.single().animeId)
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))

            // Manual reset clears open circuit immediately without waiting 60s
            shouldStall = true
            assertFailsWith<DandanplayTimeoutException> { api.searchAnime("frieren") }
            assertFailsWith<DandanplayTimeoutException> { api.searchAnime("frieren") }
            assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            DandanplaySourceCircuitGate.resetAll()
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            shouldStall = false
            assertEquals(1, api.searchAnime("frieren").animes.size)
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `DandanplayApi outer cancellation propagates cleanly without tripping circuit`() = runBlocking<Unit> {
        val nowMs = AtomicLong(10_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/api/v2/search/anime") { ex ->
                Thread.sleep(600)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/api/v2/match") { ex ->
                Thread.sleep(1_200)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val api = DandanplayApi(httpClient = http, appId = "a", appSecret = "s", baseUrl = baseUrl, requestTimeoutMs = 5_000L)
            val job = launch(Dispatchers.IO) { api.searchAnime("cancel-me") }
            delay(80)
            job.cancel()
            job.join()
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `DandanplayMatcher soft time budget stops remaining keywords once ambiguous candidates are gathered and propagates timeout when empty`() = runBlocking<Unit> {
        val nowMs = AtomicLong(0L)
        val searchCalls = AtomicInteger(0)
        var returnAmbiguous = true

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/api/v2/search/anime") { ex ->
                searchCalls.incrementAndGet()
                if (returnAmbiguous) {
                    nowMs.addAndGet(13_000L)
                    val body = """{"animes":[{"animeId":201,"animeTitle":"星空物语 甲篇"},{"animeId":202,"animeTitle":"星空物语 乙篇"}]}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    Thread.sleep(2_500)
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                }
            }
            createContext("/api/v2/match") { ex ->
                Thread.sleep(2_500)
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            http.get("$baseUrl/warmup")
            val api = DandanplayApi(httpClient = http, appId = "a", appSecret = "s", baseUrl = baseUrl, requestTimeoutMs = 600L)
            val matcher = DandanplayMatcher(
                api = api,
                monotonicClockMs = { nowMs.get() },
                softTimeBudgetMs = 12_000L,
                hardTimeBudgetMs = 16_000L,
            )
            val signals = MediaIdentityParser.parse(
                fileName = "StarStory - 01.mkv",
                logicalPath = "Anime/星空物语/StarStory - 01.mkv",
            )
            assertTrue(signals.queryCandidates.size >= 2)
            val res = matcher.matchByFileName(DandanplayMatchQuery(fileName = "StarStory - 01.mkv", signals = signals))
            assertNotNull(res)
            assertTrue(res.ambiguous)
            assertEquals(2, res.candidateAnimes.size)
            assertEquals(1, searchCalls.get(), "Soft time budget must stop remaining keywords once ambiguous candidates are collected")

            // When all searches fail with timeout and no candidates gathered, DandanplayTimeoutException propagates instead of silent NoMatch
            returnAmbiguous = false
            nowMs.set(0L)
            assertFailsWith<DandanplayTimeoutException> {
                matcher.matchByFileName(DandanplayMatchQuery(fileName = "Unreachable - 01.mkv", signals = null))
            }

            // Priority step (HASH) timing out when preferHash=true must propagate timeout instead of silent null
            DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })
            nowMs.set(0L)
            assertFailsWith<DandanplayTimeoutException> {
                matcher.match(
                    DandanplayMatchQuery(
                        fileName = "HashTimeout - 01.mkv",
                        urlOrPath = "/Anime/HashTimeout - 01.mkv",
                        config = DandanplayMatchConfig("", listOf(DandanplayMatchMethod.HASH)),
                        hashProvider = { 1024L to "0123456789abcdef0123456789abcdef" },
                        preferHash = true,
                    ),
                )
            }
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `DandanplaySourceCircuitGate allows only a single in-flight Half-Open probe and skips concurrent callers`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })
        val endpoint = "https://dandan-halfopen-single.example.test"

        // Trip circuit open after 2 consecutive failures
        assertFalse(DandanplaySourceCircuitGate.recordFailure(endpoint, wasHalfOpenProbe = false))
        assertTrue(DandanplaySourceCircuitGate.recordFailure(endpoint, wasHalfOpenProbe = false))
        assertEquals(DandanplaySourceCircuitGate.Permit.OPEN_SKIP, DandanplaySourceCircuitGate.acquirePermit(endpoint))

        // Advance past first 60s cooldown -> first caller gets HALF_OPEN_PROBE, second concurrent caller must get OPEN_SKIP
        nowMs.addAndGet(DandanplaySourceCircuitGate.BACKOFF_SCHEDULE_MS[0] + 1L)
        assertEquals(
            DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
        )
        assertEquals(
            DandanplaySourceCircuitGate.Permit.OPEN_SKIP,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
            "Second concurrent caller must receive OPEN_SKIP while Half-Open probe is in flight",
        )

        // Releasing an unfinished probe restores the single probe slot; recording probe success closes circuit
        DandanplaySourceCircuitGate.releaseHalfOpenProbe(endpoint)
        assertEquals(
            DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
        )
        DandanplaySourceCircuitGate.recordSuccess(endpoint, wasHalfOpenProbe = true)
        assertEquals(
            DandanplaySourceCircuitGate.Permit.CLOSED_ALLOW,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
        )
    }

    @Test
    fun `DandanplaySourceCircuitGate immediately reopens circuit with escalated backoff when Half-Open probe fails`() = runBlocking<Unit> {
        val nowMs = AtomicLong(1_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })
        val endpoint = "https://dandan-halfopen-reopen.example.test"

        // First strike opens 60s cooldown
        assertFalse(DandanplaySourceCircuitGate.recordFailure(endpoint, wasHalfOpenProbe = false))
        assertTrue(DandanplaySourceCircuitGate.recordFailure(endpoint, wasHalfOpenProbe = false))
        assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(endpoint))

        // Advance past 60s cooldown and acquire Half-Open probe
        nowMs.addAndGet(DandanplaySourceCircuitGate.BACKOFF_SCHEDULE_MS[0] + 1L)
        assertEquals(
            DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
        )

        // Single failure on the Half-Open probe immediately reopens circuit without needing additional failures
        assertTrue(
            DandanplaySourceCircuitGate.recordFailure(endpoint, wasHalfOpenProbe = true),
            "Failed Half-Open probe must immediately reopen circuit",
        )
        assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(endpoint))
        assertEquals(
            DandanplaySourceCircuitGate.Permit.OPEN_SKIP,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
            "Caller immediately after failed Half-Open probe must be skipped",
        )

        // Second strike holds escalated 120s cooldown before allowing next Half-Open probe
        nowMs.addAndGet(DandanplaySourceCircuitGate.BACKOFF_SCHEDULE_MS[0] + 1L)
        assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(endpoint))
        assertEquals(DandanplaySourceCircuitGate.Permit.OPEN_SKIP, DandanplaySourceCircuitGate.acquirePermit(endpoint))
        nowMs.addAndGet(
            DandanplaySourceCircuitGate.BACKOFF_SCHEDULE_MS[1] - DandanplaySourceCircuitGate.BACKOFF_SCHEDULE_MS[0],
        )
        assertEquals(
            DandanplaySourceCircuitGate.Permit.HALF_OPEN_PROBE,
            DandanplaySourceCircuitGate.acquirePermit(endpoint),
        )
    }

    @Test
    fun `DandanplayApi does not count HTTP 4xx client errors toward circuit breaker while 5xx errors open circuit`() = runBlocking<Unit> {
        val nowMs = AtomicLong(20_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })

        val calls = AtomicInteger(0)
        val statusCode = AtomicInteger(400)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-4xx-http").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/api/v2/search/anime") { ex ->
                calls.incrementAndGet()
                val code = statusCode.get()
                val body = if (code == 200) {
                    """{"animes":[{"animeId":3001,"animeTitle":"星辰物语"}]}"""
                } else {
                    """{"errorCode":$code,"errorMessage":"client or server error"}"""
                }.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            http.get("$baseUrl/warmup")
            val api = DandanplayApi(
                httpClient = http,
                appId = "test",
                appSecret = "secret",
                baseUrl = baseUrl,
                requestTimeoutMs = 2_000L,
            )

            // Repeated 400 and 404 responses (well past FAILURE_THRESHOLD=2) must never trip the circuit breaker
            val clientErrorStatuses = listOf(400, 404, 400, 404, 404)
            for (expectedStatus in clientErrorStatuses) {
                statusCode.set(expectedStatus)
                val err = assertFailsWith<DandanplayHttpException> {
                    api.searchAnime("bad-query-$expectedStatus")
                }
                assertEquals(expectedStatus, err.statusCode)
            }
            assertEquals(
                clientErrorStatuses.size,
                calls.get(),
                "All 4xx requests must reach the server without circuit-open fast-fail",
            )
            assertFalse(
                DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl),
                "4xx responses must not open circuit breaker",
            )
            assertEquals(
                DandanplaySourceCircuitGate.Permit.CLOSED_ALLOW,
                DandanplaySourceCircuitGate.acquirePermit(baseUrl),
            )

            // Subsequent healthy 200 request succeeds normally
            statusCode.set(200)
            val ok = api.searchAnime("星辰物语")
            assertEquals(1, ok.animes.size)
            assertEquals(3001L, ok.animes.single().animeId)

            // Contrast: two 503 server errors DO trip the circuit breaker
            statusCode.set(503)
            val err1 = assertFailsWith<DandanplayHttpException> { api.searchAnime("server-err-1") }
            assertEquals(503, err1.statusCode)
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            val err2 = assertFailsWith<DandanplayHttpException> { api.searchAnime("server-err-2") }
            assertEquals(503, err2.statusCode)
            assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            assertEquals(
                DandanplaySourceCircuitGate.Permit.OPEN_SKIP,
                DandanplaySourceCircuitGate.acquirePermit(baseUrl),
            )
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `DandanplayApi handles cfdanban 429 Retry-After 5 fail-fast cooldown, Bearer auth, input clamping, and 8 MiB chunked streaming fallback`() = runBlocking<Unit> {
        val nowMs = AtomicLong(50_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })

        val rateLimitHits = AtomicInteger(0)
        val relatedHits = AtomicInteger(0)
        val nonRelatedHits = AtomicInteger(0)
        var capturedAuthHeader: String? = null
        var capturedUserAgent: String? = null
        var capturedMatchBody: String? = null
        var capturedSearchQuery: String? = null
        var oversizedMode = "chunked"

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-cfdanban-dd").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/dandan/api/v2/search/anime") { ex ->
                capturedAuthHeader = ex.requestHeaders.getFirst("Authorization")
                capturedUserAgent = ex.requestHeaders.getFirst("User-Agent")
                capturedSearchQuery = ex.requestURI.rawQuery
                if (ex.requestURI.rawQuery.orEmpty().contains("trigger429")) {
                    rateLimitHits.incrementAndGet()
                    val body = """{"error":{"code":"gateway_rate_limited","retryAfterSeconds":5}}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.responseHeaders.add("Retry-After", "5")
                    ex.sendResponseHeaders(429, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    val body = """{"animes":[{"animeId":42,"animeTitle":"测试番剧"}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
            createContext("/dandan/api/v2/match") { ex ->
                capturedMatchBody = ex.requestBody.readBytes().decodeToString()
                val body = """{"isMatched":true,"matches":[{"episodeId":101,"animeId":10,"animeTitle":"T","episodeTitle":"Ep1"}]}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/dandan/api/v2/comment/777") { ex ->
                val isRelated = ex.requestURI.rawQuery.orEmpty().contains("withRelated=true")
                if (isRelated) {
                    relatedHits.incrementAndGet()
                    // Build a > 4.5 MiB payload (exceeds legacy 4 MiB cap, fits cleanly in new 8 MiB chunked stream)
                    val padding = "x".repeat(4_800_000)
                    val body = """{"count":1,"comments":[{"cid":1,"p":"12.5,1,16777215","m":"$padding"}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    nonRelatedHits.incrementAndGet()
                    val body = """{"count":1,"comments":[{"cid":2,"p":"5.0,1,16777215","m":"native-only"}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
            createContext("/dandan/api/v2/comment/888") { ex ->
                val isRelated = ex.requestURI.rawQuery.orEmpty().contains("withRelated=true")
                if (isRelated) {
                    relatedHits.incrementAndGet()
                    val payload = """{"count":1,"comments":[{"cid":1,"p":"1.0,1,16777215","m":"${"a".repeat(20_000)}"}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    if (oversizedMode == "content-length") {
                        ex.sendResponseHeaders(200, payload.size.toLong())
                    } else {
                        ex.sendResponseHeaders(200, 0L) // chunked transfer without Content-Length
                    }
                    ex.responseBody.use { it.write(payload) }
                } else {
                    nonRelatedHits.incrementAndGet()
                    val body = """{"count":1,"comments":[{"cid":9,"p":"3.0,1,16777215","m":"fallback-ok"}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/dandan"
            http.get("http://127.0.0.1:${server.address.port}/warmup")
            val api = DandanplayApi(
                httpClient = http,
                baseUrl = baseUrl,
                proxyApiKey = "cfdanban_secret_key",
                requestTimeoutMs = 5_000L,
            )

            // 1. Bearer auth + honest UVU_PLUGIN_USER_AGENT + keyword clamped to 120 chars
            val longKeyword = "k".repeat(200)
            val searchRes = api.searchAnime(longKeyword)
            assertEquals(1, searchRes.animes.size)
            assertEquals("Bearer cfdanban_secret_key", capturedAuthHeader)
            assertTrue(capturedUserAgent.orEmpty().contains("UvU-Player"), "UA=$capturedUserAgent")
            assertEquals("keyword=${"k".repeat(120)}", capturedSearchQuery)

            // 2. match() clamps fileName to 512 chars and switches to hashOnly when fileName is blank + valid 32 hex
            api.match("n".repeat(700), "0123456789abcdef0123456789abcdef", -5L)
            val body1 = assertNotNull(capturedMatchBody)
            assertTrue(body1.contains(""""fileName":"${"n".repeat(512)}""""))
            assertTrue(body1.contains(""""fileSize":0"""))
            assertTrue(body1.contains(""""matchMode":"hashAndFileName""""))

            api.match("   ", "0123456789abcdef0123456789abcdef", 1024L)
            val body2 = assertNotNull(capturedMatchBody)
            assertFalse(body2.contains("fileName"), "hashOnly must omit fileName: $body2")
            assertTrue(body2.contains(""""matchMode":"hashOnly""""))

            // 3. > 4.5 MiB comment JSON succeeds via 8 MiB chunked streaming decoder
            val bigComment = api.comment(777L, withRelated = true)
            assertEquals(1, bigComment.comments.size)
            assertEquals(4_800_000, bigComment.comments.single().m.length)

            // 4. > limit comment (both chunked and Content-Length) throws ResponseTooLarge WITHOUT tripping circuit,
            //    and DandanplayCommentFetcher automatically falls back to withRelated=false
            val cappedApi = DandanplayApi(
                httpClient = http,
                baseUrl = baseUrl,
                proxyApiKey = "cfdanban_secret_key",
                requestTimeoutMs = 5_000L,
                commentResponseLimitBytes = 4_096,
            )
            val fetcher = DandanplayCommentFetcher(cappedApi)
            oversizedMode = "chunked"
            val fallbackChunked = fetcher.fetchOrThrow(888L)
            assertEquals(listOf("fallback-ok"), fallbackChunked.map { it.text })
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))

            oversizedMode = "content-length"
            val fallbackDeclared = fetcher.fetchOrThrow(888L)
            assertEquals(listOf("fallback-ok"), fallbackDeclared.map { it.text })
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest(baseUrl))
            assertEquals(2, nonRelatedHits.get())

            // 5. cfdanban 429 Retry-After: 5 / gateway_rate_limited fails fast (no retry inside call) + sets per-origin cooldown
            val rl1 = assertFailsWith<DandanplayHttpException> { api.searchAnime("trigger429") }
            assertEquals(429, rl1.statusCode)
            assertEquals(5L, rl1.retryAfterSeconds)
            assertEquals(1, rateLimitHits.get(), "Gateway 429 Retry-After: 5 must fail fast without blind short retry")

            // Immediate follow-up within 5s cooldown skips HTTP completely
            val rl2 = assertFailsWith<DandanplayHttpException> { api.searchAnime("trigger429") }
            assertEquals(429, rl2.statusCode)
            assertEquals(1, rateLimitHits.get(), "Cooldown must prevent hammering 60s fixed window")

            // resetAll() clears rateLimitUntilMs immediately
            DandanplaySourceCircuitGate.resetAll()
            val afterReset = api.searchAnime("ok-again")
            assertEquals(1, afterReset.animes.size)
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `DandanplayApi omits HMAC headers on unauthenticated custom server and builtin 401 opens circuit while custom gateway 401 fails fast`() = runBlocking<Unit> {
        val nowMs = AtomicLong(80_000L)
        DandanplaySourceCircuitGate.resetForTest(newClock = { nowMs.get() })

        var sawAppIdHeader = false
        var sawAuthHeader = false
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-dd-401").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/unauth/api/v2/search/anime") { ex ->
                sawAppIdHeader = ex.requestHeaders.containsKey("X-AppId")
                sawAuthHeader = ex.requestHeaders.containsKey("Authorization")
                val body = """{"animes":[{"animeId":77,"animeTitle":"免签测试"}]}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/gw/api/v2/search/anime") { ex ->
                val body = """{"error":{"code":"invalid_api_key"}}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val http = HttpClient(OkHttp)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")

            // Unauthenticated custom server sends neither X-AppId nor Authorization
            val unauthApi = DandanplayApi(httpClient = http, appId = "", appSecret = "", baseUrl = "$base/unauth")
            assertEquals(1, unauthApi.searchAnime("ok").animes.size)
            assertFalse(sawAppIdHeader, "Unauthenticated custom server must not send blank X-AppId")
            assertFalse(sawAuthHeader, "Unauthenticated custom server must not send Authorization")

            val runtime = object : io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext {
                override val sourceId: String = DANDANPLAY_SOURCE_ID
                override val kvStore = io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore()
                override val secretStore = io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceSecretStore()
                override val cacheDir: java.io.File = java.io.File(System.getProperty("java.io.tmpdir"))
                override fun httpClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyOverride: String?): HttpClient = http
            }

            // Built-in gateway receiving 401 opens circuit immediately and surfaces AuthFailed when no AppId fallback exists
            val builtinSrc = DandanplayDanmakuSource(
                runtime = runtime,
                builtinGateway = DandanBuiltinGatewaySpec("$base/gw", "revoked_key"),
            )
            val builtinRes = builtinSrc.searchSeries("test")
            assertTrue(builtinRes.isFailure)
            assertTrue(builtinSrc.classifyError(builtinRes.exceptionOrNull()) is io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceError.AuthFailed)
            assertTrue(DandanplaySourceCircuitGate.isCircuitOpenForTest("$base/gw"))

            // Custom cfdanban gateway receiving 401 fails fast with AuthFailed and does NOT open circuit
            DandanplaySourceCircuitGate.resetAll()
            val customSrc = DandanplayDanmakuSource(
                runtime = runtime,
                builtinGateway = DandanBuiltinGatewaySpec("", ""),
            )
            customSrc.onSettingsChanged(
                values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/gw"),
                secrets = mapOf("gateway_api_key" to "wrong_user_key"),
            )
            val customRes = customSrc.searchSeries("test")
            assertTrue(customRes.isFailure)
            assertTrue(customSrc.classifyError(customRes.exceptionOrNull()) is io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceError.AuthFailed)
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest("$base/gw"))
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }
}
