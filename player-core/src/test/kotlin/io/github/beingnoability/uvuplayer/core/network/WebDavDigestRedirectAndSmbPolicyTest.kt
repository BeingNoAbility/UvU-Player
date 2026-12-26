package io.github.beingnoability.uvuplayer.core.network

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.ContentDataSource
import androidx.media3.exoplayer.upstream.Loader
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.HttpRangeSharedState
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media3.UvuLoadErrorHandlingPolicy
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavCustomHeaders
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import io.github.beingnoability.uvuplayer.smb.AndroidSmbClient
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.smb.SmbConnectionStore
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession
import io.github.beingnoability.uvuplayer.smb.selectPreferredSmbHostAddress
import io.github.beingnoability.uvuplayer.ui.browser.AddWebDavConnectionState
import io.github.beingnoability.uvuplayer.ui.local.formatStorageVolumeLabel
import io.github.beingnoability.uvuplayer.ui.source.smbPasswordReady
import io.github.beingnoability.uvuplayer.webdav.WebDavClient
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebDavDigestRedirectAndSmbPolicyTest {

    // ==================== 1. HTTP Digest Auth (RFC 7616) ====================

    @Test
    fun `HttpDigestSession parses MD5 and SHA-256 challenges computes exact RFC 7616 response and increments nc`() {
        val header = """Basic realm="ignore", Digest realm="nas-realm", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41", algorithm=SHA-256"""
        val parsed = HttpDigestSession.parseDigestChallenge(header)
        assertNotNull(parsed)
        assertEquals("nas-realm", parsed.realm)
        assertEquals("SHA-256", parsed.algorithm)
        assertEquals(listOf("auth", "auth-int"), parsed.qop)
        assertEquals("5ccc069c403ebaf9f0171e9517f40e41", parsed.opaque)

        val session = HttpDigestSession(
            credentials = HttpDigestCredentials("alice", "s3cr3t"),
            cnonceGenerator = { "0a4f113b" },
        )
        session.updateChallenge(listOf(header))
        val first = session.buildAuthorizationHeader("PROPFIND", "/dav/Anime/")
        val second = session.buildAuthorizationHeader("GET", "/dav/Anime/01.mkv")
        assertNotNull(first)
        assertNotNull(second)

        val ha1 = sha256Hex("alice:nas-realm:s3cr3t")
        val ha2 = sha256Hex("PROPFIND:/dav/Anime/")
        val expectedResp1 = sha256Hex("$ha1:${parsed.nonce}:00000001:0a4f113b:auth:$ha2")
        assertTrue(first.contains("""response="$expectedResp1""""), "first=$first")
        assertTrue(first.contains("nc=00000001"), "first=$first")
        assertTrue(first.contains("""opaque="5ccc069c403ebaf9f0171e9517f40e41""""), "first=$first")
        assertTrue(second.contains("nc=00000002"), "second=$second")
        assertFalse(HttpDigestCredentials("alice", "s3cr3t").toString().contains("s3cr3t"))
    }

    @Test
    fun `WebDavClient negotiates Digest 401 on PROPFIND and reuses nonce on subsequent requests with custom headers`() = runBlocking {
        val receivedAuth = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val receivedUa = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val receivedReferer = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val xmlBody = """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/ep01.mkv</D:href><D:propstat><D:prop><D:displayname>ep01.mkv</D:displayname><D:getcontentlength>1024</D:getcontentlength><D:resourcetype/></D:prop></D:propstat></D:response></D:multistatus>"""
        val xmlBytes = xmlBody.toByteArray(Charsets.UTF_8)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)

        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            val port = server.localPort
            val serverThread = thread(isDaemon = true) {
                while (running.get()) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    try {
                        sock.use { s ->
                            val input = BufferedInputStream(s.getInputStream())
                            readLine(input) ?: return@use
                            var auth: String? = null
                            var ua: String? = null
                            var referer: String? = null
                            var contentLen = 0
                            while (true) {
                                val line = readLine(input) ?: break
                                if (line.isEmpty()) break
                                when {
                                    line.startsWith("Authorization:", ignoreCase = true) -> auth = line.substringAfter(':').trim()
                                    line.startsWith("User-Agent:", ignoreCase = true) -> ua = line.substringAfter(':').trim()
                                    line.startsWith("Referer:", ignoreCase = true) -> referer = line.substringAfter(':').trim()
                                    line.startsWith("Content-Length:", ignoreCase = true) -> contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                                }
                            }
                            if (contentLen > 0) {
                                var remaining = contentLen
                                val sink = ByteArray(1024)
                                while (remaining > 0) {
                                    val n = input.read(sink, 0, minOf(sink.size, remaining))
                                    if (n <= 0) break
                                    remaining -= n
                                }
                            }
                            receivedAuth += auth
                            receivedUa += ua
                            receivedReferer += referer
                            val out = s.getOutputStream()
                            if (auth?.startsWith("Digest ") == true) {
                                val head = "HTTP/1.1 207 Multi-Status\r\nContent-Type: application/xml\r\nContent-Length: ${xmlBytes.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray())
                                out.write(xmlBytes)
                                out.flush()
                            } else {
                                val resp = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Digest realm=\"router\", nonce=\"nonce-1234\", qop=\"auth\", algorithm=MD5\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                out.write(resp.toByteArray())
                                out.flush()
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            val ktorClient = HttpClient(OkHttp)
            try {
                val client = WebDavClient(
                    httpClient = ktorClient,
                    baseUrl = "http://127.0.0.1:$port/dav",
                    username = "admin",
                    password = "pw",
                    customHeaders = mapOf("User-Agent" to "CustomBridge/2.0", "Referer" to "https://drive.example.invalid"),
                )
                val firstList = client.listDirectory("/")
                assertEquals(1, firstList.size)
                assertEquals("ep01.mkv", firstList.single().name)
                assertEquals(2, receivedAuth.size)
                // 明文 http:// 首包不再抢发 Basic 明文凭据，收到 401 WWW-Authenticate: Digest 后再发摘要认证
                assertEquals(null, receivedAuth[0])
                assertTrue(receivedAuth[1]!!.startsWith("Digest ") && receivedAuth[1]!!.contains("nc=00000001"))

                // 第二次列目录直接复用 Digest nonce 且 nc=00000002（零 401 RTT）
                val secondList = client.listDirectory("/")
                assertEquals(1, secondList.size)
                assertEquals(3, receivedAuth.size)
                assertTrue(receivedAuth[2]!!.startsWith("Digest ") && receivedAuth[2]!!.contains("nc=00000002"))
                assertTrue(receivedUa.all { it == "CustomBridge/2.0" })
                assertTrue(receivedReferer.all { it == "https://drive.example.invalid" })
            } finally {
                running.set(false)
                ktorClient.close()
                runCatching { server.close() }
                serverThread.join(1_000)
            }
        }
    }

    // ==================== 2. WebDAV Custom Headers Encryption & Cross-Origin Filter ====================

    @Test
    fun `WebDavConnection customHeaders encrypt at rest redact in toString and reject CRLF or protected headers`() = runBlocking {
        val badCrlf = WebDavCustomHeaders.buildFromForm("UA\r\nEvil: 1", "")
        assertNotNull(badCrlf.errorMessage)
        val badProtected = WebDavCustomHeaders.buildFromForm("", "Authorization: Basic 123")
        assertNotNull(badProtected.errorMessage)
        val badLine = WebDavCustomHeaders.buildFromForm("", "NoColonLine")
        assertNotNull(badLine.errorMessage)

        val valid = WebDavCustomHeaders.buildFromForm("CloudBridge/1.0", "Referer: https://pan.example.invalid\nX-Custom-Tag: v1")
        assertNull(valid.errorMessage)
        assertEquals(3, valid.headers.size)

        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            UvuPureDatabase.Schema.create(driver)
            val db = UvuPureDatabase(driver)
            val cipher = PrefixCredentialTestCipher()
            val repo = WebDavConnectionRepository(db, cipher)
            val conn = WebDavConnection(
                id = "wd-hdr",
                name = "Cloud",
                baseUrl = "https://dav.example.invalid/dav",
                username = "u",
                password = "p",
                customHeaders = valid.headers,
            )
            assertFalse(conn.toString().contains("CloudBridge"))
            assertFalse(conn.toString().contains("pan.example.invalid"))

            repo.add(conn)
            val rawStoredHeaders = db.webdavQueries.listAll { _, _, _, _, _, _, _, customHeaders -> customHeaders }
                .executeAsList().single()
            assertTrue(rawStoredHeaders.startsWith(PROTECTED_CREDENTIAL_PREFIX))
            assertFalse(rawStoredHeaders.contains("CloudBridge"))

            val loaded = repo.loadAll().single()
            assertEquals(valid.headers, loaded.customHeaders)

            val form = AddWebDavConnectionState(loaded)
            assertEquals("CloudBridge/1.0", form.customUserAgent)
            assertTrue(form.extraHeadersText.contains("Referer: https://pan.example.invalid"))
            assertEquals(valid.headers, form.requestSubmit()?.connection?.customHeaders)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `isCrossOriginSensitiveHeader strips auth and cookies while keeping User-Agent and Referer`() {
        assertTrue(HttpDigestSession.isCrossOriginSensitiveHeader("Authorization"))
        assertTrue(HttpDigestSession.isCrossOriginSensitiveHeader("Cookie"))
        assertTrue(HttpDigestSession.isCrossOriginSensitiveHeader("X-Emby-Token"))
        assertTrue(HttpDigestSession.isCrossOriginSensitiveHeader("X-API-Key"))
        assertFalse(HttpDigestSession.isCrossOriginSensitiveHeader("User-Agent"))
        assertFalse(HttpDigestSession.isCrossOriginSensitiveHeader("Referer"))
        assertFalse(HttpDigestSession.isCrossOriginSensitiveHeader("Accept"))
    }

    // ==================== 3. WebDAV 302 Signed-Link Expiry Auto-Refresh ====================

    @Test
    fun `HttpRangeByteSource caches 302 CDN URL and auto-refreshes from canonical WebDAV URL when signed link expires with 403`() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val originHits = AtomicInteger(0)
        val cdnHits = AtomicInteger(0)
        val cdnSawAuthHeader = AtomicInteger(0)
        val cdnSawCustomUa = AtomicInteger(0)

        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { cdnServer ->
            ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { originServer ->
                val cdnPort = cdnServer.localPort
                val originPort = originServer.localPort
                val running = java.util.concurrent.atomic.AtomicBoolean(true)

                val cdnThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { cdnServer.accept() }.getOrNull() ?: break
                        try {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                val reqLine = readLine(input) ?: return@use
                                val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                var rangeHeader: String? = null
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Authorization:", ignoreCase = true)) cdnSawAuthHeader.incrementAndGet()
                                    if (line.startsWith("User-Agent:", ignoreCase = true) && line.contains("CloudBridge/9")) {
                                        cdnSawCustomUa.incrementAndGet()
                                    }
                                    if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substringAfter(':').trim()
                                }
                                val hit = cdnHits.incrementAndGet()
                                val out = s.getOutputStream()
                                // 第一次访问带 sig=v1 成功；第二次访问 sig=v1 模拟签名过期返回 403；回源拿到的 sig=v2 成功！
                                if (path.contains("sig=v1") && hit >= 2) {
                                    out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                } else {
                                    val (start, end) = parseRange(rangeHeader, payload.size)
                                    val len = end - start + 1
                                    val header = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${payload.size}\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                                    out.write(header.toByteArray())
                                    out.write(payload, start, len)
                                    out.flush()
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                val originThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { originServer.accept() }.getOrNull() ?: break
                        try {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                }
                                val hit = originHits.incrementAndGet()
                                val sig = if (hit == 1) "v1" else "v2"
                                val loc = "http://127.0.0.1:$cdnPort/cdn/video.mkv?sig=$sig"
                                val resp = "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray())
                                s.getOutputStream().flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                try {
                    val canonicalUrl = "http://127.0.0.1:$originPort/dav/video.mkv"
                    val headers = mapOf(
                        "Authorization" to "Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray()),
                        "User-Agent" to "CloudBridge/9",
                    )
                    val okClient = PlaybackOkHttpFactory.createPlaybackClient(
                        initialUrl = canonicalUrl,
                        redirectPolicy = HttpRedirectPolicy.FOLLOW,
                        baseClient = OkHttpClient(),
                        headers = headers,
                    )
                    HttpRangeByteSource(
                        client = okClient,
                        url = canonicalUrl,
                        headers = headers,
                        retryBackoffMs = longArrayOf(10L, 20L),
                    ).use { src ->
                        val firstChunk = ByteArray(1024)
                        val n1 = src.readAt(0L, firstChunk)
                        assertEquals(1024, n1)
                        assertEquals(payload.copyOfRange(0, 1024).toList(), firstChunk.toList())
                        assertEquals(1, originHits.get())

                        // 第二次跨缓存窗口读：先命中缓存的 sig=v1 -> 403 -> 自动回 canonicalUrl 拿 sig=v2 并无缝返回数据！
                        val secondChunk = ByteArray(1024)
                        val n2 = src.readAt(200_000L, secondChunk)
                        assertEquals(1024, n2)
                        assertEquals(payload.copyOfRange(200_000, 201_024).toList(), secondChunk.toList())
                        assertEquals(2, originHits.get(), "Expired CDN URL should trigger exactly 1 canonical re-fetch")
                        assertEquals(0, cdnSawAuthHeader.get(), "CDN must never receive Authorization header")
                        assertTrue(cdnSawCustomUa.get() >= 2, "CDN should preserve custom User-Agent")
                    }
                } finally {
                    running.set(false)
                    runCatching { originServer.close() }
                    runCatching { cdnServer.close() }
                    originThread.join(1_000)
                    cdnThread.join(1_000)
                }
            }
        }
    }

    @Test
    fun `HttpRangeSharedState reuses 302 CDN URL and totalLength across loopback instances after close without Auth leak`() {
        val payload = ByteArray(256 * 1024) { (it % 239).toByte() }
        val originHits = AtomicInteger(0)
        val cdnHits = AtomicInteger(0)
        val cdnZeroStartHits = AtomicInteger(0)
        val cdnSawAuthHeader = AtomicInteger(0)

        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { originServer ->
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { cdnServer ->
                val originPort = originServer.localPort
                val cdnPort = cdnServer.localPort
                val running = AtomicBoolean(true)

                val cdnThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { cdnServer.accept() }.getOrNull() ?: break
                        try {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                var rangeHeader: String? = null
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Authorization:", ignoreCase = true)) cdnSawAuthHeader.incrementAndGet()
                                    if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substringAfter(':').trim()
                                }
                                cdnHits.incrementAndGet()
                                val (start, end) = parseRange(rangeHeader, payload.size)
                                if (start == 0) cdnZeroStartHits.incrementAndGet()
                                val len = end - start + 1
                                val header = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${payload.size}\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(header.toByteArray())
                                s.getOutputStream().write(payload, start, len)
                                s.getOutputStream().flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
                val originThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { originServer.accept() }.getOrNull() ?: break
                        try {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                }
                                originHits.incrementAndGet()
                                val loc = "http://127.0.0.1:$cdnPort/cdn/movie.mkv?sig=v1"
                                val resp = "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray())
                                s.getOutputStream().flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                try {
                    val canonicalUrl = "http://127.0.0.1:$originPort/dav/movie.mkv"
                    val headers = mapOf("Authorization" to "Basic dTpw")
                    val okClient = PlaybackOkHttpFactory.createPlaybackClient(
                        initialUrl = canonicalUrl,
                        redirectPolicy = HttpRedirectPolicy.FOLLOW,
                        baseClient = OkHttpClient(),
                        headers = headers,
                    )
                    val sharedState = HttpRangeSharedState()

                    // Instance 1 resolves 302 + probes totalLength, then closes (like LoopbackRangeBridge request #1)
                    HttpRangeByteSource(
                        client = okClient,
                        url = canonicalUrl,
                        headers = headers,
                        sharedState = sharedState,
                    ).use { src1 ->
                        assertEquals(payload.size.toLong(), src1.length)
                        val buf1 = ByteArray(1024)
                        assertEquals(1024, src1.readAt(0L, buf1))
                    }
                    assertEquals(1, originHits.get())
                    assertEquals(1, cdnZeroStartHits.get())
                    assertEquals("http://127.0.0.1:$cdnPort/cdn/movie.mkv?sig=v1", sharedState.resolvedRedirectUrl.get())

                    // Instance 2 (MPV seek) reuses both totalLength and CDN redirect: 0 origin hits, 0 extra 0-65535 probe, 0 Auth leak
                    HttpRangeByteSource(
                        client = okClient,
                        url = canonicalUrl,
                        headers = headers,
                        sharedState = sharedState,
                    ).use { src2 ->
                        assertEquals(payload.size.toLong(), src2.length)
                        val buf2 = ByteArray(1024)
                        assertEquals(1024, src2.readAt(200_000L, buf2))
                        assertEquals(payload.copyOfRange(200_000, 201_024).toList(), buf2.toList())
                    }
                    assertEquals(1, originHits.get(), "Second loopback instance must NOT hit origin 302 again")
                    assertEquals(1, cdnZeroStartHits.get(), "Second loopback instance must NOT trigger a second 0-65535 length probe")
                    assertEquals(0, cdnSawAuthHeader.get(), "CDN must never receive Authorization header on reused redirect")
                } finally {
                    running.set(false)
                    runCatching { originServer.close() }
                    runCatching { cdnServer.close() }
                    originThread.join(1_000)
                    cdnThread.join(1_000)
                }
            }
        }
    }

    @Test
    fun `HttpRangeSharedState preserves cached redirect on abort and 429 and defends against stale v1 403 and ABA 206`() {
        val payload = ByteArray(64 * 1024) { (it % 197).toByte() }
        val originHits = AtomicInteger(0)
        val v1Mode = java.util.concurrent.atomic.AtomicReference("HOLD_FOR_ABORT")
        val v1Entered = CountDownLatch(1)
        val v1ReleaseSlow206 = CountDownLatch(1)
        val v1Slow206Entered = CountDownLatch(1)
        val v1ReleaseLate403 = CountDownLatch(1)
        val v1Late403Entered = CountDownLatch(1)

        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { originServer ->
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { cdnServer ->
                val originPort = originServer.localPort
                val cdnPort = cdnServer.localPort
                val running = AtomicBoolean(true)

                val cdnThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { cdnServer.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            try {
                                sock.use { s ->
                                    val input = BufferedInputStream(s.getInputStream())
                                    val reqLine = readLine(input) ?: return@use
                                    val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                    var rangeHeader: String? = null
                                    while (true) {
                                        val line = readLine(input) ?: break
                                        if (line.isEmpty()) break
                                        if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substringAfter(':').trim()
                                    }
                                    val out = s.getOutputStream()
                                    if (path.contains("sig=v1")) {
                                        when (v1Mode.get()) {
                                            "HOLD_FOR_ABORT" -> {
                                                v1Entered.countDown()
                                                Thread.sleep(2_000)
                                            }
                                            "RATE_429_ONCE" -> {
                                                v1Mode.set("OK_206")
                                                out.write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                                out.flush()
                                                return@use
                                            }
                                            "STALE_403" -> {
                                                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                                out.flush()
                                                return@use
                                            }
                                            "LATE_403" -> {
                                                v1Late403Entered.countDown()
                                                v1ReleaseLate403.await(3, TimeUnit.SECONDS)
                                                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                                out.flush()
                                                return@use
                                            }
                                            "SLOW_206" -> {
                                                v1Slow206Entered.countDown()
                                                v1ReleaseSlow206.await(3, TimeUnit.SECONDS)
                                            }
                                        }
                                    }
                                    val (start, end) = parseRange(rangeHeader, payload.size)
                                    val len = end - start + 1
                                    val header = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${payload.size}\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                                    out.write(header.toByteArray())
                                    out.write(payload, start, len)
                                    out.flush()
                                }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
                val originThread = thread(isDaemon = true) {
                    while (running.get()) {
                        val sock = runCatching { originServer.accept() }.getOrNull() ?: break
                        try {
                            sock.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                }
                                originHits.incrementAndGet()
                                val loc = "http://127.0.0.1:$cdnPort/cdn/video.mkv?sig=v2"
                                val resp = "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                s.getOutputStream().write(resp.toByteArray())
                                s.getOutputStream().flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                try {
                    val canonicalUrl = "http://127.0.0.1:$originPort/dav/video.mkv"
                    val v1Url = "http://127.0.0.1:$cdnPort/cdn/video.mkv?sig=v1"
                    val v2Url = "http://127.0.0.1:$cdnPort/cdn/video.mkv?sig=v2"
                    val okClient = PlaybackOkHttpFactory.createPlaybackClient(
                        initialUrl = canonicalUrl,
                        redirectPolicy = HttpRedirectPolicy.FOLLOW,
                        baseClient = OkHttpClient(),
                    )
                    val sharedState = HttpRangeSharedState(payload.size.toLong()).apply {
                        resolvedRedirectUrl.set(v1Url)
                    }

                    // 1. Seek abort() cancels OkHttp call -> IOException must NOT clear shared redirect URL
                    val abortSrc = HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L), sharedState = sharedState)
                    val abortThread = thread { runCatching { abortSrc.readAt(0L, ByteArray(1024)) } }
                    assertTrue(v1Entered.await(3, TimeUnit.SECONDS))
                    abortSrc.abort()
                    abortThread.join(3_000)
                    abortSrc.close()
                    assertEquals(v1Url, sharedState.resolvedRedirectUrl.get(), "Seek abort must NOT evict shared 302 CDN URL")

                    // 2. 429 rate-limit retries same CDN URL without hitting origin 302
                    v1Mode.set("RATE_429_ONCE")
                    HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L, 10L), sharedState = sharedState).use { src ->
                        assertEquals(1024, src.readAt(0L, ByteArray(1024)))
                    }
                    assertEquals(0, originHits.get(), "429 must back off on cached CDN URL rather than re-hitting origin 302")
                    assertEquals(v1Url, sharedState.resolvedRedirectUrl.get())

                    // 3. Slow 206 on v1 returning AFTER another worker refreshed sharedState to v2 must NOT overwrite v2 (ABA guard)
                    v1Mode.set("SLOW_206")
                    val slowSrc = HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L), sharedState = sharedState)
                    val slowThread = thread { slowSrc.readAt(0L, ByteArray(1024)) }
                    assertTrue(v1Slow206Entered.await(3, TimeUnit.SECONDS))
                    sharedState.resolvedRedirectUrl.set(v2Url)
                    v1ReleaseSlow206.countDown()
                    slowThread.join(3_000)
                    slowSrc.close()
                    assertEquals(v2Url, sharedState.resolvedRedirectUrl.get(), "Late 206 on v1 must NOT clobber refreshed v2")

                    // 3b. Late 403 on stale v1 returning AFTER another worker refreshed sharedState to v2 must NOT evict v2 (CAS guard)
                    sharedState.resolvedRedirectUrl.set(v1Url)
                    v1Mode.set("LATE_403")
                    val late403Src = HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L), sharedState = sharedState)
                    val late403Thread = thread { runCatching { late403Src.readAt(0L, ByteArray(1024)) } }
                    assertTrue(v1Late403Entered.await(3, TimeUnit.SECONDS))
                    sharedState.resolvedRedirectUrl.set(v2Url)
                    v1ReleaseLate403.countDown()
                    late403Thread.join(3_000)
                    late403Src.close()
                    assertEquals(v2Url, sharedState.resolvedRedirectUrl.get(), "Late 403 on v1 must NOT evict refreshed v2 via CAS")
                    assertEquals(0, originHits.get(), "Retry after non-evicted v2 should hit v2 directly, not origin")

                    // 4. Current v1 hitting 403 evicts v1 via CAS, re-fetches origin -> v2, and next instance reuses v2
                    sharedState.resolvedRedirectUrl.set(v1Url)
                    v1Mode.set("STALE_403")
                    HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L), sharedState = sharedState).use { src ->
                        assertEquals(1024, src.readAt(0L, ByteArray(1024)))
                    }
                    assertEquals(1, originHits.get())
                    assertEquals(v2Url, sharedState.resolvedRedirectUrl.get())
                    HttpRangeByteSource(okClient, canonicalUrl, retryBackoffMs = longArrayOf(5L), sharedState = sharedState).use { src ->
                        assertEquals(1024, src.readAt(4096L, ByteArray(1024)))
                    }
                    assertEquals(1, originHits.get(), "Next instance must immediately reuse refreshed v2")
                } finally {
                    running.set(false)
                    runCatching { originServer.close() }
                    runCatching { cdnServer.close() }
                    originThread.join(1_000)
                    cdnThread.join(1_000)
                }
            }
        }
    }

    @Test
    fun `UvuLoadErrorHandlingPolicy fails fast on same-origin 401 and retries redirected 403 and transient SMB errors`() {
        val ioErr = IOException("HTTP error")

        val sameOriginPolicy = UvuLoadErrorHandlingPolicy(MediaSourceKind.WEBDAV) { false }
        assertEquals(C.TIME_UNSET, sameOriginPolicy.resolveRetryDelayMs(ioErr, errorCount = 1, httpResponseCode = 401))
        assertEquals(C.TIME_UNSET, sameOriginPolicy.resolveRetryDelayMs(ioErr, errorCount = 1, httpResponseCode = 404))

        val redirectedPolicy = UvuLoadErrorHandlingPolicy(MediaSourceKind.WEBDAV) { true }
        assertEquals(300L, redirectedPolicy.resolveRetryDelayMs(ioErr, errorCount = 1, httpResponseCode = 403))
        assertEquals(1_000L, redirectedPolicy.resolveRetryDelayMs(ioErr, errorCount = 2, httpResponseCode = 410))
        assertEquals(C.TIME_UNSET, redirectedPolicy.resolveRetryDelayMs(ioErr, errorCount = 3, httpResponseCode = 403))

        val smbPolicy = UvuLoadErrorHandlingPolicy(MediaSourceKind.SMB) { true }
        assertEquals(
            C.TIME_UNSET,
            smbPolicy.resolveRetryDelayMs(IOException("STATUS_OBJECT_NAME_NOT_FOUND"), errorCount = 1),
        )
        assertTrue(
            smbPolicy.resolveRetryDelayMs(IOException("Connection reset by peer"), errorCount = 1) > 0L,
        )

        val localPolicy = UvuLoadErrorHandlingPolicy(MediaSourceKind.LOCAL) { false }
        assertEquals(
            C.TIME_UNSET,
            localPolicy.resolveRetryDelayMs(
                ContentDataSource.ContentDataSourceException(
                    java.io.FileNotFoundException("Missing SAF file"),
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                ),
                errorCount = 1,
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            localPolicy.resolveRetryDelayMs(
                Loader.UnexpectedLoaderException(
                    IllegalArgumentException(
                        "Failed to determine if primary:Movies/04_truehd_sub_qa.mkv is child of primary:Movies: " +
                            "java.io.FileNotFoundException: Missing file",
                    ),
                ),
                errorCount = 1,
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            localPolicy.resolveRetryDelayMs(
                IOException(SecurityException("Permission denied")),
                errorCount = 1,
            ),
        )
    }

    // ==================== 4. SMB Guest/Anonymous, Backoff & NSD ====================

    @Test
    fun `SMB allows blank username for guest and anonymous fallback and preserves guest editability`() = runBlocking {
        val guestConn = SmbConnection(
            id = "guest-1",
            name = "OpenWrt",
            host = "192.0.2.10",
            share = "Public",
            username = "",
            password = "",
        )
        val store = object : SmbConnectionStore {
            var items = mutableListOf<SmbConnection>()
            override suspend fun loadAll(): List<SmbConnection> = items.toList()
            override suspend fun replaceAll(connections: List<SmbConnection>) { items = connections.toMutableList() }
        }
        val repo = SmbConnectionRepository(store, PrefixCredentialTestCipher())
        repo.add(guestConn)
        assertEquals(guestConn, repo.loadAll().single())

        val authContexts = AndroidSmbClient.buildAuthContexts(guestConn)
        assertEquals(2, authContexts.size)
        assertTrue(AndroidSmbClient.shouldFallbackToAnonymousAuth(IOException("STATUS_LOGON_FAILURE")))
        assertFalse(AndroidSmbClient.shouldFallbackToAnonymousAuth(IOException("STATUS_BAD_NETWORK_NAME")))
        assertTrue(smbPasswordReady(guestConn, enteredPassword = "", useEmptyPassword = false))
    }

    @Test
    fun `SmbPlaybackSession uses 6-8s bounded exponential backoff and wakes immediately on abort`() {
        val totalBackoff = SmbPlaybackSession.RECONNECT_BACKOFF_MS.sum()
        assertTrue(totalBackoff in 6_000L..8_000L, "Expected 6-8s total backoff, got ${totalBackoff}ms")

        val conn = SmbConnection(id = "s1", name = "NAS", host = "192.0.2.1", share = "media", username = "u", password = "p")
        val failedOnce = CountDownLatch(1)
        val session = SmbPlaybackSession(
            connection = conn,
            clientFactory = {
                failedOnce.countDown()
                throw IOException("Simulated Wi-Fi roam timeout")
            },
            reconnectBackoffMs = longArrayOf(5_000L),
        )
        val byteSource = session.openByteSource("ep01.mkv")
        val readerDone = CountDownLatch(1)
        val readerThread = thread(isDaemon = true) {
            runCatching { byteSource.readAt(0L, ByteArray(16)) }
            readerDone.countDown()
        }
        assertTrue(failedOnce.await(2, TimeUnit.SECONDS))
        Thread.sleep(60)
        val startNs = System.nanoTime()
        byteSource.abort()
        assertTrue(readerDone.await(1, TimeUnit.SECONDS), "abort() did not interrupt backoff wait")
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(elapsedMs < 1_000L, "abort wakeup took ${elapsedMs}ms instead of milliseconds")
        session.close()
        readerThread.join(1_000)
    }

    @Test
    fun `selectPreferredSmbHostAddress prefers non-link-local IPv4 over loopback and IPv6`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("fe80::1")
        val lanV4 = InetAddress.getByName("192.0.2.55")
        assertEquals("192.0.2.55", selectPreferredSmbHostAddress(listOf(loopback, ipv6, lanV4)))
    }

    // ==================== 5. TV USB OTG Storage Label Formatting ====================

    @Test
    fun `formatStorageVolumeLabel formats primary USB and external volumes cleanly`() {
        assertEquals(
            "Internal storage (/storage/emulated/0)",
            formatStorageVolumeLabel("Internal shared storage", isPrimary = true, isRemovable = false, path = "/storage/emulated/0"),
        )
        assertEquals(
            "USB drive · SanDisk 4TB (/storage/ABCD-1234)",
            formatStorageVolumeLabel("SanDisk 4TB", isPrimary = false, isRemovable = true, path = "/storage/ABCD-1234"),
        )
        assertEquals(
            "USB drive · ABCD-1234 (/storage/ABCD-1234)",
            formatStorageVolumeLabel(null, isPrimary = false, isRemovable = true, path = "/storage/ABCD-1234"),
        )
    }

    // ==================== Helpers ====================

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(ch.toChar())
        }
    }

    private fun parseRange(header: String?, total: Int): Pair<Int, Int> {
        val spec = header?.substringAfter("bytes=", "")?.trim().orEmpty()
        val parts = spec.split('-')
        val start = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, total - 1) ?: 0
        val end = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(start, total - 1) ?: (total - 1)
        return start to end
    }

    private class PrefixCredentialTestCipher : CredentialCipher {
        override fun protect(purpose: String, plaintext: String): String {
            val payload = Base64.getEncoder().encodeToString("$purpose|$plaintext".toByteArray(Charsets.UTF_8))
            return PROTECTED_CREDENTIAL_PREFIX + payload
        }

        override fun unprotect(purpose: String, protectedValue: String): String {
            if (!isProtected(protectedValue)) throw CredentialProtectionException("not protected")
            val raw = String(Base64.getDecoder().decode(protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)), Charsets.UTF_8)
            val sep = raw.indexOf('|')
            if (sep < 0 || raw.substring(0, sep) != purpose) throw CredentialProtectionException("purpose mismatch")
            return raw.substring(sep + 1)
        }
    }
}
