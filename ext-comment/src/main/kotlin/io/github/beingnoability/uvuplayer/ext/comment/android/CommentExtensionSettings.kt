package io.github.beingnoability.uvuplayer.ext.comment.android

import io.github.beingnoability.uvuplayer.core.platform.NamespacedStorage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.NamespacedSecretStorage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.ext.comment.CommentSource
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch
import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.runtime.SourceSecretStore
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsPersistence
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.SPI_VERSION
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.ServiceLoader

data class CommentExtensionSettings(
    val featureEnabled: Boolean = true,
    val portraitCommentsDefaultExpanded: Boolean = true,
    val defaultSourceId: String = "",
    val disabledSourceIds: Set<String> = emptySet(),
    val networkProxyUrl: String = "",
) {
    fun normalizedProxyUrl(): String? = normalizePluginNetworkProxyUrl(networkProxyUrl)?.takeIf { it.isNotEmpty() }

    fun clamped(): CommentExtensionSettings = copy(
        defaultSourceId = defaultSourceId.trim(),
        disabledSourceIds = disabledSourceIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        networkProxyUrl = normalizePluginNetworkProxyUrl(networkProxyUrl).orEmpty(),
    )
}

internal class CommentExtensionSettingsStore(
    private val storage: Storage,
    scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(CommentExtensionSettings())
    val state: StateFlow<CommentExtensionSettings> = mutableState.asStateFlow()

    val sharedProxyFlow: StateFlow<String> = state
        .map { it.normalizedProxyUrl().orEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, "")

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

    suspend fun ensureLoaded(): CommentExtensionSettings {
        loaded.await()
        return mutableState.value
    }

    suspend fun update(transform: (CommentExtensionSettings) -> CommentExtensionSettings): CommentExtensionSettings {
        loaded.await()
        return mutex.withLock {
            val next = transform(mutableState.value).clamped()
            mutableState.value = next
            writeToStorage(next)
            next
        }
    }

    fun exportGeneralSettingsMap(s: CommentExtensionSettings = mutableState.value): Map<String, String> = mapOf(
        KEY_FEATURE_ENABLED to s.featureEnabled.toString(),
        KEY_PORTRAIT_EXPANDED to s.portraitCommentsDefaultExpanded.toString(),
        KEY_DEFAULT_SOURCE_ID to s.defaultSourceId,
        KEY_DISABLED_SOURCES to s.disabledSourceIds.sorted().joinToString(","),
        KEY_PROXY_URL to s.networkProxyUrl,
    )

    suspend fun importGeneralSettingsMap(map: Map<String, String>) {
        if (map.isEmpty()) return
        update { cur ->
            cur.copy(
                featureEnabled = map[KEY_FEATURE_ENABLED]?.toBooleanStrictOrNull() ?: cur.featureEnabled,
                portraitCommentsDefaultExpanded = map[KEY_PORTRAIT_EXPANDED]?.toBooleanStrictOrNull()
                    ?: cur.portraitCommentsDefaultExpanded,
                defaultSourceId = map[KEY_DEFAULT_SOURCE_ID]?.trim() ?: cur.defaultSourceId,
                disabledSourceIds = map[KEY_DISABLED_SOURCES]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                    ?: cur.disabledSourceIds,
                networkProxyUrl = map[KEY_PROXY_URL]?.let { normalizePluginNetworkProxyUrl(it) } ?: cur.networkProxyUrl,
            )
        }
    }

    private suspend fun readFromStorage(): CommentExtensionSettings {
        val snap = storage.readSnapshot()
        suspend fun str(k: String, d: String = ""): String = snap?.getString(k, d) ?: storage.getString(k, d) ?: d
        suspend fun bool(k: String, d: Boolean): Boolean = snap?.getBoolean(k, d) ?: storage.getBoolean(k, d)
        return CommentExtensionSettings(
            featureEnabled = bool(KEY_FEATURE_ENABLED, true),
            portraitCommentsDefaultExpanded = bool(KEY_PORTRAIT_EXPANDED, true),
            defaultSourceId = str(KEY_DEFAULT_SOURCE_ID),
            disabledSourceIds = str(KEY_DISABLED_SOURCES).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            networkProxyUrl = str(KEY_PROXY_URL),
        ).clamped()
    }

    private suspend fun writeToStorage(s: CommentExtensionSettings) {
        storage.edit {
            putBoolean(KEY_FEATURE_ENABLED, s.featureEnabled)
            putBoolean(KEY_PORTRAIT_EXPANDED, s.portraitCommentsDefaultExpanded)
            putString(KEY_DEFAULT_SOURCE_ID, s.defaultSourceId)
            putString(KEY_DISABLED_SOURCES, s.disabledSourceIds.sorted().joinToString(","))
            putString(KEY_PROXY_URL, s.networkProxyUrl)
        }
    }

    companion object {
        private const val KEY_FEATURE_ENABLED = "cm_feature_enabled"
        private const val KEY_PORTRAIT_EXPANDED = "cm_portrait_expanded"
        private const val KEY_DEFAULT_SOURCE_ID = "cm_default_source_id"
        private const val KEY_DISABLED_SOURCES = "cm_disabled_sources"
        private const val KEY_PROXY_URL = "cm_proxy_url"
    }
}

