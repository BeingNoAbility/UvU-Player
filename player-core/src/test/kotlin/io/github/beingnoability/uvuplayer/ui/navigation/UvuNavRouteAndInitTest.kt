package io.github.beingnoability.uvuplayer.ui.navigation

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.ui.source.MediaSourceViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UvuNavRouteAndInitTest {

    private val registeredIds = mutableListOf<String>()

    @After
    fun tearDown() {
        registeredIds.forEach { PlayerExtensionHost.unregister(it) }
        registeredIds.clear()
        PlayerExtensionHost.resetInitializationForTest()
    }

    @Test
    fun `MediaBrowserRoute preserves percent-encoded SAF tree URI and edge strings losslessly`() {
        val cases = listOf(
            "LOCAL" to "content://com.android.externalstorage.documents/tree/primary%3AMovies",
            "LOCAL" to "content://com.android.externalstorage.documents/tree/primary%3A%E5%8A%A8%E6%BC%AB%2FS01",
            "LOCAL" to "/storage/emulated/0/Download/番剧?q=1#frag",
            "WEBDAV" to "conn-uuid-1234",
            "SMB" to "null",
            "CUSTOM" to "",
            "u_custom" to "u_already_prefixed",
        )
        val urlSafeSegmentPattern = Regex("^[A-Za-z0-9_-]+$")

        for ((providerId, rawItemId) in cases) {
            val route = MediaBrowserRoute.create(providerId, rawItemId)
            assertTrue(
                urlSafeSegmentPattern.matches(route.providerId),
                "providerId segment should be strictly URL-safe: ${route.providerId}",
            )
            assertTrue(
                urlSafeSegmentPattern.matches(route.itemId),
                "itemId segment should be strictly URL-safe: ${route.itemId}",
            )
            assertTrue(route.itemId != "null")

            // 模拟 navigation-compose URL 路径编码 + 甚至重复解码的场景
            val urlEncodedItem = URLEncoder.encode(route.itemId, "UTF-8")
            assertEquals(route.itemId, urlEncodedItem, "Encoded segment should be invariant under URL encoding")
            val decodedOnce = URLDecoder.decode(urlEncodedItem, "UTF-8")
            val decodedTwice = URLDecoder.decode(decodedOnce, "UTF-8")

            // 模拟 kotlinx.serialization 路由序列化往返
            val json = Json.encodeToString(MediaBrowserRoute.serializer(), MediaBrowserRoute(route.providerId, decodedTwice))
            val restored = Json.decodeFromString(MediaBrowserRoute.serializer(), json)

            assertEquals(providerId, restored.decodeProviderId())
            assertEquals(rawItemId, restored.decodeItemId())
        }

        // AboutRoute 与 HomeRoute 单例序列化往返
        val aboutRestored = Json.decodeFromString(
            AboutRoute.serializer(),
            Json.encodeToString(AboutRoute.serializer(), AboutRoute),
        )
        assertEquals(AboutRoute, aboutRestored)

        val homeRestored = Json.decodeFromString(
            HomeRoute.serializer(),
            Json.encodeToString(HomeRoute.serializer(), HomeRoute),
        )
        assertEquals(HomeRoute, homeRestored)

        // 未经编码的非法参数不再兼容，直接拒绝
        val invalid = MediaBrowserRoute(providerId = "LOCAL", itemId = "/storage/emulated/0")
        assertTrue(runCatching { invalid.decodeProviderId() }.isFailure)
        assertTrue(runCatching { invalid.decodeItemId() }.isFailure)
    }

    @Test
    fun `MediaSourceViewModel retains loaded items across navigation without entering full-screen loading`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val initialItems = listOf(
                MediaSourceEntryItem(id = "1", providerId = "LOCAL", name = "Movies", subtitle = "/Movies"),
                MediaSourceEntryItem(id = "2", providerId = "WEBDAV", name = "NAS", subtitle = "https://nas.local"),
            )
            val loadCallCount = AtomicInteger(0)
            val secondLoadGate = CompletableDeferred<List<MediaSourceEntryItem>>()

            val vm = MediaSourceViewModel(
                loadProvidersItems = { _ ->
                    val call = loadCallCount.incrementAndGet()
                    if (call == 1) initialItems else secondLoadGate.await()
                },
                removeProviderItem = { _, _ -> },
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = scope,
            )
            val provider = fakeMediaSourceProvider("LOCAL")

            // 首次加载
            vm.onProvidersVisible(listOf(provider))
            assertEquals(initialItems, vm.uiState.value.items)
            assertFalse(vm.uiState.value.loading)

            // 模拟从 MediaBrowserRoute 返回 HomeRoute：触发 onProvidersVisible，后台刷新尚未完成
            vm.onProvidersVisible(listOf(provider))
            assertEquals(2, loadCallCount.get())
            assertFalse(vm.uiState.value.loading, "Returning with non-empty items must not show full-screen loading")
            assertEquals(initialItems, vm.uiState.value.items, "Existing items must remain mounted to preserve scroll")

            // 后台静默刷新完成
            val updated = initialItems + MediaSourceEntryItem(id = "3", providerId = "SMB", name = "Share", subtitle = "//host/share")
            secondLoadGate.complete(updated)
            assertEquals(updated, vm.uiState.value.items)
            assertFalse(vm.uiState.value.loading)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `PlayerExtensionHost initializeAll is concurrently idempotent and initializes late dynamic plugins`() = runBlocking {
        PlayerExtensionHost.resetInitializationForTest()
        val extACount = AtomicInteger(0)
        val extBCount = AtomicInteger(0)
        val extA = fakeExtension("test.nav.ext_a") {
            delay(40)
            extACount.incrementAndGet()
        }
        val extB = fakeExtension("test.nav.ext_b") {
            extBCount.incrementAndGet()
        }
        registeredIds += extA.id
        PlayerExtensionHost.register(extA)

        val services = fakeExtensionHostServices()
        assertFalse(PlayerExtensionHost.initialized.value)

        // 并发多次 initializeAll：extA 必须仅初始化一次
        val jobs = List(5) {
            async(Dispatchers.Default) {
                PlayerExtensionHost.initializeAll(services)
            }
        }
        jobs.awaitAll()

        assertTrue(PlayerExtensionHost.initialized.value)
        assertEquals(1, extACount.get(), "Concurrent initializeAll must initialize extA exactly once")

        // 后续动态注册测试插件 extB：ensureInitialized 必须补初始化 extB，且不重复初始化 extA
        registeredIds += extB.id
        PlayerExtensionHost.register(extB)
        PlayerExtensionHost.ensureInitialized { services }

        assertEquals(1, extACount.get(), "Already initialized extA must not re-initialize")
        assertEquals(1, extBCount.get(), "Newly registered dynamic extB must be initialized")

        // 再次调用 initializeAll 依然幂等
        PlayerExtensionHost.initializeAll(services)
        assertEquals(1, extACount.get())
        assertEquals(1, extBCount.get())
    }

    private fun fakeMediaSourceProvider(id: String): MediaSourceProvider = object : MediaSourceProvider {
        override val providerId: String = id
        override val displayName: String = id
        override val addChoices: List<AddSourceChoice> = listOf(AddSourceChoice("add", "Add"))
        override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> = emptyList()
        override suspend fun removeItem(context: Context, itemId: String) = Unit
        override suspend fun preparePlayback(
            context: Context,
            request: PlaybackPrepareRequest,
        ): PreparedPlaybackTarget = error("unused")

        @Composable
        override fun AddChoiceFlow(
            choiceId: String,
            onItemsUpdated: () -> Unit,
            onDismiss: () -> Unit,
            onError: (String) -> Unit,
        ) = Unit

        @Composable
        override fun BrowserContent(
            itemId: String,
            initialPath: String?,
            onPlay: (PlayableMedia) -> Unit,
            onExit: () -> Unit,
        ) = Unit
    }

    private fun fakeExtension(
        id: String,
        onInit: suspend () -> Unit,
    ): PlayerExtension = object : PlayerExtension {
        override val id: String = id
        override val displayName: String = id
        override suspend fun initialize(services: ExtensionHostServices) {
            onInit()
        }

        override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = error("unused")

        @Composable
        override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit
    }

    private fun fakeExtensionHostServices(): ExtensionHostServices {
        val dummyContext: Context = ContextWrapper(null)
        val map = mutableMapOf<String, String>()
        val boolMap = mutableMapOf<String, Boolean>()
        val intMap = mutableMapOf<String, Int>()
        val storage = object : Storage {
            override suspend fun getString(key: String, default: String?): String? = map[key] ?: default
            override suspend fun putString(key: String, value: String) {
                map[key] = value
            }
            override suspend fun getBoolean(key: String, default: Boolean): Boolean = boolMap[key] ?: default
            override suspend fun putBoolean(key: String, value: Boolean) {
                boolMap[key] = value
            }
            override suspend fun getInt(key: String, default: Int): Int = intMap[key] ?: default
            override suspend fun putInt(key: String, value: Int) {
                intMap[key] = value
            }
            override suspend fun remove(key: String) {
                map.remove(key)
                boolMap.remove(key)
                intMap.remove(key)
            }
        }
        val secretStorage = object : SecretStorage {
            override suspend fun getString(key: String): String? = map[key]
            override suspend fun putString(key: String, value: String) {
                map[key] = value
            }
            override suspend fun remove(key: String) {
                map.remove(key)
            }
        }
        return ExtensionHostServices(
            appContext = dummyContext,
            storage = storage,
            secretStorage = secretStorage,
            appFilesDir = File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
            httpClientProvider = io.github.beingnoability.uvuplayer.extension.ExtensionHttpTlsRuntime,
        )
    }
}
