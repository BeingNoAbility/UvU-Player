package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavMediaSourceProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 线程安全的媒体源注册表存储；默认全局单例外，单测可直接构造隔离实例避免交叉污染。
 */
class MediaSourceRegistryStore(
    private val defaultProvidersFactory: () -> List<MediaSourceProvider> = ::defaultBuiltInProviders,
) {
    private val lock = Any()
    private val registered = linkedMapOf<String, MediaSourceProvider>()
    private var defaultsInitialized = false
    private val _providers = MutableStateFlow<List<MediaSourceProvider>>(emptyList())
    private val providersStateFlow = _providers.asStateFlow()
    val providers: StateFlow<List<MediaSourceProvider>>
        get() = synchronized(lock) {
            ensureDefaultsLocked()
            providersStateFlow
        }

    private fun ensureDefaultsLocked() {
        if (defaultsInitialized) return
        defaultsInitialized = true
        defaultProvidersFactory().forEach { provider ->
            registered.putIfAbsent(provider.providerId, provider)
        }
        _providers.value = registered.values.toList()
    }

    fun allProviders(): List<MediaSourceProvider> = synchronized(lock) {
        ensureDefaultsLocked()
        registered.values.toList()
    }

    fun find(providerId: String): MediaSourceProvider? = synchronized(lock) {
        ensureDefaultsLocked()
        registered[providerId]
            ?: registered.values.firstOrNull { it.handlesProvider(providerId) }
    }

    fun findByMediaLocator(
        mediaKey: String?,
        contentUri: String?,
        providerId: String? = null,
    ): MediaSourceProvider? {
        if (!providerId.isNullOrBlank()) {
            return find(providerId)
        }
        return allProviders().firstOrNull { it.matchesLocator(mediaKey, contentUri) }
            ?: find(ExternalMediaSourceProvider.PROVIDER_ID)
    }

    fun registeredRemoteFdSchemes(): Set<String> = synchronized(lock) {
        ensureDefaultsLocked()
        buildSet {
            add("content")
            registered.values.forEach { provider ->
                provider.remoteFdScheme
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(::add)
            }
        }
    }

    fun managedProviders(): List<MediaSourceProvider> =
        allProviders().filter { it.addChoices.isNotEmpty() }

    fun providersWithSettings(): List<MediaSourceProvider> =
        allProviders().filter { !it.settingsCategoryTitle.isNullOrBlank() }

    fun register(provider: MediaSourceProvider) {
        synchronized(lock) {
            ensureDefaultsLocked()
            registered[provider.providerId] = provider
            _providers.value = registered.values.toList()
        }
    }

    fun registerIfAbsent(provider: MediaSourceProvider): Boolean = synchronized(lock) {
        ensureDefaultsLocked()
        if (provider.providerId in registered) return@synchronized false
        registered[provider.providerId] = provider
        _providers.value = registered.values.toList()
        true
    }

    fun unregister(providerId: String) {
        synchronized(lock) {
            ensureDefaultsLocked()
            registered.remove(providerId)
            _providers.value = registered.values.toList()
        }
    }

    fun resetToDefaults() {
        synchronized(lock) {
            registered.clear()
            defaultsInitialized = false
            ensureDefaultsLocked()
        }
    }

    companion object {
        fun inferProviderIdFromLocator(
            mediaKey: String?,
            contentUri: String?,
        ): String = MediaSourceRegistry.findByMediaLocator(mediaKey, contentUri)?.providerId
            ?: ExternalMediaSourceProvider.PROVIDER_ID

        private fun defaultBuiltInProviders(): List<MediaSourceProvider> = listOf(
            WebDavMediaSourceProvider(),
            SmbMediaSourceProvider(),
            LocalMediaSourceProvider(),
            ExternalMediaSourceProvider(),
        )
    }
}

/** 进程级媒体源统一注册中心。 */
object MediaSourceRegistry {
    private val defaultStore = MediaSourceRegistryStore()

    val providers: StateFlow<List<MediaSourceProvider>>
        get() = defaultStore.providers

    fun allProviders(): List<MediaSourceProvider> = defaultStore.allProviders()

    fun find(providerId: String): MediaSourceProvider? = defaultStore.find(providerId)

    fun findByMediaLocator(
        mediaKey: String?,
        contentUri: String?,
        providerId: String? = null,
    ): MediaSourceProvider? = defaultStore.findByMediaLocator(mediaKey, contentUri, providerId)

    fun registeredRemoteFdSchemes(): Set<String> = defaultStore.registeredRemoteFdSchemes()

    fun managedProviders(): List<MediaSourceProvider> = defaultStore.managedProviders()

    fun providersWithSettings(): List<MediaSourceProvider> = defaultStore.providersWithSettings()

    fun register(provider: MediaSourceProvider) = defaultStore.register(provider)

    fun registerIfAbsent(provider: MediaSourceProvider): Boolean = defaultStore.registerIfAbsent(provider)

    fun unregister(providerId: String) = defaultStore.unregister(providerId)

    fun resetToDefaults() = defaultStore.resetToDefaults()
}
