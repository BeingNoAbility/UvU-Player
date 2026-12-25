package io.github.beingnoability.uvuplayer.core.network

import android.net.http.X509TrustManagerExtensions
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ValidatedPluginProxy
import io.github.beingnoability.uvuplayer.extension.isPluginLoopbackHost
import io.github.beingnoability.uvuplayer.extension.parsePluginNetworkProxyUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** HTTPS 严格源级标识 `(normalizedHost, port)`，用于按单连接/单镜像隔离自签证书放行。 */
data class TlsAuthority(
    val host: String,
    val port: Int,
)

/** 解析 HTTPS URL 的规范 `(host, port)`；非 `https://` 或非法地址返回 `null`。 */
fun parseHttpsAuthority(url: String?): TlsAuthority? {
    val trimmed = url?.trim().orEmpty()
    if (!trimmed.startsWith("https://", ignoreCase = true)) return null
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (!parsed.isHttps) return null
    val normalizedHost = normalizeTlsHost(parsed.host)
    if (normalizedHost.isEmpty() || parsed.port !in 1..65535) return null
    return TlsAuthority(host = normalizedHost, port = parsed.port)
}

/** 解析任意 HTTP/HTTPS URL 的规范 `(host, port)`，用于用户显式授权的自定义镜像源校验。 */
internal fun parseHttpOrHttpsAuthority(url: String?): TlsAuthority? {
    val trimmed = url?.trim().orEmpty()
    if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
        return null
    }
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    val normalizedHost = normalizeTlsHost(parsed.host)
    if (normalizedHost.isEmpty() || parsed.port !in 1..65535) return null
    return TlsAuthority(host = normalizedHost, port = parsed.port)
}

/**
 * 插件流量默认强制 HTTPS 拦截器：
 * - `https://` 始终放行；
 * - `http://` 仅放行本机回环（localhost / 127.0.0.1 / ::1）或用户显式授权的自定义镜像 `(host, port)`；
 * - 其余明文 HTTP 请求立即阻断，防止第三方插件明文泄露凭据或遭中间人劫持。
 */
internal fun createPluginHttpsEnforcementInterceptor(
    allowedCleartextAuthorities: Set<TlsAuthority> = emptySet(),
): Interceptor = Interceptor { chain ->
    val request = chain.request()
    val url = request.url
    if (!url.isHttps) {
        val normalizedHost = normalizeTlsHost(url.host)
        val authority = TlsAuthority(normalizedHost, url.port)
        if (!isPluginLoopbackHost(normalizedHost) && authority !in allowedCleartextAuthorities) {
            throw IOException("Cleartext HTTP blocked for extension request (only HTTPS, localhost loopback, or explicitly allowed mirror permitted): ${url.host}")
        }
    }
    chain.proceed(request)
}

internal fun normalizeTlsHost(raw: String): String {
    val clean = raw.trim().removePrefix("[").removeSuffix("]").lowercase()
    if (':' in clean) {
        runCatching { InetAddress.getByName(clean).hostAddress?.lowercase() }
            .getOrNull()
            ?.let { return it }
    }
    return clean
}

/**
 * 单向防 HTTPS -> HTTP 协议降级网络拦截器：
 * - 允许 `http://` -> `https://` 协议升级（如局域网 OpenList/AList 302 跳转网盘 HTTPS CDN）；
 * - 严格阻断任意 `https://` -> `http://` 3xx 重定向降级，防止 TLS 会话降级泄漏凭据或被劫持。
 */
internal fun createNoHttpsDowngradeInterceptor(): Interceptor = Interceptor { chain ->
    val request = chain.request()
    val response = chain.proceed(request)
    if (request.url.isHttps && response.code in REDIRECT_STATUS_CODES) {
        val location = response.header("Location")
        val target = location?.let { request.url.resolve(it) }
        if (target != null && !target.isHttps) {
            response.close()
            throw IOException("HTTPS-to-HTTP redirect downgrade blocked: ${target.host}")
        }
    }
    response
}

private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

