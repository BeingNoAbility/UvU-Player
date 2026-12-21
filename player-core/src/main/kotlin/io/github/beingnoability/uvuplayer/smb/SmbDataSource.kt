package io.github.beingnoability.uvuplayer.smb

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Media3 直连 SMB2/3 DataSource：
 * 复用 [SmbPlaybackSession] + 跨 Seek 池化 [PrefetchingMediaByteSource] 滑动预读环缓冲，
 * 消除每次 Seek 重复分配堆数组与重开 SMB 文件句柄的开销。
 */
@UnstableApi
internal class SmbDataSource(
    private val session: SmbPlaybackSession,
    private val relativePath: String,
    private val prefetchWindowBytes: Int,
    private val idlePrefetchPool: AtomicReference<PrefetchingMediaByteSource?>? = null,
) : BaseDataSource(/* isNetwork = */ true) {

    private var uri: Uri? = null
    private var source: PrefetchingMediaByteSource? = null
    private var position: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false
    private var hadReadError = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        hadReadError = false
        transferInitializing(dataSpec)
        val borrowed = idlePrefetchPool?.getAndSet(null)?.takeUnless { it.isClosedOrAborted() || session.isClosedOrAborted() }
        val prefetched = borrowed ?: PrefetchingMediaByteSource(
            delegate = session.openByteSource(relativePath),
            windowBytes = prefetchWindowBytes,
        )
        source = prefetched
        val totalLength = try {
            prefetched.length
        } catch (t: Throwable) {
            hadReadError = true
            runCatching { prefetched.close() }
            source = null
            throw t
        }
        if (totalLength < 0L) {
            hadReadError = true
            runCatching { prefetched.close() }
            source = null
            throw IOException("无法获取 SMB 文件长度: $relativePath")
        }
        position = dataSpec.position
        if (position > totalLength) {
            hadReadError = true
            runCatching { prefetched.close() }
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
        val n = try {
            active.readAt(position, buffer, offset, toRead)
        } catch (t: Throwable) {
            hadReadError = true
            throw t
        }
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
        if (s != null) {
            val pool = idlePrefetchPool
            if (!hadReadError && pool != null && !s.isClosedOrAborted() && !session.isClosedOrAborted()) {
                val displaced = pool.getAndSet(s)
                if (displaced != null && displaced !== s) {
                    runCatching { displaced.close() }
                }
                if (session.isClosedOrAborted()) {
                    runCatching { pool.getAndSet(null)?.close() }
                }
            } else {
                runCatching { s.close() }
            }
        }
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
        private val idlePrefetchPool = AtomicReference<PrefetchingMediaByteSource?>(null)

        init {
            session.registerOnClose {
                runCatching { idlePrefetchPool.getAndSet(null)?.close() }
            }
        }

        override fun createDataSource(): DataSource =
            SmbDataSource(session, relativePath, prefetchWindowBytes, idlePrefetchPool)
    }
}
