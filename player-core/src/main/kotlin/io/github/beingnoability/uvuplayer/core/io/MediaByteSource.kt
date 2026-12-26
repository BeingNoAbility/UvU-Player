package io.github.beingnoability.uvuplayer.core.io

import android.os.ParcelFileDescriptor
import android.system.Os
import io.github.beingnoability.uvuplayer.core.media.StreamingPrefixHasher
import io.github.beingnoability.uvuplayer.core.network.HttpDigestSession
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.webdav.webDavUrlsHaveSameOrigin
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 有界滑动预读窗口包装器（主要用于 SMB2/3 与自定义流式数据源随机读加速）：
 * - 受限设备（32 位 / <=3.2GB TV）建议窗口 512 KiB，64 位设备 1 MiB；
 * - Seek 命中 `[windowStart, windowEnd)` 时直接返回缓存，绝不误清（加速 EBML/Cues 往返探测）；
 * - 不应对已有 TCP 缓冲的 OkHttpDataSource 重复包裹。
 */
class PrefetchingMediaByteSource(
    private val delegate: MediaByteSource,
    private val windowBytes: Int = DEFAULT_WINDOW_BYTES,
    private val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
) : MediaByteSource {

    private val lock = Any()
    private val aborted = AtomicBoolean(false)
    private var closed = false
    private val window = ByteArray(windowBytes.coerceAtLeast(MIN_WINDOW_BYTES))
    private var windowStart: Long = -1L
    private var windowEnd: Long = -1L

    override val length: Long
        get() = delegate.length

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        require(offset >= 0L && dstOffset >= 0 && dstOffset + count <= buffer.size) {
            "Invalid readAt args: offset=$offset dstOffset=$dstOffset count=$count"
        }
        val total = length
        if (total >= 0L && offset >= total) return -1
        if (aborted.get()) throw IOException("PrefetchingMediaByteSource aborted")

        synchronized(lock) {
            if (closed || aborted.get()) throw IOException("PrefetchingMediaByteSource closed/aborted")
            if (offset !in windowStart until windowEnd) {
                refillLocked(offset)
                if (windowEnd <= windowStart || offset !in windowStart until windowEnd) {
                    return -1
                }
            }
            val rel = (offset - windowStart).toInt()
            val available = (windowEnd - offset).toInt()
            val toCopy = minOf(count, available)
            System.arraycopy(window, rel, buffer, dstOffset, toCopy)
            return toCopy
        }
    }

    fun isClosedOrAborted(): Boolean = closed || aborted.get()

    private fun refillLocked(startOffset: Long) {
        val total = length
        val maxRead = if (total >= 0L) {
            minOf(window.size.toLong(), (total - startOffset).coerceAtLeast(0L)).toInt()
        } else {
            window.size
        }
        if (maxRead <= 0) {
            windowStart = startOffset
            windowEnd = startOffset
            return
        }
        val step = chunkBytes.coerceIn(64 * 1024, window.size)
        var filled = 0
        // 按已分配窗口完整填充（消除闲置堆浪费），若底层短读且已覆盖常规读取则提前返回减少慢 RTT
        val targetFill = minOf(maxRead, window.size)
        while (filled < targetFill && !aborted.get()) {
            val want = minOf(step, targetFill - filled)
            val n = delegate.readAt(startOffset + filled, window, filled, want)
            if (n <= 0) break
            filled += n
            if (filled >= 64 * 1024 && n < want) break
        }
        windowStart = startOffset
        windowEnd = startOffset + filled
    }

    override fun abort() {
        aborted.set(true)
        delegate.abort()
    }

    override fun close() {
        aborted.set(true)
        synchronized(lock) {
            if (closed) return
            closed = true
            windowStart = -1L
            windowEnd = -1L
        }
        delegate.close()
    }

    companion object {
        const val MIN_WINDOW_BYTES = 128 * 1024
        const val CONSTRAINED_WINDOW_BYTES = 512 * 1024
        const val DEFAULT_WINDOW_BYTES = 1024 * 1024
        const val DEFAULT_CHUNK_BYTES = 256 * 1024
    }
}

