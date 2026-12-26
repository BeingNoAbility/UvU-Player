package io.github.beingnoability.uvuplayer.core.media3

import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession
import java.io.FileNotFoundException

/**
 * 面向 WebDAV 302 签名直链续链与 SMB 瞬时断网自愈的 Media3 [LoadErrorHandlingPolicy]：
 * - 同源认证失败（首帧前未发生跨源 302 的 401/403）、404 或本地/SAF 文件缺失/无权限快速失败，不让用户傻等 5~6 秒；
 * - 跨源 302 CDN 直链过期（401/403/410）允许最多 2 次快速回源重试（300ms / 1000ms），触发 OkHttp 重访规范 WebDAV URL 获取新直链；
 * - SMB / 网络瞬时 IO 断开采用有界指数退避（500ms / 1000ms / 2000ms / 3000ms），但对文件不存在/无权限等语义错误立即失败。
 */
@UnstableApi
internal class UvuLoadErrorHandlingPolicy(
    private val sourceKind: MediaSourceKind,
    private val isRedirectedOrStarted: () -> Boolean,
) : DefaultLoadErrorHandlingPolicy() {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        resolveRetryDelayMs(
            exception = loadErrorInfo.exception,
            errorCount = loadErrorInfo.errorCount,
        )

    internal fun resolveRetryDelayMs(
        exception: Throwable,
        errorCount: Int,
        httpResponseCode: Int? = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode,
    ): Long {
        if (exception is ParserException ||
            exception is FileDataSource.FileDataSourceException ||
            exception is ContentDataSource.ContentDataSourceException ||
            exception is Loader.UnexpectedLoaderException ||
            exception is HttpDataSource.CleartextNotPermittedException ||
            isNonRetryableLocalAccessError(exception)
        ) {
            return C.TIME_UNSET
        }

        if (httpResponseCode != null) {
            return when (httpResponseCode) {
                401, 403, 410 -> {
                    if (sourceKind == MediaSourceKind.WEBDAV && isRedirectedOrStarted() && errorCount <= 2) {
                        if (errorCount == 1) 300L else 1_000L
                    } else {
                        C.TIME_UNSET
                    }
                }
                429, in 500..599 -> {
                    if (errorCount <= 3) HTTP_TRANSIENT_BACKOFF_MS[errorCount - 1] else C.TIME_UNSET
                }
                else -> C.TIME_UNSET
            }
        }

        if (sourceKind == MediaSourceKind.SMB) {
            if (!SmbPlaybackSession.isConnectionResettableError(exception)) {
                return C.TIME_UNSET
            }
            return if (errorCount <= SMB_RETRY_BACKOFF_MS.size) SMB_RETRY_BACKOFF_MS[errorCount - 1] else C.TIME_UNSET
        }

        return if (errorCount <= HTTP_TRANSIENT_BACKOFF_MS.size) {
            HTTP_TRANSIENT_BACKOFF_MS[errorCount - 1]
        } else {
            C.TIME_UNSET
        }
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (sourceKind == MediaSourceKind.SMB) SMB_RETRY_BACKOFF_MS.size else HTTP_TRANSIENT_BACKOFF_MS.size

    private fun isNonRetryableLocalAccessError(exception: Throwable): Boolean {
        var cur: Throwable? = exception
        var depth = 0
        while (cur != null && depth < MAX_CAUSE_CHAIN_DEPTH) {
            if (cur is FileNotFoundException ||
                cur is SecurityException ||
                cur is FileDataSource.FileDataSourceException ||
                cur is ContentDataSource.ContentDataSourceException ||
                cur is Loader.UnexpectedLoaderException
            ) {
                return true
            }
            if (cur is IllegalArgumentException) {
                val msg = cur.message.orEmpty()
                if (msg.contains("filenotfoundexception", ignoreCase = true) ||
                    msg.contains("missing file", ignoreCase = true) ||
                    msg.contains("no such file", ignoreCase = true) ||
                    msg.contains("enoent", ignoreCase = true)
                ) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private companion object {
        const val MAX_CAUSE_CHAIN_DEPTH = 12
        val HTTP_TRANSIENT_BACKOFF_MS = longArrayOf(500L, 1_500L, 3_000L)
        val SMB_RETRY_BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L, 3_000L)
    }
}
