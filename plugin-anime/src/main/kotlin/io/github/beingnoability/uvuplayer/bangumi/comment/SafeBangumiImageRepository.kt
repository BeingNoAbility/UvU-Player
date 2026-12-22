package io.github.beingnoability.uvuplayer.bangumi.comment

import io.github.beingnoability.uvuplayer.bangumi.BangumiImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.bangumiContentImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.bangumiImageRequestHeaders
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageLoader
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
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
                throw SafeBangumiImageException("${policy.label} URL is not allowed")
            }
            initialPolicy == BangumiImageUrlPolicy.AUTO_LOAD
        } else {
            false
        }
        val visited = mutableSetOf<String>()

        repeat(policy.maxRedirects + 1) { hop ->
            if (!visited.add(currentUrl)) {
                throw SafeBangumiImageException("${policy.label} redirect loop detected")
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
                        throw SafeBangumiImageException("${policy.label} request failed: HTTP ${response.status.value}")
                    }
                    val target = resolveBangumiRedirect(currentUrl, location)
                        ?: throw SafeBangumiImageException("${policy.label} redirect URL is invalid")
                    if (policy.validateUrlPolicy) {
                        val targetPolicy = bangumiContentImageUrlPolicy(target, allowedHosts)
                        if (
                            targetPolicy == BangumiImageUrlPolicy.REJECT ||
                            (requireTrustedRedirects && targetPolicy != BangumiImageUrlPolicy.AUTO_LOAD)
                        ) {
                            throw SafeBangumiImageException("${policy.label} redirect target is not allowed")
                        }
                    }
                    if (hop == policy.maxRedirects) {
                        throw SafeBangumiImageException("${policy.label} exceeded maximum redirects")
                    }
                    currentUrl = target
                    return@execute
                }
                if (!response.status.isSuccess()) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label} request failed: HTTP ${response.status.value}")
                }
                val contentType = response.headers[HttpHeaders.ContentType].orEmpty().substringBefore(';').lowercase()
                if (!contentType.startsWith("image/")) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label} response is not an image")
                }
                val declaredLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declaredLength != null && declaredLength > policy.maxBytes) {
                    response.bodyAsChannel().cancel(null)
                    throw SafeBangumiImageException("${policy.label} response exceeds size limit")
                }
                try {
                    loadedBytes = readLimitedImageBytes(response.bodyAsChannel(), policy.maxBytes)
                } catch (_: ImageBytesLimitExceededException) {
                    throw SafeBangumiImageException("${policy.label} response exceeds size limit")
                }
            }
            loadedBytes?.let { return it }
        }
        throw SafeBangumiImageException("${policy.label} exceeded maximum redirects")
    }
}

internal object BangumiImagePools {
    val AVATAR_POLICY = ImageFetchPolicy(
        label = "Avatar",
        maxBytes = 256 * 1024,
        maxEntries = 64,
        maxCacheWeightBytes = Long.MAX_VALUE,
        ttlMillis = 30L * 60L * 1000L,
        maxRedirects = 0,
        acceptHeader = "image/avif,image/webp,image/png,image/jpeg",
        validateUrlPolicy = false,
    )

    val CONTENT_POLICY = ImageFetchPolicy(
        label = "Content image",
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
        val provider = requireNotNull(hostClientProvider) {
            "BangumiImagePools HttpClientProvider has not been initialized via ExtensionHostServices"
        }
        val proxy = activeProxyUrl?.takeIf { it.isNotBlank() }
        val origins = if (allowCustomTls) customTlsOriginUrls else emptySet()
        return if (origins.isNotEmpty()) {
            provider.createOriginScopedTlsClient(origins, followRedirects = false, proxyUrl = proxy)
        } else {
            provider.createStrictClient(followRedirects = false, proxyUrl = proxy)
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

/** Bangumi 评论图片加载器适配器：向平台无关的评论 UI 提供头像/内容图缓存与 URL 策略判定。 */
internal class BangumiCommentImageLoader : CommentImageLoader {
    override suspend fun loadAvatar(url: String, allowCustomTls: Boolean): ByteArray? =
        runSuspendCatching { BangumiImagePools.avatar.load(url, allowCustomTls = allowCustomTls) }.getOrNull()

    override suspend fun loadContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean,
    ): ByteArray = BangumiImagePools.content.load(url, allowedHosts, allowCustomTls = allowCustomTls)

    override suspend fun shouldRestoreContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean,
    ): Boolean = BangumiImagePools.content.shouldRestore(url, allowedHosts, allowCustomTls = allowCustomTls)

    override suspend fun invalidateContentImage(
        url: String,
        allowedHosts: Set<String>,
        allowCustomTls: Boolean,
    ) {
        BangumiImagePools.content.invalidate(url, allowedHosts, allowCustomTls = allowCustomTls)
    }

    override fun evaluateContentImagePolicy(
        url: String,
        allowedHosts: Set<String>,
    ): CommentImageUrlDecision = when (bangumiContentImageUrlPolicy(url, allowedHosts)) {
        BangumiImageUrlPolicy.AUTO_LOAD -> CommentImageUrlDecision.AUTO_LOAD
        BangumiImageUrlPolicy.CLICK_TO_LOAD -> CommentImageUrlDecision.CLICK_TO_LOAD
        BangumiImageUrlPolicy.REJECT -> CommentImageUrlDecision.REJECT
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
