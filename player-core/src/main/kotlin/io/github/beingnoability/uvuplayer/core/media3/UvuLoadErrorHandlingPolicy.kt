package io.github.beingnoability.uvuplayer.core.media3

import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.smb.SmbPlaybackSession

/**
 * 面向 WebDAV 302 签名直链续链与 SMB 瞬时断网自愈的 Media3 [LoadErrorHandlingPolicy]：
 * - 同源认证失败（首帧前未发生跨源 302 的 401/403）或 404 快速失败，不让用户傻等 6 秒；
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
            exception is HttpDataSource.CleartextNotPermittedException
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

    private companion object {
        val HTTP_TRANSIENT_BACKOFF_MS = longArrayOf(500L, 1_500L, 3_000L)
        val SMB_RETRY_BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L, 3_000L)
    }
}
