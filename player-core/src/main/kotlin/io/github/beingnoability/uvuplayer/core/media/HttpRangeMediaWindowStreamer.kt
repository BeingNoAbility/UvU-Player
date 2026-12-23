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

/**
 * 共享有界 HTTP Range 切片流读取器（供 `WebDavMediaSourceProvider` 与 `ExternalMediaSourceProvider` 共用）：
 * 遵守 `PlaybackOkHttpFactory` 重定向策略（跨源剥离自定义头、禁止 HTTPS 降级），支持协程取消即中断底层 Socket。
 */
internal object HttpRangeMediaWindowStreamer {

    suspend fun stream(
        url: String,
        headers: Map<String, String>,
        hintSize: Long?,
        offset: Long,
        maxBytes: Long,
        allowInsecureTls: Boolean = false,
        redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
        baseClient: OkHttpClient? = null,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) return@withContext null
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return@withContext null
        }

        val rangeHeader = if (offset < 0L) {
            if (offset == Long.MIN_VALUE) return@withContext null
            "bytes=-${-offset}"
        } else {
            "bytes=$offset-${offset + maxBytes - 1}"
        }
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Range", rangeHeader)
        for ((k, v) in headers) {
            requestBuilder.header(k, v)
        }
        val request = requestBuilder.build()

        val client = if (baseClient != null) {
            PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = url,
                redirectPolicy = redirectPolicy,
                allowInsecureTls = allowInsecureTls,
                baseClient = baseClient,
                headers = headers,
            )
        } else {
            PlaybackOkHttpFactory.createPlaybackClient(
                initialUrl = url,
                redirectPolicy = redirectPolicy,
                allowInsecureTls = allowInsecureTls,
                headers = headers,
            )
        }

        val call = client.newCall(request)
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
                    ?: hintSize?.takeIf { it > 0L }
                    ?: (if (resp.code == 200) totalFromLen else null)
                val skipBytes = if (resp.code == 200) {
                    if (offset < 0L) {
                        val sz = totalSize ?: return@withContext null
                        (sz + offset).coerceAtLeast(0L)
                    } else {
                        offset
                    }
                } else {
                    0L
                }
                val readBytes = StreamingPrefixHasher.streamInputStream(
                    input = resp.body.byteStream(),
                    skipBytes = skipBytes,
                    maxBytes = maxBytes,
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
