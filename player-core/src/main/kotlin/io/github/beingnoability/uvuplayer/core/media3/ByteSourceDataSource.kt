package io.github.beingnoability.uvuplayer.core.media3

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import io.github.beingnoability.uvuplayer.core.io.PrefetchingMediaByteSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * 数据源无关的 Media3 通用随机读 DataSource（替代旧 SMB 专用 DataSource）：
 * 复用 [PlaybackByteSession] + 跨 Seek 池化 [PrefetchingMediaByteSource] 滑动预读环缓冲，
 * 同时无缝支撑内置 SMB2/3 与任意第三方 `MediaSourceProvider` 自定义协议流。
 */
@UnstableApi
internal class ByteSourceDataSource(
    private val session: PlaybackByteSession,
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
        val borrowed = idlePrefetchPool?.getAndSet(null)?.takeUnless { it.isClosedOrAborted() || session.isClosedOrAborted }
        val prefetched = borrowed ?: PrefetchingMediaByteSource(
            delegate = session.openMainByteSource(),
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
            throw IOException("Unable to determine media stream length: ${dataSpec.uri}")
        }
        position = dataSpec.position
        if (position > totalLength) {
            hadReadError = true
            runCatching { prefetched.close() }
            source = null
            throw IOException("Media stream DataSpec offset out of bounds: pos=$position len=$totalLength")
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
            if (!hadReadError && pool != null && !s.isClosedOrAborted() && !session.isClosedOrAborted) {
                val displaced = pool.getAndSet(s)
                if (displaced != null && displaced !== s) {
                    runCatching { displaced.close() }
                }
                if (session.isClosedOrAborted) {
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
        private val session: PlaybackByteSession,
        private val prefetchWindowBytes: Int,
    ) : DataSource.Factory {
        private val idlePrefetchPool = AtomicReference<PrefetchingMediaByteSource?>(null)

        init {
            session.registerOnClose {
                runCatching { idlePrefetchPool.getAndSet(null)?.close() }
            }
        }

        override fun createDataSource(): DataSource =
            ByteSourceDataSource(session, prefetchWindowBytes, idlePrefetchPool)
    }
}
