package io.github.beingnoability.uvuplayer.smb

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import java.io.IOException

/**
 * Media3 直连 SMB2/3 DataSource：
 * 复用 [SmbPlaybackSession] + [PrefetchingMediaByteSource] 滑动预读环缓冲，彻底摆脱 FUSE/Binder 拷贝。
 */
@UnstableApi
internal class SmbDataSource(
    private val session: SmbPlaybackSession,
    private val relativePath: String,
    private val prefetchWindowBytes: Int,
) : BaseDataSource(/* isNetwork = */ true) {

    private var uri: Uri? = null
    private var source: MediaByteSource? = null
    private var position: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val raw = session.openByteSource(relativePath)
        val prefetched = PrefetchingMediaByteSource(raw, windowBytes = prefetchWindowBytes)
        source = prefetched
        val totalLength = prefetched.length
        if (totalLength < 0L) {
            prefetched.close()
            source = null
            throw IOException("无法获取 SMB 文件长度: $relativePath")
        }
        position = dataSpec.position
        if (position > totalLength) {
            prefetched.close()
            source = null
            throw IOException("SMB DataSpec 偏移越界: pos=$position len=$totalLength")
        }
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, totalLength - position)
        } else {
            totalLength - position
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val active = source ?: return C.RESULT_END_OF_INPUT
        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(bytesRemaining, length.toLong()).toInt()
        }
        val n = active.readAt(position, buffer, offset, toRead)
        if (n <= 0) return C.RESULT_END_OF_INPUT
        position += n
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= n
        }
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        val s = source
        source = null
        runCatching { s?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val session: SmbPlaybackSession,
        private val relativePath: String,
        private val prefetchWindowBytes: Int,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SmbDataSource(session, relativePath, prefetchWindowBytes)
    }
}
