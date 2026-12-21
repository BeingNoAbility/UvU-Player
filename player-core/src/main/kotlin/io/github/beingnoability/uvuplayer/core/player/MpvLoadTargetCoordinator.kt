package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget

internal interface MpvDetachedFdAccess {
    fun openReadOnly(contentUrl: String): Int
    fun close(fd: Int)
}

fun interface MpvRemoteFdAccess {
    /** 返回 detached fd；不识别的 scheme 返回 null。 */
    fun openReadOnly(url: String): Int?

    /** 无锁快速中止活跃远端读连接，供销毁原生 mpv 之前打断阻塞中的 FFmpeg read(fd)。 */
    fun abortActive() {}
}

/** 可在播放加载前预解析连接/凭据并在引擎释放时确定性关闭的远程 fd 访问会话。 */
interface MpvRemoteFdAccessSession : MpvRemoteFdAccess, AutoCloseable {
    suspend fun prepare(target: PreparedPlaybackTarget) {}
}

internal val DEFAULT_REMOTE_FD_SCHEMES: Set<String> = setOf("content", "smbfd")

/** fd/远程定位在交给 mpv 前失败；[playbackMessage] 必须可安全展示且不包含凭据或完整远程地址。 */
internal class MpvLoadTargetException(
    val playbackMessage: String,
    cause: Throwable? = null,
) : RuntimeException(playbackMessage, cause)

internal fun playbackLoadFailureMessage(error: Throwable): String =
    (error as? MpvLoadTargetException)?.playbackMessage ?: "加载失败"

internal class AndroidMpvDetachedFdAccess(
    private val context: Context,
    private val remoteFdAccess: MpvRemoteFdAccess? = null,
) : MpvDetachedFdAccess {
    override fun openReadOnly(contentUrl: String): Int {
        remoteFdAccess?.openReadOnly(contentUrl)?.let { return it }
        val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(contentUrl), "r")
            ?: error("无法打开本地媒体")
        return try {
            descriptor.detachFd()
        } finally {
            // detachFd 成功后 close 是 no-op；detach 异常时关闭仍归应用所有的 fd。
            runCatching { descriptor.close() }
        }
    }

    override fun close(fd: Int) {
        ParcelFileDescriptor.adoptFd(fd).close()
    }
}

/**
 * content:// 每次 load 都打开新 fd，并以 fdclose:// 把所有权交给 mpv。
 * command 抛错表示 mpv 未接管，此时由应用立即关闭 detached fd。
 */
internal class MpvLoadTargetCoordinator(
    private val fdAccess: MpvDetachedFdAccess,
    private val registeredFdSchemes: Set<String> = DEFAULT_REMOTE_FD_SCHEMES,
) {
    fun requiresDetachedFd(url: String): Boolean = url.requiresDetachedFd(registeredFdSchemes)

    fun load(url: String, command: (String) -> Unit) {
        val detachedFd = if (requiresDetachedFd(url)) fdAccess.openReadOnly(url) else null
        val targetUrl = detachedFd?.let { "fdclose://$it" } ?: url
        try {
            command(targetUrl)
        } catch (error: Throwable) {
            detachedFd?.let { fd -> runCatching { fdAccess.close(fd) } }
            throw error
        }
    }
}

private fun String.requiresDetachedFd(registeredFdSchemes: Set<String>): Boolean =
    registeredFdSchemes.any { scheme -> scheme.isNotBlank() && schemeEquals(scheme) }

private fun String.schemeEquals(expected: String): Boolean {
    val separator = indexOf(':')
    return separator > 0 && substring(0, separator).equals(expected, ignoreCase = true)
}
