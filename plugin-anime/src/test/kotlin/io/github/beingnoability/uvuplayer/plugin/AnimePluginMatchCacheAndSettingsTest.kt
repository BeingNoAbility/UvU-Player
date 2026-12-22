package io.github.beingnoability.uvuplayer.plugin

import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionCacheRepository
import io.github.beingnoability.uvuplayer.bangumi.BangumiAttributionSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidateSource
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.StandaloneAttributionResult
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchResult
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheRepository
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.PREFIX_HASH_MAX_BYTES
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.sanitizeExtensionHttpHeaders
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimePluginMatchCacheAndSettingsTest {

    private val prettyJson = Json { prettyPrint = true }

    @Test
    fun `插件本地 JSON 缓存支持跨实例持久化和历史移除清理`() = runBlocking {
        val dir = Files.createTempDirectory("uvu-plugin-cache-").toFile()
        try {
            val file = dir.resolve("anime_plugin_cache.json")
            val storage1 = FilePluginKeyValueStorage(file)
            val matchRepo1 = ManualMatchCacheRepository(storage1)
            val attrRepo1 = BangumiAttributionCacheRepository(storage1)
            val index1 = AnimePluginMediaKeyIndex(storage1)

            matchRepo1.save(
                "hash-abc",
                ManualMatchCacheEntry(
                    episodeId = "101",
                    seriesId = "202",
                    seriesTitle = "番剧A",
                    episodeTitle = "第1话",
                    updatedAt = 1000L,
                    matchMethod = DanmakuMatchMethod.HASH.name,
                ),
            )
            matchRepo1.saveExplicitEmpty("local:/movies/ep-empty.mkv")
            attrRepo1.save("local:/movies/ep1.mkv", 555L, "番剧A", manual = true)
            attrRepo1.saveExplicitEmpty("local:/movies/ep-empty.mkv")
            index1.link("local:/movies/ep1.mkv", matchCacheKey = "hash-abc", attributionCacheKey = "local:/movies/ep1.mkv")
            index1.link(
                "local:/movies/ep-empty.mkv",
                matchCacheKey = "local:/movies/ep-empty.mkv",
                attributionCacheKey = "local:/movies/ep-empty.mkv",
            )

            val storage2 = FilePluginKeyValueStorage(file)
            val matchRepo2 = ManualMatchCacheRepository(storage2)
            val attrRepo2 = BangumiAttributionCacheRepository(storage2)
            val index2 = AnimePluginMediaKeyIndex(storage2)

            assertNotNull(matchRepo2.load("hash-abc"))
            assertEquals(true, matchRepo2.load("local:/movies/ep-empty.mkv")?.explicitlyEmpty)
            assertEquals(555L, attrRepo2.load("local:/movies/ep1.mkv")?.subjectId)
            assertEquals(true, attrRepo2.load("local:/movies/ep-empty.mkv")?.explicitlyEmpty)

            val (matchKeys, attrKeys) = index2.consumeForRemoval("local:/movies/ep1.mkv")
            matchKeys.forEach { matchRepo2.clear(it) }
            attrKeys.forEach { attrRepo2.clear(it) }
            val (emptyMatchKeys, emptyAttrKeys) = index2.consumeForRemoval("local:/movies/ep-empty.mkv")
            emptyMatchKeys.forEach { matchRepo2.clear(it) }
            emptyAttrKeys.forEach { attrRepo2.clear(it) }

            assertNull(matchRepo2.load("hash-abc"))
            assertNull(attrRepo2.load("local:/movies/ep1.mkv"))
            assertNull(matchRepo2.load("local:/movies/ep-empty.mkv"))
            assertNull(attrRepo2.load("local:/movies/ep-empty.mkv"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `插件设置持久化与默认值解析正常`() = runBlocking {
        val fakeStorage = InMemoryStorage().apply {
            putString("dandanplayAppId", "demo-app-id")
            putString("danmakuStrokeWidth", "3.5")
            putString("bangumiSourcePreset", "CUSTOM")
            putString("danmakuMatchPriority", "HASH")
            putBoolean("danmakuHideTop", true)
            putBoolean("danmakuHideColored", true)
            putBoolean("danmakuMergeDuplicates", false)
            putString("danmakuBlockedKeywords", "剧透\n弹幕护体")
        }
        val fakeSecrets = InMemorySecretStorage().apply {
            putString("dandanplayAppSecret", "demo-secret")
        }

        val store = AnimePluginSettingsStore(fakeStorage, fakeSecrets, this)
        val loaded = store.ensureLoaded()

        assertEquals("demo-app-id", loaded.dandanplayAppId)
        assertEquals("demo-secret", loaded.dandanplayAppSecret)
        assertEquals(DanmakuEngineType.ATLAS, loaded.toDanmakuConfig().engineType)
        assertEquals(3.5f, loaded.danmakuStrokeWidth)
        assertEquals(0.75f, loaded.danmakuDisplayArea)
        assertTrue(loaded.danmakuHideTop)
        assertTrue(loaded.danmakuHideColored)
        assertFalse(loaded.danmakuMergeDuplicates)
        assertEquals(listOf("剧透", "弹幕护体"), loaded.danmakuBlockedKeywords)
        // 三态 danmakuBold=null：手机默认 false，TV 默认 true
        assertNull(loaded.danmakuBold)
        assertFalse(loaded.toDanmakuConfig(isTv = false).bold)
        assertTrue(loaded.toDanmakuConfig(isTv = true).bold)
        assertEquals(BangumiSourcePreset.OFFICIAL, loaded.bangumiDataSource.normalizedForUse().preset)
        assertEquals(listOf(DanmakuMatchMethod.HASH.name), loaded.danmakuMatchPriority)

        // 手机端改其他弹幕参数（如透明度）不应把 danmakuBold=null 误锁死为 false
        val phoneCfg = loaded.toDanmakuConfig(isTv = false).copy(opacity = 0.6f, hideScroll = true, timeOffsetSec = 3.5)
        store.update { it.withDanmakuConfig(phoneCfg, isTv = false) }
        assertNull(store.state.value.danmakuBold)
        assertTrue(store.state.value.danmakuHideScroll)
        // 偏移是单集会话态，不污染全局设置，且 TV 仍保持默认粗体 true
        assertEquals(0.0, store.state.value.toDanmakuConfig(isTv = false).timeOffsetSec)
        assertTrue(store.state.value.toDanmakuConfig(isTv = true).bold)

        // 显式在 TV 关闭粗体后持久化为 false
        val tvUnboldCfg = store.state.value.toDanmakuConfig(isTv = true).copy(bold = false)
        store.update { it.withDanmakuConfig(tvUnboldCfg, isTv = true) }
        assertEquals(false, store.state.value.danmakuBold)
        val reloadedStore = AnimePluginSettingsStore(fakeStorage, fakeSecrets, this).ensureLoaded()
        assertEquals(false, reloadedStore.danmakuBold)
        assertTrue(reloadedStore.danmakuHideScroll)
        assertTrue(reloadedStore.danmakuHideTop)
        assertTrue(reloadedStore.danmakuHideColored)
        assertFalse(reloadedStore.danmakuMergeDuplicates)

        store.update { it.copy(danmakuStrokeWidth = 1.0f) }
        assertEquals("1.0", fakeStorage.getString("danmakuStrokeWidth"))
        assertTrue(fakeSecrets.getString("dandanplayAppSecret") == "demo-secret")
        assertEquals(AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL, loaded.dandanplayBaseUrl)

        store.update { it.copy(dandanplayBaseUrl = "https://127.0.0.1:8443/") }
        assertEquals("https://127.0.0.1:8443", store.state.value.dandanplayBaseUrl)

        store.update { it.copy(dandanplayBaseUrl = "http://insecure.invalid") }
        assertEquals(AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL, store.state.value.dandanplayBaseUrl)
    }

    @Test
    fun `目录弹幕绑定与自动缓存 TTL 生效且单集删史不误杀共享或手动目录绑定`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-folder-dm-").toFile()
        try {
            var nowMs = 1_700_000_000_000L
            val kv = FilePluginKeyValueStorage(dir.resolve("cache.json"))
            val matchRepo = ManualMatchCacheRepository(kv, nowMillis = { nowMs })
            val index = AnimePluginMediaKeyIndex(kv)
            val folderKey = "folder:test-series"

            // 保存自动缓存（14 天 TTL）与手动目录绑定（永久）
            matchRepo.save(
                "ep1-key",
                ManualMatchCacheEntry(
                    episodeId = "1001",
                    seriesId = "50",
                    seriesTitle = "某番",
                    episodeTitle = "第1话",
                    updatedAt = nowMs,
                    matchMethod = DanmakuMatchMethod.HASH.name,
                ),
            )
            matchRepo.saveFolder(
                folderKey,
                io.github.beingnoability.uvuplayer.danmaku.source.FolderDanmakuBinding(
                    seriesId = "50",
                    seriesTitle = "某番",
                    episodeOffset = 1,
                    updatedAtMs = nowMs,
                    manual = true,
                ),
            )
            index.link("media-ep1", matchCacheKey = "ep1-key", folderCacheKey = folderKey)
            index.link("media-ep2", matchCacheKey = "ep2-key", folderCacheKey = folderKey)

            // 删除 ep1 时 ep2 仍共享目录 -> unsharedFolderCacheKeys 必须为空
            val plan1 = index.consumeForRemovalPlan("media-ep1")
            assertTrue(plan1.unsharedFolderCacheKeys.isEmpty())

            // 删除 ep2 后目录无共享，但 manual==true 的目录绑定绝不被 clearFolderIfAuto 误杀
            val plan2 = index.consumeForRemovalPlan("media-ep2")
            assertEquals(setOf(folderKey), plan2.unsharedFolderCacheKeys)
            matchRepo.clearFolderIfAuto(folderKey)
            assertNotNull(matchRepo.loadFolder(folderKey), "manual folder binding must survive single-episode removal")

            // 15 天后自动缓存过期，手动目录绑定仍不过期
            nowMs += 15L * 24L * 60L * 60L * 1_000L
            assertNull(matchRepo.load("ep1-key"), "auto match cache must expire after 14d TTL")
            assertNotNull(matchRepo.loadFolder(folderKey), "manual folder binding must never expire")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ServiceLoader 可自动发现并实例化 AnimePlayerExtension`() {
        val discovered = ServiceLoader.load(PlayerExtension::class.java).toList()
        assertTrue(discovered.any { it.id == "uvu.plugin.anime" && it is AnimePlayerExtension })
    }

    @Test
    fun `规范设置与 SPI 契约投影可导出用于 Schema 门禁校验`() {
        val defaults = AnimePluginSettings()
        val canonicalSettings = defaults.toCanonicalSchemaJson()
        assertTrue(canonicalSettings.contains("\"GATEWAY\""))
        assertTrue(canonicalSettings.contains("\"useProxy\": true"))
        assertTrue(canonicalSettings.contains("\"networkProxyUrl\": \"\""))
        assertTrue(canonicalSettings.contains("\"https://api.dandanplay.net\""))

        val ext = AnimePlayerExtension()
        PlayerExtensionHost.unregister(ext.id)
        PlayerExtensionHost.register(ext)
        val registeredExt = try {
            PlayerExtensionHost.extensions.value.first { it.id == ext.id }
        } finally {
            PlayerExtensionHost.unregister(ext.id)
        }
        val lifecycleHooks = PlayerExtension::class.java.declaredMethods
            .mapNotNull { method ->
                val name = method.name
                when {
                    name == "getId" || name == "getDisplayName" || name == "getShortDisplayName" || name.contains('$') -> null
                    else -> name
                }
            }
            .distinct()
            .sorted()
        val sessionChannels = ExtensionPlayerSession::class.java.declaredMethods
            .filter { method ->
                method.name.startsWith("get") &&
                    Flow::class.java.isAssignableFrom(method.returnType)
            }
            .map { method ->
                method.name.removePrefix("get").replaceFirstChar { it.lowercase() }
            }
            .distinct()
            .sorted()
        val subtitleHooks = ExtensionPlayerSession::class.java.declaredMethods
            .map { it.name }
            .filter { it == "readActiveOrSiblingTextSubtitle" || it == "attachGeneratedSubtitle" }
            .distinct()
            .sorted()
        val mediaCtx = MediaPlaybackContext(
            mediaKey = "webdav:c1:/anime/Frieren_05.mkv",
            fileName = "Frieren_05.mkv",
            urlOrPath = "https://dav.example.com/anime/Frieren_05.mkv",
            stableRemoteKey = "https://dav.example.com/anime/Frieren_05.mkv",
            sourceKind = ExtensionSourceKind.WEBDAV,
            sourceProviderId = "webdav",
            fileSizeBytes = 123456789L,
            contentUri = null,
            httpHeaders = sanitizeExtensionHttpHeaders(
                mapOf("Authorization" to "Basic secret", "User-Agent" to "UvU/1.0"),
            ),
            metadataBag = io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag(
                externalIds = mapOf(
                    io.github.beingnoability.uvuplayer.extension.ExternalIdKeys.TMDB to "209867",
                    io.github.beingnoability.uvuplayer.extension.ExternalIdKeys.BANGUMI to "400602",
                ),
                seriesTitle = "葬送的芙莉莲",
                episodeNumber = 5,
                episodeOffset = 0,
                sourceProviderId = "webdav",
            ),
            logicalPath = "动画/葬送的芙莉莲/Frieren_05.mkv",
            siblingFileNames = listOf("Frieren_01.mkv", "Frieren_05.mkv"),
        )
        assertFalse("Authorization" in mediaCtx.httpHeaders)

        val matchRes = DanmakuMatchResult(
            episodeId = 9005L,
            animeId = 100L,
            animeTitle = "葬送的芙莉莲",
            episodeTitle = "第5话",
            shift = 0,
            matchMethod = DanmakuMatchMethod.HASH,
        )
        val attrRes = StandaloneAttributionResult(
            subjectId = 400602L,
            episodeId = 1670640L,
            episodeSort = 5.0,
            episodeTitle = "死者的幻影",
            animeTitle = "葬送的芙莉莲",
            source = BangumiAttributionSource.DANDAN_BRIDGE,
            conflict = false,
            candidates = listOf(
                BangumiCandidate(
                    subjectId = 400602L,
                    title = "葬送的芙莉莲",
                    type = 2,
                    sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                ),
            ),
        )
        val renderCfg = DanmakuConfig()
        val metadataBagJson = buildJsonObject {
            putJsonObject("externalIds") {
                mediaCtx.metadataBag.externalIds.forEach { (k, v) -> put(k, v) }
            }
            put("seriesTitle", mediaCtx.metadataBag.seriesTitle)
            put("episodeNumber", mediaCtx.metadataBag.episodeNumber)
            put("episodeOffset", mediaCtx.metadataBag.episodeOffset)
            put("sourceProviderId", mediaCtx.metadataBag.sourceProviderId)
        }
        val spiSample = buildJsonObject {
            put("spiVersion", io.github.beingnoability.uvuplayer.extension.SPI_VERSION)
            putJsonObject("mediaContext") {
                put("mediaKey", mediaCtx.mediaKey)
                put("fileName", mediaCtx.fileName)
                put("urlOrPath", mediaCtx.urlOrPath)
                put("stableRemoteKey", mediaCtx.stableRemoteKey)
                put("sourceKind", mediaCtx.sourceKind.name)
                put("sourceProviderId", mediaCtx.sourceProviderId)
                put("fileSizeBytes", mediaCtx.fileSizeBytes)
                put("contentUri", mediaCtx.contentUri)
                putJsonObject("httpHeaders") {
                    mediaCtx.httpHeaders.forEach { (k, v) -> put(k, v) }
                }
                put("metadataBag", metadataBagJson)
                put("logicalPath", mediaCtx.logicalPath)
                putJsonArray("siblingFileNames") {
                    mediaCtx.siblingFileNames.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
                put("prefixMd5MaxBytes", PREFIX_HASH_MAX_BYTES)
            }
            putJsonObject("playerExtension") {
                put("id", registeredExt.id)
                put("displayName", registeredExt.displayName)
                put("shortDisplayName", registeredExt.shortDisplayName)
                putJsonArray("lifecycleHooks") {
                    lifecycleHooks.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
            }
            putJsonObject("playerSession") {
                put("media", buildJsonObject {
                    put("mediaKey", mediaCtx.mediaKey)
                    put("fileName", mediaCtx.fileName)
                    put("sourceKind", mediaCtx.sourceKind.name)
                    put("sourceProviderId", mediaCtx.sourceProviderId ?: mediaCtx.sourceKind.name)
                    put("metadataBag", metadataBagJson)
                })
                put("isTvDevice", false)
                putJsonArray("channels") {
                    sessionChannels.forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                }
                putJsonArray("subtitleHooks") {
                    subtitleHooks.forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                }
            }
            putJsonObject("controlAction") {
                put("actionId", "danmaku_toggle")
                put("label", "开启弹幕")
                put("shortLabel", "弹幕开")
                put("priority", 30)
                put("placement", io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement.PRIMARY.name)
                put("opensSideDrawer", false)
            }
        }
        val animeDomainSample = buildJsonObject {
            putJsonObject("matchResult") {
                put("episodeId", matchRes.episodeId)
                put("animeId", matchRes.animeId)
                put("animeTitle", matchRes.animeTitle)
                put("episodeTitle", matchRes.episodeTitle)
                put("shift", matchRes.shift)
                put("matchMethod", matchRes.matchMethod.name)
            }
            putJsonObject("attribution") {
                put("subjectId", attrRes.subjectId)
                put("episodeId", attrRes.episodeId)
                put("episodeSort", attrRes.episodeSort)
                put("episodeTitle", attrRes.episodeTitle)
                put("animeTitle", attrRes.animeTitle)
                put("source", attrRes.source.name)
                put("conflict", attrRes.conflict)
                putJsonArray("candidates") {
                    attrRes.candidates.forEach { cand ->
                        add(
                            buildJsonObject {
                                put("subjectId", cand.subjectId)
                                put("title", cand.title)
                                put("originalTitle", cand.originalTitle)
                                put("date", cand.date)
                                put("type", cand.type)
                            },
                        )
                    }
                }
            }
            putJsonObject("renderStyle") {
                put("enabled", renderCfg.enabled)
                put("opacity", renderCfg.opacity.toDouble())
                put("fontSize", renderCfg.fontSize.toDouble())
                put("displayArea", renderCfg.displayArea.toDouble())
                put("speedMultiplier", renderCfg.speedMultiplier.toDouble())
                put("maxOnScreen", renderCfg.maxOnScreen)
                put("strokeWidth", renderCfg.strokeWidth.toDouble())
                put("timeOffsetSec", renderCfg.timeOffsetSec)
            }
        }
        val spiJson = prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), spiSample)
        val animeDomainJson = prettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), animeDomainSample)
        val outDir = (File("plugin-anime/build").takeIf { File("plugin-anime").isDirectory } ?: File("build"))
            .resolve("spec-parity")
        outDir.mkdirs()
        outDir.resolve("canonical-settings-android.json").writeText(canonicalSettings)
        outDir.resolve("canonical-spi-android.json").writeText(spiJson)
        outDir.resolve("canonical-anime-plugin-android.json").writeText(animeDomainJson)
    }

    @Test
    fun `portraitCommentsDefaultExpanded 默认展开且持久化, 源级自签仅限自定义镜像, 匹配缓存桶纳入一键清理`() = runBlocking {
        val storage = InMemoryStorage()
        val secretStorage = InMemorySecretStorage()
        val store = AnimePluginSettingsStore(storage, secretStorage)
        val defaults = store.ensureLoaded()
        assertTrue(defaults.portraitCommentsDefaultExpanded)
        assertTrue(defaults.bangumiDataSource.insecureOriginUrls().isEmpty())
        assertTrue(defaults.dandanplayInsecureOriginUrls().isEmpty())

        // 1. 竖屏评论默认展开设置可关闭并重新持久化读取
        store.update { it.copy(portraitCommentsDefaultExpanded = false) }
        val reloaded = AnimePluginSettingsStore(storage, secretStorage).ensureLoaded()
        assertFalse(reloaded.portraitCommentsDefaultExpanded)

        // 2. B2 源级自签仅对自定义 HTTPS 镜像生效：官方与内置网关始终返回空集合
        val customBase = BangumiPluginSourceSettings(
            preset = io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset.CUSTOM,
            customSiteBaseUrl = "https://mirror.example.invalid:8443",
            customApiBaseUrl = "https://api.mirror.example.invalid:8443",
            customNextApiBaseUrl = "https://next.mirror.example.invalid:8443",
            customImageBaseUrl = "https://img.mirror.example.invalid:8443",
            allowInsecureTls = true,
        )
        val customAccepted = customBase.copy(thirdPartyDisclaimerAcceptedFor = customBase.customIdentity())
        assertEquals(4, customAccepted.insecureOriginUrls().size)
        assertTrue(
            customAccepted.copy(preset = io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset.GATEWAY)
                .insecureOriginUrls().isEmpty(),
        )
        assertTrue(
            customAccepted.copy(preset = io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset.OFFICIAL)
                .insecureOriginUrls().isEmpty(),
        )

        // 3. 弹弹play 自签仅限关闭代理且填写非官方自定义地址
        val officialDirect = AnimePluginSettings(
            dandanplayUseProxy = false,
            dandanplayBaseUrl = AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL,
            dandanplayAllowInsecureTls = true,
        )
        assertTrue(officialDirect.dandanplayInsecureOriginUrls().isEmpty())
        val customViaProxy = officialDirect.copy(
            dandanplayUseProxy = true,
            dandanplayBaseUrl = "https://dandan.local.invalid:8443",
        )
        assertTrue(customViaProxy.dandanplayInsecureOriginUrls().isEmpty())
        val customDirect = customViaProxy.copy(dandanplayUseProxy = false)
        assertEquals(setOf("https://dandan.local.invalid:8443"), customDirect.dandanplayInsecureOriginUrls())

        // 4. 匹配缓存桶声明纳入一键清理且单条手点需二次确认
        val fakeCtx = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }
        val buckets = AnimePlayerExtension().storageCacheBuckets(fakeCtx)
        val matchBucket = buckets.singleOrNull { it.id == "anime_match_cache" }
        assertTrue(matchBucket != null && matchBucket.includeInClearAll && matchBucket.requiresConfirm)
    }

    private class InMemoryStorage : Storage {
        private val map = LinkedHashMap<String, Any>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) {
            map[key] = value
        }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) {
            map[key] = value
        }
        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }

    private class InMemorySecretStorage : SecretStorage {
        private val map = LinkedHashMap<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) {
            map[key] = value
        }
        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }
}
