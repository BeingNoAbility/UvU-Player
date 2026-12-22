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
 * - 挂载每会话初始源 `(scheme, host, port)` 跨源自动剥离 `Authorization` 头的网络拦截器，
 *   支持 OpenList/AList/网盘 302 跳转至 CDN 直链而不泄漏 WebDAV Basic 凭据，且无需旧版额外 0-0 预探测。
 */
object PlaybackOkHttpFactory {

    private const val PLAYBACK_USER_AGENT = "Mozilla/5.0 (Linux; Android) UvUPlayer"

    fun createPlaybackClient(
        initialUrl: String,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
    ): OkHttpClient {
        val follow = redirectPolicy != HttpRedirectPolicy.DENY
        return baseClient.newBuilder()
            .followRedirects(follow)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val reqUrl = req.url.toString()
                if (!webDavUrlsHaveSameOrigin(initialUrl, reqUrl)) {
                    chain.proceed(
                        req.newBuilder()
                            .removeHeader("Authorization")
                            .removeHeader("X-Emby-Token")
                            .removeHeader("X-MediaBrowser-Token")
                            .build(),
                    )
                } else {
                    chain.proceed(req)
                }
            }
            .build()
    }

    @UnstableApi
    fun createDataSourceFactory(
        initialUrl: String,
        headers: Map<String, String>,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
    ): DataSource.Factory {
        val client = createPlaybackClient(initialUrl, redirectPolicy, allowInsecureTls, baseClient)
        return OkHttpDataSource.Factory(client)
            .setUserAgent(PLAYBACK_USER_AGENT)
            .setDefaultRequestProperties(headers)
    }

    fun createRangeByteSource(
        initialUrl: String,
        headers: Map<String, String>,
        knownLength: Long = -1L,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
        allowInsecureTls: Boolean = false,
        baseClient: OkHttpClient = AppHttpTlsRuntime.okHttpClientForOrigin(initialUrl, allowInsecureTls),
    ): MediaByteSource {
        val client = createPlaybackClient(initialUrl, redirectPolicy, allowInsecureTls, baseClient)
        return HttpRangeByteSource(
            client = client,
            url = initialUrl,
            headers = headers,
            knownLength = knownLength,
        )
    }
}