/**
 * 全应用唯一 HTTP / TLS 运行时（严格源级 `(host, port)` 隔离）：
 * - `strict`：始终使用系统默认 CA 与默认 [javax.net.ssl.HostnameVerifier]，绝不放行任何自签证书；
 * - `originScoped`：仅对调用方显式声明的 `(host, port)` 集合放行自签证书与主机名校验，
 *   302 跳转至同主机异端口或公网 CDN 时自动恢复 100% 严格系统 CA 校验；
 * - 有界 **LRU(max = 8)** 源级客户端槽位，共享单一 `customTlsConnectionPool` 与 `customTlsDispatcher`，
 *   编辑/删除连接时可通过 [evictOrigin] 立即驱逐旧连接池并关闭对应 Ktor 客户端；
 * - `proxySlots`：有界 **LRU(max = 4)** 插件代理槽位，支持多扩展/多源异构代理并发不互杀，
 *   使用 [InetSocketAddress.createUnresolved] 零主线程 DNS 解析。
 */
object AppHttpTlsRuntime : ExtensionHttpClientProvider {
    private const val MAX_ORIGIN_CLIENT_SLOTS = 8
    private const val MAX_PROXY_SLOTS = 4

    private val policyLock = Any()

    private val strictConnectionPool = ConnectionPool()
    private val customTlsConnectionPool = ConnectionPool()
    private val customTlsDispatcher = Dispatcher()
    private val noHttpsDowngradeInterceptor = createNoHttpsDowngradeInterceptor()

    private data class OriginClientCacheKey(
        val authorities: Set<TlsAuthority>,
        val allowedCleartextAuthorities: Set<TlsAuthority>,
        val enforceHttps: Boolean,
        val proxyCanonicalUrl: String?,
    )

    private class OriginClientSlot(
        val okHttpClient: OkHttpClient,
        val ktorNoRedirect: HttpClient,
        val ktorFollow: HttpClient,
    ) {
        fun closeQuietly() {
            runCatching { ktorNoRedirect.close() }
            runCatching { ktorFollow.close() }
        }
    }

    private class ProxyClientSlot(
        val canonicalUrl: String,
        val javaProxy: Proxy,
        val strictPool: ConnectionPool,
        val customPool: ConnectionPool,
        val strictNoRedirect: HttpClient,
        val strictFollow: HttpClient,
        val pluginHttpsStrictNoRedirect: HttpClient,
        val pluginHttpsStrictFollow: HttpClient,
    ) {
        fun closeQuietly() {
            runCatching { strictNoRedirect.close() }
            runCatching { strictFollow.close() }
            runCatching { pluginHttpsStrictNoRedirect.close() }
            runCatching { pluginHttpsStrictFollow.close() }
            runCatching { strictPool.evictAll() }
            runCatching { customPool.evictAll() }
        }
    }

    private val proxySlots = LinkedHashMap<String, ProxyClientSlot>(8, 0.75f, true)

    private val originSlots = LinkedHashMap<OriginClientCacheKey, OriginClientSlot>(16, 0.75f, true)

    private val systemTrustManager: X509TrustManager by lazy {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: error("Unable to obtain system default X509TrustManager")
    }

    private val strictHostnameVerifier = OkHttpClient().hostnameVerifier

    private val strictNoRedirectClient by lazy {
        buildStrictClient(followRedirects = false, pool = strictConnectionPool, proxy = null, enforceHttps = false)
    }
    private val strictFollowClient by lazy {
        buildStrictClient(followRedirects = true, pool = strictConnectionPool, proxy = null, enforceHttps = false)
    }
    private val pluginHttpsStrictNoRedirectClient by lazy {
        buildStrictClient(followRedirects = false, pool = strictConnectionPool, proxy = null, enforceHttps = true)
    }
    private val pluginHttpsStrictFollowClient by lazy {
        buildStrictClient(followRedirects = true, pool = strictConnectionPool, proxy = null, enforceHttps = true)
    }

