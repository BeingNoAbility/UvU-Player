package io.github.beingnoability.uvuplayer.extension

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.platform.NamespacedStorage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.NamespacedSecretStorage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpiV1IsolationAndContractTest {

    private class FakeStorage : Storage {
        val map = LinkedHashMap<String, Any?>()
        override suspend fun readSnapshot(): StorageSnapshot = StorageSnapshot(map.toMap())
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class FakeSecretStorage : SecretStorage {
        val map = LinkedHashMap<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private object DummyHttpProvider : ExtensionHttpClientProvider {
        override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
            throw UnsupportedOperationException("not called in unit test")
        override fun createOriginScopedTlsClient(
            insecureOriginUrls: Set<String>,
            followRedirects: Boolean,
            proxyUrl: String?,
        ): HttpClient = throw UnsupportedOperationException("not called in unit test")
    }

    private fun fakeContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun `SPI v1 enforces per-plugin storage and secretStorage namespace isolation against host and peer plugins`() = runBlocking {
        assertEquals(1, SPI_VERSION)

        val hostStorage = FakeStorage().apply {
            putString("webdav_conn_1", "host-only-data")
            putBoolean("enableLogs", true)
        }
        val hostSecrets = FakeSecretStorage().apply {
            putString("smb_password_nas1", "super-secret-smb-pass")
            putString("webdav_password_c1", "super-secret-webdav-pass")
        }

        val capturedServices = LinkedHashMap<String, ExtensionHostServices>()
        fun makePlugin(extId: String): PlayerExtension = object : PlayerExtension {
            override val id: String = extId
            override val displayName: String = "Plugin $extId"
            override suspend fun initialize(services: ExtensionHostServices) {
                capturedServices[extId] = services
                services.storage.putString("token_key", "value-from-$extId")
                services.secretStorage.putString("api_secret", "secret-from-$extId")
            }
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController =
                object : ExtensionSessionController {
                    @Composable override fun VideoOverlayContent(modifier: Modifier) {}
                    override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(false)
                    @Composable override fun PortraitCompanionContent(modifier: Modifier) {}
                    override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false)
                    @Composable override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) {}
                    @Composable override fun OverlayDialogsContent() {}
                    override fun release() {}
                }
            @Composable override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) {}
        }

        val p1 = makePlugin("plugin.alpha")
        val p2 = makePlugin("plugin.beta")
        val pPrefix = makePlugin("uvu.plugin")
        val pChild = makePlugin("uvu.plugin.anime")
        val rootFilesDir = File(System.getProperty("java.io.tmpdir") ?: "/tmp", "uvu-spi-test-${System.nanoTime()}")
        PlayerExtensionHost.unregister(p1.id)
        PlayerExtensionHost.unregister(p2.id)
        PlayerExtensionHost.unregister(pPrefix.id)
        PlayerExtensionHost.unregister(pChild.id)
        PlayerExtensionHost.resetInitializationForTest()
        try {
            // Invalid extension IDs (colon, single segment, traversal) must be rejected fast
            assertFailsWith<IllegalArgumentException> { validateExtensionId("bad:id") }
            assertFailsWith<IllegalArgumentException> { validateExtensionId("single") }
            assertFailsWith<IllegalArgumentException> { validateExtensionId("org.example/../escape") }

            PlayerExtensionHost.register(p1)
            PlayerExtensionHost.register(p2)
            PlayerExtensionHost.register(pPrefix)
            PlayerExtensionHost.register(pChild)
            PlayerExtensionHost.initializeAll(
                ExtensionHostServices(
                    appContext = fakeContext(),
                    storage = hostStorage,
                    secretStorage = hostSecrets,
                    appFilesDir = rootFilesDir,
                    httpClientProvider = DummyHttpProvider,
                ),
            )

            val s1 = capturedServices.getValue("plugin.alpha")
            val s2 = capturedServices.getValue("plugin.beta")
            val sPrefix = capturedServices.getValue("uvu.plugin")
            val sChild = capturedServices.getValue("uvu.plugin.anime")
            assertTrue(s1.storage is NamespacedStorage)
            assertTrue(s1.secretStorage is NamespacedSecretStorage)

            // appFilesDir must be scoped per extension under files/ext/<id>/
            assertEquals(File(File(rootFilesDir, "ext"), "plugin.alpha"), s1.appFilesDir)
            assertEquals(File(File(rootFilesDir, "ext"), "uvu.plugin.anime"), sChild.appFilesDir)
            assertTrue(s1.appFilesDir.isDirectory)

            // Neither plugin can read host keys or host SMB/WebDAV secrets
            assertNull(s1.storage.getString("webdav_conn_1"))
            assertFalse(s1.storage.getBoolean("enableLogs", false))
            assertNull(s1.secretStorage.getString("smb_password_nas1"))
            assertNull(s1.secretStorage.getString("webdav_password_c1"))

            // Snapshot is strictly filtered to the plugin's own namespace
            val snap1 = s1.storage.readSnapshot()!!
            assertEquals("value-from-plugin.alpha", snap1.getString("token_key"))
            assertNull(snap1.getString("webdav_conn_1"))
            assertEquals(setOf("token_key"), snap1.asMap().keys)

            // Prefix-overlap guard: "uvu.plugin" MUST NOT see or read "uvu.plugin.anime"'s keys
            val snapPrefix = sPrefix.storage.readSnapshot()!!
            assertEquals(setOf("token_key"), snapPrefix.asMap().keys)
            assertNull(sPrefix.storage.getString("anime.token_key"))
            assertNull(sPrefix.storage.getString("anime:token_key"))
            assertEquals("value-from-uvu.plugin.anime", sChild.storage.getString("token_key"))

            // Same key across two plugins does NOT collide
            assertEquals("value-from-plugin.alpha", s1.storage.getString("token_key"))
            assertEquals("value-from-plugin.beta", s2.storage.getString("token_key"))
            assertEquals("secret-from-plugin.alpha", s1.secretStorage.getString("api_secret"))
            assertEquals("secret-from-plugin.beta", s2.secretStorage.getString("api_secret"))

            // Underlying keys carry mandatory ext.<pluginId>: prefix (colon terminator prevents overlap)
            assertEquals("value-from-plugin.alpha", hostStorage.map["ext.plugin.alpha:token_key"])
            assertEquals("value-from-plugin.beta", hostStorage.map["ext.plugin.beta:token_key"])
            assertEquals("value-from-uvu.plugin", hostStorage.map["ext.uvu.plugin:token_key"])
            assertEquals("value-from-uvu.plugin.anime", hostStorage.map["ext.uvu.plugin.anime:token_key"])
            assertEquals("secret-from-plugin.alpha", hostSecrets.map["ext.plugin.alpha:api_secret"])
            assertEquals("secret-from-plugin.beta", hostSecrets.map["ext.plugin.beta:api_secret"])
        } finally {
            PlayerExtensionHost.unregister(p1.id)
            PlayerExtensionHost.unregister(p2.id)
            PlayerExtensionHost.unregister(pPrefix.id)
            PlayerExtensionHost.unregister(pChild.id)
            PlayerExtensionHost.resetInitializationForTest()
            rootFilesDir.deleteRecursively()
        }
    }

    @Test
    fun `PlaybackMetadataBag open externalIds and loopback host detection work cleanly`() {
        val bag = PlaybackMetadataBag(
            externalIds = mapOf(
                ExternalIdKeys.TMDB to "209867",
                ExternalIdKeys.IMDB to "tt1234567",
            ),
            seriesTitle = "Show",
        )
        assertTrue(bag.hasStructuredIdentifiers)
        assertEquals(209867L, bag.externalLongId(ExternalIdKeys.TMDB))
        assertEquals("tt1234567", bag.externalId(ExternalIdKeys.IMDB))
        assertNull(bag.externalLongId(ExternalIdKeys.BANGUMI))
        assertFalse(bag.toString().contains("209867"))
        assertFalse(bag.toString().contains("tt1234567"))

        assertTrue(isPluginLoopbackHost("localhost"))
        assertTrue(isPluginLoopbackHost("127.0.0.1"))
        assertTrue(isPluginLoopbackHost("::1"))
        assertTrue(isPluginLoopbackHost("[::1]"))
        assertFalse(isPluginLoopbackHost("api.dandanplay.net"))
        assertFalse(isPluginLoopbackHost("192.168.1.50"))
    }

    @Test
    fun `SessionSignalBus supplements unread keys without overwriting and PlayerExtensionHost sorts deterministically by priority`() {
        val bus = DefaultSessionSignalBus()
        bus.publish("ext.a", mapOf("series_title" to "Frieren", "ext_id:bangumi" to "400602"))
        bus.publish("ext.b", mapOf("series_title" to "Overwritten", "year" to "2023"))
        assertEquals(mapOf("series_title" to "Frieren", "ext_id:bangumi" to "400602", "year" to "2023"), bus.hints.value)

        fun dummyExt(extId: String, prio: Int): PlayerExtension = object : PlayerExtension {
            override val id: String = extId
            override val displayName: String = extId
            override val priority: Int = prio
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = error("unused")
            @Composable override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) {}
        }
        val late = dummyExt("test.prio.b", 20)
        val early = dummyExt("test.prio.a", 10)
        try {
            PlayerExtensionHost.registerIfAbsent(late)
            PlayerExtensionHost.registerIfAbsent(early)
            val ids = PlayerExtensionHost.extensions.value.map { it.id }.filter { it.startsWith("test.prio.") }
            assertEquals(listOf("test.prio.a", "test.prio.b"), ids)
        } finally {
            PlayerExtensionHost.unregister(late.id)
            PlayerExtensionHost.unregister(early.id)
        }
    }

    @Test
    fun `emits canonical SPI v1 contract projection for schema validation`() {
        val media = MediaPlaybackContext(
            mediaKey = "webdav:c1:/Anime/Show/ep01.mkv",
            fileName = "ep01.mkv",
            urlOrPath = "https://nas.example.invalid/dav/ep01.mkv",
            stableRemoteKey = "webdav:c1:/Anime/Show/ep01.mkv",
            sourceKind = ExtensionSourceKind.WEBDAV,
            fileSizeBytes = 1024L,
            httpHeaders = sanitizeExtensionHttpHeaders(mapOf("User-Agent" to "UvU-Player/1.0", "Authorization" to "secret")),
            sourceProviderId = "WEBDAV",
            metadataBag = PlaybackMetadataBag(
                externalIds = mapOf(
                    ExternalIdKeys.TMDB to "209867",
                    ExternalIdKeys.ANILIST to "154587",
                ),
                seriesTitle = "Show",
                episodeNumber = 1,
                sourceProviderId = "WEBDAV",
            ),
            logicalPath = "Anime/Show/ep01.mkv",
            siblingFileNames = listOf("ep01.mkv", "ep02.mkv"),
        )
        val outDir = File("build/spec-parity").apply { mkdirs() }
        val json = """
        {
          "spiVersion": $SPI_VERSION,
          "mediaContext": {
            "mediaKey": "${media.mediaKey}",
            "fileName": "${media.fileName}",
            "urlOrPath": "${media.urlOrPath}",
            "stableRemoteKey": "${media.stableRemoteKey}",
            "sourceKind": "${media.sourceKind.name}",
            "sourceProviderId": "${media.sourceProviderId}",
            "fileSizeBytes": ${media.fileSizeBytes},
            "contentUri": null,
            "httpHeaders": {"User-Agent": "UvU-Player/1.0"},
            "metadataBag": {
              "externalIds": {"tmdb": "209867", "anilist": "154587"},
              "seriesTitle": "Show",
              "episodeNumber": 1,
              "episodeOffset": null,
              "sourceProviderId": "WEBDAV"
            },
            "logicalPath": "${media.logicalPath}",
            "siblingFileNames": ["ep01.mkv", "ep02.mkv"],
            "mediaWindowMaxBytes": $MEDIA_WINDOW_MAX_BYTES,
            "supportsSidecarFile": true,
            "persistHistory": ${media.persistHistory}
          },
          "playerExtension": {
            "id": "org.example.extension",
            "displayName": "Example Extension",
            "shortDisplayName": "Example",
            "priority": 100,
            "lifecycleHooks": [
              "initialize",
              "resolveDisplayName",
              "resolveShortDisplayName",
              "initialPortraitCompanionHint",
              "onMediaHistoryRemoved",
              "onMediaHistoryCleared",
              "onPlaybackCompleted",
              "onSessionEnded",
              "onTrimMemory",
              "storageCacheBuckets",
              "exportBackupData",
              "importBackupData",
              "createSession",
              "SettingsSectionContent"
            ]
          },
          "playerSession": {
            "media": {
              "mediaKey": "${media.mediaKey}",
              "fileName": "${media.fileName}",
              "sourceKind": "${media.sourceKind.name}",
              "mediaWindowMaxBytes": $MEDIA_WINDOW_MAX_BYTES,
              "supportsSidecarFile": true
            },
            "isTvDevice": false,
            "channels": [
              "positionMs",
              "playbackState",
              "mediaInfo",
              "seekEvents",
              "siblingFileNamesFlow",
              "overlayBrightness",
              "signalBus"
            ],
            "sessionCapabilities": ["getOrComputeFingerprint"],
            "subtitleHooks": ["readActiveOrSiblingTextSubtitle", "attachGeneratedSubtitle"]
          },
          "controlAction": {
            "actionId": "example_action",
            "label": "Example Action",
            "shortLabel": "Example",
            "priority": 10,
            "placement": "PRIMARY",
            "opensSideDrawer": false
          }
        }
        """.trimIndent()
        File(outDir, "canonical-spi-android.json").writeText(json, Charsets.UTF_8)
        assertTrue(File(outDir, "canonical-spi-android.json").isFile)
    }
}
