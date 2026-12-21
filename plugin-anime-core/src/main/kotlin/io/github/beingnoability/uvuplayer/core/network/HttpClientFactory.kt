package io.github.beingnoability.uvuplayer.core.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.TimeUnit

const val APP_USER_AGENT = "UvU-Player/0.2.3 (github.com/BeingNoAbility/UvU-Player)"

private val defaultStrictHttpClient: HttpClient by lazy {
    HttpClient(OkHttp) {
        followRedirects = false
        engine {
            config {
                connectTimeout(15, TimeUnit.SECONDS)
                readTimeout(60, TimeUnit.SECONDS)
                writeTimeout(60, TimeUnit.SECONDS)
            }
        }
    }
}

/**
 * 供纯 JVM 单元测试与独立调用方使用的无状态严格 TLS 默认客户端；
 * Android 运行时一律由宿主通过 `ExtensionHostServices.httpClientProvider` 注入统一连接池。
 */
fun createStrictHttpClient(): HttpClient = defaultStrictHttpClient
