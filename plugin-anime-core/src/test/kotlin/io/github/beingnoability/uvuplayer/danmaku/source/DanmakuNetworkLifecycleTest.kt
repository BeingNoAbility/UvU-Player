package io.github.beingnoability.uvuplayer.danmaku.source

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class DanmakuNetworkLifecycleTest {
    @Test
    fun `弹弹 API 使用测试自有客户端且关闭后不污染后续用例`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v2/comment/1") { exchange ->
                val body = """{"count":0,"comments":[]}""".encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val httpClient = HttpClient(OkHttp)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val api = DandanplayApi(
                appId = "test",
                appSecret = "secret",
                httpClient = httpClient,
                baseUrl = baseUrl,
            )
            assertEquals(0, api.comment(1).comments.size)
        } finally {
            httpClient.close()
            server.stop(0)
        }
    }
}
