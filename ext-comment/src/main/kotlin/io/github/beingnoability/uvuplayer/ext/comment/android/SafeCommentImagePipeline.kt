package io.github.beingnoability.uvuplayer.ext.comment.android

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.runtime.ExpiringMemoryCache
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress

class SafeCommentImageException(message: String) : Exception(message)

internal data class SafeImageKey(
    val sourceId: String,
    val url: String,
    val insecureOrigins: Set<String>,
    val proxyUrl: String?,
    val headerPolicyVersion: Int,
)

/**
 * 托管式通用防 SSRF 流式评论图片管道（替代进程全局图片缓存单例）：
 * 1. **头像与内容图统一强制启用 HTTPS + 禁私网/回环/CGNAT/链路本地/跨源降级重定向安全校验**（根治 P0 #5 SSRF）；
 * 2. **流式按块增量读入（初始 16 KiB）**，彻底消除 2 MiB 连续大数组堆预分配（根治 P1 #11b）；
 * 3. **缓存键覆盖 `(sourceId, url, insecureOrigins, proxyUrl, headerPolicyVersion)`**，按源策略动态附加防盗链/鉴权头并在跨源重定向时剥离敏感头；
 * 4. 头像池与内容图池物理隔离，支持宿主 `onTrimMemory` 清理与关闭销毁。
 */
