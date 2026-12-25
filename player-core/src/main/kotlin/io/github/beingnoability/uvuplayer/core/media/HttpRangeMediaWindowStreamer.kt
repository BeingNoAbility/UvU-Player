package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class HttpRangeStreamRequest(
    val url: String,
    val headers: Map<String, String>,
    val hintSize: Long?,
    val offset: Long,
    val maxBytes: Long,
    val allowInsecureTls: Boolean = false,
    val redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
    val baseClient: OkHttpClient? = null,
)

/**
 * 共享有界 HTTP Range 切片流读取器（供 `WebDavMediaSourceProvider` 与 `ExternalMediaSourceProvider` 共用）：
 * 遵守 `PlaybackOkHttpFactory` 重定向策略（跨源剥离自定义头、禁止 HTTPS 降级），支持协程取消即中断底层 Socket。
 */
internal object HttpRangeMediaWindowStreamer {

    suspend fun stream(
        request: HttpRangeStreamRequest,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        if (request.maxBytes <= 0L) return@withContext null
        if (!request.url.startsWith("http://", ignoreCase = true) &&
            !request.url.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }

        val rangeHeader = if (request.offset < 0L) {
            if (request.offset == Long.MIN_VALUE) return@withContext null
            "bytes=-${-request.offset}"
        } else {
            "bytes=${request.offset}-${request.offset + request.maxBytes - 1}"
        }
        val requestBuilder = Request.Builder()
            .url(request.url)
            .header("Range", rangeHeader)
        for ((k, v) in request.headers) {
            requestBuilder.header(k, v)
        }
        val httpRequest = requestBuilder.build()

        val client = if (request.baseClient != null) {
            PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = request.url,
                redirectPolicy = request.redirectPolicy,
                allowInsecureTls = request.allowInsecureTls,
                baseClient = request.baseClient,
                headers = request.headers,
            )
        } else {
            PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = request.url,
                redirectPolicy = request.redirectPolicy,
                allowInsecureTls = request.allowInsecureTls,
                headers = request.headers,
            )
        }

        val call = client.newCall(httpRequest)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            val response = call.execute()
            response.use { resp ->
                if (resp.code !in 200..299) return@withContext null
                val totalFromRange = StreamingPrefixHasher.parseContentRangeTotal(resp.header("Content-Range"))
                val totalFromLen = resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                val totalSize = totalFromRange
                    ?: request.hintSize?.takeIf { it > 0L }
                    ?: (if (resp.code == 200) totalFromLen else null)
                val skipBytes = if (resp.code == 200) {
                    if (request.offset < 0L) {
                        val sz = totalSize ?: return@withContext null
                        (sz + request.offset).coerceAtLeast(0L)
                    } else {
                        request.offset
                    }
                } else {
                    0L
                }
                val readBytes = StreamingPrefixHasher.streamInputStream(
                    input = resp.body.byteStream(),
                    skipBytes = skipBytes,
                    maxBytes = request.maxBytes,
                    onChunk = onChunk,
                )
                call.cancel()
                if (readBytes <= 0L) null else MediaWindowReadResult(bytesRead = readBytes, totalSizeBytes = totalSize)
            }
        } catch (cancelled: CancellationException) {
            call.cancel()
            throw cancelled
        } catch (_: Throwable) {
            call.cancel()
            null
        } finally {
            cancelHandle?.dispose()
        }
    }
}
