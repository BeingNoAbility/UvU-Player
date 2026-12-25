package io.github.beingnoability.uvuplayer.core.media

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HttpSiblingResourceDiscoveryTest {

    private val sampleAss = "[Script Info]\nScriptType: v4.00+\n[Events]\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Hello\n"
    private val sampleSrt = "1\n00:00:01,000 --> 00:00:03,000\nHello\n"
    private val sampleXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><i><d p=\"1.0,1,25,16777215,0,0,0,0\">danmaku</d></i>"

    private val rawOkHttp = OkHttpClient()
    private val testClientFactory: (String, Map<String, String>, Boolean, io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy) -> OkHttpClient =
        { _, _, _, _ -> rawOkHttp }

    private fun withServer(handler: (HttpExchange) -> Unit, block: suspend (baseUrl: String) -> Unit) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            try {
                handler(ex)
            } finally {
                ex.close()
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun sendText(ex: HttpExchange, status: Int, body: String, contentType: String = "text/plain; charset=utf-8") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", contentType)
        if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
            ex.responseHeaders.add("Content-Length", bytes.size.toString())
            ex.sendResponseHeaders(status, -1)
        } else {
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    @Test
    fun `Layer 1 PROPFIND 207 enumerates subtitles, sidecar xml, and sibling episode queue in 1 RTT and caches`() {
        val propfindHits = AtomicInteger(0)
        val totalHits = AtomicInteger(0)
        withServer(
            handler = { ex ->
                totalHits.incrementAndGet()
                val path = ex.requestURI.rawPath
                when {
                    ex.requestMethod == "PROPFIND" && path == "/dav/Show/" -> {
                        propfindHits.incrementAndGet()
                        val xml = """
                            <?xml version="1.0" encoding="utf-8"?>
                            <D:multistatus xmlns:D="DAV:">
                              <D:response><D:href>/dav/Show/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
                              <D:response><D:href>/dav/Show/ep01.mkv</D:href><D:propstat><D:prop><D:displayname>ep01.mkv</D:displayname><D:getcontentlength>500000</D:getcontentlength></D:prop></D:propstat></D:response>
                              <D:response><D:href>/dav/Show/ep02.mkv</D:href><D:propstat><D:prop><D:displayname>ep02.mkv</D:displayname><D:getcontentlength>500000</D:getcontentlength></D:prop></D:propstat></D:response>
                              <D:response><D:href>/dav/Show/ep01.sc.ass</D:href><D:propstat><D:prop><D:displayname>ep01.sc.ass</D:displayname><D:getcontentlength>${sampleAss.length}</D:getcontentlength></D:prop></D:propstat></D:response>
                              <D:response><D:href>/dav/Show/ep01.xml</D:href><D:propstat><D:prop><D:displayname>ep01.xml</D:displayname><D:getcontentlength>${sampleXml.length}</D:getcontentlength></D:prop></D:propstat></D:response>
                            </D:multistatus>
                        """.trimIndent()
                        sendText(ex, 207, xml, "application/xml; charset=utf-8")
                    }
                    ex.requestMethod == "GET" && path == "/dav/Show/ep01.sc.ass" -> sendText(ex, 200, sampleAss)
                    ex.requestMethod == "GET" && path == "/dav/Show/ep01.xml" -> sendText(ex, 200, sampleXml, "application/xml")
                    else -> sendText(ex, 404, "not found")
                }
            },
        ) { base ->
            val cache = SiblingDiscoveryCache()
            val videoUrl = "$base/dav/Show/ep01.mkv"

            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = videoUrl,
                headers = mapOf("Authorization" to "Basic dGVzdDp0ZXN0"),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = true,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("ep01.sc.ass"), subs.map { it.displayName })

            val tmp = Files.createTempFile("uvu_sub_test", ".ass").toFile()
            try {
                assertTrue(subs.first().fetch(tmp))
                assertTrue(tmp.readText().contains("[Script Info]"))
            } finally {
                tmp.delete()
            }

            // Reusing cache across listAllSiblingSubtitles, listSiblingVideoEntries, and loadSiblingSidecar fires ZERO new PROPFINDs!
            val allSubs = HttpSiblingResourceDiscovery.listAllSiblingSubtitles(
                playUrl = videoUrl,
                headers = emptyMap(),
                allowInsecureTls = false,
                isEphemeralWebDav = true,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("ep01.sc.ass"), allSubs.map { it.displayName })

            val videos = HttpSiblingResourceDiscovery.listDirectoryVideosIfEnumerable(
                playUrl = videoUrl,
                headers = emptyMap(),
                allowInsecureTls = false,
                isEphemeralWebDav = true,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("ep01.mkv", "ep02.mkv"), videos.map { it.name })

            val sidecar = HttpSiblingResourceDiscovery.loadSiblingSidecar(
                request = HttpSiblingProbeRequest(
                    playUrl = videoUrl,
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    isEphemeralWebDav = true,
                    cache = cache,
                    clientFactory = testClientFactory,
                ),
                suffixes = listOf(".danmaku.xml", ".xml"),
                maxBytes = 1024 * 1024,
            )
            assertNotNull(sidecar)
            assertEquals("ep01.xml", sidecar?.fileName)
            assertEquals(1, propfindHits.get())
        }
    }

    @Test
    fun `Layer 1 HTML autoindex filters relative siblings only and rejects traversal, query, and cross-origin links`() {
        withServer(
            handler = { ex ->
                val path = ex.requestURI.rawPath
                when {
                    ex.requestMethod == "PROPFIND" -> sendText(ex, 405, "Method Not Allowed")
                    ex.requestMethod == "GET" && path == "/files/" -> {
                        val html = """
                            <html><body>
                              <a href="../secret.ass">Parent</a>
                              <a href="/other/ep01.ass">AbsOther</a>
                              <a href="https://evil.example/ep01.ass">CrossOrigin</a>
                              <a href="ep01.ass?download=1">WithQuery</a>
                              <a href="sub/ep01.srt">Nested</a>
                              <a href="ep01.mkv">ep01.mkv</a>
                              <a href="ep02.mkv">ep02.mkv</a>
                              <a href="ep01.chs.ass">ep01.chs.ass</a>
                            </body></html>
                        """.trimIndent()
                        sendText(ex, 200, html, "text/html; charset=utf-8")
                    }
                    else -> sendText(ex, 404, "not found")
                }
            },
        ) { base ->
            val cache = SiblingDiscoveryCache()
            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = "$base/files/ep01.mkv",
                headers = emptyMap(),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("ep01.chs.ass"), subs.map { it.displayName })
            val videos = HttpSiblingResourceDiscovery.listDirectoryVideosIfEnumerable(
                playUrl = "$base/files/ep01.mkv",
                headers = emptyMap(),
                allowInsecureTls = false,
                isEphemeralWebDav = false,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("ep01.mkv", "ep02.mkv"), videos.map { it.name })
        }
    }

    @Test
    fun `Layer 2 403 fallback discovers ass despite bogus audio_aac Content-Type, rejects CL==videoSize, and caches`() {
        val requests = CopyOnWriteArrayList<String>()
        val fakeVideoSize = 987_654L
        withServer(
            handler = { ex ->
                val method = ex.requestMethod
                val path = ex.requestURI.rawPath
                requests += "$method $path"
                when {
                    path == "/SMB/12/" -> sendText(ex, 403, "Forbidden")
                    path == "/SMB/12/Sample.Movie.2024.ass" -> {
                        // Local HTTP proxy quirk: bogus Content-Type audio/aac
                        sendText(ex, 200, sampleAss, contentType = "audio/aac")
                    }
                    path == "/SMB/12/Sample.Movie.2024.srt" && method == "HEAD" -> {
                        // Misbehaving proxy returning video body size -> MUST be rejected by CL == videoSizeBytes!
                        ex.responseHeaders.add("Content-Length", fakeVideoSize.toString())
                        ex.sendResponseHeaders(200, -1)
                    }
                    path == "/SMB/12/Sample.Movie.2024.xml" -> sendText(ex, 200, sampleXml, contentType = "application/octet-stream")
                    else -> sendText(ex, 404, "Not Found")
                }
            },
        ) { base ->
            val cache = SiblingDiscoveryCache()
            val videoUrl = "$base/SMB/12/Sample.Movie.2024.mkv"

            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = videoUrl,
                headers = emptyMap(),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                videoSizeBytes = fakeVideoSize,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("Sample.Movie.2024.ass"), subs.map { it.displayName })

            // Second call hits SiblingDiscoveryCache with ZERO new HTTP requests!
            val countAfterFirst = requests.size
            val allSubs = HttpSiblingResourceDiscovery.listAllSiblingSubtitles(
                playUrl = videoUrl,
                headers = emptyMap(),
                allowInsecureTls = false,
                isEphemeralWebDav = false,
                videoSizeBytes = fakeVideoSize,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("Sample.Movie.2024.ass"), allSubs.map { it.displayName })
            assertEquals(countAfterFirst, requests.size)

            // Layer 2 NEVER fabricates sibling episode queues!
            val queueEntries = HttpSiblingResourceDiscovery.listDirectoryVideosIfEnumerable(
                playUrl = videoUrl,
                headers = emptyMap(),
                allowInsecureTls = false,
                isEphemeralWebDav = false,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertTrue(queueEntries.isEmpty())

            // Layer 2 sidecar .xml probe succeeds
            val sidecar = HttpSiblingResourceDiscovery.loadSiblingSidecar(
                request = HttpSiblingProbeRequest(
                    playUrl = videoUrl,
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    isEphemeralWebDav = false,
                    cache = cache,
                    clientFactory = testClientFactory,
                ),
                suffixes = listOf(".danmaku.xml", ".xml"),
                maxBytes = 1024 * 1024,
            )
            assertEquals("Sample.Movie.2024.xml", sidecar?.fileName)
        }
    }

    @Test
    fun `Layer 2 405 HEAD falls back to Range GET 206`() {
        withServer(
            handler = { ex ->
                val path = ex.requestURI.rawPath
                when {
                    path == "/v/" -> sendText(ex, 403, "Forbidden")
                    ex.requestMethod == "HEAD" && path == "/v/movie.srt" -> sendText(ex, 405, "Method Not Allowed")
                    ex.requestMethod == "GET" && path == "/v/movie.srt" -> {
                        val bytes = sampleSrt.toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Range", "bytes 0-${bytes.size - 1}/${bytes.size}")
                        ex.sendResponseHeaders(206, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }
                    else -> sendText(ex, 404, "Not Found")
                }
            },
        ) { base ->
            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = "$base/v/movie.mkv",
                headers = emptyMap(),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("movie.srt"), subs.map { it.displayName })
        }
    }

    @Test
    fun `Layer 2 Canary aborts entire domain on soft-404 and rejects HTML error bodies and 302 redirects`() {
        // Case A: Soft-404 server returning 200 for everything (including random canary)
        withServer(
            handler = { ex ->
                if (ex.requestURI.rawPath == "/soft/") {
                    sendText(ex, 403, "Forbidden")
                } else {
                    sendText(ex, 200, sampleAss)
                }
            },
        ) { base ->
            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = "$base/soft/ep01.mkv",
                headers = emptyMap(),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                clientFactory = testClientFactory,
            )
            assertTrue("Canary soft-404 must abort and return empty", subs.isEmpty())
        }

        // Case B: HTML error page on .ass (canary returns 404) + 302 redirect on .srt -> both rejected, redirect never followed
        val redirectTargetHits = AtomicInteger(0)
        withServer(
            handler = { ex ->
                val path = ex.requestURI.rawPath
                when {
                    path == "/mixed/" -> sendText(ex, 403, "Forbidden")
                    path == "/mixed/ep01.ass" -> sendText(ex, 200, "<!DOCTYPE html><html><body>Login</body></html>", "text/html")
                    path == "/mixed/ep01.srt" -> {
                        ex.responseHeaders.add("Location", "/secret_target.srt")
                        ex.sendResponseHeaders(302, -1)
                    }
                    path == "/secret_target.srt" -> {
                        redirectTargetHits.incrementAndGet()
                        sendText(ex, 200, sampleSrt)
                    }
                    else -> sendText(ex, 404, "Not Found")
                }
            },
        ) { base ->
            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = "$base/mixed/ep01.mkv",
                headers = mapOf("Authorization" to "Bearer secret"),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                clientFactory = testClientFactory,
            )
            assertTrue(subs.isEmpty())
            assertEquals("302 must NEVER be followed under HttpRedirectPolicy.DENY", 0, redirectTargetHits.get())
        }
    }

    @Test
    fun `admission guard skips query URLs and adaptive streams with zero HTTP requests and bounds public probes`() {
        val hits = AtomicInteger(0)
        withServer(
            handler = { ex ->
                hits.incrementAndGet()
                sendText(ex, 200, sampleAss)
            },
        ) { base ->
            assertTrue(
                HttpSiblingResourceDiscovery.listSiblingSubtitles(
                    playUrl = "$base/signed/ep01.mkv?token=abc123",
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    preference = "sc",
                    isEphemeralWebDav = false,
                    clientFactory = testClientFactory,
                ).isEmpty(),
            )
            assertTrue(
                HttpSiblingResourceDiscovery.listSiblingSubtitles(
                    playUrl = "$base/hls/master.m3u8",
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    preference = "sc",
                    isEphemeralWebDav = false,
                    clientFactory = testClientFactory,
                ).isEmpty(),
            )
            assertTrue(
                HttpSiblingResourceDiscovery.listSiblingSubtitles(
                    playUrl = "$base/dash/manifest.mpd",
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    preference = "sc",
                    isEphemeralWebDav = false,
                    clientFactory = testClientFactory,
                ).isEmpty(),
            )
            assertEquals(0, hits.get())
        }

        // Public host detection & strict 2-probe cap
        assertTrue(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("127.0.0.1"))
        assertTrue(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("::1"))
        assertTrue(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("192.168.50.10"))
        assertTrue(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("10.0.0.5"))
        assertTrue(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("fd12:3456::1"))
        assertFalse(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("cdn.example.com"))
        assertFalse(HttpSiblingResourceDiscovery.isPrivateOrLoopbackHost("8.8.8.8"))

        assertEquals(listOf("ass", "srt"), HttpSiblingResourceDiscovery.buildLayer2SubtitleSuffixes("sc", fullMode = false))
        assertEquals(10, HttpSiblingResourceDiscovery.buildLayer2SubtitleSuffixes("sc", fullMode = true).size)
    }

    @Test
    fun `Layer 2 survives broken HTTP_1_1 server that writes body on HEAD and ignores PROPFIND body`() = runBlocking {
        // Simulates embedded NanoHTTPD servers that send 403 without draining PROPFIND body
        // AND violate RFC 9110 by writing the full subtitle payload after HEAD 200 with Connection: keep-alive!
        val serverSocket = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val assPayload = ("\uFEFF" + sampleAss).toByteArray(Charsets.UTF_8)
        val acceptThread = Thread {
            while (running.get()) {
                val client = try { serverSocket.accept() } catch (_: Throwable) { break }
                Thread {
                    client.use { sock ->
                        sock.soTimeout = 3_000
                        val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val out = sock.getOutputStream()
                        val reqLine = reader.readLine() ?: return@use
                        // Read headers only (intentionally do NOT drain PROPFIND body!)
                        var line: String?
                        while (true) {
                            line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val parts = reqLine.split(' ')
                        val method = parts.getOrNull(0).orEmpty()
                        val path = parts.getOrNull(1).orEmpty()
                        when {
                            method == "PROPFIND" && path == "/SMB/12/" -> {
                                val resp = "HTTP/1.1 403 Forbidden\r\nContent-Length: 9\r\nConnection: keep-alive\r\n\r\nFORBIDDEN"
                                out.write(resp.toByteArray(Charsets.ISO_8859_1))
                                out.flush()
                            }
                            method == "HEAD" && path == "/SMB/12/movie.ass" -> {
                                // Broken NanoHTTPD bug: sends Content-Length AND writes full body after HEAD 200!
                                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: audio/aac\r\nContent-Length: ${assPayload.size}\r\nConnection: keep-alive\r\n\r\n"
                                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                out.write(assPayload)
                                out.flush()
                            }
                            method == "GET" && path == "/SMB/12/movie.ass" -> {
                                val hdr = "HTTP/1.1 206 Partial Content\r\nContent-Type: audio/aac\r\nContent-Range: bytes 0-${assPayload.size - 1}/${assPayload.size}\r\nContent-Length: ${assPayload.size}\r\nConnection: keep-alive\r\n\r\n"
                                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                out.write(assPayload)
                                out.flush()
                            }
                            else -> {
                                val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: keep-alive\r\n\r\nNOT FOUND"
                                out.write(resp.toByteArray(Charsets.ISO_8859_1))
                                out.flush()
                            }
                        }
                    }
                }.start()
            }
        }.apply { isDaemon = true; start() }

        try {
            val cache = SiblingDiscoveryCache()
            val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                playUrl = "http://127.0.0.1:${serverSocket.localPort}/SMB/12/movie.mkv",
                headers = emptyMap(),
                allowInsecureTls = false,
                preference = "sc",
                isEphemeralWebDav = false,
                cache = cache,
                clientFactory = testClientFactory,
            )
            assertEquals(listOf("movie.ass"), subs.map { it.displayName })
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun `Layer 2 aborts remaining suffix probes after 2 IO failures`() = runBlocking {
        val layer2ProbeHits = AtomicInteger(0)
        val running = AtomicBoolean(true)
        val noRetryOkHttp = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val noRetryFactory: HttpProbeClientFactory = { _, _, _, _ -> noRetryOkHttp }

        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { serverSocket ->
            val acceptThread = Thread {
                val drainBuf = ByteArray(1024)
                while (running.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    runCatching {
                        client.use { sock ->
                            sock.soTimeout = 2_000
                            val input = BufferedInputStream(sock.getInputStream())
                            val reqLine = readAsciiLine(input) ?: return@use
                            if (reqLine.startsWith("PROPFIND ")) {
                                var contentLength = 0
                                while (true) {
                                    val line = readAsciiLine(input) ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                    }
                                }
                                var remaining = contentLength
                                while (remaining > 0) {
                                    val n = input.read(drainBuf, 0, minOf(remaining, drainBuf.size))
                                    if (n <= 0) break
                                    remaining -= n
                                }
                                val resp = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                                sock.getOutputStream().flush()
                            } else {
                                layer2ProbeHits.incrementAndGet()
                                // Abrupt TCP RST forces immediate IOException on Layer 2 probe
                                sock.setSoLinger(true, 0)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            try {
                val subs = HttpSiblingResourceDiscovery.listSiblingSubtitles(
                    playUrl = "http://127.0.0.1:${serverSocket.localPort}/v/ep01.mkv",
                    headers = emptyMap(),
                    allowInsecureTls = false,
                    preference = "sc",
                    isEphemeralWebDav = false,
                    cache = SiblingDiscoveryCache(),
                    clientFactory = noRetryFactory,
                )
                assertTrue(subs.isEmpty())
                val hits = layer2ProbeHits.get()
                assertTrue(
                    "Expected Layer 2 circuit-breaker to abort after 2 IO failures (<= 5 of 10 probes), got $hits",
                    hits in 2..5,
                )
            } finally {
                running.set(false)
                runCatching { serverSocket.close() }
                acceptThread.join(1_000)
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
