package io.github.beingnoability.uvuplayer.extension

import android.content.ComponentCallbacks2
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.core.network.TlsAuthority
import io.github.beingnoability.uvuplayer.core.network.parseHttpsAuthority
import io.ktor.client.request.get
import okhttp3.Request
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class ExtensionRuntimeStage24Test {

    @Test
    fun `PlaybackMetadataBag and MediaPlaybackContext toString redact sensitive values`() {
        val bag = PlaybackMetadataBag(
            externalIds = mapOf(
                ExternalIdKeys.TMDB to "114514",
                ExternalIdKeys.BANGUMI to "1919810",
            ),
            seriesTitle = "绝密测试番剧标题",
            episodeNumber = 7,
            episodeOffset = 2,
            sourceProviderId = "ext.media.server",
        )
        val ctx = MediaPlaybackContext(
            mediaKey = "key-1",
            fileName = "ep07.mkv",
            urlOrPath = "https://user:secretpass@example.com/private/ep07.mkv",
            stableRemoteKey = "stable-1",
            sourceKind = ExtensionSourceKind.EXTERNAL_INTENT,
            contentUri = "content://secret.provider/item/9",
            httpHeaders = mapOf("Authorization" to "Bearer top-secret"),
            sourceProviderId = "ext.media.server",
            metadataBag = bag,
            logicalPath = "动画/绝密路径/1.旧TV+剧场版/01.mkv",
            siblingFileNames = listOf("01.mkv", "02.mkv"),
        )

        val dump = ctx.toString()
        assertFalse(dump.contains("114514"))
        assertFalse(dump.contains("1919810"))
        assertFalse(dump.contains("绝密测试番剧标题"))
        assertFalse(dump.contains("绝密路径"))
        assertFalse(dump.contains("secretpass"))
        assertFalse(dump.contains("Bearer top-secret"))
        assertFalse(dump.contains("content://secret.provider"))
        assertTrue(dump.contains("externalIdKeys=[bangumi, tmdb]"))
        assertTrue(dump.contains("hasSeriesTitle=true"))
        assertTrue(dump.contains("sourceProviderId=ext.media.server"))
        assertTrue(dump.contains("episodeNumber=7"))
        assertTrue(dump.contains("logicalPath=<redacted>"))
        assertTrue(dump.contains("siblingCount=2"))
    }

    @Test
    fun `ExtensionHttpTlsRuntime isolates origin-scoped TLS by host and port and evictOrigin clears cache`() {
        val (strictPool, customPool) = ExtensionHttpTlsRuntime.inspectIsolationSnapshot()
        assertNotSame(strictPool, customPool)
        assertEquals(strictPool to customPool, AppHttpTlsRuntime.inspectIsolationSnapshot())
        assertEquals(strictPool, AppHttpTlsRuntime.rawStrictOkHttpClient.connectionPool)

        val tmpDir = createTempDirectory("uvu-tls-test-").toFile()
        val keystoreFile = File(tmpDir, "selfsigned.p12")
        var serverSocketA: SSLServerSocket? = null
        var serverSocketB: SSLServerSocket? = null
        var acceptThreadA: Thread? = null
        var acceptThreadB: Thread? = null
        val keepRunning = AtomicBoolean(true)

        fun startAcceptLoop(server: SSLServerSocket, redirectTargetUrl: String? = null): Thread = thread(isDaemon = true) {
            while (keepRunning.get() && !server.isClosed) {
                try {
                    val sock = server.accept()
                    thread(isDaemon = true) {
                        sock.use { s ->
                            runCatching {
                                s.soTimeout = 2000
                                val reader = s.getInputStream().bufferedReader()
                                val requestLine = reader.readLine().orEmpty()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val outBuf = ByteArrayOutputStream()
                                if (redirectTargetUrl != null && requestLine.startsWith("GET /redirect-to-b")) {
                                    val redirectHeader = (
                                        "HTTP/1.1 302 Found\r\n" +
                                            "Location: $redirectTargetUrl\r\n" +
                                            "Content-Length: 0\r\n" +
                                            "Connection: close\r\n\r\n"
                                        ).toByteArray()
                                    outBuf.write(redirectHeader)
                                } else {
                                    val body = "ok".toByteArray()
                                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
                                    outBuf.write(header)
                                    outBuf.write(body)
                                }
                                s.getOutputStream().write(outBuf.toByteArray())
                                s.getOutputStream().flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }

        try {
            val keytoolBin = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val process = ProcessBuilder(
                keytoolBin,
                "-genkeypair",
                "-alias", "test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystoreFile.absolutePath,
                "-storepass", "changeit",
                "-keypass", "changeit",
                "-dname", "CN=localhost, OU=Test, O=UvU, L=SH, ST=SH, C=CN",
                "-validity", "1",
            ).redirectErrorStream(true).start()
            val exit = process.waitFor()
            val out = process.inputStream.readBytes().decodeToString()
            assertEquals(0, exit, "keytool failed: $out")

            val ks = KeyStore.getInstance("PKCS12").apply {
                keystoreFile.inputStream().use { load(it, "changeit".toCharArray()) }
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, "changeit".toCharArray())
            }
            val sslCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
            serverSocketA = sslCtx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            serverSocketB = sslCtx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            val portA = serverSocketA.localPort
            val portB = serverSocketB.localPort
            val urlA = "https://127.0.0.1:$portA/"
            val urlB = "https://127.0.0.1:$portB/"
            val authA = parseHttpsAuthority(urlA)!!
            acceptThreadA = startAcceptLoop(serverSocketA, redirectTargetUrl = urlB)
            acceptThreadB = startAcceptLoop(serverSocketB)

            runBlocking {
                // 1. Default strict rejects both portA and portB
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createStrictClient().get(urlA)
                }
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createOriginScopedTlsClient(emptySet()).get(urlA)
                }

                // 2. Origin-scoped client authorizing ONLY portA succeeds on portA, strictly rejects portB (same host, different port)!
                val scopedClient = ExtensionHttpTlsRuntime.createOriginScopedTlsClient(setOf(urlA))
                val respA = scopedClient.get(urlA)
                assertEquals(200, respA.status.value)
                assertFailsWith<SSLException> {
                    scopedClient.get(urlB)
                }

                // 2b. 302 redirect from authorized self-signed portA -> unauthorized self-signed portB MUST FAIL
                val followScopedClient = ExtensionHttpTlsRuntime.createOriginScopedTlsClient(
                    insecureOriginUrls = setOf(urlA),
                    followRedirects = true,
                )
                assertFailsWith<SSLException> {
                    followScopedClient.get("${urlA}redirect-to-b")
                }

                // 3. Direct OkHttp origin-scoped client uses customPool and enforces strict (host, port) isolation
                val okClientA = AppHttpTlsRuntime.okHttpClientForOrigin(urlA, allowInsecureTls = true)
                assertEquals(customPool, okClientA.connectionPool)
                okClientA.newCall(Request.Builder().url(urlA).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
                assertFailsWith<SSLException> {
                    okClientA.newCall(Request.Builder().url(urlB).build()).execute().close()
                }

                // 4. Strict client STILL rejects portA even while portA is authorized in origin-scoped pool
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createStrictClient().get(urlA)
                }

                // 5. evictOrigin removes pooled slot cleanly (new OkHttp instance created afterwards)
                AppHttpTlsRuntime.evictOrigin(TlsAuthority("127.0.0.1", portA))
                val okClientAfterEvict = AppHttpTlsRuntime.okHttpClientForOrigin(urlA, allowInsecureTls = true)
                assertNotSame(okClientA, okClientAfterEvict)
                AppHttpTlsRuntime.evictOrigin(authA)

                // 6. Bounded LRU(8) caps origin-scoped slots even when many distinct ports are requested
                AppHttpTlsRuntime.evictAllOriginScopedClientsForTest()
                for (port in 21001..21012) {
                    AppHttpTlsRuntime.okHttpClientForOrigin("https://127.0.0.1:$port/", allowInsecureTls = true)
                }
                assertTrue(AppHttpTlsRuntime.originSlotCountForTest() <= 8)
                AppHttpTlsRuntime.evictAllOriginScopedClientsForTest()
                assertEquals(0, AppHttpTlsRuntime.originSlotCountForTest())
            }
            keepRunning.set(false)
        } finally {
            runCatching { serverSocketA?.close() }
            runCatching { serverSocketB?.close() }
            runCatching { acceptThreadA?.join(500) }
            runCatching { acceptThreadB?.join(500) }
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `PlayerExtensionHost notifyTrimMemory forwards level and isolates failing extension`() {
        val trimLevels = mutableListOf<Int>()
        val failingExt = object : PlayerExtension {
            override val id: String = "test.failing.trim"
            override val displayName: String = "Failing"
            override fun onTrimMemory(level: Int) {
                error("boom")
            }
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = dummyController()
            @Composable override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) {}
        }
        val healthyExt = object : PlayerExtension {
            override val id: String = "test.healthy.trim"
            override val displayName: String = "Healthy"
            override fun onTrimMemory(level: Int) {
                trimLevels += level
            }
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = dummyController()
            @Composable override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) {}
        }

        try {
            PlayerExtensionHost.registerIfAbsent(failingExt)
            PlayerExtensionHost.registerIfAbsent(healthyExt)
            PlayerExtensionHost.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertEquals(listOf(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND), trimLevels)
        } finally {
            PlayerExtensionHost.unregister(failingExt.id)
            PlayerExtensionHost.unregister(healthyExt.id)
        }
    }

    @Test
    fun `ExtensionSessionController defaults report inactive modal, expanded companion, and empty controlActions`() {
        val ctrl = dummyController()
        assertTrue(ctrl.controlActions.value.isEmpty())
        assertFalse(ctrl.hasActiveModal.value)
        assertFalse(ctrl.isPortraitCompanionCollapsed.value)
        assertFalse(ctrl.requestCloseModal())
    }

    @Test
    fun `parsePluginNetworkProxyUrl strictly validates scheme host port and rejects credentials`() {
        assertEquals("http://127.0.0.1:7890", normalizePluginNetworkProxyUrl("  HTTP://127.0.0.1:7890/  "))
        assertEquals("socks5://127.0.0.1:1080", normalizePluginNetworkProxyUrl("socks5://127.0.0.1:1080"))
        assertEquals("", normalizePluginNetworkProxyUrl("   "))

        listOf(
            "http://user:pass@127.0.0.1:7890",
            "socks5://user@127.0.0.1:1080",
            "https://127.0.0.1:7890",
            "ftp://127.0.0.1:21",
            "http://127.0.0.1:0",
            "http://127.0.0.1:65536",
            "http://127.0.0.1:7890/path",
            "http://127.0.0.1:7890?a=1",
            "127.0.0.1:7890",
        ).forEach { invalid ->
            assertEquals(null, normalizePluginNetworkProxyUrl(invalid), "must reject $invalid")
        }

        val directClient = AppHttpTlsRuntime.createStrictClient(followRedirects = false, proxyUrl = "")
        val proxyClient1 = AppHttpTlsRuntime.createStrictClient(followRedirects = false, proxyUrl = "http://127.0.0.1:17890")
        val proxyClient1Again = AppHttpTlsRuntime.createStrictClient(followRedirects = false, proxyUrl = "http://127.0.0.1:17890")
        val proxyClient2 = AppHttpTlsRuntime.createStrictClient(followRedirects = false, proxyUrl = "socks5://127.0.0.1:11080")
        assertNotSame(directClient, proxyClient1)
        assertEquals(proxyClient1, proxyClient1Again)
        assertNotSame(proxyClient1, proxyClient2)
        // Host direct pools remain untouched
        val (strictPool, customPool) = AppHttpTlsRuntime.inspectIsolationSnapshot()
        assertEquals(strictPool, AppHttpTlsRuntime.rawStrictOkHttpClient.connectionPool)
        assertNotSame(strictPool, customPool)
    }

    private fun dummyController(): ExtensionSessionController = object : ExtensionSessionController {
        @Composable override fun VideoOverlayContent(modifier: Modifier) {}
        override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(false)
        @Composable override fun PortraitCompanionContent(modifier: Modifier) {}
        override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false)
        @Composable override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) {}
        @Composable override fun OverlayDialogsContent() {}
        override fun release() {}
    }
}