internal class HostCommentStorageBridge(private val delegate: Storage) : SourceKeyValueStore {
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

internal class HostCommentSecretStorageBridge(private val delegate: SecretStorage) : SourceSecretStore {
    override suspend fun getString(key: String): String? = delegate.getString(key)
    override suspend fun putString(key: String, value: String) = delegate.putString(key, value)
    override suspend fun remove(key: String) = delegate.remove(key)
}

internal data class RegisteredCommentSource(
    val source: CommentSource,
    val kvStore: SourceKeyValueStore,
    val secretStore: SourceSecretStore,
)

/**
 * 通用评论源注册表：
 * 通过 `ServiceLoader<CommentSourceFactory>` 发现全部评论源，为每个源分配隔离存储/密钥/缓存目录，
 * 托管声明式 Schema 设置持久化与自动加密备份闭环。
 */
internal class CommentSourceRegistry(
    private val services: ExtensionHostServices,
    private val sharedProxyFlow: StateFlow<String>,
    extraSources: List<CommentSource> = emptyList(),
) {
    private val registeredById = LinkedHashMap<String, RegisteredCommentSource>()

    init {
        extraSources.forEach(::registerInstance)
        discoverFromServiceLoader()
    }

    private fun isValidSourceId(id: String): Boolean =
        VALID_SOURCE_ID_REGEX.matches(id)

    private fun discoverFromServiceLoader() {
        val loader = CommentSourceFactory::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val iterator = try {
            ServiceLoader.load(CommentSourceFactory::class.java, loader).iterator()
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
            registeredById[created.sourceId] = RegisteredCommentSource(created, runtime.kvStore, runtime.secretStore)
        }
    }

    private fun registerInstance(source: CommentSource) {
        if (!isValidSourceId(source.sourceId) || source.sourceId in registeredById) return
        val runtime = createRuntimeContext(source.sourceId)
        registeredById[source.sourceId] = RegisteredCommentSource(source, runtime.kvStore, runtime.secretStore)
    }

    private companion object {
        private const val MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8
        private val VALID_SOURCE_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    }

    private fun createRuntimeContext(sourceId: String): SourceRuntimeContext {
        val cleanId = sourceId.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        val kv = HostCommentStorageBridge(NamespacedStorage(services.storage, "src.$cleanId:"))
        val secret = HostCommentSecretStorageBridge(NamespacedSecretStorage(services.secretStorage, "src.$cleanId:"))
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

    suspend fun hydrateAllSourceSettings() {
        for ((_, reg) in registeredById) {
            val schema = reg.source.settingsSchema
            if (schema.isEmpty()) continue
            val snap = SourceSettingsPersistence.load(schema, reg.kvStore, reg.secretStore)
            runCatching { reg.source.onSettingsChanged(snap.values, snap.secrets) }
        }
    }

    fun allSourcesOrdered(): List<CommentSource> =
        registeredById.values.map { it.source }.sortedWith(
            compareBy<CommentSource>({ it.defaultPriority }, { it.sourceId }),
        )

    fun enabledSourcesOrdered(settings: CommentExtensionSettings): List<CommentSource> =
        allSourcesOrdered().filter { it.sourceId !in settings.disabledSourceIds }

    fun resolveDefaultSource(settings: CommentExtensionSettings): CommentSource? {
        val enabled = enabledSourcesOrdered(settings)
        if (enabled.isEmpty()) return null
        if (settings.defaultSourceId.isNotBlank()) {
            enabled.firstOrNull { it.sourceId == settings.defaultSourceId }?.let { return it }
        }
        return enabled.first()
    }

    fun find(sourceId: String): RegisteredCommentSource? = registeredById[sourceId]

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

    suspend fun clearAllSourceMemoryCaches() {
        registeredById.values.forEach { reg ->
            runCatching { reg.source.clearMemoryCache() }
        }
    }

    fun closeAll() {
        registeredById.values.forEach { reg ->
            runCatching { reg.source.close() }
        }
    }

    suspend fun exportBackupData(
        settingsStore: CommentExtensionSettingsStore,
        bindingStore: CommentBindingStore,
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
        settingsStore: CommentExtensionSettingsStore,
        bindingStore: CommentBindingStore,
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
