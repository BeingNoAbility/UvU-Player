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
}
