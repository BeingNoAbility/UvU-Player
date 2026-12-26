package io.github.beingnoability.uvuplayer.source.bangumi

import com.sun.net.httpserver.HttpServer
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceSecretStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionErrorKind
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BangumiConnectionTesterTest {

    @BeforeTest
    fun resetBefore() {
        BangumiGatewayRequestGate.resetForTest()
    }

    @AfterTest
    fun resetAfter() {
        BangumiGatewayRequestGate.resetForTest()
    }

    @Test
    fun `testConnection verifies dual HEAD bgm and bgm-p1, OFFICIAL GET subjects-1, INVALID_CONFIG, no circuit or live stack mutation, and evictInsecureOrigin`() = runBlocking<Unit> {
        val bgmStatus = AtomicInteger(204)
        val p1Status = AtomicInteger(204)
        val officialStatus = AtomicInteger(200)
        val bgmHits = AtomicInteger(0)
        val p1Hits = AtomicInteger(0)
        val officialHits = AtomicInteger(0)
        val bgmMethod = AtomicReference<String?>(null)
        val p1Method = AtomicReference<String?>(null)
        val bgmAuth = AtomicReference<String?>(null)
        val p1Auth = AtomicReference<String?>(null)
        val officialSawAuth = AtomicReference<String?>(null)

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-bgm-conn").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/bgm/p1") { ex ->
                p1Hits.incrementAndGet()
                p1Method.set(ex.requestMethod)
                p1Auth.set(ex.requestHeaders.getFirst("Authorization"))
                ex.sendResponseHeaders(p1Status.get(), -1)
                ex.close()
            }
            createContext("/bgm") { ex ->
                bgmHits.incrementAndGet()
                bgmMethod.set(ex.requestMethod)
                bgmAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val code = bgmStatus.get()
                if (code == 302) {
                    ex.responseHeaders.add("Location", "/bgm/redirected")
                }
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            createContext("/official/v0/subjects/1") { ex ->
                officialHits.incrementAndGet()
                officialSawAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val code = officialStatus.get()
                if (code == 200) {
                    // > 64 KiB body to confirm bounded drain succeeds cleanly
                    val body = ("""{"id":1,"name":"${"a".repeat(80_000)}"}""").toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                } else {
                    ex.sendResponseHeaders(code, -1)
                    ex.close()
                }
            }
            createContext("/stall") { ex ->
                Thread.sleep(1_500)
                ex.sendResponseHeaders(204, -1)
                ex.close()
            }
            start()
        }

        val http = HttpClient(OkHttp) { followRedirects = false }
        val evictedOrigins = CopyOnWriteArrayList<String?>()
        val observedFollowRedirects = CopyOnWriteArrayList<Boolean>()
        val runtime = object : SourceRuntimeContext {
            override val sourceId: String = BANGUMI_SOURCE_ID
            override val kvStore = InMemorySourceKeyValueStore()
            override val secretStore = InMemorySourceSecretStore()
            override val cacheDir: File = File(System.getProperty("java.io.tmpdir"))
            override fun httpClient(
                insecureOriginUrls: Set<String>,
                followRedirects: Boolean,
                proxyOverride: String?,
            ): HttpClient {
                observedFollowRedirects += followRedirects
                return http
            }

            override fun evictInsecureOrigin(url: String?) {
                evictedOrigins += url
            }
        }

        val base = "http://127.0.0.1:${server.address.port}"
        val source = BangumiCommentSource(
            runtime = runtime,
            builtinGateway = BangumiBuiltinGatewaySpec("$base/bgm", "builtin_bgm_key"),
            testConnectionTimeoutMs = 400L,
            officialApiBaseUrl = "$base/official",
        )

        try {
            http.get("$base/warmup")
            assertTrue(source.supportsConnectionTest)
            val initialPolicyVersion = source.mediaPolicyFlow.value.policyVersion

            // 1. INVALID_CONFIG short-circuits with ZERO network traffic
            val invalidRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "http://remote.invalid/bgm"),
                    secrets = emptyMap(),
                ),
            )
            assertEquals(SourceConnectionErrorKind.INVALID_CONFIG, invalidRes.kind)
            assertEquals(0, bgmHits.get())
            assertEquals(0, p1Hits.get())

            // 2. Built-in GATEWAY dual HEAD /bgm + /bgm/p1 both 204 -> Success
            bgmStatus.set(204)
            p1Status.set(204)
            val gwOk = assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(mapOf("preset" to "GATEWAY"), emptyMap()),
            )
            assertEquals("HEAD", bgmMethod.get())
            assertEquals("HEAD", p1Method.get())
            assertEquals("Bearer builtin_bgm_key", bgmAuth.get())
            assertEquals("Bearer builtin_bgm_key", p1Auth.get())
            assertEquals(1, bgmHits.get())
            assertEquals(1, p1Hits.get())
            val latency = assertNotNull(gwOk.latencyMs)
            assertTrue(latency >= 0L)
            assertTrue(observedFollowRedirects.all { !it })

            // 3. CUSTOM_GATEWAY /bgm 401 -> AUTH_FAILED and stops before /p1
            bgmStatus.set(401)
            p1Status.set(204)
            val prevP1 = p1Hits.get()
            val fail401V0 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/bgm"),
                    secrets = mapOf("custom_gateway_api_key" to "wrong_key"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.AUTH_FAILED, fail401V0.kind)
            assertEquals(prevP1, p1Hits.get(), "Failed v0 HEAD must short-circuit before probing /p1")

            // 4. CUSTOM_GATEWAY /bgm 204 + /bgm/p1 401 -> AUTH_FAILED
            bgmStatus.set(204)
            p1Status.set(401)
            val fail401P1 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/bgm"),
                    secrets = mapOf("custom_gateway_api_key" to "wrong_p1_key"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.AUTH_FAILED, fail401P1.kind)

            // 5. /bgm/p1 429 -> RATE_LIMITED
            bgmStatus.set(200)
            p1Status.set(429)
            val fail429 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/bgm"),
                    secrets = mapOf("custom_gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.RATE_LIMITED, fail429.kind)

            // 6. /bgm 503 -> NETWORK (does NOT open BangumiGatewayRequestGate!)
            bgmStatus.set(503)
            val fail503a = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "GATEWAY"),
                    secrets = emptyMap(),
                ),
            )
            val fail503b = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "GATEWAY"),
                    secrets = emptyMap(),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, fail503a.kind)
            assertEquals(SourceConnectionErrorKind.NETWORK, fail503b.kind)
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())

            // 7. /bgm 302 -> NETWORK (redirects disabled)
            bgmStatus.set(302)
            val fail302 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/bgm"),
                    secrets = mapOf("custom_gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, fail302.kind)

            // 8. OFFICIAL GET /v0/subjects/1 -> 200 Success (no Authorization header) + 403 AUTH_FAILED + 429 RATE_LIMITED
            officialStatus.set(200)
            val officialOk = assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(mapOf("preset" to "OFFICIAL"), emptyMap()),
            )
            assertNotNull(officialOk.latencyMs)
            assertEquals(1, officialHits.get())
            assertEquals(null, officialSawAuth.get())

            officialStatus.set(403)
            val official403 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(mapOf("preset" to "OFFICIAL"), emptyMap()),
            )
            assertEquals(SourceConnectionErrorKind.AUTH_FAILED, official403.kind)

            officialStatus.set(429)
            val official429 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(mapOf("preset" to "OFFICIAL"), emptyMap()),
            )
            assertEquals(SourceConnectionErrorKind.RATE_LIMITED, official429.kind)

            // 9. Timeout + temp self-signed origin evicted in finally + live stack policyVersion untouched
            evictedOrigins.clear()
            val timeoutRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "preset" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "$base/stall",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("custom_gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.TIMEOUT, timeoutRes.kind)
            assertEquals(listOf("$base/stall"), evictedOrigins.toList())
            assertEquals(initialPolicyVersion, source.mediaPolicyFlow.value.policyVersion, "Draft test must never mutate live stack")
            assertFalse(BangumiGatewayRequestGate.isGatewayCircuitOpen())
        } finally {
            source.close()
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `testConnection classifies TLS errors, redacts secrets, and preserves active insecure origins`() = runBlocking<Unit> {
        val evictedOrigins = CopyOnWriteArrayList<String?>()
        val failMode = AtomicReference("tls")
        val throwingClient = HttpClient(OkHttp) {
            followRedirects = false
            engine {
                addInterceptor(
                    Interceptor {
                        if (failMode.get() == "tls") {
                            throw SSLHandshakeException("Untrusted certificate")
                        } else {
                            throw IOException("Connection reset while using bgm_secret_xyz_987")
                        }
                    },
                )
            }
        }
        val runtime = object : SourceRuntimeContext {
            override val sourceId: String = BANGUMI_SOURCE_ID
            override val kvStore = InMemorySourceKeyValueStore()
            override val secretStore = InMemorySourceSecretStore()
            override val cacheDir: File = File(System.getProperty("java.io.tmpdir"))
            override fun httpClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyOverride: String?): HttpClient =
                throwingClient
            override fun evictInsecureOrigin(url: String?) {
                evictedOrigins += url
            }
        }

        val source = BangumiCommentSource(runtime, BangumiBuiltinGatewaySpec("", ""))
        try {
            source.onSettingsChanged(
                values = mapOf(
                    "preset" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://active.bgm.local/bgm",
                    "custom_gateway_allow_self_signed_tls" to "true",
                ),
                secrets = mapOf("custom_gateway_api_key" to "active_key"),
            )

            // Same active origin -> not evicted
            failMode.set("tls")
            val tlsRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "preset" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "https://active.bgm.local/bgm",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("custom_gateway_api_key" to "bgm_secret_xyz_987"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.TLS_ERROR, tlsRes.kind)
            assertTrue(evictedOrigins.isEmpty())

            // New draft origin -> evicted in finally and secret redacted
            failMode.set("network")
            val netRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "preset" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "https://draft.bgm.local/bgm",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("custom_gateway_api_key" to "bgm_secret_xyz_987"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, netRes.kind)
            assertFalse(netRes.message.en.contains("bgm_secret_xyz_987"))
            assertFalse(netRes.message.zh.contains("bgm_secret_xyz_987"))
            assertEquals(listOf("https://draft.bgm.local/bgm"), evictedOrigins.toList())
        } finally {
            source.close()
            throwingClient.close()
        }
    }
}
