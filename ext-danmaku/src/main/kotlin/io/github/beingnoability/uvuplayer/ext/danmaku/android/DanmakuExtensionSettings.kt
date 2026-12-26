package io.github.beingnoability.uvuplayer.ext.danmaku.android

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.NamespacedStorage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.NamespacedSecretStorage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.runtime.SourceSecretStore
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsPersistence
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.SPI_VERSION
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.ServiceLoader

/** 弹幕加粗三态策略：自动（TV 默认粗体 / 手机默认常规）、强制开启、强制关闭。 */
enum class DanmakuBoldMode {
    AUTO,
    ON,
    OFF,
    ;

    fun resolve(isTv: Boolean): Boolean = when (this) {
        AUTO -> isTv
        ON -> true
        OFF -> false
    }

    companion object {
        fun fromStored(raw: String?): DanmakuBoldMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

data class DanmakuExtensionSettings(
    val featureEnabled: Boolean = true,
    val defaultShow: Boolean = true,
    val showMatchToast: Boolean = true,
    val showTimelineDensity: Boolean = true,
    val opacity: Float = 1.0f,
    val fontSize: Float = 0f,
    val displayArea: Float = 0.75f,
    val speedMultiplier: Float = 1.0f,
    val strokeWidth: Float = 2.0f,
    val hideScroll: Boolean = false,
    val hideTop: Boolean = false,
    val hideBottom: Boolean = false,
    val hideColored: Boolean = false,
    val mergeDuplicates: Boolean = true,
    val boldMode: DanmakuBoldMode = DanmakuBoldMode.AUTO,
    val blockedKeywords: List<String> = emptyList(),
    val maxOnScreen: Int = 0,
    val sourceOrder: List<String> = emptyList(),
    val disabledSourceIds: Set<String> = emptySet(),
) {
    fun clamped(): DanmakuExtensionSettings = copy(
        opacity = opacity.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.OPACITY_MIN, DanmakuBounds.OPACITY_MAX) ?: 1.0f,
        fontSize = fontSize.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.FONT_SIZE_MIN, DanmakuBounds.FONT_SIZE_MAX) ?: 0f,
        displayArea = displayArea.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.DISPLAY_AREA_MIN, DanmakuBounds.DISPLAY_AREA_MAX) ?: 0.75f,
        speedMultiplier = speedMultiplier.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.SPEED_MIN, DanmakuBounds.SPEED_MAX) ?: 1.0f,
        strokeWidth = strokeWidth.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.STROKE_MIN, DanmakuBounds.STROKE_MAX) ?: 2.0f,
        maxOnScreen = maxOnScreen.coerceIn(DanmakuBounds.MAX_ON_SCREEN_MIN, DanmakuBounds.MAX_ON_SCREEN_MAX),
        blockedKeywords = blockedKeywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(DanmakuBounds.MAX_BLOCKED_KEYWORDS),
        sourceOrder = sourceOrder.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        disabledSourceIds = disabledSourceIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
    )

    fun toDanmakuConfig(isTv: Boolean = false): DanmakuConfig = DanmakuConfig(
        enabled = defaultShow,
        opacity = opacity,
        fontSize = fontSize,
        displayArea = displayArea,
        speedMultiplier = speedMultiplier,
        strokeWidth = strokeWidth,
        hideScroll = hideScroll,
        hideTop = hideTop,
        hideBottom = hideBottom,
        hideColored = hideColored,
        mergeDuplicates = mergeDuplicates,
        bold = boldMode.resolve(isTv),
        blockedKeywords = blockedKeywords,
        maxOnScreen = maxOnScreen,
    ).clamped()

    /**
     * 仅同步播放内样式/过滤调节至全局持久化偏好，保留 [defaultShow]（起播默认显示由主设置页独立管理）。
     */
    fun withDanmakuStyleConfig(config: DanmakuConfig): DanmakuExtensionSettings {
        val c = config.clamped()
        return copy(
            opacity = c.opacity,
            fontSize = c.fontSize,
            displayArea = c.displayArea,
            speedMultiplier = c.speedMultiplier,
            strokeWidth = c.strokeWidth,
            hideScroll = c.hideScroll,
            hideTop = c.hideTop,
            hideBottom = c.hideBottom,
            hideColored = c.hideColored,
            mergeDuplicates = c.mergeDuplicates,
            blockedKeywords = c.blockedKeywords,
            maxOnScreen = c.maxOnScreen,
        ).clamped()
    }
}