class SafeCommentImagePipeline(
    private val httpClientProvider: ExtensionHttpClientProvider,
    private val sharedProxyProvider: () -> String? = { null },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    internal val allowLoopbackForTest: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val avatarPool = Pool(
        label = "Avatar",
        maxBytes = 256 * 1024,
        maxEntries = 64,
        maxWeightBytes = 12L * 1024L * 1024L,
        ttlMillis = 30L * 60L * 1000L,
        maxRedirects = 0,
        acceptHeader = "image/avif,image/webp,image/png,image/jpeg",
    )
    private val contentPool = Pool(
        label = "Content image",
        maxBytes = 2 * 1024 * 1024,
        maxEntries = 32,
        maxWeightBytes = 16L * 1024L * 1024L,
        ttlMillis = 10L * 60L * 1000L,
        maxRedirects = 4,
        acceptHeader = "image/*",
    )

    suspend fun loadAvatar(sourceId: String, url: String, policy: CommentMediaPolicy): ByteArray? =
        runSuspendCatching { avatarPool.load(sourceId, url, policy) }.getOrNull()

    suspend fun loadContentImage(sourceId: String, url: String, policy: CommentMediaPolicy): ByteArray =
        contentPool.load(sourceId, url, policy)

    suspend fun shouldRestoreContentImage(sourceId: String, url: String, policy: CommentMediaPolicy): Boolean =
        contentPool.shouldRestore(sourceId, url, policy)

    suspend fun invalidateContentImage(sourceId: String, url: String, policy: CommentMediaPolicy) {
        contentPool.invalidate(sourceId, url, policy)
    }

    fun evaluateContentImagePolicy(url: String, policy: CommentMediaPolicy): CommentImageUrlDecision {
        if (!isSafeRemoteImageUrl(url, allowHttp = false, allowLoopback = allowLoopbackForTest)) {
            return CommentImageUrlDecision.REJECT
        }
        return policy.evaluateImageUrl(url)
    }

    suspend fun clearAllMemoryCaches() {
        avatarPool.clear()
        contentPool.clear()
    }

    internal suspend fun avatarCacheSize(): Int = avatarPool.size()
    internal suspend fun contentCacheSize(): Int = contentPool.size()

    fun close() {
        scope.cancel()
    }

    private inner class Pool(
        val label: String,
        val maxBytes: Int,
        maxEntries: Int,
        maxWeightBytes: Long,
        ttlMillis: Long,
        val maxRedirects: Int,
        val acceptHeader: String,
    ) {
        private val cache = ExpiringMemoryCache<SafeImageKey, ByteArray>(
            ttlMillis = ttlMillis,
            maxEntries = maxEntries,
            nowMillis = nowMillis,
            maxWeight = maxWeightBytes,
            weightOf = { it.size.toLong() },
        )
        private val slots = Semaphore(MAX_CONCURRENT_IMAGE_LOADS)
        private val mutex = Mutex()
        private val inFlight = mutableMapOf<SafeImageKey, Deferred<ByteArray>>()

        private fun resolveEffectiveProxy(policy: CommentMediaPolicy): String? =
            policy.proxyOverride()?.takeIf { it.isNotBlank() }
                ?: sharedProxyProvider()?.takeIf { it.isNotBlank() }

        private fun makeKey(sourceId: String, url: String, policy: CommentMediaPolicy): SafeImageKey = SafeImageKey(
            sourceId = sourceId,
            url = url,
            insecureOrigins = policy.insecureImageOrigins(),
            proxyUrl = resolveEffectiveProxy(policy),
            headerPolicyVersion = policy.policyVersion,
        )

        suspend fun load(sourceId: String, url: String, policy: CommentMediaPolicy): ByteArray {
            val key = makeKey(sourceId, url, policy)
            val deferred = mutex.withLock {
                inFlight[key] ?: scope.async {
                    try {
                        cache.getOrLoad(key, refresh = false) {
                            slots.withPermit { fetchBytes(url, policy) }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            mutex.withLock { inFlight.remove(key) }
                        }
                    }
                }.also { inFlight[key] = it }
            }
            return deferred.await()
        }

        suspend fun shouldRestore(sourceId: String, url: String, policy: CommentMediaPolicy): Boolean {
            val key = makeKey(sourceId, url, policy)
            return cache.contains(key) || mutex.withLock { inFlight.containsKey(key) }
        }

        suspend fun invalidate(sourceId: String, url: String, policy: CommentMediaPolicy) {
            cache.invalidate(makeKey(sourceId, url, policy))
        }

        suspend fun clear() = cache.clear()
        suspend fun size(): Int = cache.size()

        private suspend fun fetchBytes(initialUrl: String, policy: CommentMediaPolicy): ByteArray {
            // 统一强校验：头像与内容图一律强制 HTTPS + 禁私网/回环/内网 DNS 解析 SSRF
            if (!isSafeRemoteImageUrl(initialUrl, allowHttp = false, allowLoopback = allowLoopbackForTest)) {
                throw SafeCommentImageException("$label URL rejected by SSRF/HTTPS policy")
            }
            val initialDecision = policy.evaluateImageUrl(initialUrl)
            if (initialDecision == CommentImageUrlDecision.REJECT) {
                throw SafeCommentImageException("$label URL rejected by source policy")
            }
            val requireTrustedRedirects = initialDecision == CommentImageUrlDecision.AUTO_LOAD
            val insecureOrigins = policy.insecureImageOrigins()
            val proxy = resolveEffectiveProxy(policy)
            val client: HttpClient = if (insecureOrigins.isNotEmpty()) {
                httpClientProvider.createOriginScopedTlsClient(insecureOrigins, followRedirects = false, proxyUrl = proxy)
            } else {
                httpClientProvider.createStrictClient(followRedirects = false, proxyUrl = proxy)
            }

            var currentUrl = initialUrl
            val initialOrigin = parseOrigin(initialUrl)
            val visited = mutableSetOf<String>()

            repeat(maxRedirects + 1) { hop ->
                if (!visited.add(currentUrl)) {
                    throw SafeCommentImageException("$label redirect loop detected")
                }
                if (!isSafeRemoteImageUrl(currentUrl, allowHttp = false, allowLoopback = allowLoopbackForTest)) {
                    throw SafeCommentImageException("$label redirect target rejected by SSRF/HTTPS policy")
                }
                // 配置显式代理时由代理端完成远端 DNS 解析，跳过本地 DNS 校验（避免代理外 DNS 泄漏与本地污染误杀，保留上方字面量私网/localhost 强拦截）
                if (proxy == null) {
                    assertHostNotPrivateAddress(currentUrl, allowLoopbackForTest)
                }

                val sameOrigin = parseOrigin(currentUrl) == initialOrigin
                val headers = if (sameOrigin) {
                    policy.requestHeaders(currentUrl)
                } else {
                    policy.requestHeaders(currentUrl).filterKeys { key ->
                        val lower = key.trim().lowercase()
                        lower == "user-agent" || lower == "referer" || lower == "accept"
                    }
                }
                var loadedBytes: ByteArray? = null
                client.prepareGet(currentUrl) {
                    header(HttpHeaders.Accept, acceptHeader)
                    headers.forEach { (k, v) -> header(k, v) }
                }.execute { response ->
                    if (response.status.value in 300..399) {
                        val location = response.headers[HttpHeaders.Location]
                        response.bodyAsChannel().cancel(null)
                        if (maxRedirects == 0) {
                            throw SafeCommentImageException("$label redirects disabled (HTTP ${response.status.value})")
                        }
                        val target = resolveSafeRedirect(currentUrl, location)
                            ?: throw SafeCommentImageException("$label invalid or downgraded redirect target")
                        if (!isSafeRemoteImageUrl(target, allowHttp = false, allowLoopback = allowLoopbackForTest)) {
                            throw SafeCommentImageException("$label redirect target blocked by SSRF policy")
                        }
                        val targetDecision = policy.evaluateImageUrl(target)
                        if (targetDecision == CommentImageUrlDecision.REJECT ||
                            (requireTrustedRedirects && targetDecision != CommentImageUrlDecision.AUTO_LOAD)
                        ) {
                            throw SafeCommentImageException("$label redirect target rejected by source policy")
                        }
                        if (hop == maxRedirects) {
                            throw SafeCommentImageException("$label exceeded maximum redirects")
                        }
                        currentUrl = target
                        return@execute
                    }
                    if (!response.status.isSuccess()) {
                        response.bodyAsChannel().cancel(null)
                        throw SafeCommentImageException("$label HTTP ${response.status.value}")
                    }
                    val contentType = response.headers[HttpHeaders.ContentType].orEmpty().substringBefore(';').lowercase()
                    if (!contentType.startsWith("image/")) {
                        response.bodyAsChannel().cancel(null)
                        throw SafeCommentImageException("$label response is not an image")
                    }
                    val declared = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    if (declared != null && declared > maxBytes) {
                        response.bodyAsChannel().cancel(null)
                        throw SafeCommentImageException("$label exceeds size limit")
                    }
                    loadedBytes = readStreamingLimitedImageBytes(response.bodyAsChannel(), maxBytes)
                }
                loadedBytes?.let { return it }
            }
            throw SafeCommentImageException("$label exceeded maximum redirects")
        }
    }

    companion object {
        private const val MAX_CONCURRENT_IMAGE_LOADS = 4
        private const val MAX_URL_LENGTH = 2048
        private const val STREAM_CHUNK_BYTES = 16 * 1024

        internal fun isSafeRemoteImageUrl(
            raw: String,
            allowHttp: Boolean = false,
            allowLoopback: Boolean = false,
        ): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH || '#' in trimmed) return false
            val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return false
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "https" && !(allowHttp && scheme == "http") && !(allowLoopback && scheme == "http")) return false
            if (parsed.user != null || parsed.password != null) return false
            val host = parsed.host.trim().removePrefix("[").removeSuffix("]").lowercase()
            if (host.isBlank()) return false
            if (!allowLoopback && (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local"))) {
                return false
            }
            val isIpLiteral = host.all { it in '0'..'9' || it == '.' } || ':' in host
            if (isIpLiteral) {
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
                if (isForbiddenAddress(addr, allowLoopback, allowBenchmarkRange = false)) return false
            }
            return true
        }

        internal fun assertHostNotPrivateAddress(url: String, allowLoopback: Boolean) {
            val host = runCatching { Url(url).host.trim().removePrefix("[").removeSuffix("]") }.getOrNull().orEmpty()
            if (host.isBlank()) throw SafeCommentImageException("Empty image host")
            val resolved = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return
            for (addr in resolved) {
                // 域名 DNS 解析放行 198.18.0.0/15（兼容 Clash/Mihomo/sing-box TUN Fake-IP 模式），同时继续严格封禁全部私网/回环/CGNAT/链路本地地址
                if (isForbiddenAddress(addr, allowLoopback, allowBenchmarkRange = true)) {
                    throw SafeCommentImageException("Blocked private/loopback image destination")
                }
            }
        }

        internal fun isForbiddenAddress(
            addr: InetAddress,
            allowLoopback: Boolean,
            allowBenchmarkRange: Boolean = false,
        ): Boolean {
            if (allowLoopback && addr.isLoopbackAddress) return false
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return true
            }
            if (addr is Inet4Address) {
                val b = addr.address
                val o0 = b[0].toInt() and 0xFF
                val o1 = b[1].toInt() and 0xFF
                // CGNAT 100.64.0.0/10 & 0.0.0.0/8；benchmark 198.18.0.0/15 仅阻断字面量 IP（域名解析阶段允许 TUN Fake-IP）
                if (o0 == 0 || (o0 == 100 && o1 in 64..127)) return true
                if (!allowBenchmarkRange && o0 == 198 && (o1 == 18 || o1 == 19)) return true
            } else {
                // IPv6 Unique Local fc00::/7
                val b0 = addr.address.firstOrNull()?.toInt()?.and(0xFE) ?: 0
                if (b0 == 0xFC) return true
            }
            return false
        }

        private fun parseOrigin(url: String): String? {
            val parsed = runCatching { Url(url) }.getOrNull() ?: return null
            return "${parsed.protocol.name.lowercase()}://${parsed.host.lowercase()}:${parsed.port}"
        }

        private fun resolveSafeRedirect(baseUrl: String, location: String?): String? {
            val target = location?.trim().orEmpty()
            if (target.isEmpty()) return null
            val base = runCatching { Url(baseUrl) }.getOrNull() ?: return null
            val origin = "${base.protocol.name}://${base.host}${base.port.takeIf { it != 0 && it != base.protocol.defaultPort }?.let { ":$it" }.orEmpty()}"
            val resolved = when {
                target.startsWith("http://", true) || target.startsWith("https://", true) -> target
                target.startsWith("//") -> "${base.protocol.name}:$target"
                target.startsWith('/') -> origin + target
                target.startsWith('?') -> origin + base.encodedPath + target
                else -> origin + base.encodedPath.substringBeforeLast('/', "") + "/" + target
            }
            val parsed = runCatching { Url(resolved) }.getOrNull() ?: return null
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "http" && scheme != "https") return null
            // 严禁 HTTPS -> HTTP 降级
            if (base.protocol.name.equals("https", ignoreCase = true) && scheme != "https") return null
            return resolved.substringBefore('#')
        }

        /** 流式增量读取（初始 16 KiB，按需扩容，绝不预分配 2 MiB 连续堆数组）。 */
        internal suspend fun readStreamingLimitedImageBytes(channel: ByteReadChannel, maxBytes: Int): ByteArray = try {
            val out = ByteArrayOutputStream(STREAM_CHUNK_BYTES.coerceAtMost(maxBytes))
            val chunk = ByteArray(STREAM_CHUNK_BYTES)
            var total = 0
            while (true) {
                val read = channel.readAvailable(chunk, 0, chunk.size)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    throw SafeCommentImageException("Image exceeds maximum size ($maxBytes bytes)")
                }
                out.write(chunk, 0, read)
            }
            out.toByteArray()
        } finally {
            channel.cancel(null)
        }
    }
}
