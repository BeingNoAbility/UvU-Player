package io.github.beingnoability.uvuplayer.bangumi.comment

import io.github.beingnoability.uvuplayer.bangumi.BangumiImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.bangumiContentImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.bangumiImageRequestHeaders
import io.github.beingnoability.uvuplayer.core.network.createStrictHttpClient
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class ImageFetchPolicy(
    val label: String,
    val maxBytes: Int,
    val maxEntries: Int,
    val maxCacheWeightBytes: Long,
    val ttlMillis: Long,
    val maxRedirects: Int,
    val acceptHeader: String,
    val validateUrlPolicy: Boolean,
)

/**
 * 参数化 Bangumi 安全图片加载与内存缓存仓库：
 * - 统一承载头像池与内容图片池的限流（`Semaphore(4)`）、并发去重（`activeLoads`）、
 *   内容类型与大小硬上限校验、`strict`/`customTls` 客户端与缓存键隔离；
 * - 头像池与内容图片池分别实例化为独立缓存池，避免大内容图驱逐头像缓存。
 */
internal class SafeBangumiImageRepository(
    private val policy: ImageFetchPolicy,
    private val clientSelector: (allowCustomTls: Boolean) -> HttpClient,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val cache = CommentMemoryCache<SafeImageKey, ByteArray>(
        ttlMillis = policy.ttlMillis,
        maxEntries = policy.maxEntries,
        maxWeight = policy.maxCacheWeightBytes,
        weightOf = { it.size.toLong() },
        nowMillis = nowMillis,
    )
    private val loadSlots = Semaphore(MAX_CONCURRENT_IMAGE_LOADS)
    private val loaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    private val activeLoads = mutableMapOf<SafeImageKey, Deferred<ByteArray>>()

    suspend fun load(
        url: String,
        allowedHosts: Set<String> = emptySet(),
        allowCustomTls: Boolean = false,
    ): ByteArray {
        val key = cacheKey(url, allowedHosts, allowCustomTls)
        val deferred = loadMutex.withLock {
            activeLoads[key] ?: loaderScope.async {
                try {
                    cache.getOrLoad(key, refresh = false) {
                        loadSlots.withPermit { fetchBytes(url, allowedHosts, allowCustomTls) }
                    }
                } finally {
                    withContext(NonCancellable) {
                        loadMutex.withLock { activeLoads.remove(key) }
                    }
                }
            }.also { activeLoads[key] = it }
        }
        return deferred.await()
    }

    suspend fun shouldRestore(
        url: String,
        allowedHosts: Set<String> = emptySet(),
        allowCustomTls: Boolean = false,
    ): Boolean {
        val key = cacheKey(url, allowedHosts, allowCustomTls)
        return cache.contains(key) || loadMutex.withLock { activeLoads.containsKey(key) }
    }

    suspend fun invalidate(
        url: String,
        allowedHosts: Set<String> = emptySet(),
        allowCustomTls: Boolean = false,
    ) {
        cache.invalidate(cacheKey(url, allowedHosts, allowCustomTls))
    }

    suspend fun clearMemoryCache() {
        cache.clear()
    }

    internal suspend fun cacheSize(): Int = cache.size()

    private fun cacheKey(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean,
    ): SafeImageKey = SafeImageKey(
        url = url,
        allowedHosts = allowedHosts.map { it.lowercase() }.distinct().sorted(),
        allowCustomTls = allowCustomTls,
    )

    private suspend fun fetchBytes(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean,
    ): ByteArray {
        val client = clientSelector(allowCustomTls)
        var currentUrl = url
        val requireTrustedRedirects = if (policy.validateUrlPolicy) {
            val initialPolicy = bangumiContentImageUrlPolicy(currentUrl, allowedHosts)
            if (initialPolicy == BangumiImageUrlPolicy.REJECT) {
                throw SafeBangumiImageException("${policy.label}地址不允许加载")
            }
            initialPolicy == BangumiImageUrlPolicy.AUTO_LOAD
        } else {
            false
        }
        val visited = mutableSetOf<String>()

        repeat(policy.maxRedirects + 1) { hop ->
            if (!visited.add(currentUrl)) {
                throw SafeBangumiImageException("${policy.label}重定向形成循环")
            }
            var loadedBytes: ByteArray? = null
            client.prepareGet(currentUrl) {
                header(HttpHeaders.Accept, policy.acceptHeader)
                bangumiImageRequestHeaders(currentUrl).forEach { (k, v) -> header(k, v) }
            }.execute { response ->
                if (response.status.value in 300..399) {
                    val location = response.headers[HttpHeaders.Location]
                    response.bodyAsChannel().cancel(null)
                    if (policy.maxRedirects == 0) {
                        throw SafeBangumiImageException("${policy.label}请求失败：HTTP ${response.status.value}")
                    }
                    val target = resolveBangumiRedirect(currentUrl, location)
                        ?: throw SafeBangumiImageException("${policy.label}重定向地址无效")
                    if (policy.validateUrlPolicy) {
                        val targetPolicy = bangumiContentImageUrlPolicy(target, allowedHosts)
                        if (
                            targetPolicy == BangumiImageUrlPolicy.REJECT ||
                            (requireTrustedRedirects && targetPolicy != BangumiImageUrlPolicy.AUTO_LOAD)
                        ) {
                            throw SafeBangumiImageException("${policy.label}重定向目标不允许加载")
                        }
                    }
                    if (hop == policy.maxRedirects) {
                        throw SafeBangumiImageException("${policy.label}重定向次数超过上限")
                    }
                    currentUrl = target
                    return@execute
                }
                if (!response.status.isSuccess()) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label}请求失败：HTTP ${response.status.value}")
                }
                val contentType = response.headers[HttpHeaders.ContentType].orEmpty().substringBefore(';').lowercase()
                if (!contentType.startsWith("image/")) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label}响应不是图片")
                }
                val declaredLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declaredLength != null && declaredLength > policy.maxBytes) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label}响应超过大小上限")
                }
                try {
                    loadedBytes = readLimitedImageBytes(response.bodyAsChannel(), policy.maxBytes)
                } catch (_: ImageBytesLimitExceededException) {
                    throw SafeBangumiImageException("${policy.label}响应超过大小上限")
                }
            }
            loadedBytes?.let { return it }
        }
        throw SafeBangumiImageException("${policy.label}重定向次数超过上限")
    }
}