internal class DanmakuExtensionSettingsStore(
    private val storage: Storage,
    scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(DanmakuExtensionSettings())
    val state: StateFlow<DanmakuExtensionSettings> = mutableState.asStateFlow()

    private val mutex = Mutex()
    private val loaded = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                val snap = readFromStorage()
                mutex.withLock { mutableState.value = snap }
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    suspend fun ensureLoaded(): DanmakuExtensionSettings {
        loaded.await()
        return mutableState.value
    }

    suspend fun update(transform: (DanmakuExtensionSettings) -> DanmakuExtensionSettings): DanmakuExtensionSettings {
        loaded.await()
        return mutex.withLock {
            val next = transform(mutableState.value).clamped()
            mutableState.value = next
            writeToStorage(next)
            next
        }
    }

    fun exportGeneralSettingsMap(s: DanmakuExtensionSettings = mutableState.value): Map<String, String> = mapOf(
        KEY_FEATURE_ENABLED to s.featureEnabled.toString(),
        KEY_DEFAULT_SHOW to s.defaultShow.toString(),
        KEY_SHOW_TOAST to s.showMatchToast.toString(),
        KEY_SHOW_TIMELINE_DENSITY to s.showTimelineDensity.toString(),
        KEY_OPACITY to s.opacity.toString(),
        KEY_FONT_SIZE to s.fontSize.toString(),
        KEY_DISPLAY_AREA to s.displayArea.toString(),
        KEY_SPEED to s.speedMultiplier.toString(),
        KEY_STROKE to s.strokeWidth.toString(),
        KEY_HIDE_SCROLL to s.hideScroll.toString(),
        KEY_HIDE_TOP to s.hideTop.toString(),
        KEY_HIDE_BOTTOM to s.hideBottom.toString(),
        KEY_HIDE_COLORED to s.hideColored.toString(),
        KEY_MERGE_DUP to s.mergeDuplicates.toString(),
        KEY_BOLD_MODE to s.boldMode.name,
        KEY_BLOCKED_KEYWORDS to encodeBlockedKeywords(s.blockedKeywords),
        KEY_MAX_ON_SCREEN to s.maxOnScreen.toString(),
        KEY_SOURCE_ORDER to s.sourceOrder.joinToString(","),
        KEY_DISABLED_SOURCES to s.disabledSourceIds.sorted().joinToString(","),
    )

    suspend fun importGeneralSettingsMap(map: Map<String, String>) {
        if (map.isEmpty()) return
        update { cur ->
            cur.copy(
                featureEnabled = map[KEY_FEATURE_ENABLED]?.toBooleanStrictOrNull() ?: cur.featureEnabled,
                defaultShow = map[KEY_DEFAULT_SHOW]?.toBooleanStrictOrNull() ?: cur.defaultShow,
                showMatchToast = map[KEY_SHOW_TOAST]?.toBooleanStrictOrNull() ?: cur.showMatchToast,
                showTimelineDensity = map[KEY_SHOW_TIMELINE_DENSITY]?.toBooleanStrictOrNull() ?: cur.showTimelineDensity,
                opacity = map[KEY_OPACITY]?.toFloatOrNull() ?: cur.opacity,
                fontSize = map[KEY_FONT_SIZE]?.toFloatOrNull() ?: cur.fontSize,
                displayArea = map[KEY_DISPLAY_AREA]?.toFloatOrNull() ?: cur.displayArea,
                speedMultiplier = map[KEY_SPEED]?.toFloatOrNull() ?: cur.speedMultiplier,
                strokeWidth = map[KEY_STROKE]?.toFloatOrNull() ?: cur.strokeWidth,
                hideScroll = map[KEY_HIDE_SCROLL]?.toBooleanStrictOrNull() ?: cur.hideScroll,
                hideTop = map[KEY_HIDE_TOP]?.toBooleanStrictOrNull() ?: cur.hideTop,
                hideBottom = map[KEY_HIDE_BOTTOM]?.toBooleanStrictOrNull() ?: cur.hideBottom,
                hideColored = map[KEY_HIDE_COLORED]?.toBooleanStrictOrNull() ?: cur.hideColored,
                mergeDuplicates = map[KEY_MERGE_DUP]?.toBooleanStrictOrNull() ?: cur.mergeDuplicates,
                boldMode = map[KEY_BOLD_MODE]?.let(DanmakuBoldMode::fromStored) ?: cur.boldMode,
                blockedKeywords = map[KEY_BLOCKED_KEYWORDS]?.let(::decodeBlockedKeywords) ?: cur.blockedKeywords,
                maxOnScreen = map[KEY_MAX_ON_SCREEN]?.toIntOrNull() ?: cur.maxOnScreen,
                sourceOrder = map[KEY_SOURCE_ORDER]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: cur.sourceOrder,
                disabledSourceIds = map[KEY_DISABLED_SOURCES]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                    ?: cur.disabledSourceIds,
            )
        }
    }

    private suspend fun readFromStorage(): DanmakuExtensionSettings {
        val snap = storage.readSnapshot()
        suspend fun str(k: String, d: String = ""): String = snap?.getString(k, d) ?: storage.getString(k, d) ?: d
        suspend fun bool(k: String, d: Boolean): Boolean = snap?.getBoolean(k, d) ?: storage.getBoolean(k, d)
        suspend fun int(k: String, d: Int): Int = snap?.getInt(k, d) ?: storage.getInt(k, d)
        return DanmakuExtensionSettings(
            featureEnabled = bool(KEY_FEATURE_ENABLED, true),
            defaultShow = bool(KEY_DEFAULT_SHOW, true),
            showMatchToast = bool(KEY_SHOW_TOAST, true),
            showTimelineDensity = bool(KEY_SHOW_TIMELINE_DENSITY, true),
            opacity = str(KEY_OPACITY).toFloatOrNull() ?: 1.0f,
            fontSize = str(KEY_FONT_SIZE).toFloatOrNull() ?: 0f,
            displayArea = str(KEY_DISPLAY_AREA).toFloatOrNull() ?: 0.75f,
            speedMultiplier = str(KEY_SPEED).toFloatOrNull() ?: 1.0f,
            strokeWidth = str(KEY_STROKE).toFloatOrNull() ?: 2.0f,
            hideScroll = bool(KEY_HIDE_SCROLL, false),
            hideTop = bool(KEY_HIDE_TOP, false),
            hideBottom = bool(KEY_HIDE_BOTTOM, false),
            hideColored = bool(KEY_HIDE_COLORED, false),
            mergeDuplicates = bool(KEY_MERGE_DUP, true),
            boldMode = DanmakuBoldMode.fromStored(str(KEY_BOLD_MODE, DanmakuBoldMode.AUTO.name)),
            blockedKeywords = decodeBlockedKeywords(str(KEY_BLOCKED_KEYWORDS)),
            maxOnScreen = int(KEY_MAX_ON_SCREEN, 0),
            sourceOrder = str(KEY_SOURCE_ORDER).split(',').map { it.trim() }.filter { it.isNotEmpty() },
            disabledSourceIds = str(KEY_DISABLED_SOURCES).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        ).clamped()
    }

    private suspend fun writeToStorage(s: DanmakuExtensionSettings) {
        storage.edit {
            putBoolean(KEY_FEATURE_ENABLED, s.featureEnabled)
            putBoolean(KEY_DEFAULT_SHOW, s.defaultShow)
            putBoolean(KEY_SHOW_TOAST, s.showMatchToast)
            putBoolean(KEY_SHOW_TIMELINE_DENSITY, s.showTimelineDensity)
            putString(KEY_OPACITY, s.opacity.toString())
            putString(KEY_FONT_SIZE, s.fontSize.toString())
            putString(KEY_DISPLAY_AREA, s.displayArea.toString())
            putString(KEY_SPEED, s.speedMultiplier.toString())
            putString(KEY_STROKE, s.strokeWidth.toString())
            putBoolean(KEY_HIDE_SCROLL, s.hideScroll)
            putBoolean(KEY_HIDE_TOP, s.hideTop)
            putBoolean(KEY_HIDE_BOTTOM, s.hideBottom)
            putBoolean(KEY_HIDE_COLORED, s.hideColored)
            putBoolean(KEY_MERGE_DUP, s.mergeDuplicates)
            putString(KEY_BOLD_MODE, s.boldMode.name)
            putString(KEY_BLOCKED_KEYWORDS, encodeBlockedKeywords(s.blockedKeywords))
            putInt(KEY_MAX_ON_SCREEN, s.maxOnScreen)
            putString(KEY_SOURCE_ORDER, s.sourceOrder.joinToString(","))
            putString(KEY_DISABLED_SOURCES, s.disabledSourceIds.sorted().joinToString(","))
        }
    }

    companion object {
        private val keywordJson = Json { ignoreUnknownKeys = true }
        private val keywordListSerializer = ListSerializer(String.serializer())

        internal fun encodeBlockedKeywords(keywords: List<String>): String =
            if (keywords.isEmpty()) "" else keywordJson.encodeToString(keywordListSerializer, keywords)

        internal fun decodeBlockedKeywords(raw: String): List<String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (trimmed.startsWith("[")) {
                runCatching {
                    return keywordJson.decodeFromString(keywordListSerializer, trimmed)
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                }
            }
            return trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }

        private const val KEY_FEATURE_ENABLED = "dm_feature_enabled"
        private const val KEY_DEFAULT_SHOW = "dm_default_show"
        private const val KEY_SHOW_TOAST = "dm_show_toast"
        private const val KEY_SHOW_TIMELINE_DENSITY = "dm_show_timeline_density"
        private const val KEY_OPACITY = "dm_opacity"
        private const val KEY_FONT_SIZE = "dm_font_size"
        private const val KEY_DISPLAY_AREA = "dm_display_area"
        private const val KEY_SPEED = "dm_speed"
        private const val KEY_STROKE = "dm_stroke"
        private const val KEY_HIDE_SCROLL = "dm_hide_scroll"
        private const val KEY_HIDE_TOP = "dm_hide_top"
        private const val KEY_HIDE_BOTTOM = "dm_hide_bottom"
        private const val KEY_HIDE_COLORED = "dm_hide_colored"
        private const val KEY_MERGE_DUP = "dm_merge_dup"
        private const val KEY_BOLD_MODE = "dm_bold_mode"
        private const val KEY_BLOCKED_KEYWORDS = "dm_blocked_keywords"
        private const val KEY_MAX_ON_SCREEN = "dm_max_on_screen"
        private const val KEY_SOURCE_ORDER = "dm_source_order"
        private const val KEY_DISABLED_SOURCES = "dm_disabled_sources"
    }
}