    val rawStrictOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .connectionPool(strictConnectionPool)
            .hostnameVerifier(strictHostnameVerifier)
            .build()
    }

    /**
     * 获取面向指定 [url] 的 OkHttpClient：
     * - [allowInsecureTls] 为 false 或非 `https://` 时直接返回全局严格客户端；
     * - 为 true 时返回仅放行该 `(host, port)` 的有界 LRU 源级客户端。
     */
    fun okHttpClientForOrigin(url: String, allowInsecureTls: Boolean): OkHttpClient {
        if (!allowInsecureTls) return rawStrictOkHttpClient
        val authority = parseHttpsAuthority(url) ?: return rawStrictOkHttpClient
        return getOrCreateOriginSlot(
            authorities = setOf(authority),
            allowedCleartextAuthorities = emptySet(),
            enforceHttps = false,
            validatedProxy = null,
        ).okHttpClient
    }

    override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
        createStrictClientInternal(followRedirects = followRedirects, proxyUrl = proxyUrl, enforceHttps = false)

    internal fun createPluginStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient =
        createStrictClientInternal(followRedirects = followRedirects, proxyUrl = proxyUrl, enforceHttps = true)

    private fun createStrictClientInternal(
        followRedirects: Boolean,
        proxyUrl: String?,
        enforceHttps: Boolean,
    ): HttpClient {
        val validated = parsePluginNetworkProxyUrl(proxyUrl)
            ?: return when {
                enforceHttps && followRedirects -> pluginHttpsStrictFollowClient
                enforceHttps -> pluginHttpsStrictNoRedirectClient
                followRedirects -> strictFollowClient
                else -> strictNoRedirectClient
            }
        val slot = getOrCreateProxySlot(validated)
        return when {
            enforceHttps && followRedirects -> slot.pluginHttpsStrictFollow
            enforceHttps -> slot.pluginHttpsStrictNoRedirect
            followRedirects -> slot.strictFollow
            else -> slot.strictNoRedirect
        }
    }

    override fun createOriginScopedTlsClient(
        insecureOriginUrls: Set<String>,
        followRedirects: Boolean,
        proxyUrl: String?,
    ): HttpClient = createOriginScopedClientInternal(
        insecureOriginUrls = insecureOriginUrls,
        followRedirects = followRedirects,
        proxyUrl = proxyUrl,
        enforceHttps = false,
    )

    internal fun createPluginOriginScopedTlsClient(
        insecureOriginUrls: Set<String>,
        followRedirects: Boolean,
        proxyUrl: String?,
    ): HttpClient = createOriginScopedClientInternal(
        insecureOriginUrls = insecureOriginUrls,
        followRedirects = followRedirects,
        proxyUrl = proxyUrl,
        enforceHttps = true,
    )

    private fun createOriginScopedClientInternal(
        insecureOriginUrls: Set<String>,
        followRedirects: Boolean,
        proxyUrl: String?,
        enforceHttps: Boolean,
    ): HttpClient {
        val authorities = insecureOriginUrls.mapNotNull(::parseHttpsAuthority).toSet()
        val cleartextAuthorities = if (enforceHttps) {
            insecureOriginUrls
                .filter { it.trim().startsWith("http://", ignoreCase = true) }
                .mapNotNull(::parseHttpOrHttpsAuthority)
                .toSet()
        } else {
            emptySet()
        }
        if (authorities.isEmpty() && cleartextAuthorities.isEmpty()) {
            return createStrictClientInternal(
                followRedirects = followRedirects,
                proxyUrl = proxyUrl,
                enforceHttps = enforceHttps,
            )
        }
        val validatedProxy = parsePluginNetworkProxyUrl(proxyUrl)
        val slot = getOrCreateOriginSlot(
            authorities = authorities,
            allowedCleartextAuthorities = cleartextAuthorities,
            enforceHttps = enforceHttps,
            validatedProxy = validatedProxy,
        )
        return if (followRedirects) slot.ktorFollow else slot.ktorNoRedirect
    }

    /** 编辑或删除 WebDAV 连接 / 修改自签策略时调用，立即驱逐关联源槽位与闲置自定义连接池。 */
    fun evictOrigin(authority: TlsAuthority) {
        val retired = mutableListOf<OriginClientSlot>()
        val activeProxies: List<ProxyClientSlot>
        synchronized(policyLock) {
            val iterator = originSlots.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (authority in entry.key.authorities || authority in entry.key.allowedCleartextAuthorities) {
                    retired += entry.value
                    iterator.remove()
                }
            }
            activeProxies = proxySlots.values.toList()
        }
        retired.forEach { it.closeQuietly() }
        customTlsConnectionPool.evictAll()
        activeProxies.forEach { it.customPool.evictAll() }
    }

    override fun evictOriginByUrl(url: String?) {
        parseHttpOrHttpsAuthority(url)?.let(::evictOrigin)
    }

    internal fun evictAllOriginScopedClientsForTest() {
        val retired: List<OriginClientSlot>
        val activeProxies: List<ProxyClientSlot>
        synchronized(policyLock) {
            retired = originSlots.values.toList()
            originSlots.clear()
            activeProxies = proxySlots.values.toList()
        }
        retired.forEach { it.closeQuietly() }
        customTlsConnectionPool.evictAll()
        activeProxies.forEach { it.customPool.evictAll() }
    }

    internal fun evictAllProxySlotsForTest() {
        val retiredProxies: List<ProxyClientSlot>
        val retiredOrigins = mutableListOf<OriginClientSlot>()
        synchronized(policyLock) {
            retiredProxies = proxySlots.values.toList()
            proxySlots.clear()
            val iterator = originSlots.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.proxyCanonicalUrl != null) {
                    retiredOrigins += entry.value
                    iterator.remove()
                }
            }
        }
        retiredOrigins.forEach { it.closeQuietly() }
        retiredProxies.forEach { it.closeQuietly() }
    }

    internal fun originSlotCountForTest(): Int = synchronized(policyLock) { originSlots.size }

    internal fun proxySlotCountForTest(): Int = synchronized(policyLock) { proxySlots.size }

    internal fun inspectIsolationSnapshot(): Pair<ConnectionPool, ConnectionPool> =
        strictConnectionPool to customTlsConnectionPool

    private fun getOrCreateOriginSlot(
        authorities: Set<TlsAuthority>,
        allowedCleartextAuthorities: Set<TlsAuthority>,
        enforceHttps: Boolean,
        validatedProxy: ValidatedPluginProxy?,
    ): OriginClientSlot {
        val proxySlot = validatedProxy?.let(::getOrCreateProxySlot)
        val key = OriginClientCacheKey(
            authorities = authorities,
            allowedCleartextAuthorities = allowedCleartextAuthorities,
            enforceHttps = enforceHttps,
            proxyCanonicalUrl = proxySlot?.canonicalUrl,
        )
        var evicted: OriginClientSlot? = null
        val slot = synchronized(policyLock) {
            originSlots[key]?.let { return@synchronized it }
            val pool = proxySlot?.customPool ?: customTlsConnectionPool
            val created = buildOriginSlot(
                authorities = authorities,
                allowedCleartextAuthorities = allowedCleartextAuthorities,
                enforceHttps = enforceHttps,
                pool = pool,
                proxy = proxySlot?.javaProxy,
            )
            originSlots[key] = created
            if (originSlots.size > MAX_ORIGIN_CLIENT_SLOTS) {
                val eldest = originSlots.entries.iterator()
                if (eldest.hasNext()) {
                    evicted = eldest.next().value
                    eldest.remove()
                }
            }
            created
        }
        evicted?.closeQuietly()
        return slot
    }

    private fun getOrCreateProxySlot(validated: ValidatedPluginProxy): ProxyClientSlot {
        var evictedProxy: ProxyClientSlot? = null
        val evictedOriginSlots = mutableListOf<OriginClientSlot>()
        val slot = synchronized(policyLock) {
            proxySlots[validated.canonicalUrl]?.let { return@synchronized it }
            val proxyType = if (validated.scheme == "socks5") Proxy.Type.SOCKS else Proxy.Type.HTTP
            // 严禁在主线程触发 DNS 解析（防止 NetworkOnMainThreadException）
            val javaProxy = Proxy(proxyType, InetSocketAddress.createUnresolved(validated.host, validated.port))
            val strictPool = ConnectionPool()
            val customPool = ConnectionPool()
            val created = ProxyClientSlot(
                canonicalUrl = validated.canonicalUrl,
                javaProxy = javaProxy,
                strictPool = strictPool,
                customPool = customPool,
                strictNoRedirect = buildStrictClient(followRedirects = false, pool = strictPool, proxy = javaProxy, enforceHttps = false),
                strictFollow = buildStrictClient(followRedirects = true, pool = strictPool, proxy = javaProxy, enforceHttps = false),
                pluginHttpsStrictNoRedirect = buildStrictClient(followRedirects = false, pool = strictPool, proxy = javaProxy, enforceHttps = true),
                pluginHttpsStrictFollow = buildStrictClient(followRedirects = true, pool = strictPool, proxy = javaProxy, enforceHttps = true),
            )
            proxySlots[validated.canonicalUrl] = created
            if (proxySlots.size > MAX_PROXY_SLOTS) {
                val eldest = proxySlots.entries.iterator()
                if (eldest.hasNext()) {
                    val removed = eldest.next().value
                    evictedProxy = removed
                    eldest.remove()
                    val originIt = originSlots.entries.iterator()
                    while (originIt.hasNext()) {
                        val entry = originIt.next()
                        if (entry.key.proxyCanonicalUrl == removed.canonicalUrl) {
                            evictedOriginSlots += entry.value
                            originIt.remove()
                        }
                    }
                }
            }
            created
        }
        evictedOriginSlots.forEach { it.closeQuietly() }
        evictedProxy?.closeQuietly()
        return slot
    }

    private fun buildOriginSlot(
        authorities: Set<TlsAuthority>,
        allowedCleartextAuthorities: Set<TlsAuthority>,
        enforceHttps: Boolean,
        pool: ConnectionPool,
        proxy: Proxy?,
    ): OriginClientSlot {
        val trustManager = OriginScopedTrustManager(authorities, systemTrustManager)
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }
        val baseBuilder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .connectionPool(pool)
            .dispatcher(customTlsDispatcher)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { host, session ->
                val peerPort = session.peerPort
                if (peerPort > 0 && TlsAuthority(normalizeTlsHost(host), peerPort) in authorities) {
                    true
                } else {
                    strictHostnameVerifier.verify(host, session)
                }
            }
        if (enforceHttps) {
            // Application interceptor fails fast before DNS/TCP on initial cleartext URLs;
            // Network interceptor re-checks every redirect hop so an allowed cleartext host cannot redirect to a public http:// host.
            val httpsInterceptor = createPluginHttpsEnforcementInterceptor(allowedCleartextAuthorities)
            baseBuilder.addInterceptor(httpsInterceptor)
            baseBuilder.addNetworkInterceptor(httpsInterceptor)
        }
        if (proxy != null) {
            baseBuilder.proxy(proxy)
        }
        val baseOkHttp = baseBuilder.build()
        // 使用 preconfigured 共享同一个 ConnectionPool 与 Dispatcher，确保驱逐槽位调用 Ktor.close() 不会关闭共享线程池；
        // follow 分支允许 HTTP -> HTTPS 协议升级，同时通过 noHttpsDowngradeInterceptor 严格阻断 HTTPS -> HTTP 降级。
        val noRedirectOkHttp = baseOkHttp.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val followOkHttp = baseOkHttp.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor(noHttpsDowngradeInterceptor)
            .build()
        val ktorNoRedirect = HttpClient(OkHttp) {
            this.followRedirects = false
            engine { preconfigured = noRedirectOkHttp }
        }
        val ktorFollow = HttpClient(OkHttp) {
            this.followRedirects = true
            engine { preconfigured = followOkHttp }
        }
        return OriginClientSlot(
            okHttpClient = baseOkHttp,
            ktorNoRedirect = ktorNoRedirect,
            ktorFollow = ktorFollow,
        )
    }

    private fun buildStrictClient(
        followRedirects: Boolean,
        pool: ConnectionPool,
        proxy: Proxy?,
        enforceHttps: Boolean,
    ): HttpClient = HttpClient(OkHttp) {
        this.followRedirects = followRedirects
        engine {
            config {
                connectTimeout(15, TimeUnit.SECONDS)
                readTimeout(60, TimeUnit.SECONDS)
                writeTimeout(60, TimeUnit.SECONDS)
                followRedirects(followRedirects)
                followSslRedirects(followRedirects)
                if (followRedirects) {
                    addNetworkInterceptor(noHttpsDowngradeInterceptor)
                }
                connectionPool(pool)
                hostnameVerifier(strictHostnameVerifier)
                if (enforceHttps) {
                    val httpsInterceptor = createPluginHttpsEnforcementInterceptor()
                    addInterceptor(httpsInterceptor)
                    addNetworkInterceptor(httpsInterceptor)
                }
                if (proxy != null) {
                    proxy(proxy)
                }
            }
        }
    }

    /**
     * 仅在能拿到明确 `(peerHost, peerPort)` 的 [Socket]/[SSLEngine] 重载中按白名单放行自签证书；
     * 2 参无上下文重载与 Android 无端口 3 参 `(chain, authType, host: String)` 重载始终严格委托系统 CA，
     * 杜绝同主机异端口或 302 跳转第三方域名发生证书校验降级。
     */
    // AUDIT: 仅对用户显式勾选允许自签证书的精确 (host, port) 放行，全仓唯一 X509TrustManager 子类
    @android.annotation.SuppressLint("CustomX509TrustManager")
    private class OriginScopedTrustManager(
        private val allowedAuthorities: Set<TlsAuthority>,
        private val delegate: X509TrustManager,
    ) : X509ExtendedTrustManager() {

        private fun isAllowedPeer(host: String?, port: Int): Boolean {
            if (host.isNullOrBlank() || port !in 1..65535) return false
            return TlsAuthority(normalizeTlsHost(host), port) in allowedAuthorities
        }

        private fun resolveSocketPeer(socket: Socket?): Pair<String?, Int> {
            if (socket == null) return null to -1
            val session = (socket as? SSLSocket)?.handshakeSession
            val host = session?.peerHost?.takeIf { it.isNotBlank() }
                ?: (socket.remoteSocketAddress as? InetSocketAddress)?.hostString
                ?: socket.inetAddress?.hostAddress
            val port = session?.peerPort?.takeIf { it in 1..65535 } ?: socket.port
            return host to port
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            delegate.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            val ext = delegate as? X509ExtendedTrustManager
            if (ext != null) ext.checkClientTrusted(chain, authType, socket)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            val ext = delegate as? X509ExtendedTrustManager
            if (ext != null) ext.checkClientTrusted(chain, authType, engine)
            else delegate.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            delegate.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            val (host, port) = resolveSocketPeer(socket)
            if (isAllowedPeer(host, port)) return
            val ext = delegate as? X509ExtendedTrustManager
            if (ext != null) ext.checkServerTrusted(chain, authType, socket)
            else delegate.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            val host = engine?.handshakeSession?.peerHost?.takeIf { it.isNotBlank() } ?: engine?.peerHost
            val port = engine?.handshakeSession?.peerPort?.takeIf { it in 1..65535 } ?: engine?.peerPort ?: -1
            if (isAllowedPeer(host, port)) return
            val ext = delegate as? X509ExtendedTrustManager
            if (ext != null) ext.checkServerTrusted(chain, authType, engine)
            else delegate.checkServerTrusted(chain, authType)
        }

        // AUDIT: Android X509TrustManagerExtensions reflection ABI
        @Suppress("unused")
        fun checkServerTrusted(
            chain: Array<X509Certificate>,
            authType: String,
            host: String,
        ): List<X509Certificate> {
            // 无端口信息，严禁放行，始终严格委托系统 CA 校验
            return X509TrustManagerExtensions(delegate).checkServerTrusted(chain, authType, host)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
    }
}
