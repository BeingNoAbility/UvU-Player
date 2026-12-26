package io.github.beingnoability.uvuplayer.core.io

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按需 127.0.0.1 HTTP/1.1 Range 回环桥：
 * 仅在瘦身版 `MpvPlayerEngine` 播放远程（SMB / WebDAV / SAF）媒体时启动，
 * 复用与 Media3 完全一致的 [MediaByteSource] 传输层，彻底替代旧版 FUSE `ProxyFileDescriptor`、
 * `SystemCaBundle` 与 `WebDavClient.resolvePlaybackRequest`。
 *
 * 安全与稳定性约束：
 * - 严格绑定 `127.0.0.1`（绝不监听 `0.0.0.0`）；
 * - 128-bit 随机 URL 路径 Token 鉴权；
 * - 有界并发线程池支持 FFmpeg/mpv Seek 多连接探测；
 * - 完整支持 `HEAD`/`GET`、`Range: bytes=X-` / `X-Y` / `-N`、`206`/`416`/`Accept-Ranges: bytes`；
 * - 支持注册同目录兄弟文件并生成临时 `.m3u`，配合 `--ordered-chapters-files` 支持远程有序章节 MKV。
 */
class LoopbackRangeBridge : AutoCloseable {

    private data class RegisteredSource(
        val contentType: String,
        val sourceFactory: () -> MediaByteSource,
    )

    private val token: String = generateToken()
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val entries = ConcurrentHashMap<String, RegisteredSource>()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeSources = ConcurrentHashMap.newKeySet<MediaByteSource>()
    private val tempPlaylists = ConcurrentHashMap.newKeySet<File>()
    private val closed = AtomicBoolean(false)

    private val workerPool: ExecutorService = Executors.newFixedThreadPool(MAX_WORKERS) { r ->
        Thread(r, "uvu-loopback-worker").apply { isDaemon = true }
    }
    private val acceptThread = Thread(::acceptLoop, "uvu-loopback-accept").apply {
        isDaemon = true
        start()
    }

    val port: Int get() = serverSocket.localPort

    fun registerEntry(
        entryId: String,
        contentType: String = "application/octet-stream",
        sourceFactory: () -> MediaByteSource,
    ): String {
        check(!closed.get()) { "LoopbackRangeBridge already closed" }
        val cleanId = entryId.trimStart('/')
        entries[cleanId] = RegisteredSource(contentType, sourceFactory)
        return urlFor(cleanId)
    }

    fun urlFor(entryId: String): String =
        "http://127.0.0.1:$port/$token/${entryId.trimStart('/')}"