internal object BangumiImagePools {
    val AVATAR_POLICY = ImageFetchPolicy(
        label = "头像",
        maxBytes = 256 * 1024,
        maxEntries = 64,
        maxCacheWeightBytes = Long.MAX_VALUE,
        ttlMillis = 30L * 60L * 1000L,
        maxRedirects = 0,
        acceptHeader = "image/avif,image/webp,image/png,image/jpeg",
        validateUrlPolicy = false,
    )

    val CONTENT_POLICY = ImageFetchPolicy(
        label = "内容图片",
        maxBytes = 2 * 1024 * 1024,
        maxEntries = 32,
        maxCacheWeightBytes = 16L * 1024L * 1024L,
        ttlMillis = 10L * 60L * 1000L,
        maxRedirects = 4,
        acceptHeader = "image/*",
        validateUrlPolicy = true,
    )

    @Volatile
    private var hostClientProvider: ExtensionHttpClientProvider? = null

    @Volatile
    private var activeProxyUrl: String? = null

    @Volatile
    private var customTlsOriginUrls: Set<String> = emptySet()

    private fun selectClient(allowCustomTls: Boolean): HttpClient {
        val provider = hostClientProvider
        val proxy = activeProxyUrl?.takeIf { it.isNotBlank() }
        val origins = if (allowCustomTls) customTlsOriginUrls else emptySet()
        return when {
            provider != null && origins.isNotEmpty() ->
                provider.createOriginScopedTlsClient(origins, followRedirects = false, proxyUrl = proxy)
            provider != null -> provider.createStrictClient(followRedirects = false, proxyUrl = proxy)
            else -> createStrictHttpClient()
        }
    }

    val avatar = SafeBangumiImageRepository(AVATAR_POLICY, ::selectClient)
    val content = SafeBangumiImageRepository(CONTENT_POLICY, ::selectClient)

    fun configureHttpClientProvider(provider: ExtensionHttpClientProvider) {
        hostClientProvider = provider
    }

    fun configureProxyUrl(proxyUrl: String?) {
        activeProxyUrl = proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun configureCustomTlsOrigins(origins: Set<String>) {
        customTlsOriginUrls = origins
    }

    suspend fun clearAllMemoryCaches() {
        avatar.clearMemoryCache()
        content.clearMemoryCache()
    }
}

private data class SafeImageKey(
    val url: String,
    val allowedHosts: List<String>,
    val allowCustomTls: Boolean,
)

private fun resolveBangumiRedirect(baseUrl: String, location: String?): String? {
    val target = location?.trim().orEmpty()
    if (target.isEmpty()) return null
    val base = runCatching { Url(baseUrl) }.getOrNull() ?: return null
    val origin = "${base.protocol.name}://${base.host}${base.port.takeIf { it != 0 }?.let { ":$it" }.orEmpty()}"
    val resolved = when {
        target.startsWith("http://", true) || target.startsWith("https://", true) -> target
        target.startsWith("//") -> "${base.protocol.name}:$target"
        target.startsWith('/') -> origin + normalizeBangumiPath(target)
        target.startsWith('?') -> origin + base.encodedPath + target
        else -> {
            val directory = base.encodedPath.substringBeforeLast('/', missingDelimiterValue = "") + "/"
            origin + normalizeBangumiPath(directory + target)
        }
    }
    val parsed = runCatching { Url(resolved) }.getOrNull() ?: return null
    if (parsed.protocol.name !in setOf("http", "https")) return null
    if (base.protocol.name == "https" && parsed.protocol.name != "https") return null
    return resolved.substringBefore('#')
}

private fun normalizeBangumiPath(value: String): String {
    val suffixIndex = listOf(value.indexOf('?'), value.indexOf('#')).filter { it >= 0 }.minOrNull() ?: value.length
    val rawPath = value.substring(0, suffixIndex)
    val suffix = value.substring(suffixIndex)
    val segments = mutableListOf<String>()
    rawPath.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments += segment
        }
    }
    return "/" + segments.joinToString("/") + suffix
}

internal suspend fun readLimitedImageBytes(channel: ByteReadChannel, maxBytes: Int): ByteArray = try {
    val bytes = ByteArray(maxBytes + 1)
    var total = 0
    while (total < bytes.size) {
        val read = channel.readAvailable(bytes, total, bytes.size - total)
        if (read <= 0) break
        total += read
    }
    if (total > maxBytes) throw ImageBytesLimitExceededException()
    bytes.copyOf(total)
} finally {
    channel.cancel(null)
}

internal class ImageBytesLimitExceededException : Exception()

internal class SafeBangumiImageException(message: String) : Exception(message)

private const val MAX_CONCURRENT_IMAGE_LOADS = 4
