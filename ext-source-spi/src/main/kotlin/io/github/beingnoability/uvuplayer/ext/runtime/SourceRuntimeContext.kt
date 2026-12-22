package io.github.beingnoability.uvuplayer.ext.runtime

import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * 扩展源应用级长生命周期运行时上下文（由 `:ext-danmaku` / `:ext-comment` 桥接宿主服务构造）。
 * 单集播放会话期能力（媒体窗口读取、单飞指纹缓存、旁挂文件读取）严格挂于单集匹配上下文而非本对象。
 */
interface SourceRuntimeContext {
    val sourceId: String
    val kvStore: SourceKeyValueStore
    val secretStore: SourceSecretStore
    val cacheDir: File
    val sharedProxyUrlFlow: StateFlow<String>
        get() = EMPTY_PROXY_FLOW

    fun httpClient(
        insecureOriginUrls: Set<String> = emptySet(),
        followRedirects: Boolean = false,
        proxyOverride: String? = null,
    ): HttpClient

    fun evictInsecureOrigin(url: String?) {}

    companion object {
        private val EMPTY_PROXY_FLOW: StateFlow<String> = MutableStateFlow("").asStateFlow()
    }
}
