package io.github.beingnoability.uvuplayer.core.network

import android.net.http.X509TrustManagerExtensions
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ValidatedPluginProxy
import io.github.beingnoability.uvuplayer.extension.parsePluginNetworkProxyUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * 全应用唯一 HTTP / TLS 运行时：
 * 物理隔离两套 [ConnectionPool] 与客户端集合：
 * - `strict`：始终使用系统默认 CA 与默认 [javax.net.ssl.HostnameVerifier]，绝不随用户开关降级；
 * - `customTls`：遵循用户显式授权的 [allowCustomInsecure] 策略，策略切换时仅驱逐 `customTls` 连接池，
 *   同时暴露 [rawOkHttpClient] 供 WebDAV Range 流式哈希复用（严禁经过插件代理）；
 * - `proxySlot`：有界单活跃插件代理槽位，使用 [InetSocketAddress.createUnresolved] 零主线程 DNS 解析，
 *   切换代理地址时自动关闭并回收旧连接池。
 */
object AppHttpTlsRuntime : ExtensionHttpClientProvider {
    private val policyLock = Any()

    @Volatile
    private var allowCustomInsecure: Boolean = false

    private val strictConnectionPool = ConnectionPool()
    private val customTlsConnectionPool = ConnectionPool()

    private class ProxyClientSlot(
        val canonicalUrl: String,
        val strictPool: ConnectionPool,
        val customPool: ConnectionPool,
        val strictNoRedirect: HttpClient,
        val strictFollow: HttpClient,
        val customNoRedirect: HttpClient,
        val customFollow: HttpClient,
    ) {
        fun closeQuietly() {
            runCatching { strictNoRedirect.close() }
            runCatching { strictFollow.close() }
            runCatching { customNoRedirect.close() }
            runCatching { customFollow.close() }
            runCatching { strictPool.evictAll() }
            runCatching { customPool.evictAll() }
        }
    }

    @Volatile
    private var activeProxySlot: ProxyClientSlot? = null

    private val systemTrustManager: X509TrustManager by lazy {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: error("无法获取系统默认 X509TrustManager")
    }

    private val strictHostnameVerifier = OkHttpClient().hostnameVerifier

