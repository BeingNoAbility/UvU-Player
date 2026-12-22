package io.github.beingnoability.uvuplayer.bangumi.comment

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafeBangumiImageRepositoryTest {

    @Test
    fun `avatar pool rejects 3xx redirects and oversized payloads while content pool follows bounded redirects`() = runBlocking {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/ok.png") { exchange ->
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, pngBytes.size.toLong())
                exchange.responseBody.use { it.write(pngBytes) }
            }
            createContext("/redirect") { exchange ->
                exchange.responseHeaders.add("Location", "/ok.png")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/loop") { exchange ->
                exchange.responseHeaders.add("Location", "/loop")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/oversized.png") { exchange ->
                val big = ByteArray(256 * 1024 + 16) { 0x2A }
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, big.size.toLong())
                exchange.responseBody.use { it.write(big) }
            }
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val strictClient = HttpClient(OkHttp) { followRedirects = false }
            val avatarRepo = SafeBangumiImageRepository(BangumiImagePools.AVATAR_POLICY, clientSelector = { strictClient })
            val contentRepo = SafeBangumiImageRepository(BangumiImagePools.CONTENT_POLICY, clientSelector = { strictClient })

            // Avatar succeeds on direct 200 image <= 256 KiB
            assertContentEquals(pngBytes, avatarRepo.load("$base/ok.png"))
            assertEquals(1, avatarRepo.cacheSize())

            // Avatar strictly rejects 3xx redirects and payloads > 256 KiB
            assertFailsWith<SafeBangumiImageException> {
                avatarRepo.load("$base/redirect")
            }
            assertFailsWith<SafeBangumiImageException> {
                avatarRepo.load("$base/oversized.png")
            }

            // Content follows bounded redirect and rejects redirect loops
            assertContentEquals(pngBytes, contentRepo.load("$base/redirect", allowedHosts = setOf("lain.bgm.tv")))
            assertTrue(contentRepo.shouldRestore("$base/redirect", allowedHosts = setOf("lain.bgm.tv")))
            assertFailsWith<SafeBangumiImageException> {
                contentRepo.load("$base/loop", allowedHosts = setOf("lain.bgm.tv"))
            }

            // Invalidate & clearMemoryCache work cleanly without affecting the other pool
            contentRepo.invalidate("$base/redirect", allowedHosts = setOf("lain.bgm.tv"))
            assertFalse(contentRepo.shouldRestore("$base/redirect", allowedHosts = setOf("lain.bgm.tv")))
            assertEquals(1, avatarRepo.cacheSize())
            avatarRepo.clearMemoryCache()
            assertEquals(0, avatarRepo.cacheSize())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `cache key isolates strict vs customTls and deduplicates concurrent loads`() = runBlocking {
        val requestCount = AtomicInteger(0)
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/img.png") { exchange ->
                requestCount.incrementAndGet()
                Thread.sleep(60)
                exchange.responseHeaders.add("Content-Type", "image/png")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            start()
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/img.png"
            val observedTlsFlags = mutableListOf<Boolean>()
            val strictClient = HttpClient(OkHttp) { followRedirects = false }
            val repo = SafeBangumiImageRepository(
                policy = BangumiImagePools.CONTENT_POLICY,
                clientSelector = { allowCustomTls ->
                    synchronized(observedTlsFlags) { observedTlsFlags += allowCustomTls }
                    strictClient
                },
            )

            // 4 concurrent requests for the same (url, allowedHosts, allowCustomTls=false) coalesce into 1 HTTP fetch
            val results = (1..4).map {
                async { repo.load(url, allowedHosts = setOf("lain.bgm.tv"), allowCustomTls = false) }
            }.awaitAll()
            results.forEach { assertContentEquals(payload, it) }
            assertEquals(1, requestCount.get())
            assertEquals(listOf(false), observedTlsFlags)

            // Same URL with allowCustomTls=true MUST miss the strict cache entry and use customTls selector
            assertFalse(repo.shouldRestore(url, allowedHosts = setOf("lain.bgm.tv"), allowCustomTls = true))
            assertContentEquals(payload, repo.load(url, allowedHosts = setOf("lain.bgm.tv"), allowCustomTls = true))
            assertEquals(2, requestCount.get())
            assertEquals(listOf(false, true), observedTlsFlags)
            assertEquals(2, repo.cacheSize())
        } finally {
            server.stop(0)
        }
    }
}
