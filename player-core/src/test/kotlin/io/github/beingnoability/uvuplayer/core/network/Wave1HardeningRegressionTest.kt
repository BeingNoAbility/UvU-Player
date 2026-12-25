package io.github.beingnoability.uvuplayer.core.network

import io.github.beingnoability.uvuplayer.bridge.LanInterfaceCandidate
import io.github.beingnoability.uvuplayer.bridge.TvBridgeCallbacks
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeServer
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.core.security.redactForPublicDiagnostics
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.platform.DiagnosticsBundleBuilder
import io.github.beingnoability.uvuplayer.playback.migrateDatabaseFiles
import io.github.beingnoability.uvuplayer.webdav.WebDavClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave1HardeningRegressionTest {

    @Test
    fun `AppHttpTlsRuntime maintains bounded 4-slot LRU proxy pool without evicting distinct concurrent proxies`() {
        AppHttpTlsRuntime.evictAllProxySlotsForTest()
        try {
            val c1 = AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7891")
            val c2 = AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7892")
            val c3 = AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7893")
            val c4 = AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7894")
            assertEquals(4, AppHttpTlsRuntime.proxySlotCountForTest())
            // Re-fetching c1 returns exact same client instance (not evicted!)
            assertTrue(c1 === AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7891"))
            assertTrue(c2 === AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7892"))
            assertTrue(c3 === AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7893"))
            assertTrue(c4 === AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7894"))
            // Adding a 5th distinct proxy stays bounded at 4 slots
            AppHttpTlsRuntime.createStrictClient(proxyUrl = "http://127.0.0.1:7895")
            assertEquals(4, AppHttpTlsRuntime.proxySlotCountForTest())
        } finally {
            AppHttpTlsRuntime.evictAllProxySlotsForTest()
        }
    }

    @Test
    fun `WebDavClient strips Keystore custom headers on cross-origin 302 and negotiates plaintext http Basic 401`() = runBlocking {
        val originAuths = Collections.synchronizedList(mutableListOf<String?>())
        val cdnHeaders = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val running = AtomicBoolean(true)

        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { cdnServer ->
            ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { originServer ->
                val cdnPort = cdnServer.localPort
                val originPort = originServer.localPort

                val cdnThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { cdnServer.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                readAsciiLine(input) ?: return@use
                                while (true) {
                                    val line = readAsciiLine(input) ?: break
                                    if (line.isEmpty()) break
                                    val idx = line.indexOf(':')
                                    if (idx > 0) {
                                        cdnHeaders[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                                    }
                                }
                                val body = "hello-subtitle".toByteArray()
                                val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(head.toByteArray())
                                s.getOutputStream().write(body)
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }

                val originThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { originServer.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                readAsciiLine(input) ?: return@use
                                var auth: String? = null
                                while (true) {
                                    val line = readAsciiLine(input) ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Authorization:", ignoreCase = true)) {
                                        auth = line.substringAfter(':').trim()
                                    }
                                }
                                originAuths += auth
                                val out = s.getOutputStream()
                                if (auth?.startsWith("Basic ") == true) {
                                    val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$cdnPort/cdn/sub.srt\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray())
                                } else {
                                    val resp = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"nas\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray())
                                }
                                out.flush()
                            }
                        }
                    }
                }

                val ktor = HttpClient(OkHttp) { followRedirects = false }
                try {
                    val client = WebDavClient(
                        httpClient = ktor,
                        baseUrl = "http://127.0.0.1:$originPort/dav",
                        username = "u",
                        password = "p",
                        customHeaders = mapOf(
                            "Cookie" to "sid=supersecret",
                            "X-Custom-Secret" to "topsecret",
                            "User-Agent" to "SafeUA/1.0",
                            "Referer" to "https://safe.example.invalid/",
                        ),
                    )
                    val text = client.fetchText("/dav/sub.srt")
                    assertEquals("hello-subtitle", text)
                    // 1st request on plaintext http had no preemptive Basic; 2nd negotiated Basic after 401
                    assertEquals(2, originAuths.size)
                    assertNull(originAuths[0])
                    assertTrue(originAuths[1]!!.startsWith("Basic "))
                    // Cross-origin 302 CDN MUST NOT receive Authorization, Cookie, or X-Custom-Secret,
                    // while retaining safe User-Agent and Referer
                    assertFalse("authorization" in cdnHeaders)
                    assertFalse("cookie" in cdnHeaders)
                    assertFalse("x-custom-secret" in cdnHeaders)
                    assertEquals("SafeUA/1.0", cdnHeaders["user-agent"])
                    assertEquals("https://safe.example.invalid/", cdnHeaders["referer"])
                } finally {
                    running.set(false)
                    ktor.close()
                    runCatching { originServer.close() }
                    runCatching { cdnServer.close() }
                    originThread.join(1_000)
                    cdnThread.join(1_000)
                }
            }
        }
    }

    @Test
    fun `TvLanQrBridgeServer rejects excessive unauthenticated headers with 431 before allocating`() {
        val bridge = TvLanQrBridgeServer(
            callbacks = object : TvBridgeCallbacks {
                override suspend fun testWebDav(connection: WebDavConnection) = ConnectionTestResult.Success
                override suspend fun saveWebDav(connection: WebDavConnection) = Unit
                override suspend fun testSmb(connection: SmbConnection) = ConnectionTestResult.Success
                override suspend fun saveSmb(connection: SmbConnection) = Unit
                override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean) = ByteArray(0)
                override suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean) = "ok"
                override suspend fun exportDiagnosticsZip() = ByteArray(0)
            },
            interfacesOverride = listOf(LanInterfaceCandidate("lo", "127.0.0.1")),
            allowLoopbackForTest = true,
        )
        try {
            val port = bridge.state.value.port
            val rawRequest = buildString {
                append("POST /api/push-source HTTP/1.1\r\nHost: 127.0.0.1\r\n")
                for (i in 1..80) {
                    append("X-Flood-").append(i).append(": value\r\n")
                }
                append("\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                out.write(rawRequest)
                out.flush()
                sock.shutdownOutput()
                val respLine = readAsciiLine(BufferedInputStream(sock.getInputStream())).orEmpty()
                assertTrue(respLine.contains("431"), "Expected 431 for header flood, got: $respLine")
            }
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `migrateDatabaseFiles aborts cleanly and preserves original WAL when beforeCopy checkpoint fails`() {
        val dir = createTempDirectory("uvu_wal_abort_").toFile()
        try {
            val from = File(dir, "from/uvu_v1.db").apply { parentFile?.mkdirs(); writeText("main-db") }
            val fromWal = File(dir, "from/uvu_v1.db-wal").apply { writeText("uncommitted-wal") }
            val to = File(dir, "to/uvu_v1.db")

            val ok = migrateDatabaseFiles(
                fromFile = from,
                toFile = to,
                beforeCopy = { error("checkpoint busy=1") },
                verify = {},
                commitLocation = { true },
            )
            assertFalse(ok)
            assertTrue(from.exists())
            assertTrue(fromWal.exists())
            assertEquals("uncommitted-wal", fromWal.readText())
            assertFalse(to.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `PlaybackOkHttpFactory negotiates plaintext http Basic-only 401 to 200 and reuses Basic on next range request`() {
        val seenAuths = Collections.synchronizedList(mutableListOf<String?>())
        val running = AtomicBoolean(true)
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            val port = server.localPort
            val t = thread(isDaemon = true) {
                while (running.get()) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val input = BufferedInputStream(s.getInputStream())
                            readAsciiLine(input) ?: return@use
                            var auth: String? = null
                            while (true) {
                                val line = readAsciiLine(input) ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Authorization:", ignoreCase = true)) {
                                    auth = line.substringAfter(':').trim()
                                }
                            }
                            seenAuths += auth
                            val out = s.getOutputStream()
                            if (auth?.startsWith("Basic ") == true) {
                                val body = "ok-video-chunk".toByteArray()
                                val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray())
                                out.write(body)
                            } else {
                                val resp = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"nas\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                out.write(resp.toByteArray())
                            }
                            out.flush()
                        }
                    }
                }
            }
            try {
                val url = "http://127.0.0.1:$port/dav/ep01.mkv"
                val basicAuth = "Basic " + java.util.Base64.getEncoder().encodeToString("u:p".toByteArray(Charsets.UTF_8))
                val client = PlaybackOkHttpFactory.createPlaybackClient(
                    initialUrl = url,
                    headers = mapOf("Authorization" to basicAuth),
                )
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .header("Authorization", basicAuth)
                    .build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("ok-video-chunk", resp.body.string())
                }
                // Second request reuses negotiated Basic immediately without extra 401 round-trip
                client.newCall(req).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("ok-video-chunk", resp.body.string())
                }
                assertEquals(3, seenAuths.size)
                assertNull(seenAuths[0])
                assertEquals(basicAuth, seenAuths[1])
                assertEquals(basicAuth, seenAuths[2])
            } finally {
                running.set(false)
                runCatching { server.close() }
                t.join(1_000)
            }
        }
    }

    @Test
    fun `PlaybackOkHttpFactory strips Cookie and Authorization headers on cross-origin 302 redirect`() {
        val targetHeaders = Collections.synchronizedMap(LinkedHashMap<String, String>())
        val redirectedUrls = Collections.synchronizedList(mutableListOf<String>())
        val running = AtomicBoolean(true)

        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { targetServer ->
            ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { originServer ->
                val targetPort = targetServer.localPort
                val originPort = originServer.localPort

                val targetThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { targetServer.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                readAsciiLine(input) ?: return@use
                                while (true) {
                                    val line = readAsciiLine(input) ?: break
                                    if (line.isEmpty()) break
                                    val idx = line.indexOf(':')
                                    if (idx > 0) {
                                        targetHeaders[line.substring(0, idx).trim().lowercase()] =
                                            line.substring(idx + 1).trim()
                                    }
                                }
                                val body = "redirect-target-ok".toByteArray()
                                val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(head.toByteArray())
                                s.getOutputStream().write(body)
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }

                val originThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { originServer.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                readAsciiLine(input) ?: return@use
                                while (true) {
                                    val line = readAsciiLine(input) ?: break
                                    if (line.isEmpty()) break
                                }
                                val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$targetPort/video.mkv\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray())
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }

                try {
                    val initialUrl = "http://127.0.0.1:$originPort/start.mkv"
                    val headers = mapOf(
                        "Cookie" to "session=TopSecretCookie",
                        "Authorization" to "Bearer TopSecretToken",
                        "X-Custom-Secret" to "TopSecretCustom",
                        "User-Agent" to "SafeUA/1.0",
                        "Referer" to "https://safe.example.invalid/",
                    )
                    val client = PlaybackOkHttpFactory.createPlaybackClient(
                        initialUrl = initialUrl,
                        redirectPolicy = HttpRedirectPolicy.FOLLOW,
                        headers = headers,
                        onCrossOriginRedirect = { redirectedUrls += it },
                    )
                    val req = okhttp3.Request.Builder()
                        .url(initialUrl)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }
                        .build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertEquals("redirect-target-ok", resp.body.string())
                    }
                    assertEquals(listOf("http://127.0.0.1:$targetPort/video.mkv"), redirectedUrls)
                    assertFalse("cookie" in targetHeaders, "Cookie must be stripped on cross-origin redirect")
                    assertFalse("authorization" in targetHeaders, "Authorization must be stripped on cross-origin redirect")
                    assertFalse("x-custom-secret" in targetHeaders, "Custom secret header must be stripped on cross-origin redirect")
                    assertEquals("SafeUA/1.0", targetHeaders["user-agent"])
                    assertEquals("https://safe.example.invalid/", targetHeaders["referer"])
                } finally {
                    running.set(false)
                    runCatching { originServer.close() }
                    runCatching { targetServer.close() }
                    originThread.join(1_000)
                    targetThread.join(1_000)
                }
            }
        }
    }

    @Test
    fun `redactSensitiveText strips embedded URL userinfo credentials while keeping host and path`() {
        val raw = "GET https://alice:SuperSecret99@nas.local:5006/dav/video.mkv"
        val redacted = redactSensitiveText(raw)
        assertFalse("SuperSecret99" in redacted, "Password must be redacted: $redacted")
        assertFalse("alice:SuperSecret99" in redacted, "Userinfo must be redacted: $redacted")
        assertTrue(
            "https://<redacted>@nas.local:5006/dav/video.mkv" in redacted,
            "Expected redacted userinfo placeholder, got: $redacted",
        )
    }

    @Test
    fun `redactSensitiveText and redactForPublicDiagnostics cover Digest headers, secrets, CGNAT, IPv6, and DDNS`() {
        val raw = "Authorization: Digest username=\"alice\", realm=\"nas\", nonce=\"abc123\", response=\"deadbeef\"\n" +
            "Set-Cookie: sid=xyz123; X-UvU-Pin: 654321; X-UvU-Passphrase-B64: c2VjcmV0; passphrase=mysecret\n" +
            "Peer 100.64.12.34 and 203.0.113.45 and 2001:db8::1 and nas.example.org:8443\n" +
            "at io.github.beingnoability.uvuplayer.Media3PlayerEngine.load(Media3PlayerEngine.kt:680)\n" +
            "at io.github.beingnoability.uvuplayer.PlayerActivity.onCreate(PlayerActivity.java:251)\n" +
            "at uvu_libass.c:514"
        val basic = redactSensitiveText(raw)
        assertFalse("deadbeef" in basic)
        assertFalse("xyz123" in basic)
        assertFalse("654321" in basic)
        assertFalse("c2VjcmV0" in basic)
        assertFalse("mysecret" in basic)

        val pub = redactForPublicDiagnostics(raw)
        assertFalse("100.64.12.34" in pub)
        assertFalse("203.0.113.45" in pub)
        assertFalse("2001:db8::1" in pub)
        assertFalse("nas.example.org:8443" in pub)
        // Crash stack trace file:line MUST remain intact for debugging
        assertTrue("Media3PlayerEngine.kt:680" in pub, "Stack frame was mangled: $pub")
        assertTrue("PlayerActivity.java:251" in pub, "Java stack frame was mangled: $pub")
        assertTrue("uvu_libass.c:514" in pub, "C stack frame was mangled: $pub")
    }

    @Test
    fun `DiagnosticsBundleBuilder readStreamTailBytes returns latest tail bytes instead of oldest head`() {
        val content = ("OLD_LOG_HEADER_".repeat(100) + "LATEST_CRASH_STACK_TRACE").toByteArray(Charsets.UTF_8)
        val tail = DiagnosticsBundleBuilder.readStreamTailBytes(
            input = ByteArrayInputStream(content),
            knownLength = content.size.toLong(),
            maxBytes = 40,
        )
        val decoded = String(tail, Charsets.UTF_8)
        assertEquals(40, tail.size)
        assertTrue(decoded.endsWith("LATEST_CRASH_STACK_TRACE"))
        assertFalse(decoded.startsWith("OLD_LOG_HEADER_OLD_LOG_HEADER_"))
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