/** 桥接 `:player-core-spi` 的 [Storage] 到 `:ext-source-spi` 的纯 JVM [SourceKeyValueStore]。 */
internal class HostStorageBridge(private val delegate: Storage) : SourceKeyValueStore {
    override suspend fun getString(key: String, default: String?): String? = delegate.getString(key, default)
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
    override suspend fun edit(block: SourceKeyValueBatch.() -> Unit) {
        delegate.edit {
            val batch = object : SourceKeyValueBatch {
                override fun putString(key: String, value: String) = this@edit.putString(key, value)
                override fun remove(key: String) = this@edit.remove(key)
            }
            block(batch)
        }
    }
}

internal class HostSecretStorageBridge(private val delegate: SecretStorage) : SourceSecretStore {
    override suspend fun getString(key: String): String? = delegate.getString(key)
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
}

internal data class RegisteredDanmakuSource(
    val source: DanmakuSource,
    val kvStore: SourceKeyValueStore,
    val secretStore: SourceSecretStore,
)

/**
 * 通用弹幕源注册表：
 * 自动装配内置 [LocalFileDanmakuSource]（优先级 0）及全部通过 `ServiceLoader<DanmakuSourceFactory>` 发现的第三方源，
 * 为每个源分配隔离存储/缓存目录与统一加密备份闭环。
 */
