package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.local.LocalMediaSourceProvider
import io.github.beingnoability.uvuplayer.smb.SmbMediaSourceProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavMediaSourceProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

/**
 * 线程安全的媒体源注册表存储（内置 + `ServiceLoader<MediaSourceProvider>` 动态发现第三方源）；
 * 默认全局单例外，单测可直接构造隔离实例避免交叉污染。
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

    /**
     * 通过标准 [ServiceLoader] 从 `META-INF/services/...MediaSourceProvider` 发现并注册第三方媒体源插件。
     * 带故障隔离与连续 8 次失败熔断保护。
     */
    fun discoverAndRegister(
        classLoader: ClassLoader = MediaSourceProvider::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        onError: ((Throwable) -> Unit)? = null,
    ): List<MediaSourceProvider> {
        val iterator = try {
            ServiceLoader.load(MediaSourceProvider::class.java, classLoader).iterator()
        } catch (e: ServiceConfigurationError) {
            onError?.invoke(e)
            return emptyList()
        } catch (e: LinkageError) {
            onError?.invoke(e)
            return emptyList()
        } catch (e: Exception) {
            onError?.invoke(e)
            return emptyList()
        }
        return discoverFromIterator(iterator, onError)
    }

    fun discoverFromIterator(
        iterator: Iterator<MediaSourceProvider>,
        onError: ((Throwable) -> Unit)? = null,
    ): List<MediaSourceProvider> {
        val discovered = mutableListOf<MediaSourceProvider>()
        var consecutiveFailures = 0
        while (true) {
            val provider = try {
                if (!iterator.hasNext()) break
                iterator.next()
            } catch (e: ServiceConfigurationError) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            } catch (e: LinkageError) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            } catch (e: Exception) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            }
            consecutiveFailures = 0
            val added = try {
                registerIfAbsent(provider)
            } catch (e: Throwable) {
                onError?.invoke(e)
                continue
            }
            if (added) {
                discovered += provider
            }
        }
        return discovered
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
        private const val MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8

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

    fun managedProviders(): List<MediaSourceProvider> = defaultStore.managedProviders()

    fun providersWithSettings(): List<MediaSourceProvider> = defaultStore.providersWithSettings()

    fun register(provider: MediaSourceProvider) = defaultStore.register(provider)

    fun registerIfAbsent(provider: MediaSourceProvider): Boolean = defaultStore.registerIfAbsent(provider)

    fun discoverAndRegister(
        classLoader: ClassLoader = MediaSourceProvider::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        onError: ((Throwable) -> Unit)? = null,
    ): List<MediaSourceProvider> = defaultStore.discoverAndRegister(classLoader, onError)

    fun unregister(providerId: String) = defaultStore.unregister(providerId)

    fun resetToDefaults() = defaultStore.resetToDefaults()
}
