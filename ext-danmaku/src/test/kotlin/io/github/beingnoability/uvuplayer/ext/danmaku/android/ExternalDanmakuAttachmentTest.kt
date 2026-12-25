package io.github.beingnoability.uvuplayer.ext.danmaku.android

import com.sun.net.httpserver.HttpServer
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.ExternalDanmakuAttachment
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.runtime.SidecarFile
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.runtime.SourceSecretStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress

class ExternalDanmakuAttachmentTest {

    @Test
    fun `StandardJsonDanmakuParser maps 4-segment p field without shifting color and font size`() {
        val json = """
            {
              "count": 2,
              "comments": [
                {"cid": 1, "p": "12.50,1,16711680,[userA]", "m": "Hello Scroll"},
                {"cid": 2, "p": "3.25,5,65280,[userB]", "m": "Top Green"}
              ]
            }
        """.trimIndent()
        val parsed = StandardJsonDanmakuParser.parse(json)
        assertEquals(2, parsed.size)
        assertEquals(3.25, parsed[0].timeSec, 0.001)
        assertEquals(DanmakuMode.TOP, parsed[0].mode)
        assertEquals(65280, parsed[0].colorRgb)
        assertEquals("Top Green", parsed[0].text)

        assertEquals(12.50, parsed[1].timeSec, 0.001)
        assertEquals(DanmakuMode.SCROLL, parsed[1].mode)
        assertEquals(16711680, parsed[1].colorRgb)
        assertEquals("Hello Scroll", parsed[1].text)
    }

    @Test
    fun `LocalFileDanmakuSource prioritizes openBytes external attachment and falls back to sidecar on failure`() = runBlocking {
        val xmlBytes = """<i><d p="1.5,1,25,16777215,0,0,0,0">External XML</d></i>""".toByteArray()
        val sidecarBytes = """<i><d p="2.0,1,25,16777215,0,0,0,0">Sidecar XML</d></i>""".toByteArray()

        val source = LocalFileDanmakuSource()
        val signals = MediaIdentityParser.parse("Show S01E01.mkv")

        // 1. External openBytes succeeds -> EXTERNAL_ATTACHED wins over sidecar
        val ctx = DanmakuMatchContext(
            mediaKey = "ext:test",
            fileName = "Show S01E01.mkv",
            signals = signals,
            loadSiblingSidecar = { _, _ -> SidecarFile("Show S01E01.xml", "xml", sidecarBytes) },
            externalAttachments = listOf(
                ExternalDanmakuAttachment(
                    displayName = "caller_dm.xml",
                    formatHint = "xml",
                    openBytes = { xmlBytes },
                ),
            ),
        )
        val outcome = source.autoMatch(ctx)
        assertNotNull(outcome.hit)
        assertEquals(MatchOriginKind.EXTERNAL_ATTACHED, outcome.hit!!.origin.kind)
        assertEquals(1, outcome.hit!!.preloadedItems?.size)
        assertEquals("External XML", outcome.hit!!.preloadedItems!![0].text)

        // 2. External attachment returns invalid/empty -> cleanly falls back to sidecar
        val fallbackCtx = ctx.copy(
            externalAttachments = listOf(
                ExternalDanmakuAttachment(
                    displayName = "broken.xml",
                    openBytes = { "not danmaku".toByteArray() },
                ),
            ),
        )
        val fallbackOutcome = source.autoMatch(fallbackCtx)
        assertNotNull(fallbackOutcome.hit)
        assertEquals(MatchOriginKind.LOCAL_SIDECAR, fallbackOutcome.hit!!.origin.kind)
        assertEquals("Sidecar XML", fallbackOutcome.hit!!.preloadedItems!![0].text)
    }

    @Test
    fun `LocalFileDanmakuSource fetches remoteUrl with manual redirects and supports JSON sniffing`() = runBlocking {
        val jsonBody = """{"comments":[{"p":"5.0,1,255,u1","m":"Remote JSON DM"}]}""".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { ex ->
            ex.responseHeaders.add("Location", "/final.json")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/final.json") { ex ->
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, jsonBody.size.toLong())
            ex.responseBody.use { it.write(jsonBody) }
        }
        server.createContext("/loop") { ex ->
            ex.responseHeaders.add("Location", "/loop")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.start()
        val clients = mutableListOf<HttpClient>()
        try {
            val runtime = object : SourceRuntimeContext {
                override val sourceId: String = LOCAL_DANMAKU_SOURCE_ID
                override val kvStore: SourceKeyValueStore = object : SourceKeyValueStore {
                    override suspend fun getString(key: String, default: String?): String? = default
                    override suspend fun putString(key: String, value: String) {}
                    override suspend fun remove(key: String) {}
                }
                override val secretStore: SourceSecretStore = object : SourceSecretStore {
                    override suspend fun getString(key: String): String? = null
                    override suspend fun putString(key: String, value: String) {}
                    override suspend fun remove(key: String) {}
                }
                override val cacheDir: File = File(System.getProperty("java.io.tmpdir") ?: ".")
                override val sharedProxyUrlFlow: StateFlow<String> = MutableStateFlow("")
                override fun httpClient(
                    insecureOriginUrls: Set<String>,
                    followRedirects: Boolean,
                    proxyOverride: String?,
                ): HttpClient = HttpClient(OkHttp) { this.followRedirects = followRedirects }.also { clients += it }
            }
            val source = LocalFileDanmakuSource(runtime)
            val base = "http://127.0.0.1:${server.address.port}"
            val signals = MediaIdentityParser.parse("Anime 01.mkv")

            // 1. 302 redirect -> 200 JSON parsed cleanly
            val okOutcome = source.autoMatch(
                DanmakuMatchContext(
                    mediaKey = "ext:remote",
                    fileName = "Anime 01.mkv",
                    signals = signals,
                    externalAttachments = listOf(
                        ExternalDanmakuAttachment(displayName = "remote.json", remoteUrl = "$base/redirect"),
                    ),
                ),
            )
            assertNotNull(okOutcome.hit)
            assertEquals(MatchOriginKind.EXTERNAL_ATTACHED, okOutcome.hit!!.origin.kind)
            assertEquals("Remote JSON DM", okOutcome.hit!!.preloadedItems!![0].text)
            assertTrue(okOutcome.hit!!.itemId.startsWith("external:"))

            // 2. Infinite redirect loop stopped at MAX_EXTERNAL_DANMAKU_REDIRECTS -> returns null hit
            val loopOutcome = source.autoMatch(
                DanmakuMatchContext(
                    mediaKey = "ext:loop",
                    fileName = "Anime 01.mkv",
                    signals = signals,
                    externalAttachments = listOf(
                        ExternalDanmakuAttachment(displayName = "loop.json", remoteUrl = "$base/loop"),
                    ),
                ),
            )
            assertNull(loopOutcome.hit)
        } finally {
            clients.forEach { runCatching { it.close() } }
            server.stop(0)
        }
    }
}