internal class DanmakuSourceRegistry(
    private val services: ExtensionHostServices,
    private val sharedProxyFlow: StateFlow<String>,
    extraSources: List<DanmakuSource> = emptyList(),
) {
    val localSource: LocalFileDanmakuSource
    private val registeredById = LinkedHashMap<String, RegisteredDanmakuSource>()

    init {
        val localRuntime = createRuntimeContext(LOCAL_DANMAKU_SOURCE_ID)
        localSource = LocalFileDanmakuSource(runtime = localRuntime)
        registeredById[localSource.sourceId] = RegisteredDanmakuSource(localSource, localRuntime.kvStore, localRuntime.secretStore)
        extraSources.forEach(::registerInstance)
        discoverFromServiceLoader()
    }

    private fun isValidSourceId(id: String): Boolean =
        VALID_SOURCE_ID_REGEX.matches(id)

    private fun discoverFromServiceLoader() {
        val loader = DanmakuSourceFactory::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val iterator = try {
            ServiceLoader.load(DanmakuSourceFactory::class.java, loader).iterator()
        } catch (_: Throwable) {
            return
        }
        var consecutiveFailures = 0
        while (consecutiveFailures < MAX_CONSECUTIVE_DISCOVERY_FAILURES) {
            val hasNext = try {
                iterator.hasNext()
            } catch (_: Throwable) {
                consecutiveFailures++
                continue
            }
            if (!hasNext) break
            val factory = try {
                iterator.next()
            } catch (_: Throwable) {
                consecutiveFailures++
                continue
            }
            consecutiveFailures = 0
            val factoryId = runCatching { factory.sourceId }.getOrNull().orEmpty()
            if (!isValidSourceId(factoryId) || factoryId in registeredById) continue
            val runtime = createRuntimeContext(factoryId)
            val created = try {
                factory.create(runtime)
            } catch (_: Throwable) {
                continue
            }
            if (created.sourceId != factoryId) continue
            registeredById[created.sourceId] = RegisteredDanmakuSource(created, runtime.kvStore, runtime.secretStore)
        }
    }

    private fun registerInstance(source: DanmakuSource) {
        if (!isValidSourceId(source.sourceId) || source.sourceId in registeredById) return
        val runtime = createRuntimeContext(source.sourceId)
        registeredById[source.sourceId] = RegisteredDanmakuSource(source, runtime.kvStore, runtime.secretStore)
    }

    private companion object {
        private const val MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8
        private val VALID_SOURCE_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    }

    private fun createRuntimeContext(sourceId: String): SourceRuntimeContext {
        val cleanId = sourceId.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        val kv = HostStorageBridge(NamespacedStorage(services.storage, "src.$cleanId:"))
        val secret = HostSecretStorageBridge(NamespacedSecretStorage(services.secretStorage, "src.$cleanId:"))
        val dir = File(File(services.appFilesDir, "src"), cleanId).apply { mkdirs() }
        return object : SourceRuntimeContext {
            override val sourceId: String = sourceId
            override val kvStore: SourceKeyValueStore = kv
            override val secretStore: SourceSecretStore = secret
            override val cacheDir: File = dir
            override val sharedProxyUrlFlow: StateFlow<String> = sharedProxyFlow
            override fun httpClient(
                insecureOriginUrls: Set<String>,
                followRedirects: Boolean,
                proxyOverride: String?,
            ): HttpClient {
                val proxy = proxyOverride?.takeIf { it.isNotBlank() } ?: sharedProxyFlow.value.takeIf { it.isNotBlank() }
                return if (insecureOriginUrls.isNotEmpty()) {
                    services.httpClientProvider.createOriginScopedTlsClient(insecureOriginUrls, followRedirects, proxy)
                } else {
                    services.httpClientProvider.createStrictClient(followRedirects, proxy)
                }
            }

            override fun evictInsecureOrigin(url: String?) {
                services.httpClientProvider.evictOriginByUrl(url)
            }
        }
    }

    fun allSourcesOrdered(settings: DanmakuExtensionSettings): List<DanmakuSource> {
        val orderIdx = settings.sourceOrder.withIndex().associate { (i, id) -> id to i }
        return registeredById.values.map { it.source }.sortedWith(
            compareBy<DanmakuSource>(
                { orderIdx[it.sourceId] ?: Int.MAX_VALUE },
                { it.defaultPriority },
                { it.sourceId },
            ),
        )
    }

    fun enabledSourcesOrdered(settings: DanmakuExtensionSettings): List<DanmakuSource> =
        allSourcesOrdered(settings).filter { it.sourceId !in settings.disabledSourceIds }

    fun find(sourceId: String): RegisteredDanmakuSource? = registeredById[sourceId]

    suspend fun hydrateAllSourceSettings() {
        for ((_, reg) in registeredById) {
            val schema = reg.source.settingsSchema
            if (schema.isEmpty()) continue
            val snap = SourceSettingsPersistence.load(schema, reg.kvStore, reg.secretStore)
            runSuspendCatching { reg.source.onSettingsChanged(snap.values, snap.secrets) }
        }
    }

    suspend fun loadSourceSettings(sourceId: String): Pair<Map<String, String>, Map<String, String>> {
        val reg = registeredById[sourceId] ?: return emptyMap<String, String>() to emptyMap()
        val snap = SourceSettingsPersistence.load(reg.source.settingsSchema, reg.kvStore, reg.secretStore)
        return snap.values to snap.secrets
    }

    suspend fun saveSourceSettings(
        sourceId: String,
        values: Map<String, String>,
        secrets: Map<String, String>,
    ) {
        val reg = registeredById[sourceId] ?: return
        SourceSettingsPersistence.save(reg.source.settingsSchema, reg.kvStore, reg.secretStore, values, secrets)
        reg.source.onSettingsChanged(values, secrets)
    }

    suspend fun exportBackupData(
        settingsStore: DanmakuExtensionSettingsStore,
        bindingStore: DanmakuBindingStore,
        includeSecrets: Boolean,
    ): ExtensionBackupData {
        val settingsMap = LinkedHashMap<String, String>(settingsStore.exportGeneralSettingsMap())
        val secretsMap = LinkedHashMap<String, String>()
        for ((srcId, reg) in registeredById) {
            val schema = reg.source.settingsSchema
            if (schema.isEmpty()) continue
            val snap = SourceSettingsPersistence.load(schema, reg.kvStore, reg.secretStore)
            snap.values.forEach { (k, v) -> settingsMap["src.$srcId.$k"] = v }
            if (includeSecrets) {
                snap.secrets.forEach { (k, v) ->
                    if (v.isNotBlank()) secretsMap["src.$srcId.$k"] = v
                }
            }
        }
        return ExtensionBackupData(
            schemaVersion = SPI_VERSION,
            settings = settingsMap,
            secrets = secretsMap,
            opaquePayloadJson = bindingStore.exportBackupJson(),
        )
    }

    suspend fun importBackupData(
        settingsStore: DanmakuExtensionSettingsStore,
        bindingStore: DanmakuBindingStore,
        data: ExtensionBackupData,
        includeSecrets: Boolean,
    ) {
        val generalMap = data.settings.filterKeys { !it.startsWith("src.") }
        settingsStore.importGeneralSettingsMap(generalMap)
        for ((srcId, reg) in registeredById) {
            val schema = reg.source.settingsSchema
            if (schema.isEmpty()) continue
            val prefix = "src.$srcId."
            val srcValues = data.settings.entries
                .filter { it.key.startsWith(prefix) }
                .associate { it.key.removePrefix(prefix) to it.value }
            val srcSecrets = if (includeSecrets) {
                data.secrets.entries
                    .filter { it.key.startsWith(prefix) }
                    .associate { it.key.removePrefix(prefix) to it.value }
            } else {
                null
            }
            if (srcValues.isNotEmpty() || !srcSecrets.isNullOrEmpty()) {
                val existing = SourceSettingsPersistence.load(schema, reg.kvStore, reg.secretStore)
                val mergedValues = existing.values + srcValues
                val mergedSecrets = if (srcSecrets != null) existing.secrets + srcSecrets else existing.secrets
                if (reg.source.validateSettings(mergedValues, mergedSecrets).isNotEmpty()) continue
                SourceSettingsPersistence.save(schema, reg.kvStore, reg.secretStore, srcValues, srcSecrets)
                val reloaded = SourceSettingsPersistence.load(schema, reg.kvStore, reg.secretStore)
                reg.source.onSettingsChanged(reloaded.values, reloaded.secrets)
            }
        }
        data.opaquePayloadJson?.let { bindingStore.mergeImportBackupJson(it) }
    }
}
