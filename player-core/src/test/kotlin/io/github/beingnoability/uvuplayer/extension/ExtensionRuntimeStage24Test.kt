package io.github.beingnoability.uvuplayer.extension

import android.content.ComponentCallbacks2
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.ktor.client.request.get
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
            tmdbId = 114514L,
            bangumiSubjectId = 1919810L,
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
        assertTrue(dump.contains("hasTmdbId=true"))
        assertTrue(dump.contains("hasBangumiSubjectId=true"))
        assertTrue(dump.contains("hasSeriesTitle=true"))
        assertTrue(dump.contains("sourceProviderId=ext.media.server"))
        assertTrue(dump.contains("episodeNumber=7"))
        assertTrue(dump.contains("logicalPath=<redacted>"))
        assertTrue(dump.contains("siblingCount=2"))
    }

    @Test
    fun `ExtensionHttpTlsRuntime isolates strict and custom TLS pools and keeps strict safe when insecure enabled`() {
        val (strictPool, customPool) = ExtensionHttpTlsRuntime.inspectIsolationSnapshot()
        assertNotSame(strictPool, customPool)
        assertEquals(strictPool to customPool, AppHttpTlsRuntime.inspectIsolationSnapshot())
        assertEquals(customPool, AppHttpTlsRuntime.rawOkHttpClient.connectionPool)

        val tmpDir = createTempDirectory("uvu-tls-test-").toFile()
        val keystoreFile = File(tmpDir, "selfsigned.p12")
        val initialAllowInsecure = ExtensionHttpTlsRuntime.isCustomInsecureEnabled()
        var serverSocket: SSLServerSocket? = null
        var acceptThread: Thread? = null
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
            serverSocket = (sslCtx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket)
            val port = serverSocket.localPort
            val keepRunning = AtomicBoolean(true)
            acceptThread = thread(isDaemon = true) {
                while (keepRunning.get() && !serverSocket.isClosed) {
                    try {
                        val sock = serverSocket.accept()
                        thread(isDaemon = true) {
                            sock.use { s ->
                                runCatching {
                                    s.soTimeout = 2000
                                    val reader = s.getInputStream().bufferedReader()
                                    while (true) {
                                        val line = reader.readLine() ?: break
                                        if (line.isEmpty()) break
                                    }
                                    val body = "ok".toByteArray()
                                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
                                    val outBuf = ByteArrayOutputStream().apply { write(header); write(body) }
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

            runBlocking {
                // 1. Default strict: both strict and custom reject self-signed cert
                ExtensionHttpTlsRuntime.onTlsPolicyChanged(false)
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createStrictClient().get("https://127.0.0.1:$port/")
                }
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createCustomTlsClient().get("https://127.0.0.1:$port/")
                }

                // 2. Enable insecure for custom domain: custom succeeds, strict STILL rejects!
                ExtensionHttpTlsRuntime.onTlsPolicyChanged(true)
                val customResp = ExtensionHttpTlsRuntime.createCustomTlsClient().get("https://127.0.0.1:$port/")
                assertEquals(200, customResp.status.value)

                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createStrictClient().get("https://127.0.0.1:$port/")
                }

                // 3. Turn insecure back off -> custom connection pool evicted & rejects again!
                ExtensionHttpTlsRuntime.onTlsPolicyChanged(false)
                assertFailsWith<SSLException> {
                    ExtensionHttpTlsRuntime.createCustomTlsClient().get("https://127.0.0.1:$port/")
                }
            }
            keepRunning.set(false)
        } finally {
            ExtensionHttpTlsRuntime.onTlsPolicyChanged(initialAllowInsecure)
            runCatching { serverSocket?.close() }
            runCatching { acceptThread?.join(500) }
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
    fun `ExtensionSessionController defaults report inactive modal and empty controlActions`() {
        val ctrl = dummyController()
        assertTrue(ctrl.controlActions.value.isEmpty())
        assertFalse(ctrl.hasActiveModal.value)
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
        assertEquals(customPool, AppHttpTlsRuntime.rawOkHttpClient.connectionPool)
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