/** 本地文件随机读源（基于 FileChannel.read(pos) 无共享游标竞争）。 */
class LocalFileByteSource(private val file: File) : MediaByteSource {
    private val raf = RandomAccessFile(file, "r")
    private val channel = raf.channel
    private val closed = AtomicBoolean(false)

    override val length: Long = file.length()

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (offset >= length) return -1
        val bb = java.nio.ByteBuffer.wrap(buffer, dstOffset, count)
        val n = channel.read(bb, offset)
        return if (n <= 0) -1 else n
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { channel.close() }
            runCatching { raf.close() }
        }
    }
}

/** SAF ParcelFileDescriptor 随机读源（通过 Os.pread 线程安全读取）。 */
class SafParcelFdByteSource(
    private val pfd: ParcelFileDescriptor,
    knownLength: Long = -1L,
) : MediaByteSource {
    private val closed = AtomicBoolean(false)

    override val length: Long = knownLength.takeIf { it >= 0L }
        ?: runCatching { Os.fstat(pfd.fileDescriptor).st_size }.getOrDefault(-1L)

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (length >= 0L && offset >= length) return -1
        val n = Os.pread(pfd.fileDescriptor, buffer, dstOffset, count, offset)
        return if (n <= 0) -1 else n
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { pfd.close() }
        }
    }
}

/**
 * 同一次播放会话内同一 HTTP/WebDAV 资源跨 [HttpRangeByteSource] 实例共享的线程安全元数据：
 * - 共享 302 跨源 CDN 直链，避免 MPV 回环代理每次 Seek 重建实例重复请求网盘 302 触发限流；
 * - 共享已探测的 `totalLength`，避免 `fileSizeBytes == null` 或外挂音轨每次 Seek 重复发起 64 KiB 头部探测。
 * 严格按单 URL / 单回环条目独立持有，严禁跨不同媒体 URL 共享。
 */
class HttpRangeSharedState(initialLength: Long = -1L) {
    val totalLength: AtomicLong = AtomicLong(initialLength)
    val resolvedRedirectUrl: AtomicReference<String?> = AtomicReference(null)
}

/**
 * 基于已配置安全策略的 OkHttpClient 的 HTTP Range 随机读源：
 * - 首读自动带回 64 KiB 头部窗口并解析 `Content-Range` 总长度，供容器探测与 SeekHead 零额外 RTT 复用；
 * - 自动缓存 302 跳转后的跨源 CDN 直链减少对网盘 WebDAV 桥接的重复限流请求；
 * - 遇到 CDN 签名过期返回 `401`/`403`/`410` 或瞬时连接中断时，CAS 清空直链缓存并回到规范原始 [url] 触发有界续链重试（带无锁 [abort] 秒级中断）；
 * - 供 WebDAV 的 MediaContainerProbe、并行 MKV 字体提取、流式 `.sup` 与 LoopbackRangeBridge 共用。
 */
