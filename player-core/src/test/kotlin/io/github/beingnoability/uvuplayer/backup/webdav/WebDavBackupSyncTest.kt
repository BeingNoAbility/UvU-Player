package io.github.beingnoability.uvuplayer.backup.webdav

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.beingnoability.uvuplayer.backup.UvuBackupCodec
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.bridge.LanInterfaceCandidate
import io.github.beingnoability.uvuplayer.bridge.TvBridgeCallbacks
import io.github.beingnoability.uvuplayer.bridge.TvBridgeStatus
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeServer
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeSyncEndpoints
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryImpl
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.ui.settings.hasUnsavedSyncConfigChanges
import io.github.beingnoability.uvuplayer.ui.settings.toDraftState
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebDavBackupSyncTest {

    private class InMemoryStorage : Storage {
        val map = LinkedHashMap<String, Any>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
        override suspend fun readSnapshot(): StorageSnapshot = StorageSnapshot(map)
    }

    private class RecordingCipher(private val failDecrypt: Boolean = false) : CredentialCipher {
        val protectedPurposes = CopyOnWriteArrayList<String>()
        override fun protect(purpose: String, plaintext: String): String {
            protectedPurposes += purpose
            return PROTECTED_CREDENTIAL_PREFIX + Base64.getEncoder().encodeToString("$purpose|$plaintext".toByteArray())
        }

        override fun unprotect(purpose: String, protectedValue: String): String {
            if (failDecrypt) throw CredentialProtectionException("Simulated keystore failure")
            val raw = String(Base64.getDecoder().decode(protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)))
            require(raw.startsWith("$purpose|")) { "AAD mismatch" }
            return raw.removePrefix("$purpose|")
        }
    }

    private fun openInMemoryDb(): UvuPureDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        return UvuPureDatabase(driver)
    }

    private fun newNoRedirectHttpClient(): HttpClient = HttpClient(OkHttp) {
        followRedirects = false
        engine {
            config {
                followRedirects(false)
                followSslRedirects(false)
            }
        }
    }

    private suspend fun <T> withServer(
        handler: (HttpExchange) -> Unit,
        block: suspend (baseUrl: String, httpClient: HttpClient) -> T,
    ): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", handler)
        server.start()
        val httpClient = newNoRedirectHttpClient()
        return try {
            block("http://127.0.0.1:${server.address.port}", httpClient)
        } finally {
            httpClient.close()
            server.stop(0)
        }
    }

    private fun HttpExchange.respondEmpty(status: Int, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        sendResponseHeaders(status, -1)
        close()
    }

    private fun HttpExchange.respondBytes(
        status: Int,
        bytes: ByteArray,
        contentType: String = "application/octet-stream",
        headers: Map<String, String> = emptyMap(),
    ) {
        responseHeaders.add("Content-Type", contentType)
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    @Test
    fun `PUT fails fast on 301 302 307 308 redirects without replaying request or leaking credentials`() = runBlocking {
        val redirectCodes = listOf(301, 302, 307, 308)
        for (code in redirectCodes) {
            val targetHits = AtomicInteger(0)
            val evilServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            evilServer.createContext("/") { ex ->
                targetHits.incrementAndGet()
                ex.respondEmpty(200)
            }
            evilServer.start()
            try {
                val evilTargetUrl = "http://127.0.0.1:${evilServer.address.port}/stolen.uvubak"
                withServer({ ex ->
                    when (ex.requestMethod) {
                        "HEAD" -> ex.respondEmpty(404)
                        "PROPFIND" -> ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
                        "PUT" -> {
                            ex.requestBody.use { it.readBytes() }
                            ex.respondEmpty(code, mapOf("Location" to evilTargetUrl))
                        }
                        else -> ex.respondEmpty(500)
                    }
                }) { baseUrl, httpClient ->
                    val client = WebDavBackupSyncClient(
                        config = WebDavSyncConfig(
                            baseUrl = baseUrl,
                            username = "alice",
                            password = "top-secret-password",
                        ),
                        allowCleartext = true,
                        httpClientFactory = { _, _ -> httpClient },
                    )
                    val result = client.pushSnapshot(
                        archiveBytes = "UVUBAK1-payload".toByteArray(),
                        expectedEtag = null,
                        allowOverwrite = true,
                    )
                    val err = assertIs<SyncPushResult.Error>(result, "Expected PUT redirect $code to fail fast")
                    assertEquals(SyncErrorKind.REDIRECT_REJECTED, err.kind)
                    assertEquals(code, err.httpStatus)
                    assertEquals(0, targetHits.get(), "PUT must NEVER follow redirect $code or leak credentials")
                }
            } finally {
                evilServer.stop(0)
            }
        }
    }

    @Test
    fun `MKCOL fails fast on 301 302 307 308 redirects without following or attempting PUT`() = runBlocking {
        val redirectCodes = listOf(301, 302, 307, 308)
        for (code in redirectCodes) {
            val evilHits = AtomicInteger(0)
            val putHits = AtomicInteger(0)
            val evilServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            evilServer.createContext("/") { ex ->
                evilHits.incrementAndGet()
                ex.respondEmpty(201)
            }
            evilServer.start()
            try {
                val evilTargetUrl = "http://127.0.0.1:${evilServer.address.port}/mkcol-target/"
                withServer({ ex ->
                    when (ex.requestMethod) {
                        "HEAD" -> ex.respondEmpty(404)
                        "PROPFIND" -> ex.respondEmpty(404)
                        "MKCOL" -> ex.respondEmpty(code, mapOf("Location" to evilTargetUrl))
                        "PUT" -> {
                            putHits.incrementAndGet()
                            ex.respondEmpty(201)
                        }
                        else -> ex.respondEmpty(500)
                    }
                }) { baseUrl, httpClient ->
                    val client = WebDavBackupSyncClient(
                        config = WebDavSyncConfig(baseUrl = baseUrl, username = "bob", password = "pw"),
                        allowCleartext = true,
                        httpClientFactory = { _, _ -> httpClient },
                    )
                    val result = client.pushSnapshot("payload".toByteArray(), expectedEtag = null, allowOverwrite = true)
                    val err = assertIs<SyncPushResult.Error>(result, "Expected MKCOL redirect $code to fail fast")
                    assertEquals(SyncErrorKind.REDIRECT_REJECTED, err.kind)
                    assertEquals(code, err.httpStatus)
                    assertEquals(0, evilHits.get(), "MKCOL must NEVER follow redirect $code")
                    assertEquals(0, putHits.get(), "PUT must not execute after MKCOL redirect rejection")
                }
            } finally {
                evilServer.stop(0)
            }
        }
    }

    @Test
    fun `validateAndNormalizeSyncTarget rejects path traversal, depth overflow, non-uvubak filenames, userinfo, and unconfirmed http`() {
        val valid = validateAndNormalizeSyncTarget(
            baseUrl = "https://dav.example.test:5006/dav/",
            remoteDirectory = "//Backups/UvU/TV/Room1/",
            remoteFileName = "living_room-01.uvubak",
            allowCleartext = false,
        )
        assertTrue(valid.isValid)
        assertEquals("https://dav.example.test:5006/dav", valid.normalizedBaseUrl)
        assertEquals("/Backups/UvU/TV/Room1", valid.normalizedDirectory)
        assertEquals("living_room-01.uvubak", valid.normalizedFileName)
        assertEquals(4, valid.directorySegments.size)

        // Forbidden directories: traversal, encoded traversal, backslash, query, fragment, control chars, depth > 4
        val badDirs = listOf(
            "/../etc",
            "/UvU/../evil",
            "/.",
            "/UvU/.",
            "/%2e%2e/secret",
            "/%2E%2E/secret",
            "/a%2fb",
            "/a%5cb",
            "/a\\b",
            "/a?x=1",
            "/a#frag",
            "/a\r\nb",
            "/d1/d2/d3/d4/d5",
        )
        for (dir in badDirs) {
            val res = validateAndNormalizeSyncTarget("https://dav.example.test/dav", dir, "uvu-sync.uvubak")
            assertFalse(res.isValid, "Expected invalid directory to be rejected: $dir")
            assertFailsWith<IllegalArgumentException>("Client must reject invalid directory: $dir") {
                WebDavBackupSyncClient(WebDavSyncConfig(baseUrl = "https://dav.example.test/dav", remoteDirectory = dir))
            }
        }

        // Forbidden filenames: non-.uvubak, dot-only, traversal, slash, spaces
        val badFiles = listOf(
            "",
            "backup.zip",
            "uvu-sync.uvubak.txt",
            ".uvubak",
            ".hidden.uvubak",
            "../evil.uvubak",
            "sub/file.uvubak",
            "a..b.uvubak",
            "my backup.uvubak",
            "sync?a=1.uvubak",
        )
        for (file in badFiles) {
            val res = validateAndNormalizeSyncTarget("https://dav.example.test/dav", "/UvU-Player", file)
            assertFalse(res.isValid, "Expected invalid filename to be rejected: $file")
            assertEquals(SyncTargetValidationError.INVALID_FILE_NAME, res.errorCode)
            assertFailsWith<IllegalArgumentException>("Client must reject invalid filename: $file") {
                WebDavBackupSyncClient(WebDavSyncConfig(baseUrl = "https://dav.example.test/dav", remoteFileName = file))
            }
        }

        // URL scheme, userinfo, query/fragment, cleartext confirmation
        assertEquals(
            SyncTargetValidationError.USERINFO_FORBIDDEN,
            validateAndNormalizeSyncTarget("https://user:pass@dav.example.test/dav").errorCode,
        )
        assertEquals(
            SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN,
            validateAndNormalizeSyncTarget("https://dav.example.test/dav?sig=1").errorCode,
        )
        assertEquals(
            SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN,
            validateAndNormalizeSyncTarget("https://dav.example.test/dav#frag").errorCode,
        )
        assertEquals(
            SyncTargetValidationError.INVALID_SCHEME,
            validateAndNormalizeSyncTarget("ftp://dav.example.test/dav").errorCode,
        )

        val httpUnconfirmed = validateAndNormalizeSyncTarget("http://192.168.1.10:5005/dav", allowCleartext = false)
        assertFalse(httpUnconfirmed.isValid)
        assertTrue(httpUnconfirmed.requiresCleartextConfirmation)
        assertEquals(SyncTargetValidationError.CLEARTEXT_CONFIRMATION_REQUIRED, httpUnconfirmed.errorCode)

        val httpConfirmed = validateAndNormalizeSyncTarget("http://192.168.1.10:5005/dav", allowCleartext = true)
        assertTrue(httpConfirmed.isValid)
        assertTrue(httpConfirmed.requiresCleartextConfirmation)
    }

    @Test
    fun `testTarget uses PROPFIND Depth 0 only and MKCOL treats 201 and 405 as success`() = runBlocking {
        val methods = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        withServer({ ex ->
            methods += ex.requestMethod to ex.requestURI.path
            when {
                ex.requestMethod == "PROPFIND" && ex.requestURI.path == "/Level1/Level2/" -> ex.respondEmpty(404)
                ex.requestMethod == "PROPFIND" && ex.requestURI.path == "/" ->
                    ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
                ex.requestMethod == "HEAD" -> ex.respondEmpty(404)
                ex.requestMethod == "MKCOL" && ex.requestURI.path == "/Level1/" -> ex.respondEmpty(405)
                ex.requestMethod == "MKCOL" && ex.requestURI.path == "/Level1/Level2/" -> ex.respondEmpty(201)
                ex.requestMethod == "PUT" && ex.requestURI.path == "/Level1/Level2/uvu-sync.uvubak" -> {
                    ex.requestBody.use { it.readBytes() }
                    ex.respondEmpty(201, mapOf("ETag" to "\"etag-created\""))
                }
                else -> ex.respondEmpty(500)
            }
        }) { baseUrl, httpClient ->
            val client = WebDavBackupSyncClient(
                config = WebDavSyncConfig(
                    baseUrl = baseUrl,
                    remoteDirectory = "/Level1/Level2",
                    remoteFileName = "uvu-sync.uvubak",
                ),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )

            // testTarget must ONLY issue PROPFIND and NEVER call MKCOL or PUT
            val testRes = client.testTarget()
            val reachable = assertIs<SyncConnectionTestResult.Reachable>(testRes)
            assertFalse(reachable.directoryExists)
            assertTrue(methods.all { it.first == "PROPFIND" }, "testTarget must only send PROPFIND, got $methods")

            // pushSnapshot creates segments with MKCOL (405 + 201 both accepted) then PUT
            val pushRes = client.pushSnapshot("archive-bytes".toByteArray(), expectedEtag = null, allowOverwrite = false)
            val ok = assertIs<SyncPushResult.Success>(pushRes)
            assertEquals("\"etag-created\"", ok.remoteEtag)
            assertTrue(methods.contains("MKCOL" to "/Level1/"))
            assertTrue(methods.contains("MKCOL" to "/Level1/Level2/"))
            assertTrue(methods.contains("PUT" to "/Level1/Level2/uvu-sync.uvubak"))
        }
    }

    @Test
    fun `8 MiB size limit is enforced on both push and pull`() = runBlocking {
        val serverHits = AtomicInteger(0)
        withServer({ ex ->
            serverHits.incrementAndGet()
            when (ex.requestURI.path) {
                "/UvU-Player/cl-big.uvubak" -> {
                    ex.responseHeaders.add("Content-Length", (MAX_SYNC_ARCHIVE_BYTES + 1).toString())
                    ex.sendResponseHeaders(200, (MAX_SYNC_ARCHIVE_BYTES + 1).toLong())
                    ex.close()
                }
                "/UvU-Player/chunked-big.uvubak" -> {
                    ex.sendResponseHeaders(200, 0) // chunked transfer encoding (unknown Content-Length)
                    val chunk = ByteArray(64 * 1024) { 0x41 }
                    ex.responseBody.use { out ->
                        var written = 0
                        while (written <= MAX_SYNC_ARCHIVE_BYTES) {
                            runCatching { out.write(chunk) }.onFailure { return@use }
                            written += chunk.size
                        }
                    }
                }
                else -> ex.respondEmpty(404)
            }
        }) { baseUrl, httpClient ->
            // 1. Push > 8 MiB fails before issuing ANY network request
            val pushClient = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )
            val oversized = ByteArray(MAX_SYNC_ARCHIVE_BYTES + 1) { 1 }
            val pushRes = pushClient.pushSnapshot(oversized, expectedEtag = null, allowOverwrite = true)
            val pushErr = assertIs<SyncPushResult.Error>(pushRes)
            assertEquals(SyncErrorKind.SIZE_LIMIT_EXCEEDED, pushErr.kind)
            assertEquals(0, serverHits.get(), "Oversized push must fail locally before touching server")

            // 2. Pull with Content-Length > 8 MiB rejected
            val clClient = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl, remoteFileName = "cl-big.uvubak"),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )
            val clErr = assertFailsWith<WebDavSyncException> { clClient.pullSnapshot() }
            assertEquals(SyncErrorKind.SIZE_LIMIT_EXCEEDED, clErr.kind)

            // 3. Pull with chunked body > 8 MiB rejected while streaming
            val chunkClient = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl, remoteFileName = "chunked-big.uvubak"),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )
            val chunkErr = assertFailsWith<WebDavSyncException> { chunkClient.pullSnapshot() }
            assertEquals(SyncErrorKind.SIZE_LIMIT_EXCEEDED, chunkErr.kind)
        }
    }

    @Test
    fun `ETag mismatch triggers Conflict unless allowOverwrite is true and HEAD 405 falls back to PROPFIND`() = runBlocking {
        val putCount = AtomicInteger(0)
        val storedBytes = AtomicReference("old-data".toByteArray())
        val storedEtag = AtomicReference("\"v2\"")
        var rejectHeadWith405 = false

        withServer({ ex ->
            when (ex.requestMethod) {
                "HEAD" -> {
                    if (rejectHeadWith405) {
                        ex.respondEmpty(405)
                    } else {
                        ex.respondEmpty(
                            200,
                            mapOf(
                                "ETag" to storedEtag.get(),
                                "Content-Length" to storedBytes.get().size.toString(),
                            ),
                        )
                    }
                }
                "PROPFIND" -> {
                    if (ex.requestURI.path.endsWith(".uvubak")) {
                        val xml = """
                            <D:multistatus xmlns:D="DAV:">
                              <D:response><D:propstat><D:prop>
                                <D:getetag>${storedEtag.get()}</D:getetag>
                                <D:getcontentlength>${storedBytes.get().size}</D:getcontentlength>
                              </D:prop></D:propstat></D:response>
                            </D:multistatus>
                        """.trimIndent()
                        ex.respondBytes(207, xml.toByteArray(), "application/xml")
                    } else {
                        ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
                    }
                }
                "PUT" -> {
                    putCount.incrementAndGet()
                    storedBytes.set(ex.requestBody.use { it.readBytes() })
                    storedEtag.set("\"v3\"")
                    ex.respondEmpty(200, mapOf("ETag" to "\"v3\""))
                }
                else -> ex.respondEmpty(500)
            }
        }) { baseUrl, httpClient ->
            val client = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )

            // HEAD 405 falls back to PROPFIND Depth:0
            rejectHeadWith405 = true
            val fallbackMeta = client.probeRemoteSnapshot()
            assertNotNull(fallbackMeta)
            assertEquals("\"v2\"", fallbackMeta.etag)
            assertEquals(8L, fallbackMeta.contentLength)
            rejectHeadWith405 = false

            // Missing baseline ETag when remote exists -> Conflict
            val noBaseline = client.pushSnapshot("new".toByteArray(), expectedEtag = null, allowOverwrite = false)
            assertIs<SyncPushResult.Conflict>(noBaseline)
            assertEquals(0, putCount.get())

            // Stale ETag -> Conflict
            val stale = client.pushSnapshot("new".toByteArray(), expectedEtag = "\"v1\"", allowOverwrite = false)
            val conflict = assertIs<SyncPushResult.Conflict>(stale)
            assertEquals("\"v2\"", conflict.remote.etag)
            assertEquals(0, putCount.get())

            // Matching ETag -> Success
            val matched = client.pushSnapshot("new-v3".toByteArray(), expectedEtag = "\"v2\"", allowOverwrite = false)
            val ok1 = assertIs<SyncPushResult.Success>(matched)
            assertEquals("\"v3\"", ok1.remoteEtag)
            assertEquals(1, putCount.get())

            // Explicit allowOverwrite ignores stale ETag -> Success
            val forced = client.pushSnapshot("forced".toByteArray(), expectedEtag = "\"v1\"", allowOverwrite = true)
            assertIs<SyncPushResult.Success>(forced)
            assertEquals(2, putCount.get())
        }
    }

    @Test
    fun `pullSnapshot strips Authorization on cross-origin redirect and blocks HTTPS-to-HTTP downgrade`() = runBlocking {
        val cdnAuthHeader = AtomicReference<String?>(null)
        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdnServer.createContext("/") { ex ->
            cdnAuthHeader.set(ex.requestHeaders.getFirst("Authorization"))
            ex.respondBytes(200, "remote-encrypted-bytes".toByteArray(), headers = mapOf("ETag" to "\"cdn-1\""))
        }
        cdnServer.start()
        try {
            val cdnUrl = "http://127.0.0.1:${cdnServer.address.port}/snapshot.uvubak"
            withServer({ ex ->
                if (ex.requestHeaders.getFirst("Authorization").isNullOrBlank()) {
                    ex.respondEmpty(401, mapOf("WWW-Authenticate" to "Basic realm=\"uvu\""))
                } else {
                    ex.respondEmpty(302, mapOf("Location" to cdnUrl))
                }
            }) { baseUrl, httpClient ->
                val client = WebDavBackupSyncClient(
                    config = WebDavSyncConfig(baseUrl = baseUrl, username = "alice", password = "secret"),
                    allowCleartext = true,
                    httpClientFactory = { _, _ -> httpClient },
                )
                val pulled = client.pullSnapshot()
                assertContentEquals("remote-encrypted-bytes".toByteArray(), pulled.archiveBytes)
                assertNull(cdnAuthHeader.get(), "Cross-origin redirect MUST strip Authorization header")
            }
        } finally {
            cdnServer.stop(0)
        }

        val downgradeErr = assertFailsWith<WebDavSyncException> {
            resolveSyncRedirectUrl("https://dav.example.test/UvU-Player/uvu-sync.uvubak", "http://dav.example.test/down.uvubak")
        }
        assertEquals(SyncErrorKind.REDIRECT_DOWNGRADE, downgradeErr.kind)
    }

    @Test
    fun `Digest 401 retry is bounded to at most 1 retry on same origin`() = runBlocking {
        val hits = AtomicInteger(0)
        withServer({ ex ->
            val attempt = hits.incrementAndGet()
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            if (attempt == 1 || !auth.startsWith("Digest ")) {
                ex.respondEmpty(
                    401,
                    mapOf("WWW-Authenticate" to "Digest realm=\"uvu\", nonce=\"n01\", qop=\"auth\", algorithm=SHA-256"),
                )
            } else {
                ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
            }
        }) { baseUrl, httpClient ->
            val client = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl, username = "u", password = "p"),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )
            val res = client.testTarget()
            assertIs<SyncConnectionTestResult.Reachable>(res)
            assertEquals(2, hits.get())
        }

        // Persistent 401 must stop after 1 retry (total 2 requests)
        val always401Hits = AtomicInteger(0)
        withServer({ ex ->
            always401Hits.incrementAndGet()
            ex.respondEmpty(
                401,
                mapOf("WWW-Authenticate" to "Digest realm=\"uvu\", nonce=\"n02\", qop=\"auth\", algorithm=SHA-256"),
            )
        }) { baseUrl, httpClient ->
            val client = WebDavBackupSyncClient(
                config = WebDavSyncConfig(baseUrl = baseUrl, username = "u", password = "wrong"),
                allowCleartext = true,
                httpClientFactory = { _, _ -> httpClient },
            )
            val res = client.testTarget()
            assertIs<SyncConnectionTestResult.AuthFailed>(res)
            assertEquals(2, always401Hits.get(), "401 retry must be strictly bounded to <= 1 retry")
        }
    }

    @Test
    fun `detectReadOnlySourceOverlap catches overlapping same-origin paths and ignores distinct origins or sibling paths`() {
        val mediaUrls = listOf(
            "https://nas.example.test:5006/dav/Media",
            "https://media-root.example.test/dav",
            "http://[fd00::10]:5005/share",
        )

        // Sync inside media root -> overlap
        assertTrue(detectReadOnlySourceOverlap("https://media-root.example.test/dav", "/UvU-Player", mediaUrls))
        // Exact same path -> overlap
        assertTrue(detectReadOnlySourceOverlap("https://nas.example.test:5006/dav", "/Media", mediaUrls))
        // Media root inside sync dir -> overlap
        assertTrue(detectReadOnlySourceOverlap("https://nas.example.test:5006/dav", "/", mediaUrls))
        // IPv6 bracketed same origin overlap -> overlap
        assertTrue(detectReadOnlySourceOverlap("http://[fd00:0::10]:5005/share", "/UvU-Player", mediaUrls))

        // Disjoint sibling directory -> NO overlap
        assertFalse(detectReadOnlySourceOverlap("https://nas.example.test:5006/dav", "/UvU-Player", mediaUrls))
        // Different port -> NO overlap
        assertFalse(detectReadOnlySourceOverlap("https://nas.example.test:5007/dav", "/Media", mediaUrls))
        // Different scheme -> NO overlap
        assertFalse(detectReadOnlySourceOverlap("http://media-root.example.test/dav", "/UvU-Player", mediaUrls))
        // Different host -> NO overlap
        assertFalse(detectReadOnlySourceOverlap("https://backup.other.test/dav", "/UvU-Player", mediaUrls))
    }

    @Test
    fun `WebDavSyncConfigRepository round-trips with independent Keystore AAD and is NEVER exported into uvubak`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sharedStorage = InMemoryStorage()
            val cipher = RecordingCipher()
            val syncRepo = WebDavSyncConfigRepository(sharedStorage, cipher, onOriginChanged = {})

            val input = WebDavSyncConfig(
                baseUrl = "https://sync-only.example.test/dav/",
                remoteDirectory = "/UvU-Backups/",
                remoteFileName = "my-sync.uvubak",
                username = "sync-user",
                password = "sync-only-secret-password",
                rememberBackupPassphrase = true,
                savedBackupPassphrase = "sync-saved-passphrase-123",
                allowInsecureTls = true,
                includeSecrets = true,
            )
            syncRepo.save(input, allowCleartext = false)

            // Verify independent Keystore AADs and no plaintext in Storage
            assertTrue(AAD_WEBDAV_SYNC_PASSWORD in cipher.protectedPurposes)
            assertTrue(AAD_WEBDAV_SYNC_PASSPHRASE in cipher.protectedPurposes)
            val allStoredStrings = sharedStorage.map.values.filterIsInstance<String>()
            assertTrue(allStoredStrings.none { "sync-only-secret-password" in it })
            assertTrue(allStoredStrings.none { "sync-saved-passphrase-123" in it })
            assertTrue(sharedStorage.map.keys.all { it.startsWith(WebDavSyncConfigRepository.KEY_PREFIX) })

            val loaded = syncRepo.load()
            assertEquals("https://sync-only.example.test/dav", loaded.baseUrl)
            assertEquals("/UvU-Backups", loaded.remoteDirectory)
            assertEquals("my-sync.uvubak", loaded.remoteFileName)
            assertEquals("sync-only-secret-password", loaded.password)
            assertEquals("sync-saved-passphrase-123", loaded.savedBackupPassphrase)
            assertFalse(loaded.credentialUnavailable)

            // Corrupted Keystore degrades safely without crashing
            val brokenRepo = WebDavSyncConfigRepository(sharedStorage, RecordingCipher(failDecrypt = true), onOriginChanged = {})
            val degraded = brokenRepo.load()
            assertTrue(degraded.credentialUnavailable)
            assertEquals("", degraded.password)
            assertEquals("", degraded.savedBackupPassphrase)

            // Export .uvubak from UvuBackupManager sharing the EXACT SAME Storage -> ZERO sync config leakage!
            val db = openInMemoryDb()
            val settingsRepo = SettingsRepositoryImpl(sharedStorage, scope)
            val manager = UvuBackupManager(
                settingsRepository = settingsRepo,
                webDavRepository = WebDavConnectionRepository(db, cipher),
                smbRepository = SmbConnectionRepository(db, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db)),
                progressWriter = null,
            )
            val archiveBytes = manager.exportArchive("backup-pass-1234", includeSecrets = true)
            val decryptedPayload = UvuBackupCodec.decrypt(archiveBytes, "backup-pass-1234".toCharArray())
            val payloadText = decryptedPayload.toString()
            assertFalse(payloadText.contains("sync-only.example.test"))
            assertFalse(payloadText.contains("sync-user"))
            assertFalse(payloadText.contains("sync-only-secret-password"))
            assertFalse(payloadText.contains("sync-saved-passphrase-123"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `Coordinator two-step push preview pull works and enforces incognito history skip`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val remoteBlob = AtomicReference<ByteArray?>(null)
        val remoteEtag = AtomicReference("")
        try {
            withServer({ ex ->
                when (ex.requestMethod) {
                    "HEAD" -> {
                        val b = remoteBlob.get()
                        if (b == null) {
                            ex.respondEmpty(404)
                        } else {
                            ex.respondEmpty(200, mapOf("ETag" to remoteEtag.get(), "Content-Length" to b.size.toString()))
                        }
                    }
                    "PROPFIND" -> ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
                    "MKCOL" -> ex.respondEmpty(201)
                    "PUT" -> {
                        remoteBlob.set(ex.requestBody.use { it.readBytes() })
                        remoteEtag.set("\"snap-1\"")
                        ex.respondEmpty(201, mapOf("ETag" to "\"snap-1\""))
                    }
                    "GET" -> {
                        val b = remoteBlob.get()
                        if (b == null) ex.respondEmpty(404) else ex.respondBytes(200, b, headers = mapOf("ETag" to remoteEtag.get()))
                    }
                    else -> ex.respondEmpty(500)
                }
            }) { baseUrl, httpClient ->
                val cipher = RecordingCipher()

                // Device 1: normal mode with WebDAV media source + history + folder prefs
                val db1 = openInMemoryDb()
                val storage1 = InMemoryStorage()
                val settings1 = SettingsRepositoryImpl(storage1, scope)
                val webDav1 = WebDavConnectionRepository(db1, cipher)
                val smb1 = SmbConnectionRepository(db1, cipher)
                val pins1 = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db1))
                val rec1 = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db1))
                val folderPrefs1 = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db1))
                settings1.awaitLoaded()
                webDav1.add(
                    WebDavConnection(
                        id = "m1",
                        name = "Media",
                        baseUrl = "https://media.example.test/dav",
                        username = "",
                        password = "",
                    ),
                )
                rec1.upsert(
                    PlaybackRecord(
                        id = 0L,
                        media_key = "webdav:m1:/ep01.mkv",
                        source_kind = "WEBDAV",
                        url = "https://media.example.test/dav/ep01.mkv",
                        content_uri = null,
                        title = "ep01.mkv",
                        position_ms = 90_000L,
                        duration_ms = 1_400_000L,
                        watch_progress = 0.06,
                        is_completed = 0L,
                        last_played_at = 10_000L,
                    ),
                )
                folderPrefs1.upsert(FolderPlaybackPrefs(folderKey = "webdav:m1:/", introSkipSec = 90, updatedAt = 10_000L), true)

                val mgr1 = UvuBackupManager(
                    settingsRepository = settings1,
                    webDavRepository = webDav1,
                    smbRepository = smb1,
                    pinnedFolderRepository = pins1,
                    playbackRecordRepository = rec1,
                    progressWriter = null,
                    folderPlaybackPrefsRepository = folderPrefs1,
                )
                val syncRepo1 = WebDavSyncConfigRepository(storage1, cipher, onOriginChanged = {})
                val coord1 = WebDavBackupSyncCoordinator(
                    configRepository = syncRepo1,
                    exportArchive = mgr1::exportArchive,
                    importArchive = mgr1::importArchive,
                    isRecordPlaybackHistoryEnabled = { settings1.state.value.appearance.recordPlaybackHistory },
                    clientFactory = { cfg, evict ->
                        WebDavBackupSyncClient(cfg, allowCleartext = true, httpClientFactory = { _, _ -> httpClient }, onCloseEvictOrigin = evict)
                    },
                )
                coord1.saveConfig(WebDavSyncConfig(baseUrl = baseUrl), allowCleartext = true)
                val pushed = assertIs<SyncPushOutcome.Success>(coord1.pushSnapshot("sync-pass-12345", allowOverwrite = false))
                assertEquals("\"snap-1\"", pushed.remoteEtag)
                assertFalse(pushed.incognitoSkippedHistory)

                // Device 2: INCOGNITO mode (recordPlaybackHistory = false)
                val db2 = openInMemoryDb()
                val storage2 = InMemoryStorage()
                val settings2 = SettingsRepositoryImpl(storage2, scope)
                val webDav2 = WebDavConnectionRepository(db2, cipher)
                val smb2 = SmbConnectionRepository(db2, cipher)
                val pins2 = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db2))
                val rec2 = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db2))
                val folderPrefs2 = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db2))
                settings2.awaitLoaded()
                settings2.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }

                val mgr2 = UvuBackupManager(
                    settingsRepository = settings2,
                    webDavRepository = webDav2,
                    smbRepository = smb2,
                    pinnedFolderRepository = pins2,
                    playbackRecordRepository = rec2,
                    progressWriter = null,
                    folderPlaybackPrefsRepository = folderPrefs2,
                )
                val syncRepo2 = WebDavSyncConfigRepository(storage2, cipher, onOriginChanged = {})
                val coord2 = WebDavBackupSyncCoordinator(
                    configRepository = syncRepo2,
                    exportArchive = mgr2::exportArchive,
                    importArchive = mgr2::importArchive,
                    isRecordPlaybackHistoryEnabled = { settings2.state.value.appearance.recordPlaybackHistory },
                    clientFactory = { cfg, evict ->
                        WebDavBackupSyncClient(cfg, allowCleartext = true, httpClientFactory = { _, _ -> httpClient }, onCloseEvictOrigin = evict)
                    },
                )
                coord2.saveConfig(WebDavSyncConfig(baseUrl = baseUrl), allowCleartext = true)

                // Step 1: preview must decrypt & inspect WITHOUT modifying local DB
                val previewRes = assertIs<SyncPullPreviewOutcome.Ready>(coord2.previewRemoteSnapshot("sync-pass-12345"))
                assertEquals(1, previewRes.preview.webDavCount)
                assertTrue(previewRes.preview.incognitoActive)
                assertEquals(0, previewRes.preview.historyCount)
                assertEquals(0, previewRes.preview.folderPlaybackPrefsCount)
                assertTrue(webDav2.loadAll().isEmpty(), "Preview must NOT mutate local repositories")

                // Step 2: apply merges media sources while skipping history & folder prefs in Incognito mode
                val applyRes = assertIs<SyncPullApplyOutcome.Success>(
                    coord2.applyPulledArchive(previewRes.preview, "sync-pass-12345", restoreSecrets = true),
                )
                assertTrue(applyRes.incognitoSkippedHistory)
                assertEquals(1, webDav2.loadAll().size)
                assertTrue(rec2.listAll().isEmpty(), "Incognito pull must NOT import playback history")
                assertTrue(folderPrefs2.listAll(historyEnabled = true).isEmpty(), "Incognito pull must NOT import folder playback prefs")
                assertFalse(settings2.state.value.appearance.recordPlaybackHistory, "Incognito mode must remain enabled")
                assertEquals("\"snap-1\"", syncRepo2.load().lastRemoteEtag)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `TvLanQrBridgeServer exposes Cloud Sync tab and handles sync test and save endpoints`() {
        val savedSync = CopyOnWriteArrayList<WebDavSyncConfig>()
        val callbacks = object : TvBridgeCallbacks {
            override suspend fun testWebDav(connection: WebDavConnection) = ConnectionTestResult.Success
            override suspend fun saveWebDav(connection: WebDavConnection) = Unit
            override suspend fun testSmb(connection: SmbConnection) = ConnectionTestResult.Success
            override suspend fun saveSmb(connection: SmbConnection) = Unit
            override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean) = ByteArray(0)
            override suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean) = "ok"
            override suspend fun exportDiagnosticsZip() = ByteArray(0)
            override suspend fun testWebDavSync(config: WebDavSyncConfig) =
                SyncConnectionTestResult.Reachable(directoryExists = true)
            override suspend fun saveWebDavSync(config: WebDavSyncConfig) {
                savedSync += config
            }
        }

        TvLanQrBridgeServer(
            callbacks = callbacks,
            defaultLang = "en",
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("eth0", "192.168.10.20")),
        ).use { bridge ->
            val page = httpRequest("http://127.0.0.1:${bridge.port}/?t=${bridge.token}", "GET")
            assertEquals(200, page.first)
            assertTrue(page.second.contains("id=\"pane-sync\""))
            assertTrue(page.second.contains("data-tab=\"sync\""))
            assertTrue(page.second.contains("btnSyncSave"))

            val authHeaders = mapOf(
                "Content-Type" to "application/json",
                "X-UvU-Token" to bridge.token,
                "X-UvU-Pin" to bridge.pin,
            )

            // Reject invalid traversal filename on sync test
            val badPath = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_TEST}",
                "POST",
                authHeaders,
                """{"baseUrl":"https://dav.example.test/dav","remoteDirectory":"/../evil","remoteFileName":"bad.zip"}""",
            )
            assertEquals(400, badPath.first)

            // Valid sync test succeeds without closing bridge
            val testOk = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_TEST}",
                "POST",
                authHeaders,
                """{"baseUrl":"https://dav.example.test/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak","username":"u","password":"p"}""",
            )
            assertEquals(200, testOk.first)
            assertTrue(testOk.second.contains("\"ok\":true"))
            assertEquals(TvBridgeStatus.RUNNING, bridge.state.value.status)

            // Valid sync save persists config and closes bridge
            val saveOk = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_SAVE}",
                "POST",
                authHeaders,
                """{"baseUrl":"https://dav.example.test/dav","remoteDirectory":"/UvU-Player","remoteFileName":"tv.uvubak","username":"u","password":"p","rememberBackupPassphrase":true,"savedBackupPassphrase":"tv-pass-1234"}""",
            )
            assertEquals(200, saveOk.first)
            assertEquals(1, savedSync.size)
            assertEquals("https://dav.example.test/dav", savedSync.single().baseUrl)
            assertEquals("tv.uvubak", savedSync.single().remoteFileName)
            assertEquals("tv-pass-1234", savedSync.single().savedBackupPassphrase)
            assertEquals(TvBridgeStatus.COMPLETED, bridge.state.value.status)
            assertEquals(TvLanQrBridgeSyncEndpoints.ACTION_SYNC_SAVED, bridge.state.value.completionAction)
        }
    }

    @Test
    fun `incognito export, incognito import, and incognito WebDAV pull strip extension opaquePayloadJson while preserving settings`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val remoteBlob = AtomicReference<ByteArray?>(null)
        val remoteEtag = AtomicReference("")
        try {
            val cipher = RecordingCipher()

            // 1. Incognito export strips opaquePayloadJson while keeping settings and secrets
            val dbExport = openInMemoryDb()
            val storageExport = InMemoryStorage()
            val settingsExport = SettingsRepositoryImpl(storageExport, scope)
            settingsExport.awaitLoaded()
            settingsExport.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
            val exportMgr = UvuBackupManager(
                settingsRepository = settingsExport,
                webDavRepository = WebDavConnectionRepository(dbExport, cipher),
                smbRepository = SmbConnectionRepository(dbExport, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbExport)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbExport)),
                exportExtensions = { _ ->
                    mapOf(
                        "ext.danmaku" to ExtensionBackupData(
                            schemaVersion = 1,
                            settings = mapOf("opacity" to "0.85"),
                            secrets = mapOf("token" to "tok-1"),
                            opaquePayloadJson = """{"bindings":[{"mediaKey":"ep01","episodeId":42}]}""",
                        ),
                    )
                },
                progressWriter = null,
            )
            val incognitoExportBytes = exportMgr.exportArchive("incognito-pass-123", includeSecrets = true)
            val decryptedExport = UvuBackupCodec.decrypt(incognitoExportBytes, "incognito-pass-123".toCharArray())
            val exportedExt = assertNotNull(decryptedExport.extensions["ext.danmaku"])
            assertNull(exportedExt.opaquePayloadJson)
            assertEquals(mapOf("opacity" to "0.85"), exportedExt.settings)
            assertEquals(mapOf("token" to "tok-1"), exportedExt.secrets)

            // 2. Incognito import strips opaquePayloadJson from an incognito archive while keeping settings
            val dbNormal = openInMemoryDb()
            val storageNormal = InMemoryStorage()
            val settingsNormal = SettingsRepositoryImpl(storageNormal, scope)
            settingsNormal.awaitLoaded()
            val normalMgr = UvuBackupManager(
                settingsRepository = settingsNormal,
                webDavRepository = WebDavConnectionRepository(dbNormal, cipher),
                smbRepository = SmbConnectionRepository(dbNormal, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbNormal)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbNormal)),
                exportExtensions = { _ ->
                    mapOf(
                        "ext.danmaku" to ExtensionBackupData(
                            schemaVersion = 1,
                            settings = mapOf("fontScale" to "1.1"),
                            secrets = mapOf("apiKey" to "sec-2"),
                            opaquePayloadJson = """{"bindings":[{"mediaKey":"ep02","episodeId":99}]}""",
                        ),
                    )
                },
                progressWriter = null,
            )
            val normalBytes = normalMgr.exportArchive("incognito-pass-123", includeSecrets = true)
            val craftedIncognitoPayload = UvuBackupCodec.decrypt(normalBytes, "incognito-pass-123".toCharArray()).let { p ->
                p.copy(settings = p.settings.copy(recordPlaybackHistory = false))
            }
            val craftedIncognitoBytes = UvuBackupCodec.encrypt(craftedIncognitoPayload, "incognito-pass-123".toCharArray(), iterations = 10_000)

            val dbImport = openInMemoryDb()
            val storageImport = InMemoryStorage()
            val settingsImport = SettingsRepositoryImpl(storageImport, scope)
            settingsImport.awaitLoaded()
            val importedExtCapture = AtomicReference<Map<String, ExtensionBackupData>>(emptyMap())
            val importMgr = UvuBackupManager(
                settingsRepository = settingsImport,
                webDavRepository = WebDavConnectionRepository(dbImport, cipher),
                smbRepository = SmbConnectionRepository(dbImport, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbImport)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbImport)),
                importExtensions = { map, _ ->
                    importedExtCapture.set(map)
                    map.size
                },
                progressWriter = null,
            )
            importMgr.importArchive(craftedIncognitoBytes, "incognito-pass-123", restoreSecrets = true)
            val importedExt = assertNotNull(importedExtCapture.get()["ext.danmaku"])
            assertNull(importedExt.opaquePayloadJson)
            assertEquals(mapOf("fontScale" to "1.1"), importedExt.settings)
            assertEquals(mapOf("apiKey" to "sec-2"), importedExt.secrets)

            // 3. Incognito WebDAV pull strips opaquePayloadJson in coordinator sanitization and preserves settings
            withServer({ ex ->
                when (ex.requestMethod) {
                    "HEAD" -> {
                        val b = remoteBlob.get()
                        if (b == null) {
                            ex.respondEmpty(404)
                        } else {
                            ex.respondEmpty(200, mapOf("ETag" to remoteEtag.get(), "Content-Length" to b.size.toString()))
                        }
                    }
                    "PROPFIND" -> ex.respondBytes(207, "<D:multistatus xmlns:D=\"DAV:\"/>".toByteArray(), "application/xml")
                    "MKCOL" -> ex.respondEmpty(201)
                    "PUT" -> {
                        remoteBlob.set(ex.requestBody.use { it.readBytes() })
                        remoteEtag.set("\"ext-snap-1\"")
                        ex.respondEmpty(201, mapOf("ETag" to "\"ext-snap-1\""))
                    }
                    "GET" -> {
                        val b = remoteBlob.get()
                        if (b == null) ex.respondEmpty(404) else ex.respondBytes(200, b, headers = mapOf("ETag" to remoteEtag.get()))
                    }
                    else -> ex.respondEmpty(500)
                }
            }) { baseUrl, httpClient ->
                val syncRepoSrc = WebDavSyncConfigRepository(storageNormal, cipher, onOriginChanged = {})
                val coordSrc = WebDavBackupSyncCoordinator(
                    configRepository = syncRepoSrc,
                    exportArchive = normalMgr::exportArchive,
                    importArchive = normalMgr::importArchive,
                    isRecordPlaybackHistoryEnabled = { true },
                    clientFactory = { cfg, evict ->
                        WebDavBackupSyncClient(cfg, allowCleartext = true, httpClientFactory = { _, _ -> httpClient }, onCloseEvictOrigin = evict)
                    },
                )
                coordSrc.saveConfig(WebDavSyncConfig(baseUrl = baseUrl), allowCleartext = true)
                assertIs<SyncPushOutcome.Success>(coordSrc.pushSnapshot("sync-pass-12345", allowOverwrite = false))

                val uploadedPayload = UvuBackupCodec.decrypt(assertNotNull(remoteBlob.get()), "sync-pass-12345".toCharArray())
                assertNotNull(assertNotNull(uploadedPayload.extensions["ext.danmaku"]).opaquePayloadJson)

                val dbPull = openInMemoryDb()
                val storagePull = InMemoryStorage()
                val settingsPull = SettingsRepositoryImpl(storagePull, scope)
                settingsPull.awaitLoaded()
                settingsPull.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
                val pullImportedCapture = AtomicReference<Map<String, ExtensionBackupData>>(emptyMap())
                val pullMgr = UvuBackupManager(
                    settingsRepository = settingsPull,
                    webDavRepository = WebDavConnectionRepository(dbPull, cipher),
                    smbRepository = SmbConnectionRepository(dbPull, cipher),
                    pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbPull)),
                    playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbPull)),
                    importExtensions = { map, _ ->
                        pullImportedCapture.set(map)
                        map.size
                    },
                    progressWriter = null,
                )
                val sanitizedBytesCapture = AtomicReference<ByteArray?>(null)
                val syncRepoDst = WebDavSyncConfigRepository(storagePull, cipher, onOriginChanged = {})
                val coordDst = WebDavBackupSyncCoordinator(
                    configRepository = syncRepoDst,
                    exportArchive = pullMgr::exportArchive,
                    importArchive = { bytes, pass, restoreSecrets ->
                        sanitizedBytesCapture.set(bytes)
                        pullMgr.importArchive(bytes, pass, restoreSecrets)
                    },
                    isRecordPlaybackHistoryEnabled = { settingsPull.state.value.appearance.recordPlaybackHistory },
                    clientFactory = { cfg, evict ->
                        WebDavBackupSyncClient(cfg, allowCleartext = true, httpClientFactory = { _, _ -> httpClient }, onCloseEvictOrigin = evict)
                    },
                )
                coordDst.saveConfig(WebDavSyncConfig(baseUrl = baseUrl), allowCleartext = true)
                val previewRes = assertIs<SyncPullPreviewOutcome.Ready>(coordDst.previewRemoteSnapshot("sync-pass-12345"))
                assertIs<SyncPullApplyOutcome.Success>(
                    coordDst.applyPulledArchive(previewRes.preview, "sync-pass-12345", restoreSecrets = true),
                )

                val sanitizedPayload = UvuBackupCodec.decrypt(assertNotNull(sanitizedBytesCapture.get()), "sync-pass-12345".toCharArray())
                val sanitizedExt = assertNotNull(sanitizedPayload.extensions["ext.danmaku"])
                assertNull(sanitizedExt.opaquePayloadJson)
                assertEquals(mapOf("fontScale" to "1.1"), sanitizedExt.settings)

                val pulledExt = assertNotNull(pullImportedCapture.get()["ext.danmaku"])
                assertNull(pulledExt.opaquePayloadJson)
                assertEquals(mapOf("fontScale" to "1.1"), pulledExt.settings)
                assertEquals(mapOf("apiKey" to "sec-2"), pulledExt.secrets)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `testTarget evicts temporary insecure TLS origin when saved same-origin config uses strict TLS`() = runBlocking {
        val storage = InMemoryStorage()
        val cipher = RecordingCipher()
        val syncRepo = WebDavSyncConfigRepository(storage, cipher, onOriginChanged = {})
        val evictedOrigins = CopyOnWriteArrayList<String>()
        val fakeHttpsClient = HttpClient(OkHttp) {
            followRedirects = false
            engine {
                config {
                    followRedirects(false)
                    followSslRedirects(false)
                    addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(207)
                            .message("Multi-Status")
                            .body("<D:multistatus xmlns:D=\"DAV:\"/>".toResponseBody("application/xml".toMediaType()))
                            .build()
                    }
                }
            }
        }
        try {
            val coordinator = WebDavBackupSyncCoordinator(
                configRepository = syncRepo,
                exportArchive = { _, _ -> ByteArray(0) },
                importArchive = { _, _, _ -> error("unused") },
                isRecordPlaybackHistoryEnabled = { true },
                clientFactory = { cfg, evict ->
                    WebDavBackupSyncClient(
                        config = cfg,
                        allowCleartext = true,
                        httpClientFactory = { _, _ -> fakeHttpsClient },
                        onCloseEvictOrigin = evict,
                    )
                },
                evictTemporaryOrigin = { origin -> evictedOrigins += origin },
            )

            val targetUrl = "https://strict-nas.example.test:5006/dav"
            syncRepo.save(WebDavSyncConfig(baseUrl = targetUrl, allowInsecureTls = false))

            val strictSameOriginRes = coordinator.testTarget(
                WebDavSyncConfig(baseUrl = targetUrl, allowInsecureTls = true),
            )
            assertIs<SyncConnectionTestResult.Reachable>(strictSameOriginRes)
            assertEquals(listOf(targetUrl), evictedOrigins)

            evictedOrigins.clear()
            syncRepo.save(WebDavSyncConfig(baseUrl = targetUrl, allowInsecureTls = true))
            val savedInsecureRes = coordinator.testTarget(
                WebDavSyncConfig(baseUrl = targetUrl, allowInsecureTls = true),
            )
            assertIs<SyncConnectionTestResult.Reachable>(savedInsecureRes)
            assertTrue(evictedOrigins.isEmpty())

            val otherOriginUrl = "https://other-nas.example.test:5006/dav"
            val otherOriginRes = coordinator.testTarget(
                WebDavSyncConfig(baseUrl = otherOriginUrl, allowInsecureTls = true),
            )
            assertIs<SyncConnectionTestResult.Reachable>(otherOriginRes)
            assertEquals(listOf(otherOriginUrl), evictedOrigins)
        } finally {
            fakeHttpsClient.close()
        }
    }

    @Test
    fun `hasUnsavedSyncConfigChanges detects persistent config edits and ignores transient actionPassphrase`() {
        val saved = WebDavSyncConfig(
            baseUrl = "https://dav.example.test/dav",
            remoteDirectory = "/UvU-Player",
            remoteFileName = "uvu-sync.uvubak",
            username = "alice",
            password = "secret-password",
            rememberBackupPassphrase = true,
            savedBackupPassphrase = "saved-pass-1234",
            allowInsecureTls = false,
            includeSecrets = true,
        )
        val baseDraft = saved.toDraftState()

        assertFalse(hasUnsavedSyncConfigChanges(baseDraft, saved))
        assertFalse(hasUnsavedSyncConfigChanges(baseDraft.copy(actionPassphrase = "one-time-passphrase-999"), saved))
        assertFalse(
            hasUnsavedSyncConfigChanges(
                baseDraft.copy(baseUrl = " https://dav.example.test/dav/ ", username = " alice "),
                saved,
            ),
        )

        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(includeSecrets = false), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(remoteFileName = "alt-sync.uvubak"), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(remoteDirectory = "/Backup"), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(baseUrl = "https://other.example.test/dav"), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(username = "bob"), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(password = "other-password"), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(allowInsecureTls = true), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(rememberPassphrase = false, savedPassphrase = ""), saved))
        assertTrue(hasUnsavedSyncConfigChanges(baseDraft.copy(savedPassphrase = "changed-pass-5678"), saved))
    }

    @Test
    fun `TV QR sync enforces allowCleartext confirmation and repository validates saved backup passphrase length`() = runBlocking {
        val testedSyncs = CopyOnWriteArrayList<WebDavSyncConfig>()
        val savedSyncs = CopyOnWriteArrayList<WebDavSyncConfig>()
        val callbacks = object : TvBridgeCallbacks {
            override suspend fun testWebDav(connection: WebDavConnection) = ConnectionTestResult.Success
            override suspend fun saveWebDav(connection: WebDavConnection) = Unit
            override suspend fun testSmb(connection: SmbConnection) = ConnectionTestResult.Success
            override suspend fun saveSmb(connection: SmbConnection) = Unit
            override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean) = ByteArray(0)
            override suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean) = "ok"
            override suspend fun exportDiagnosticsZip() = ByteArray(0)
            override suspend fun testWebDavSync(config: WebDavSyncConfig): SyncConnectionTestResult {
                testedSyncs += config
                return SyncConnectionTestResult.Reachable(directoryExists = true)
            }
            override suspend fun saveWebDavSync(config: WebDavSyncConfig) {
                savedSyncs += config
            }
        }

        TvLanQrBridgeServer(
            callbacks = callbacks,
            defaultLang = "en",
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("eth0", "192.168.10.20")),
        ).use { bridge ->
            val page = httpRequest("http://127.0.0.1:${bridge.port}/?t=${bridge.token}", "GET")
            assertEquals(200, page.first)
            assertTrue(page.second.contains("id=\"sync-allow-http\""))
            assertTrue(page.second.contains("syncAllowCleartext"))

            val authHeaders = mapOf(
                "Content-Type" to "application/json",
                "X-UvU-Token" to bridge.token,
                "X-UvU-Pin" to bridge.pin,
            )

            val unconfirmedDefault = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_TEST}",
                "POST",
                authHeaders,
                """{"baseUrl":"http://192.168.10.50:5005/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak"}""",
            )
            assertEquals(400, unconfirmedDefault.first)
            assertTrue(testedSyncs.isEmpty())

            val unconfirmedFalse = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_SAVE}",
                "POST",
                authHeaders,
                """{"baseUrl":"http://192.168.10.50:5005/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak","allowCleartext":false}""",
            )
            assertEquals(400, unconfirmedFalse.first)
            assertTrue(savedSyncs.isEmpty())
            assertEquals(TvBridgeStatus.RUNNING, bridge.state.value.status)

            val confirmedTest = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_TEST}",
                "POST",
                authHeaders,
                """{"baseUrl":"http://192.168.10.50:5005/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak","allowCleartext":true}""",
            )
            assertEquals(200, confirmedTest.first)
            assertTrue(confirmedTest.second.contains("\"ok\":true"))
            assertEquals(1, testedSyncs.size)
            assertTrue(testedSyncs.single().allowCleartext)

            val shortSavedPass = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_SAVE}",
                "POST",
                authHeaders,
                """{"baseUrl":"http://192.168.10.50:5005/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak","allowCleartext":true,"rememberBackupPassphrase":true,"savedBackupPassphrase":"abc"}""",
            )
            assertEquals(400, shortSavedPass.first)
            assertTrue(savedSyncs.isEmpty())
            assertEquals(TvBridgeStatus.RUNNING, bridge.state.value.status)

            val confirmedSave = httpRequest(
                "http://127.0.0.1:${bridge.port}${TvLanQrBridgeSyncEndpoints.PATH_SYNC_SAVE}",
                "POST",
                authHeaders,
                """{"baseUrl":"http://192.168.10.50:5005/dav","remoteDirectory":"/UvU-Player","remoteFileName":"uvu-sync.uvubak","allowCleartext":true}""",
            )
            assertEquals(200, confirmedSave.first)
            assertEquals(1, savedSyncs.size)
            assertTrue(savedSyncs.single().allowCleartext)
            assertEquals(TvBridgeStatus.COMPLETED, bridge.state.value.status)
        }

        val storage = InMemoryStorage()
        val syncRepo = WebDavSyncConfigRepository(storage, RecordingCipher(), onOriginChanged = {})

        assertFailsWith<IllegalArgumentException> {
            syncRepo.save(
                WebDavSyncConfig(
                    baseUrl = "https://dav.example.test/dav",
                    rememberBackupPassphrase = true,
                    savedBackupPassphrase = "",
                    includeSecrets = true,
                ),
            )
        }
        assertTrue(storage.map.isEmpty())

        assertFailsWith<IllegalArgumentException> {
            syncRepo.save(
                WebDavSyncConfig(
                    baseUrl = "https://dav.example.test/dav",
                    rememberBackupPassphrase = true,
                    savedBackupPassphrase = "abc",
                    includeSecrets = false,
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            syncRepo.save(
                WebDavSyncConfig(
                    baseUrl = "https://dav.example.test/dav",
                    rememberBackupPassphrase = true,
                    savedBackupPassphrase = "123456789",
                    includeSecrets = true,
                ),
            )
        }
        assertTrue(storage.map.isEmpty())

        val savedNoSecrets = syncRepo.save(
            WebDavSyncConfig(
                baseUrl = "https://dav.example.test/dav",
                rememberBackupPassphrase = true,
                savedBackupPassphrase = "12345678",
                includeSecrets = false,
            ),
        )
        assertTrue(savedNoSecrets.rememberBackupPassphrase)
        assertEquals("12345678", savedNoSecrets.savedBackupPassphrase)

        val savedWithSecrets = syncRepo.save(
            WebDavSyncConfig(
                baseUrl = "https://dav.example.test/dav",
                rememberBackupPassphrase = true,
                savedBackupPassphrase = "1234567890",
                includeSecrets = true,
            ),
        )
        assertTrue(savedWithSecrets.rememberBackupPassphrase)
        assertEquals("1234567890", savedWithSecrets.savedBackupPassphrase)
    }

    private fun httpRequest(
        url: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 3_000
            instanceFollowRedirects = false
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}
