package io.github.beingnoability.uvuplayer.source.dandanplay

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

class DandanplayConnectionTesterTest {

    @BeforeTest
    fun resetBefore() {
        DandanplaySourceCircuitGate.resetForTest()
    }

    @AfterTest
    fun resetAfter() {
        DandanplaySourceCircuitGate.resetForTest()
    }

    @Test
    fun `testConnection supports HEAD 204-200-401-429-503-302, direct GET, INVALID_CONFIG short-circuit, no live config or circuit mutation, and evictInsecureOrigin cleanup`() = runBlocking<Unit> {
        val gatewayStatus = AtomicInteger(204)
        val directStatus = AtomicInteger(200)
        val gatewayHits = AtomicInteger(0)
        val directHits = AtomicInteger(0)
        val capturedMethod = AtomicReference<String?>(null)
        val capturedAuth = AtomicReference<String?>(null)
        val capturedAppId = AtomicReference<String?>(null)
        val capturedSignature = AtomicReference<String?>(null)

        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-dd-conn").apply { isDaemon = true } }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/warmup") { ex ->
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/dandan") { ex ->
                gatewayHits.incrementAndGet()
                capturedMethod.set(ex.requestMethod)
                capturedAuth.set(ex.requestHeaders.getFirst("Authorization"))
                val code = gatewayStatus.get()
                if (code == 302) {
                    ex.responseHeaders.add("Location", "/dandan/other")
                }
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
            createContext("/direct/api/v2/search/anime") { ex ->
                directHits.incrementAndGet()
                capturedMethod.set(ex.requestMethod)
                capturedAppId.set(ex.requestHeaders.getFirst("X-AppId"))
                capturedSignature.set(ex.requestHeaders.getFirst("X-Signature"))
                val code = directStatus.get()
                val body = if (code == 200) """{"animes":[]}""".toByteArray() else ByteArray(0)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
                if (body.isNotEmpty()) {
                    ex.responseBody.use { it.write(body) }
                } else {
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
            override val sourceId: String = DANDANPLAY_SOURCE_ID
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

        try {
            val base = "http://127.0.0.1:${server.address.port}"
            http.get("$base/warmup")

            val source = DandanplayDanmakuSource(
                runtime = runtime,
                builtinGateway = DandanBuiltinGatewaySpec("$base/dandan", "builtin_secret_123"),
                testConnectionTimeoutMs = 400L,
                officialBaseUrl = "$base/direct",
            )
            assertTrue(source.supportsConnectionTest)
            assertTrue(source.isConfigured)

            // 1. INVALID_CONFIG short-circuits with ZERO network traffic
            val invalidRes = source.testConnection(
                values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "http://remote.invalid/dandan"),
                secrets = mapOf("gateway_api_key" to ""),
            )
            val invalidFail = assertIs<SourceConnectionTestResult.Failure>(invalidRes)
            assertEquals(SourceConnectionErrorKind.INVALID_CONFIG, invalidFail.kind)
            assertEquals(0, gatewayHits.get())
            assertEquals(0, directHits.get())

            // Official direct with blank AppId+AppSecret also short-circuits with INVALID_CONFIG
            val missingOfficialCreds = source.testConnection(
                values = mapOf("gateway_mode" to "OFFICIAL_DIRECT"),
                secrets = emptyMap(),
            )
            assertEquals(
                SourceConnectionErrorKind.INVALID_CONFIG,
                assertIs<SourceConnectionTestResult.Failure>(missingOfficialCreds).kind,
            )
            assertEquals(0, directHits.get())

            // 2. BUILTIN_PROXY HEAD 204 -> Success with latencyMs
            gatewayStatus.set(204)
            val ok204 = assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(mapOf("gateway_mode" to "BUILTIN_PROXY"), emptyMap()),
            )
            assertEquals("HEAD", capturedMethod.get())
            assertEquals("Bearer builtin_secret_123", capturedAuth.get())
            val latency = assertNotNull(ok204.latencyMs)
            assertTrue(latency >= 0L)
            assertTrue(observedFollowRedirects.all { !it }, "testConnection must always disable redirects")

            // 3. CUSTOM_GATEWAY HEAD 200 -> Success + temporary self-signed origin evicted in finally
            gatewayStatus.set(200)
            evictedOrigins.clear()
            val okCustom200 = assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(
                    values = mapOf(
                        "gateway_mode" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "$base/dandan",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("gateway_api_key" to "draft_gw_key"),
                ),
            )
            assertNotNull(okCustom200.latencyMs)
            assertEquals("Bearer draft_gw_key", capturedAuth.get())
            assertEquals(listOf("$base/dandan"), evictedOrigins.toList(), "Temp self-signed origin must be evicted in finally")

            // 4. HEAD 401 -> AUTH_FAILED (never Success!)
            gatewayStatus.set(401)
            val fail401 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/dandan"),
                    secrets = mapOf("gateway_api_key" to "bad_key"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.AUTH_FAILED, fail401.kind)
            assertFalse(fail401.message.en.contains("bad_key"))

            // 5. HEAD 429 -> RATE_LIMITED
            gatewayStatus.set(429)
            val fail429 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/dandan"),
                    secrets = mapOf("gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.RATE_LIMITED, fail429.kind)

            // 6. HEAD 503 -> NETWORK (does NOT open circuit breaker!)
            gatewayStatus.set(503)
            val fail503First = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/dandan"),
                    secrets = mapOf("gateway_api_key" to "k"),
                ),
            )
            val fail503Second = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/dandan"),
                    secrets = mapOf("gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, fail503First.kind)
            assertEquals(SourceConnectionErrorKind.NETWORK, fail503Second.kind)
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest("$base/dandan"))

            // 7. HEAD 302 -> NETWORK (followRedirects=false)
            gatewayStatus.set(302)
            val fail302 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_GATEWAY", "custom_gateway_url" to "$base/dandan"),
                    secrets = mapOf("gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, fail302.kind)

            // 8. OFFICIAL_DIRECT GET /api/v2/search/anime?keyword=test -> 200 Success + 401 AUTH_FAILED + 429 RATE_LIMITED
            directStatus.set(200)
            val directOk = assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "OFFICIAL_DIRECT", "app_id" to "myApp"),
                    secrets = mapOf("app_secret" to "mySecret"),
                ),
            )
            assertNotNull(directOk.latencyMs)
            assertEquals("GET", capturedMethod.get())
            assertEquals("myApp", capturedAppId.get())
            assertFalse(capturedSignature.get().isNullOrBlank())

            directStatus.set(401)
            val direct401 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "OFFICIAL_DIRECT", "app_id" to "myApp"),
                    secrets = mapOf("app_secret" to "mySecret"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.AUTH_FAILED, direct401.kind)

            directStatus.set(429)
            val direct429 = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf("gateway_mode" to "CUSTOM_SERVER", "custom_base_url" to "$base/direct"),
                    secrets = emptyMap(),
                ),
            )
            assertEquals(SourceConnectionErrorKind.RATE_LIMITED, direct429.kind)

            // 9. Timeout -> TIMEOUT and still evicts temp insecure origin + does NOT open circuit
            evictedOrigins.clear()
            val timeoutRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "gateway_mode" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "$base/stall",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("gateway_api_key" to "k"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.TIMEOUT, timeoutRes.kind)
            assertEquals(listOf("$base/stall"), evictedOrigins.toList())
            assertFalse(DandanplaySourceCircuitGate.isCircuitOpenForTest("$base/stall"))

            // 10. Live config was NEVER mutated by any draft testConnection calls
            assertTrue(source.isConfigured)
            gatewayStatus.set(204)
            assertIs<SourceConnectionTestResult.Success>(
                source.testConnection(mapOf("gateway_mode" to "BUILTIN_PROXY"), emptyMap()),
            )
            assertEquals("Bearer builtin_secret_123", capturedAuth.get())
        } finally {
            http.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `testConnection classifies TLS errors, redacts secrets from network errors, and preserves active insecure origins`() = runBlocking<Unit> {
        val evictedOrigins = CopyOnWriteArrayList<String?>()
        val failMode = AtomicReference("tls")
        val throwingClient = HttpClient(OkHttp) {
            followRedirects = false
            engine {
                addInterceptor(
                    Interceptor {
                        if (failMode.get() == "tls") {
                            throw SSLHandshakeException("PKIX path building failed")
                        } else {
                            throw IOException("Failed calling endpoint with Authorization: Bearer super_secret_token_999")
                        }
                    },
                )
            }
        }
        val runtime = object : SourceRuntimeContext {
            override val sourceId: String = DANDANPLAY_SOURCE_ID
            override val kvStore = InMemorySourceKeyValueStore()
            override val secretStore = InMemorySourceSecretStore()
            override val cacheDir: File = File(System.getProperty("java.io.tmpdir"))
            override fun httpClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyOverride: String?): HttpClient =
                throwingClient
            override fun evictInsecureOrigin(url: String?) {
                evictedOrigins += url
            }
        }

        try {
            val source = DandanplayDanmakuSource(runtime, DandanBuiltinGatewaySpec("", ""))
            // Activate an existing self-signed origin in live config
            source.onSettingsChanged(
                values = mapOf(
                    "gateway_mode" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://active.selfsigned.local/dandan",
                    "custom_gateway_allow_self_signed_tls" to "true",
                ),
                secrets = mapOf("gateway_api_key" to "active_key"),
            )

            // Testing the SAME active origin must NOT evict it in finally
            failMode.set("tls")
            val tlsRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "gateway_mode" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "https://active.selfsigned.local/dandan",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("gateway_api_key" to "super_secret_token_999"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.TLS_ERROR, tlsRes.kind)
            assertTrue(evictedOrigins.isEmpty(), "Active insecure origin must not be evicted by draft test")

            // Testing a NEW draft origin MUST evict it even on exception, and MUST redact secrets from error message
            failMode.set("network")
            val netRes = assertIs<SourceConnectionTestResult.Failure>(
                source.testConnection(
                    values = mapOf(
                        "gateway_mode" to "CUSTOM_GATEWAY",
                        "custom_gateway_url" to "https://draft.selfsigned.local/dandan",
                        "custom_gateway_allow_self_signed_tls" to "true",
                    ),
                    secrets = mapOf("gateway_api_key" to "super_secret_token_999"),
                ),
            )
            assertEquals(SourceConnectionErrorKind.NETWORK, netRes.kind)
            assertFalse(netRes.message.en.contains("super_secret_token_999"), "Secret leaked in EN message: ${netRes.message.en}")
            assertFalse(netRes.message.zh.contains("super_secret_token_999"), "Secret leaked in ZH message: ${netRes.message.zh}")
            assertEquals(listOf("https://draft.selfsigned.local/dandan"), evictedOrigins.toList())
        } finally {
            throwingClient.close()
        }
    }
}