    /**
     * 继承 [X509ExtendedTrustManager]（API 24+）并透传带 hostname 上下文的校验重载，
     * 兼容 `network_security_config.xml` 中 `<domain-config>` 触发的 Android `RootTrustManager` 强校验。
     */
    private val customDelegatingTrustManager: X509TrustManager = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            if (allowCustomInsecure) return
            systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            if (allowCustomInsecure) return
            val ext = systemTrustManager as? X509ExtendedTrustManager
            if (ext != null) ext.checkClientTrusted(chain, authType, socket)
            else systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            if (allowCustomInsecure) return
            val ext = systemTrustManager as? X509ExtendedTrustManager
            if (ext != null) ext.checkClientTrusted(chain, authType, engine)
            else systemTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (allowCustomInsecure) return
            systemTrustManager.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            if (allowCustomInsecure) return
            val ext = systemTrustManager as? X509ExtendedTrustManager
            if (ext != null) ext.checkServerTrusted(chain, authType, socket)
            else systemTrustManager.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            if (allowCustomInsecure) return
            val ext = systemTrustManager as? X509ExtendedTrustManager
            if (ext != null) ext.checkServerTrusted(chain, authType, engine)
            else systemTrustManager.checkServerTrusted(chain, authType)
        }

        @Suppress("unused")
        fun checkServerTrusted(
            chain: Array<X509Certificate>,
            authType: String,
            host: String,
        ): List<X509Certificate> {
            if (allowCustomInsecure) return chain.toList()
            return X509TrustManagerExtensions(systemTrustManager).checkServerTrusted(chain, authType, host)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = systemTrustManager.acceptedIssuers
    }

    private val customDelegatingSslContext: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(customDelegatingTrustManager), null) }
    }

    private val strictNoRedirectClient by lazy { buildStrictClient(followRedirects = false, pool = strictConnectionPool, proxy = null) }
    private val strictFollowClient by lazy { buildStrictClient(followRedirects = true, pool = strictConnectionPool, proxy = null) }
    private val customNoRedirectClient by lazy { buildCustomClient(followRedirects = false, pool = customTlsConnectionPool, proxy = null) }
    private val customFollowClient by lazy { buildCustomClient(followRedirects = true, pool = customTlsConnectionPool, proxy = null) }

    val rawOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().apply { configureCustomTls(this, customTlsConnectionPool, proxy = null) }.build()
    }

    override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient {
        val validated = parsePluginNetworkProxyUrl(proxyUrl) ?: return if (followRedirects) strictFollowClient else strictNoRedirectClient
        val slot = getOrReplaceProxySlot(validated)
        return if (followRedirects) slot.strictFollow else slot.strictNoRedirect
    }

    override fun createCustomTlsClient(followRedirects: Boolean, proxyUrl: String?): HttpClient {
        val validated = parsePluginNetworkProxyUrl(proxyUrl) ?: return if (followRedirects) customFollowClient else customNoRedirectClient
        val slot = getOrReplaceProxySlot(validated)
        return if (followRedirects) slot.customFollow else slot.customNoRedirect
    }

    private fun getOrReplaceProxySlot(validated: ValidatedPluginProxy): ProxyClientSlot {
        val current = activeProxySlot
        if (current != null && current.canonicalUrl == validated.canonicalUrl) return current
        var retired: ProxyClientSlot? = null
        val next = synchronized(policyLock) {
            val again = activeProxySlot
            if (again != null && again.canonicalUrl == validated.canonicalUrl) {
                return@synchronized again
            }
            retired = again
            val proxyType = if (validated.scheme == "socks5") Proxy.Type.SOCKS else Proxy.Type.HTTP
            // 严禁在主线程触发 DNS 解析（防止 NetworkOnMainThreadException）
            val javaProxy = Proxy(proxyType, InetSocketAddress.createUnresolved(validated.host, validated.port))
            val strictPool = ConnectionPool()
            val customPool = ConnectionPool()
            ProxyClientSlot(
                canonicalUrl = validated.canonicalUrl,
                strictPool = strictPool,
                customPool = customPool,
                strictNoRedirect = buildStrictClient(followRedirects = false, pool = strictPool, proxy = javaProxy),
                strictFollow = buildStrictClient(followRedirects = true, pool = strictPool, proxy = javaProxy),
                customNoRedirect = buildCustomClient(followRedirects = false, pool = customPool, proxy = javaProxy),
                customFollow = buildCustomClient(followRedirects = true, pool = customPool, proxy = javaProxy),
            ).also { activeProxySlot = it }
        }
        retired?.closeQuietly()
        return next
    }

    fun setAllowInsecure(allowInsecure: Boolean): Boolean {
        val changed = synchronized(policyLock) {
            if (allowCustomInsecure == allowInsecure) return false
            allowCustomInsecure = allowInsecure
            true
        }
        if (changed) {
            // 仅驱逐自定义域名连接池（含代理自定义连接池），绝不干扰官方 Strict 通道连接复用
            customTlsConnectionPool.evictAll()
            activeProxySlot?.customPool?.evictAll()
        }
        return changed
    }

    fun isCustomInsecureEnabled(): Boolean = allowCustomInsecure

    internal fun inspectIsolationSnapshot(): Pair<ConnectionPool, ConnectionPool> =
        strictConnectionPool to customTlsConnectionPool

    private fun configureCustomTls(builder: OkHttpClient.Builder, pool: ConnectionPool, proxy: Proxy?) {
        builder
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .connectionPool(pool)
            .sslSocketFactory(customDelegatingSslContext.socketFactory, customDelegatingTrustManager)
            .hostnameVerifier { host, session ->
                if (allowCustomInsecure) true else strictHostnameVerifier.verify(host, session)
            }
        if (proxy != null) {
            builder.proxy(proxy)
        }
    }

    private fun buildStrictClient(followRedirects: Boolean, pool: ConnectionPool, proxy: Proxy?): HttpClient = HttpClient(OkHttp) {
        this.followRedirects = followRedirects
        engine {
            config {
                connectTimeout(15, TimeUnit.SECONDS)
                readTimeout(60, TimeUnit.SECONDS)
                writeTimeout(60, TimeUnit.SECONDS)
                connectionPool(pool)
                hostnameVerifier(strictHostnameVerifier)
                if (proxy != null) {
                    proxy(proxy)
                }
            }
        }
    }

    private fun buildCustomClient(followRedirects: Boolean, pool: ConnectionPool, proxy: Proxy?): HttpClient = HttpClient(OkHttp) {
        this.followRedirects = followRedirects
        engine {
            config {
                configureCustomTls(this, pool, proxy)
            }
        }
    }
}