    /** 为远程有序章节 / 片段链接 MKV 生成临时 `.m3u`（供 mpv `--ordered-chapters-files` 使用）。 */
    fun writeOrderedChaptersPlaylist(tempDir: File, entryIds: List<String>): File {
        check(!closed.get()) { "LoopbackRangeBridge already closed" }
        tempDir.mkdirs()
        val file = File.createTempFile("uvu_ordered_", ".m3u", tempDir)
        try {
            val content = buildString {
                appendLine("#EXTM3U")
                for (id in entryIds) {
                    appendLine(urlFor(id))
                }
            }
            file.writeText(content, Charsets.UTF_8)
            tempPlaylists.add(file)
            if (closed.get()) {
                tempPlaylists.remove(file)
                runCatching { file.delete() }
                throw IllegalStateException("LoopbackRangeBridge closed concurrently")
            }
            return file
        } catch (t: Throwable) {
            tempPlaylists.remove(file)
            runCatching { file.delete() }
            throw t
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (closed.get()) break else continue
            }
            if (closed.get()) {
                runCatching { socket.close() }
                break
            }
            activeSockets.add(socket)
            try {
                workerPool.execute { handleSocket(socket) }
            } catch (_: Throwable) {
                activeSockets.remove(socket)
                runCatching { socket.close() }
            }
        }
    }

    private data class ParsedHttpRequest(
        val method: String,
        val rawTarget: String,
        val rangeHeader: String?,
    )

    private fun handleSocket(socket: Socket) {
        var activeSource: MediaByteSource? = null
        try {
            socket.soTimeout = HEADER_READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), STREAM_CHUNK_BYTES)

            val parsed = parseHttpRequest(input, output) ?: return
            if (parsed.method != "GET" && parsed.method != "HEAD") {
                writeError(output, 405, "Method Not Allowed")
                return
            }
            val expectedPrefix = "/$token/"
            if (!parsed.rawTarget.startsWith(expectedPrefix)) {
                writeError(output, 403, "Forbidden")
                return
            }
            socket.soTimeout = 30_000
            val entryId = parsed.rawTarget.removePrefix(expectedPrefix)
            val reg = entries[entryId]
            if (reg == null) {
                writeError(output, 404, "Not Found")
                return
            }

            val source = try {
                reg.sourceFactory()
            } catch (_: FileNotFoundException) {
                writeError(output, 404, "Not Found")
                return
            } catch (_: IllegalArgumentException) {
                writeError(output, 404, "Not Found")
                return
            } catch (_: SecurityException) {
                writeError(output, 403, "Forbidden")
                return
            } catch (_: Exception) {
                writeError(output, 502, "Bad Gateway")
                return
            }
            activeSource = source
            activeSources.add(source)
            if (closed.get()) {
                runCatching { source.abort() }
                return
            }
            writeSourceResponse(source, reg.contentType, parsed.method, parsed.rangeHeader, output)
        } catch (_: IOException) {
            // 客户端 Seek 取消或关闭连接时，立刻中止底层阻塞读
            runCatching { activeSource?.abort() }
        } catch (_: Exception) {
            // 防任意来源工厂/读取实现抛出未受检异常（如 SAF 文件删除抛 IllegalArgumentException）击穿后台工作线程闪退
            runCatching { activeSource?.abort() }
        } finally {
            activeSource?.let { src ->
                activeSources.remove(src)
                runCatching { src.close() }
            }
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun parseHttpRequest(
        input: BufferedInputStream,
        output: BufferedOutputStream,
    ): ParsedHttpRequest? {
        val requestLine = try {
            readHttpLine(input, MAX_HEADER_LINE_BYTES)
        } catch (_: IllegalStateException) {
            writeError(output, 431, "Request Header Fields Too Large")
            return null
        } ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            writeError(output, 400, "Bad Request")
            return null
        }
        val method = parts[0].uppercase()
        val rawTarget = parts[1].substringBefore('?')
        var rangeHeader: String? = null
        var headerCount = 0
        var totalHeaderBytes = requestLine.length
        while (true) {
            val line = try {
                readHttpLine(input, MAX_HEADER_LINE_BYTES)
            } catch (_: IllegalStateException) {
                writeError(output, 431, "Request Header Fields Too Large")
                return null
            } ?: break
            if (line.isEmpty()) break
            headerCount++
            totalHeaderBytes += line.length + 2
            if (headerCount > MAX_HEADER_COUNT || totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                writeError(output, 431, "Request Header Fields Too Large")
                return null
            }
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                rangeHeader = line.substring(colon + 1).trim()
            }
        }
        return ParsedHttpRequest(method = method, rawTarget = rawTarget, rangeHeader = rangeHeader)
    }

    private fun writeSourceResponse(
        source: MediaByteSource,
        contentType: String,
        method: String,
        rangeHeader: String?,
        output: BufferedOutputStream,
    ) {
        val totalLen = source.length
        if (totalLen < 0L) {
            writeError(output, 502, "Unknown Content Length")
            return
        }

        val range = parseRangeHeader(rangeHeader, totalLen)
        if (rangeHeader != null && range == null) {
            val resp = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalLen\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }

        val start = range?.first ?: 0L
        val end = range?.last ?: (totalLen - 1L).coerceAtLeast(0L)
        val contentLength = if (totalLen == 0L) 0L else (end - start + 1L)
        val statusLine = if (range != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append(statusLine).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            if (range != null) {
                append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(totalLen).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.flush()
        if (method == "HEAD" || contentLength == 0L) return

        val buf = ByteArray(STREAM_CHUNK_BYTES)
        var cursor = start
        var remaining = contentLength
        while (remaining > 0L && !closed.get()) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = source.readAt(cursor, buf, 0, want)
            if (n <= 0) break
            output.write(buf, 0, n)
            cursor += n
            remaining -= n
        }
        output.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        // 直接使用 ConcurrentHashMap.KeySetView 弱一致性迭代器，避免 Kotlin Collection.toList() 在 size==1 并发移除时抛出 NoSuchElementException
        for (src in activeSources) {
            runCatching { src.abort() }
        }
        activeSources.clear()
        for (s in activeSockets) {
            runCatching { s.close() }
        }
        activeSockets.clear()
        workerPool.shutdownNow()
        entries.clear()
        for (f in tempPlaylists) {
            runCatching { f.delete() }
        }
        tempPlaylists.clear()
    }

    companion object {
        private const val MAX_WORKERS = 8
        private const val STREAM_CHUNK_BYTES = 64 * 1024
        private const val HEADER_READ_TIMEOUT_MS = 5_000
        private const val MAX_HEADER_COUNT = 64
        private const val MAX_HEADER_LINE_BYTES = 4 * 1024
        private const val MAX_TOTAL_HEADER_BYTES = 16 * 1024

        private fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun readHttpLine(input: BufferedInputStream, maxLineBytes: Int = MAX_HEADER_LINE_BYTES): String? {
            val sb = StringBuilder(128)
            var prevCr = false
            while (true) {
                val ch = input.read()
                if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
                if (ch == '\n'.code) {
                    if (prevCr && sb.isNotEmpty()) sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                if (sb.length >= maxLineBytes) {
                    throw IllegalStateException("HTTP header line too long")
                }
                prevCr = ch == '\r'.code
                sb.append(ch.toChar())
            }
        }

        private fun writeError(out: BufferedOutputStream, code: Int, reason: String) {
            val resp = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.flush()
        }

        /** 解析标准单区间 `bytes=X-`、`bytes=X-Y`、`bytes=-N`，非法或越界返回 null。 */
        internal fun parseRangeHeader(header: String?, totalLength: Long): LongRange? {
            if (header.isNullOrBlank() || totalLength <= 0L) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()
            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (totalLength - suffix).coerceAtLeast(0L)
                start..(totalLength - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= totalLength) return null
                val end = if (endStr.isEmpty()) {
                    totalLength - 1L
                } else {
                    val parsedEnd = endStr.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    parsedEnd.coerceAtMost(totalLength - 1L)
                }
                start..end
            }
        }
    }
}