class HttpRangeByteSource(
    private val client: OkHttpClient,
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    knownLength: Long = -1L,
    private val retryBackoffMs: LongArray = DEFAULT_RETRY_BACKOFF_MS,
    private val sharedState: HttpRangeSharedState = HttpRangeSharedState(knownLength),
) : MediaByteSource {

    private val aborted = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)
    private val lock = Any()
    private val waitLock = ReentrantLock()
    private val waitCond = waitLock.newCondition()
    private var cacheStart: Long = -1L
    private var cacheData: ByteArray = ByteArray(0)

    init {
        if (knownLength >= 0L) {
            sharedState.totalLength.compareAndSet(-1L, knownLength)
        }
    }

    override val length: Long
        get() {
            val current = sharedState.totalLength.get()
            if (current >= 0L) return current
            runCatching { ensureProbed() }
            return sharedState.totalLength.get()
        }

    private fun ensureProbed() {
        if (sharedState.totalLength.get() >= 0L || aborted.get()) return
        synchronized(lock) {
            if (sharedState.totalLength.get() >= 0L || aborted.get()) return
            fetchRangeLocked(0L, INITIAL_PROBE_BYTES)
        }
    }

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        require(offset >= 0L && dstOffset >= 0 && dstOffset + count <= buffer.size)
        if (aborted.get()) throw IOException("HttpRangeByteSource aborted")
        val knownTotal = sharedState.totalLength.get()
        if (knownTotal >= 0L && offset >= knownTotal) return -1

        synchronized(lock) {
            if (aborted.get()) throw IOException("HttpRangeByteSource aborted")
            val cEnd = cacheStart + cacheData.size
            if (cacheStart >= 0L && offset in cacheStart until cEnd) {
                val rel = (offset - cacheStart).toInt()
                val n = minOf(count, cacheData.size - rel)
                System.arraycopy(cacheData, rel, buffer, dstOffset, n)
                return n
            }
            val fetchLen = maxOf(count, MIN_RANGE_FETCH_BYTES).coerceAtMost(MAX_RANGE_FETCH_BYTES)
            fetchRangeLocked(offset, fetchLen)
            val newEnd = cacheStart + cacheData.size
            if (cacheStart < 0L || offset !in cacheStart until newEnd) return -1
            val rel = (offset - cacheStart).toInt()
            val n = minOf(count, cacheData.size - rel)
            System.arraycopy(cacheData, rel, buffer, dstOffset, n)
            return n
        }
    }

    private fun fetchRangeLocked(offset: Long, fetchLen: Int) {
        val knownTotal = sharedState.totalLength.get()
        val endInclusive = if (knownTotal > 0L) {
            minOf(offset + fetchLen.toLong() - 1L, knownTotal - 1L)
        } else {
            offset + fetchLen.toLong() - 1L
        }
        if (endInclusive < offset) {
            cacheStart = offset
            cacheData = ByteArray(0)
            return
        }

        val maxAttempts = retryBackoffMs.size + 1
        var lastError: IOException? = null
        for (attempt in 0 until maxAttempts) {
            if (aborted.get()) throw IOException("HttpRangeByteSource aborted")
            val cachedRedirect = sharedState.resolvedRedirectUrl.get()
            val targetUrl = cachedRedirect ?: url
            val usingCachedRedirect = cachedRedirect != null
            val request = buildRangeRequest(targetUrl, offset, endInclusive, stripSensitive = usingCachedRedirect)
            val call = client.newCall(request)
            activeCall.set(call)
            try {
                call.execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    val redirectedOffOrigin = !webDavUrlsHaveSameOrigin(url, finalUrl)

                    if (resp.code == 416) {
                        StreamingPrefixHasher.parseContentRangeTotal(resp.header("Content-Range"))
                            ?.takeIf { it >= 0L }
                            ?.let { sharedState.totalLength.set(it) }
                        cacheStart = offset
                        cacheData = ByteArray(0)
                        return
                    }
                    if (resp.code !in 200..299) {
                        val isSignedLinkExpired = resp.code in EXPIRED_REDIRECT_STATUS_CODES &&
                            (usingCachedRedirect || redirectedOffOrigin)
                        val isTransientStatus = resp.code == 429 || resp.code in 500..599
                        if (usingCachedRedirect && !aborted.get() && resp.code != 429) {
                            sharedState.resolvedRedirectUrl.compareAndSet(cachedRedirect, null)
                        }
                        val err = IOException("HTTP Range failed: status=${resp.code}")
                        if ((isSignedLinkExpired || isTransientStatus) && attempt < maxAttempts - 1 && !aborted.get()) {
                            lastError = err
                            // 缓存的 302 签名直链过期时立即回源获取新直链，无需长等待
                            val delayMs = if (usingCachedRedirect && isSignedLinkExpired) 0L else retryBackoffMs[attempt]
                            waitBackoffOrAbort(delayMs)
                            return@use
                        }
                        throw err
                    }
                    if (resp.code == 200 && offset > 0L) {
                        // 服务器忽略 Range 返回全量 200 OK：严禁整文件读入内存引发 OOM，立刻取消连接并快速失败
                        call.cancel()
                        throw IOException("HTTP server ignored Range request (200 OK) at offset=$offset")
                    }

                    if (redirectedOffOrigin && !aborted.get()) {
                        if (!usingCachedRedirect) {
                            sharedState.resolvedRedirectUrl.set(finalUrl)
                        } else if (finalUrl != cachedRedirect) {
                            sharedState.resolvedRedirectUrl.compareAndSet(cachedRedirect, finalUrl)
                        }
                    }
                    val fromRange = StreamingPrefixHasher.parseContentRangeTotal(resp.header("Content-Range"))
                    if (fromRange != null && fromRange > 0L) {
                        sharedState.totalLength.set(fromRange)
                    } else if (resp.code == 200 && offset == 0L) {
                        resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }?.let {
                            sharedState.totalLength.set(it)
                        }
                    }
                    val maxRead = minOf(fetchLen, MAX_RANGE_FETCH_BYTES)
                    val bodyLen = resp.header("Content-Length")?.toLongOrNull()?.takeIf { it in 0L..maxRead.toLong() }?.toInt()
                    val bufSize = bodyLen?.coerceAtLeast(0) ?: maxRead
                    val buf = ByteArray(bufSize)
                    var got = 0
                    val stream = resp.body.byteStream()
                    while (got < bufSize && !aborted.get()) {
                        val n = stream.read(buf, got, bufSize - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (resp.code == 200) {
                        // 仅截取开头有界前缀后立刻 cancel，避免 close() 排空多 GB 响应体
                        call.cancel()
                    }
                    if (aborted.get()) throw IOException("HttpRangeByteSource aborted")
                    cacheStart = offset
                    cacheData = if (got == buf.size) buf else buf.copyOf(got)
                    return
                }
            } catch (io: IOException) {
                if (usingCachedRedirect && !aborted.get()) {
                    sharedState.resolvedRedirectUrl.compareAndSet(cachedRedirect, null)
                }
                if (aborted.get() || attempt >= maxAttempts - 1 || !isRetryableRangeIoError(io)) {
                    throw io
                }
                lastError = io
                waitBackoffOrAbort(retryBackoffMs[attempt])
            } finally {
                activeCall.compareAndSet(call, null)
            }
        }
        throw lastError ?: IOException("HTTP Range failed after retries")
    }

    private fun buildRangeRequest(
        targetUrl: String,
        offset: Long,
        endInclusive: Long,
        stripSensitive: Boolean,
    ): Request {
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header("Range", "bytes=$offset-$endInclusive")
        var hasUa = false
        for ((k, v) in headers) {
            if (k.equals("Range", ignoreCase = true)) continue
            if (stripSensitive && HttpDigestSession.isCrossOriginSensitiveHeader(k)) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            reqBuilder.header(k, v)
        }
        if (!hasUa) {
            reqBuilder.header("User-Agent", PlaybackOkHttpFactory.PLAYBACK_USER_AGENT)
        }
        return reqBuilder.build()
    }

    private fun waitBackoffOrAbort(delayMs: Long) {
        if (delayMs <= 0L || aborted.get()) return
        waitLock.withLock {
            if (aborted.get()) return
            runCatching { waitCond.await(delayMs, TimeUnit.MILLISECONDS) }
        }
    }

    private fun isRetryableRangeIoError(error: IOException): Boolean {
        val msg = error.message.orEmpty()
        if (msg.contains("ignored Range request", ignoreCase = true)) return false
        if (msg.contains("HTTP Range failed: status=", ignoreCase = true)) return false
        return true
    }

    override fun abort() {
        aborted.set(true)
        activeCall.getAndSet(null)?.cancel()
        waitLock.withLock {
            waitCond.signalAll()
        }
    }

    override fun close() {
        abort()
        synchronized(lock) {
            cacheStart = -1L
            cacheData = ByteArray(0)
        }
    }

    companion object {
        private const val INITIAL_PROBE_BYTES = 64 * 1024
        private const val MIN_RANGE_FETCH_BYTES = 128 * 1024
        private const val MAX_RANGE_FETCH_BYTES = 1024 * 1024
        private val EXPIRED_REDIRECT_STATUS_CODES = setOf(401, 403, 410)
        private val DEFAULT_RETRY_BACKOFF_MS = longArrayOf(200L, 600L)
    }
}
