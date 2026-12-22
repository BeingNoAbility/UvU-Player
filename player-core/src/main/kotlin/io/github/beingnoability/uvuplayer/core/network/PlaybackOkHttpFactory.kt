package io.github.beingnoability.uvuplayer.core.network

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.webdav.webDavUrlsHaveSameOrigin
import okhttp3.OkHttpClient

/**
 * 播放专用 OkHttp 客户端与 Media3 DataSource 工厂：
 * - 基于 [AppHttpTlsRuntime.okHttpClientForOrigin] 派生（严格 CA 或单连接 `(host, port)` 源级隔离客户端）；
 * - 强制 `followSslRedirects(false)` 严禁 HTTPS→HTTP 协议降级；
 * - 接入标准 RFC 7616 HTTP Digest 认证器与同源 `nonce` 复用拦截器（兼容仅 Digest NAS/路由器）；
 * - 挂载每会话初始源 `(scheme, host, port)` 跨源自动剥离敏感头（`Authorization` / `Cookie` / Token 类自定义头）
 *   同时保留 `User-Agent` / `Referer` 等网盘 CDN 必需头的网络拦截器，支持 302 跳转 CDN 直链而不泄漏凭据。
 */
object PlaybackOkHttpFactory {

    internal const val PLAYBACK_USER_AGENT = "Mozilla/5.0 (Linux; Android) UvUPlayer"

    fun createPlaybackClient(
        initialUrl: String,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
        headers: Map<String, String> = emptyMap(),
        digestCredentials: HttpDigestCredentials? = HttpDigestSession.extractBasicCredentials(headers),
        onCrossOriginRedirect: ((redirectedUrl: String) -> Unit)? = null,
    ): OkHttpClient {
        val follow = redirectPolicy != HttpRedirectPolicy.DENY
        val digestSession = digestCredentials?.let { HttpDigestSession(it) }
        val builder = baseClient.newBuilder()
            .followRedirects(follow)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val reqUrl = req.url.toString()
                if (!webDavUrlsHaveSameOrigin(initialUrl, reqUrl)) {
                    onCrossOriginRedirect?.invoke(reqUrl)
                    val stripped = req.newBuilder()
                    for (headerName in req.headers.names()) {
                        if (HttpDigestSession.isCrossOriginSensitiveHeader(headerName)) {
                            stripped.removeHeader(headerName)
                        }
                    }
                    chain.proceed(stripped.build())
                } else {
                    val currentAuth = req.header("Authorization")
                    if (digestSession != null &&
                        digestSession.hasChallenge() &&
                        (currentAuth == null || currentAuth.startsWith("Basic ", ignoreCase = true))
                    ) {
                        val target = HttpDigestSession.buildOkHttpRequestTarget(req)
                        val digestHeader = digestSession.buildAuthorizationHeader(req.method, target)
                        if (digestHeader != null) {
                            return@addNetworkInterceptor chain.proceed(
                                req.newBuilder().header("Authorization", digestHeader).build(),
                            )
                        }
                    }
                    chain.proceed(req)
                }
            }
        if (digestSession != null) {
            builder.authenticator(digestSession.createOkHttpAuthenticator(initialUrl))
        }
        return builder.build()
    }

    @UnstableApi
    fun createDataSourceFactory(
        initialUrl: String,
        headers: Map<String, String>,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
        onCrossOriginRedirect: ((redirectedUrl: String) -> Unit)? = null,
    ): DataSource.Factory {
        val client = createPlaybackClient(
            initialUrl = initialUrl,
            redirectPolicy = redirectPolicy,
            allowInsecureTls = allowInsecureTls,
            baseClient = baseClient,
            headers = headers,
            onCrossOriginRedirect = onCrossOriginRedirect,
        )
        // Media3 OkHttpDataSource 的 setUserAgent 会覆盖 defaultRequestProperties 里的 User-Agent，故在此显式优先提取用户自定义 UA
        val customUserAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
        val nonUaHeaders = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        return OkHttpDataSource.Factory(client)
            .setUserAgent(customUserAgent ?: PLAYBACK_USER_AGENT)
            .setDefaultRequestProperties(nonUaHeaders)
    }

    fun createRangeByteSource(
        initialUrl: String,
        headers: Map<String, String>,
        knownLength: Long = -1L,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
    ): MediaByteSource {
        val client = createPlaybackClient(
            initialUrl = initialUrl,
            redirectPolicy = redirectPolicy,
            allowInsecureTls = allowInsecureTls,
            baseClient = baseClient,
            headers = headers,
        )
        return HttpRangeByteSource(
            client = client,
            url = initialUrl,
            headers = headers,
            knownLength = knownLength,
        )
    }
}
