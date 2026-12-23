package io.github.beingnoability.uvuplayer.webdav

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.network.HttpDigestCredentials
import io.github.beingnoability.uvuplayer.core.network.HttpDigestSession
import io.github.beingnoability.uvuplayer.core.network.NegotiatedAuthScheme
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavCustomHeaders
import io.github.beingnoability.uvuplayer.domain.WebDavSearchTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import java.io.File
import java.io.FileOutputStream
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * WebDAV 客户端。参考 NipaPlay webdav_service.dart 的双轨实现, 用 Ktor 替代 Dart http。
 *
 * 双轨:
 * - 主路径: 标准 PROPFIND(Depth:1 + XML body)
 * - 回退 legacy: 5 种 PROPFIND 变体 + 根地址子路径(/dav /webdav)
 *
 * 自动 HTTPS -> HTTP 降级会把 Basic 凭据发送到明文连接, 当前不启用。
 */
class WebDavClient(
    private val httpClient: HttpClient,
    val baseUrl: String,
    private val username: String,
    private val password: String,
    private val fallbackRequestIntervalMs: Long = DEFAULT_FALLBACK_REQUEST_INTERVAL_MS,
    private val cpuDispatcher: CoroutineDispatcher = Dispatchers.Default,
    customHeaders: Map<String, String> = emptyMap(),
) {

    private val sanitizedCustomHeaders: Map<String, String> = WebDavCustomHeaders.sanitize(customHeaders)
    private val digestSession: HttpDigestSession? =
        if (username.isNotEmpty()) HttpDigestSession(HttpDigestCredentials(username, password)) else null
    private val propfindStateMutex = Mutex()
    private var preferredPropfindCandidate: PropfindRequestCandidate? = null

    /** 标准 PROPFIND 请求体(NipaPlay webdav_service.dart:951-959)。 */
    private val propfindBody = """<?xml version="1.0" encoding="utf-8" ?>
        |<D:propfind xmlns:D="DAV:">
        |  <D:prop>
        |    <D:displayname/>
        |    <D:getcontentlength/>
        |    <D:getlastmodified/>
        |    <D:resourcetype/>
        |  </D:prop>
        |</D:propfind>""".trimMargin()

    // === 主路径: 标准 PROPFIND ===

    suspend fun listDirectory(path: String): List<MediaEntry> {
        val entries = propfind(path)
        // 浏览用: 只保留目录 + 视频文件
        return withContext(cpuDispatcher) {
            entries.filter { it.isDirectory || isVideoFile(it.name) }
        }
    }

    /**
     * PROPFIND 列一层(Depth:1), 返回全量条目(已去请求目录自身, 不过滤类型)。
     * 浏览用 [listDirectory](过滤视频), 搜索用 [listDirectoryAll](全量统计)。
     */
    private suspend fun propfind(path: String): List<MediaEntry> {
        val candidates = buildPropfindCandidates(baseUrl)
        val preferred = propfindStateMutex.withLock { preferredPropfindCandidate }
        val orderedCandidates = preferred?.let { preferredCandidate ->
            listOf(preferredCandidate) + candidates.filterNot { it == preferredCandidate }
        } ?: candidates
        var lastFailure = "no available candidates"
        // 候选链耗尽时随最终异常带出最后响应码(T2-m1): 供上层结构化判定(如 404/405/409 目录不存在)。
        var lastStatusCode: Int? = null

        for ((index, candidate) in orderedCandidates.withIndex()) {
            if (index > 0 && fallbackRequestIntervalMs > 0L) {
                delay(fallbackRequestIntervalMs)
            }

            val url = buildWebDavRequestUrl(candidate.baseUrl, path)
            val response = try {
                executeWithDigestRetry(
                    url = url,
                    httpMethod = HttpMethod("PROPFIND"),
                    configure = {
                        header("Depth", candidate.depth)
                        header("Content-Type", candidate.contentType)
                        if (candidate.includeBody) setBody(propfindBody)
                    },
                ) { httpResponse ->
                    val channel = httpResponse.bodyAsChannel()
                    try {
                        httpResponse.status to if (httpResponse.status.isSuccess()) {
                            readLimitedText(channel)
                        } else {
                            null
                        }
                    } finally {
                        channel.cancel(null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: WebDavException) {
                throw error
            } catch (error: Throwable) {
                throw WebDavException("PROPFIND connection failed: $url (${error.message ?: error::class.simpleName})", error)
            }

            val responseStatus = response.first
            val statusCode = responseStatus.value
            if (statusCode == 401 || statusCode == 403) {
                throw WebDavException("PROPFIND authentication failed: $responseStatus; fallback aborted", statusCode = statusCode)
            }
            if (!responseStatus.isSuccess()) {
                lastFailure = "${candidate.description} returned $responseStatus"
                lastStatusCode = statusCode
                if (statusCode !in RETRYABLE_PROPFIND_STATUS_CODES) {
                    throw WebDavException("PROPFIND failed: $lastFailure", statusCode = statusCode)
                }
                continue
            }

            val body = checkNotNull(response.second)
            val entries = try {
                withContext(cpuDispatcher) { parsePropfindResponse(body) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                lastFailure = "${candidate.description} response parse failed: ${error.message ?: error::class.simpleName}"
                continue
            }
            propfindStateMutex.withLock {
                preferredPropfindCandidate = candidate.takeUnless { it == candidates.first() }
            }
            return withContext(cpuDispatcher) {
                val filtered = filterWebDavSelfEntry(candidate.baseUrl, path, entries)
                    .map { entry ->
                        entry.copy(path = sanitizeWebDavHref(candidate.baseUrl, entry.path))
                    }
                if (candidate.baseUrl.trimEnd('/') == baseUrl.trim().trimEnd('/')) {
                    filtered
                } else {
                    filtered.map { entry ->
                        entry.copy(path = normalizeFallbackHref(candidate.baseUrl, path, entry.path))
                    }
                }
            }
        }

        throw WebDavException(
            "PROPFIND compatibility fallback failed: tried ${orderedCandidates.size} same-origin candidates; last error: $lastFailure",
            statusCode = lastStatusCode,
        )
    }

    /** 全量列举(供搜索统计 searchedCount), 不过滤类型。 */
    suspend fun listDirectoryAll(path: String): List<MediaEntry> = propfind(path)

    /**
     * 递归搜索文件（从 [startPath] 按 [depthLimit] 向下搜索，0 表示仅当前目录）。
     * - 关键词大小写不敏感包含匹配, 只匹配 file.name。
     * - 限流: 非首层且 requestIntervalMs>0 时 delay(每两次 PROPFIND 之间)。
     * - 超时: 墙钟比较, 超时 return 保留已收集结果(不抛异常)。
     * - 停止: onStopRequested getter 回调多处检查; maxResults 由调用方经此反馈。
     */
    suspend fun searchFiles(
        keyword: String,
        startPath: String,
        depthLimit: Int,
        searchTargets: Set<WebDavSearchTarget> = WebDavSearchTarget.DEFAULT,
        timeoutSeconds: Int = WebDavSettingsStore.DEFAULT_SEARCH_TIMEOUT_SECONDS,
        requestIntervalMs: Int = WebDavSettingsStore.DEFAULT_SEARCH_REQUEST_INTERVAL_MS,
        connectionId: String,
        onProgress: ((searched: Int, found: Int) -> Unit)? = null,
        onResultFound: ((WebDavSearchResult) -> Unit)? = null,
        onStopRequested: (() -> Boolean)? = null,
    ): List<WebDavSearchResult> {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty()) return emptyList()

        val actualStartPath = startPath
        val effectiveDepth = depthLimit.coerceIn(0, 5)

        val results = mutableListOf<WebDavSearchResult>()
        var searched = 0
        val startTime = System.currentTimeMillis()
        fun timedOut(): Boolean =
            timeoutSeconds > 0 && (System.currentTimeMillis() - startTime) / 1000 >= timeoutSeconds
        // visited 防环: 服务器 href 可能自指/别名指向祖先(软链 collection/NAS 挂载点), 未去重会
        // 无限重列同一目录直到超时; 归一化(去尾斜杠)后再判重, 幂等路径只展开一次。
        // 使用有界 BFS 遍历，避免深层慢目录阻塞同级兄弟目录搜索；depth-0 认证/TLS 失败直接上抛不伪装 0 结果。
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(actualStartPath to 0)

        while (queue.isNotEmpty()) {
            val (currentPath, currentDepth) = queue.removeFirst()
            if (onStopRequested?.invoke() == true) break
            if (timedOut()) break
            if (currentDepth > effectiveDepth) continue
            val normalized = currentPath.trimEnd('/').ifEmpty { "/" }
            if (!visited.add(normalized)) continue

            if (currentDepth > 0 && requestIntervalMs > 0) {
                delay(requestIntervalMs.toLong())
            }

            val files = try {
                listDirectoryAll(currentPath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (currentDepth == 0 && isFatalSearchRootError(error)) {
                    throw error
                }
                emptyList()
            }
            if (onStopRequested?.invoke() == true) break
            searched += files.size

            val matched = withContext(cpuDispatcher) {
                BooleanArray(files.size) { index ->
                    val file = files[index]
                    matchesTarget(file, searchTargets) && file.name.lowercase().contains(kw)
                }
            }
            for (index in files.indices) {
                val file = files[index]
                if (onStopRequested?.invoke() == true) return results
                if (timedOut()) return results

                if (matched[index]) {
                    val result = WebDavSearchResult(
                        file = file,
                        fullPath = file.path,
                        relativePath = relativePath(file.path, actualStartPath),
                        connectionId = connectionId,
                    )
                    results.add(result)
                    onResultFound?.invoke(result)
                    onProgress?.invoke(searched, results.size)
                    if (onStopRequested?.invoke() == true) return results
                }
                if (file.isDirectory && currentDepth + 1 <= effectiveDepth) {
                    queue.addLast(file.path to (currentDepth + 1))
                }
                if ((index and 0x7F) == 0) yield()
            }
            onProgress?.invoke(searched, results.size)
        }

        return results
    }

    private fun isFatalSearchRootError(error: Throwable): Boolean {
        if (error is WebDavException && (error.statusCode == 401 || error.statusCode == 403)) return true
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is SSLException || cur is CertPathValidatorException) return true
            cur = cur.cause
        }
        return false
    }

    /** 搜索目标过滤: 文件夹看 FOLDER, 视频看 VIDEO+扩展名。 */
    private fun matchesTarget(file: MediaEntry, targets: Set<WebDavSearchTarget>): Boolean {
        if (file.isDirectory) return WebDavSearchTarget.FOLDER in targets
        return WebDavSearchTarget.VIDEO in targets && isVideoFile(file.name)
    }

    /** fullPath 相对 basePath 的路径（剥离 baseUrl 挂载前缀与跨编码差异）。 */
    private fun relativePath(fullPath: String, basePath: String): String {
        val strippedFull = stripWebDavBaseMountPath(baseUrl, fullPath)
        val hadTrailingSlash = strippedFull.endsWith('/')
        val fullSegs = strippedFull.trim('/').split('/').filter { it.isNotEmpty() }
        val baseSegs = stripWebDavBaseMountPath(baseUrl, basePath)
            .trim('/')
            .split('/')
            .filter { it.isNotEmpty() }
            .map { decodeUrlComponentPreservingPlus(it) }
        val relSegs = if (baseSegs.isNotEmpty() && fullSegs.size >= baseSegs.size &&
            baseSegs.indices.all { idx -> decodeUrlComponentPreservingPlus(fullSegs[idx]) == baseSegs[idx] }
        ) {
            fullSegs.drop(baseSegs.size)
        } else {
            fullSegs
        }
        if (relSegs.isEmpty()) return ""
        val joined = relSegs.joinToString("/")
        return if (hadTrailingSlash) "$joined/" else joined
    }

    // === 连通性测试 ===

    suspend fun ping(): Boolean = pingDetailed() is ConnectionTestResult.Success

    suspend fun pingDetailed(): ConnectionTestResult = try {
        listDirectory("/")
        ConnectionTestResult.Success
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        classifyWebDavConnectionError(error)
    }

    private fun classifyWebDavConnectionError(error: Throwable): ConnectionTestResult {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is SSLHandshakeException ||
                cur is SSLPeerUnverifiedException ||
                cur is CertPathValidatorException ||
                cur is SSLException
            ) {
                return ConnectionTestResult.TlsUntrusted(cur.message)
            }
            if (cur is WebDavException && (cur.statusCode == 401 || cur.statusCode == 403)) {
                return ConnectionTestResult.AuthFailed()
            }
            cur = cur.cause
            depth++
        }
        val msg = error.message.orEmpty()
        val lower = msg.lowercase()
        return when {
            "handshake" in lower || "certificate" in lower || "certpath" in lower || "ssl" in lower ->
                ConnectionTestResult.TlsUntrusted(msg)
            "401" in lower || "403" in lower || "unauthorized" in lower ->
                ConnectionTestResult.AuthFailed()
            else -> ConnectionTestResult.Unreachable(msg.take(120))
        }
    }

    // === 播放 URL + 认证头 ===

    /**
     * 生成播放 URL(纯 URL, 不含凭据)。
     *
     * 认证改为通过 http-header-fields 的 Authorization 头传给 mpv(见 authHeader),
     * 不再用 URL 内嵌 user:pass@host —— 后者 mpv 对 percent-encoding 解码不可靠,
     * 密码含特殊字符时无法播放。纯 URL 也避免凭据出现在日志/历史里。
     *
     * path 来源是 PROPFIND 的 href, 三种形态都要正确处理:
     * - 绝对 URL(http(s)://...): 原样返回。
     * - 服务器绝对路径(以 / 开头, 含 mount, 如 123pan 的 /webdav/番剧/x.mkv):
     *   按 RFC 3986 URL 解析, 绝对路径"替换 base 的整个 path" → 用 scheme://host + path,
     *   否则 base(/webdav) + path(/webdav/...) = /webdav/webdav/...(双层, 实测 123pan 踩坑)。
     * - 相对路径(不以 / 开头): base + / + path。
     * 路径按段 percent-encode(先 decode 再 encode, 防止对已编码 href 双重编码),
     * 对齐 NipaPlay 的 %E7%95%AA... 形态, 提高 ffmpeg HTTP 兼容性。
     */
    fun resolvePlayUrl(path: String): String {
        return resolveWebDavUrl(baseUrl, path)
    }

    /**
     * 播放用的 HTTP 头（含认证与每连接自定义头）。匿名且无自定义头时返回空 map。
     */
    fun playHeaders(): Map<String, String> {
        val auth = authHeader()
        if (auth.isEmpty() && sanitizedCustomHeaders.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(sanitizedCustomHeaders.size + 1)
        out.putAll(sanitizedCustomHeaders)
        if (auth.isNotEmpty()) {
            out["Authorization"] = auth
        }
        return out
    }

    /**
     * 下载远程文件到本地(字幕等小文件, 全量 GET 写盘)。失败返回 false。
     *
     * @param path 文件路径(同 [resolvePlayUrl] 的 path, PROPFIND href)
     * @param dest 目标平台文件
     */
    suspend fun downloadTo(
        path: String,
        dest: File,
        maxBytes: Long = Long.MAX_VALUE,
    ): Boolean {
        var channel: io.ktor.utils.io.ByteReadChannel? = null
        try {
            if (maxBytes < 0L) {
                runCatching { dest.delete() }
                return false
            }
            val url = resolvePlayUrl(path)
            return executeWithDigestRetry(url = url, httpMethod = HttpMethod.Get) { resp ->
                val responseChannel = resp.bodyAsChannel()
                channel = responseChannel
                try {
                    if (!resp.status.isSuccess()) {
                        runCatching { dest.delete() }
                        return@executeWithDigestRetry false
                    }
                    val contentLength = resp.headers["Content-Length"]?.toLongOrNull()
                    if (contentLength != null && contentLength > maxBytes) {
                        runCatching { dest.delete() }
                        return@executeWithDigestRetry false
                    }

                    val exceeded = withContext(Dispatchers.IO) {
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var overLimit = false
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { output ->
                            while (true) {
                                val read = responseChannel.readAvailable(buffer)
                                if (read <= 0) break
                                if (total > maxBytes - read.toLong()) {
                                    overLimit = true
                                    break
                                }
                                output.write(buffer, 0, read)
                                total += read
                            }
                        }
                        if (overLimit) runCatching { dest.delete() }
                        overLimit
                    }
                    !exceeded
                } finally {
                    responseChannel.cancel(null)
                }
            }
        } catch (cancelled: CancellationException) {
            runCatching { channel?.cancel(cancelled) }
            runCatching { dest.delete() }
            throw cancelled
        } catch (error: Throwable) {
            runCatching { channel?.cancel(error) }
            runCatching { dest.delete() }
            return false
        } finally {
            runCatching { channel?.cancel(null) }
        }
    }

    /**
     * DELETE 文件/目录(WebDAV DELETE, 删 collection 递归删内容, RFC 4918)。
     * @param path 同 [resolvePlayUrl] 的 path(PROPFIND href)
     * @return true=2xx 成功; false=失败/异常
     */
    suspend fun delete(path: String): Boolean = try {
        val url = resolvePlayUrl(path)
        executeWithDigestRetry(url = url, httpMethod = HttpMethod("DELETE")) { resp ->
            val channel = resp.bodyAsChannel()
            try {
                resp.status.isSuccess()
            } finally {
                channel.cancel(null)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        false
    }

    /**
     * 拉远程小文件文本(nfo/ini 解析用, 全量 GET)。
     * 带基本认证或 Digest 认证, 8MiB 限量(复用 readLimitedText 防 OOM)。失败/不存在返回 null。
     * @param path 文件路径(同 resolvePlayUrl 的 path, PROPFIND href)
     */
    suspend fun fetchText(path: String): String? = try {
        val url = resolvePlayUrl(path)
        executeWithDigestRetry(url = url, httpMethod = HttpMethod.Get) { resp ->
            val channel = resp.bodyAsChannel()
            try {
                if (!resp.status.isSuccess()) null else readLimitedText(channel)
            } finally {
                channel.cancel(null)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    /**
     * 有界流式 GET 读取小图/封面原字节（继承跨源 302 剥头、Digest/Basic 协商与源级 TLS）：
     * - 仅明确缺失（404/403/410/405）或超过 [maxBytes] 返回 `null`（允许上层记入 24h 负缓存）；
     * - 遇 429/5xx/网络超时等瞬时故障抛出异常，避免将有效封面误锁入 24h 负缓存。
     */
    suspend fun fetchBytesBounded(path: String, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        var channel: io.ktor.utils.io.ByteReadChannel? = null
        return try {
            val url = resolvePlayUrl(path)
            executeWithDigestRetry(url = url, httpMethod = HttpMethod.Get) { resp ->
                val responseChannel = resp.bodyAsChannel()
                channel = responseChannel
                try {
                    if (!resp.status.isSuccess()) {
                        val code = resp.status.value
                        if (code == 404 || code == 403 || code == 410 || code == 405) {
                            return@executeWithDigestRetry null
                        }
                        throw java.io.IOException("Transient WebDAV cover status HTTP $code")
                    }
                    val contentLength = resp.headers["Content-Length"]?.toLongOrNull()
                    if (contentLength != null && contentLength > maxBytes.toLong()) {
                        return@executeWithDigestRetry null
                    }
                    val out = java.io.ByteArrayOutputStream(
                        contentLength?.toInt()?.coerceIn(1024, minOf(maxBytes, 256 * 1024)) ?: 32 * 1024,
                    )
                    val buffer = ByteArray(32 * 1024)
                    var total = 0
                    while (true) {
                        val read = responseChannel.readAvailable(buffer)
                        if (read <= 0) break
                        if (total > maxBytes - read) {
                            return@executeWithDigestRetry null
                        }
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.toByteArray().takeIf { it.isNotEmpty() }
                } finally {
                    responseChannel.cancel(null)
                }
            }
        } catch (cancelled: CancellationException) {
            runCatching { channel?.cancel(cancelled) }
            throw cancelled
        } catch (err: Throwable) {
            runCatching { channel?.cancel(err) }
            throw err
        } finally {
            runCatching { channel?.cancel(null) }
        }
    }

    // === 内部 ===

    /**
     * 统一执行带受控跨源重定向剥头 + RFC 7616/7617 Digest/Basic 401 协商重试的请求：
     * - 逐跳处理 3xx 重定向（上限 5 跳）：允许 `http -> https` 升级、严禁 `https -> http` 降级；
     *   跨源跳转第三方 CDN 时强制剥离 `Authorization` 与除 CDN 安全头（`User-Agent`/`Referer`/`Accept`）外的全部 Keystore 加密自定义请求头；
     * - 同源请求：HTTPS 允许首包预发 Basic（单 RTT），明文 HTTP 禁首包抢发 Basic、遇 401 按 `WWW-Authenticate` 协商 Digest 或 Basic 并会话级缓存；
     * - 重定向不计入认证重试次数，且对 `stale=true` 刷新 nonce。
     */
    private suspend fun <T> executeWithDigestRetry(
        url: String,
        httpMethod: HttpMethod,
        configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {},
        block: suspend (io.ktor.client.statement.HttpResponse) -> T,
    ): T {
        var currentUrl = url
        var currentMethod = httpMethod
        var redirectsFollowed = 0
        var authRetriesForCurrentHop = 0
        var explicitAuthOverride: String? = null
        val visitedRedirects = mutableSetOf(canonicalWebDavRedirectUrl(currentUrl))

        while (true) {
            val sameOrigin = webDavUrlsHaveSameOrigin(baseUrl, currentUrl)
            val requestTarget = HttpDigestSession.extractRequestTargetFromUrl(currentUrl)
            val isHttps = currentUrl.startsWith("https://", ignoreCase = true)
            val effectiveAuth: String = when {
                !sameOrigin -> ""
                explicitAuthOverride != null -> explicitAuthOverride
                digestSession != null && digestSession.hasChallenge() ->
                    digestSession.buildAuthorizationHeader(currentMethod.value, requestTarget).orEmpty()
                digestSession != null && digestSession.negotiatedScheme() == NegotiatedAuthScheme.BASIC ->
                    authHeader()
                isHttps -> authHeader()
                else -> ""
            }
            explicitAuthOverride = null

            var nextRedirectUrl: String? = null
            var nextRedirectMethod: HttpMethod = currentMethod
            var nextAuthRetry: String? = null

            val stepResult = httpClient.prepareRequest(currentUrl) {
                method = currentMethod
                for ((k, v) in sanitizedCustomHeaders) {
                    if (sameOrigin || HttpDigestSession.isCrossOriginSafeCdnHeader(k)) {
                        header(k, v)
                    }
                }
                effectiveAuth.takeIf { it.isNotEmpty() }?.let { header("Authorization", it) }
                if (sameOrigin || currentMethod == httpMethod) {
                    configure()
                }
            }.execute { resp ->
                val statusCode = resp.status.value
                if (statusCode in WEBDAV_REDIRECT_STATUS_CODES && redirectsFollowed < MAX_WEBDAV_REDIRECT_HOPS) {
                    val location = resp.headers[HttpHeaders.Location]
                    val resolved = location?.let { resolveWebDavRedirectUrl(currentUrl, it) }
                    if (resolved != null && visitedRedirects.add(canonicalWebDavRedirectUrl(resolved))) {
                        nextRedirectUrl = resolved
                        nextRedirectMethod = if (statusCode == 303 && currentMethod != HttpMethod.Head) {
                            HttpMethod.Get
                        } else {
                            currentMethod
                        }
                        runCatching { resp.bodyAsChannel().cancel(null) }
                        return@execute null
                    }
                }

                if (statusCode == 401 && sameOrigin && digestSession != null && authRetriesForCurrentHop < 2) {
                    val wwwAuthHeaders = resp.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty()
                    val challenge = digestSession.updateChallenge(wwwAuthHeaders)
                    if (challenge != null) {
                        val computed = digestSession.buildAuthorizationHeader(currentMethod.value, requestTarget, challenge)
                        if (computed != null && (challenge.stale || !effectiveAuth.startsWith("Digest ", ignoreCase = true) || authRetriesForCurrentHop == 0)) {
                            nextAuthRetry = computed
                            runCatching { resp.bodyAsChannel().cancel(null) }
                            return@execute null
                        }
                    } else if (HttpDigestSession.hasBasicChallenge(wwwAuthHeaders) &&
                        !effectiveAuth.startsWith("Basic ", ignoreCase = true)
                    ) {
                        val basic = authHeader()
                        if (basic.isNotEmpty()) {
                            digestSession.markBasicNegotiated()
                            nextAuthRetry = basic
                            runCatching { resp.bodyAsChannel().cancel(null) }
                            return@execute null
                        }
                    }
                }
                BoxedResult(block(resp))
            }

            if (stepResult != null) {
                return stepResult.value
            }
            val redirectTo = nextRedirectUrl
            if (redirectTo != null) {
                currentUrl = redirectTo
                currentMethod = nextRedirectMethod
                redirectsFollowed++
                authRetriesForCurrentHop = 0
                continue
            }
            val retryAuth = nextAuthRetry
            if (retryAuth != null) {
                explicitAuthOverride = retryAuth
                authRetriesForCurrentHop++
                continue
            }
            error("Unexpected empty stepResult in executeWithDigestRetry")
        }
    }

    private class BoxedResult<T>(val value: T)

    private companion object {
        private const val MAX_WEBDAV_REDIRECT_HOPS = 5
        private val WEBDAV_REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }

    /**
     * HTTP Basic Auth 头: "Basic base64(user:pass)"。
     * PROPFIND 列目录请求必须带(原裸请求致 401)。用原始 user/pass(非 urlEncode),
     * 服务器 base64 decode 后得到原始凭据。空凭据返回空串(匿名)。
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun authHeader(): String =
        if (username.isEmpty()) ""
        else "Basic " + Base64.encode("$username:$password".encodeToByteArray())

    /**
     * 限量读取响应体为文本(上限 8MiB)。
     * 防恶意/异常服务器返回超大 PROPFIND 响应耗尽内存。
     */
    private suspend fun readLimitedText(channel: io.ktor.utils.io.ByteReadChannel): String {
        // 外层 execute 块已通过 finally { channel.cancel(null) } 负责释放非 2xx/异常通道，此处不再重复 cancel。
        return withContext(cpuDispatcher) {
            val limit = 8 * 1024 * 1024
            var buffer = ByteArray(INITIAL_LIMITED_READ_BUFFER_SIZE)
            var totalRead = 0
            while (true) {
                // 缓冲写满才扩容; 已到 limit+1 仍写满 => 后面还有数据, 与原实现一致判定超限。
                if (totalRead == buffer.size) {
                    val expandedSize = (buffer.size * 2).coerceAtMost(limit + 1)
                    if (expandedSize == buffer.size) break
                    buffer = buffer.copyOf(expandedSize)
                }
                val n = channel.readAvailable(buffer, totalRead, buffer.size - totalRead)
                if (n <= 0) break
                totalRead += n
            }
            if (totalRead > limit) {
                throw WebDavException("PROPFIND response exceeded ${limit / 1024 / 1024}MiB limit")
            }
            buffer.decodeToString(0, totalRead)
        }
    }
}

private data class PlaybackProbeResponse(
    val statusCode: Int,
    val location: String?,
)

data class WebDavPlaybackRequest(
    val url: String,
    val headers: Map<String, String>,
    val redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.DENY,
    val allowInsecureTls: Boolean = false,
)

private const val DEFAULT_FALLBACK_REQUEST_INTERVAL_MS = 75L
private const val MAX_PROPFIND_CANDIDATES = 15
private const val MAX_PLAYBACK_REDIRECTS = 5
private val PLAYBACK_REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

/** readLimitedText 起始缓冲: 小目录响应无需一次性分配 8MiB+1, 按需倍增到上限。 */
private const val INITIAL_LIMITED_READ_BUFFER_SIZE = 64 * 1024

private val RETRYABLE_PROPFIND_STATUS_CODES = setOf(
    400, // 部分服务器拒绝特定 Depth/body 组合
    404, // 用户只填 origin 时继续探测 /dav、/webdav
    405,
    415,
    501,
)

private data class PropfindVariant(
    val depth: String,
    val contentType: String,
    val includeBody: Boolean,
)

private val PROPFIND_VARIANTS = listOf(
    PropfindVariant("1", "text/xml; charset=\"utf-8\"", includeBody = true),
    PropfindVariant("0", "text/xml; charset=\"utf-8\"", includeBody = true),
    PropfindVariant("1", "text/xml; charset=\"utf-8\"", includeBody = false),
    PropfindVariant("1", "application/xml", includeBody = true),
    PropfindVariant("0", "application/xml", includeBody = true),
)

internal data class PropfindRequestCandidate(
    val baseUrl: String,
    val depth: String,
    val contentType: String,
    val includeBody: Boolean,
) {
    val description: String
        get() = "$baseUrl [Depth=$depth, Content-Type=$contentType, body=$includeBody]"
}

/**
 * 生成有限且同源的 PROPFIND 候选链。原地址已有挂载路径时不猜测子路径，避免把
 * 凭据发送到用户未配置的位置；只有纯 origin 才探测 /dav 与 /webdav。
 *
 * /dav 与 /dav/（/webdav 同理）在列目录路径拼接后请求 URL 相同，因此主动去重，
 * 最坏为 3 个地址 x 5 个变体 = 15 次，不会无限重试。
 */
internal fun buildPropfindCandidates(baseUrl: String): List<PropfindRequestCandidate> {
    val normalizedBase = baseUrl.trim().trimEnd('/')
    val parsed = WEB_DAV_BASE_URL.matchEntire(normalizedBase)
    val bases = buildList {
        add(normalizedBase)
        if (parsed != null && parsed.groupValues[3].trim('/').isEmpty()) {
            val origin = "${parsed.groupValues[1]}://${parsed.groupValues[2]}"
            add("$origin/dav")
            add("$origin/webdav")
        }
    }.distinct()

    return bases.flatMap { candidateBase ->
        PROPFIND_VARIANTS.map { variant ->
            PropfindRequestCandidate(
                baseUrl = candidateBase,
                depth = variant.depth,
                contentType = variant.contentType,
                includeBody = variant.includeBody,
            )
        }
    }.take(MAX_PROPFIND_CANDIDATES)
}

private val WEB_DAV_BASE_URL = Regex(
    pattern = "^(https?)://([^/?#]+)(/[^?#]*)?$",
    option = RegexOption.IGNORE_CASE,
)

private val ABSOLUTE_URI_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

internal fun buildWebDavRequestUrl(baseUrl: String, path: String): String {
    val safePath = sanitizeWebDavHref(baseUrl, path)
    // 服务器可能以绝对 URL href 表示子目录(https://host/dav/Anime/, RFC 4918 合法, 部分 NAS/反代常见)。
    // 无此分支会被拼成 base+绝对 URL 的双层路径致 404; 递归搜索对该 404 静默吞错, 用户只见"0 结果"。
    // 与 resolveWebDavUrl 的绝对分支同语义: 先同源校验再原样使用, 拒绝把 Basic 凭据发往异源。
    if (safePath.startsWith("http://", true) || safePath.startsWith("https://", true)) {
        return safePath
    }
    // 其它绝对 URI 前缀(如 ftp://、file://)不可能是服务器路径: 拒绝而非拼接,
    // 既避免双层路径 404, 也防止凭据发往未知 scheme。
    if (ABSOLUTE_URI_SCHEME.containsMatchIn(safePath)) {
        throw WebDavException("WebDAV server returned an unsupported absolute URL, rejected to protect Basic credentials")
    }
    // path 来源两种: 浏览用 name 拼的 mount-relative(如 /anime/); 搜索递归/跳转用
    // PROPFIND href(服务器绝对路径, 含 mount, 如 /webdav/anime/Season 1/)。后者若直接
    // base+path 会双层 mount(/webdav/webdav/...)致 404, 故含 mount 时用 origin+path。
    val base = baseUrl.trimEnd('/')
    val cleanPath = if (safePath.startsWith("/")) safePath else "/$safePath"
    val afterScheme = base.substringAfter("://")
    val host = afterScheme.substringBefore('/')
    val basePath = afterScheme.substringAfter('/', "")
    return if (basePath.isNotEmpty() &&
        (cleanPath == "/$basePath" || cleanPath.startsWith("/$basePath/"))) {
        val origin = "${base.substringBefore("://")}://$host"
        "$origin$cleanPath"
    } else {
        "$base$cleanPath"
    }
}

/** 根 origin 探测到 /dav 或 /webdav 后，按实际请求目录解析服务器返回的相对 href。 */
private fun normalizeFallbackHref(candidateBaseUrl: String, requestPath: String, href: String): String {
    if (href.startsWith('/') || href.startsWith("http://", true) || href.startsWith("https://", true)) {
        return href
    }
    val requestUrl = buildWebDavRequestUrl(candidateBaseUrl, requestPath)
    val resourceDirectory = requestUrl.substringAfter("://").substringAfter('/', "").trim('/')
    val relativeHref = href.trimStart('/')
    return if (resourceDirectory.isEmpty()) "/$relativeHref" else "/$resourceDirectory/$relativeHref"
}

/**
 * 只过滤与请求目录精确相同的 PROPFIND response。WebDAV 服务器可能不返回 self、
 * 把 self 放在任意位置，或分别使用绝对 URL、带挂载点路径、挂载点相对路径。
 */
internal fun filterWebDavSelfEntry(
    baseUrl: String,
    requestPath: String,
    entries: List<MediaEntry>,
): List<MediaEntry> {
    val requested = canonicalWebDavResourceUrl(resolveWebDavUrl(baseUrl, requestPath))
    return entries.filter { entry ->
        entry.name.isNotEmpty() &&
            canonicalWebDavResourceUrl(resolveWebDavUrl(baseUrl, entry.path)) != requested
    }
}

/**
 * 将 WebDAV 服务器返回的绝对 URL 或带挂载点前缀路径（如 `/openlist/dav/动画/x.mkv`）
 * 归一化为相对于 `baseUrl` 的逻辑浏览路径（`/动画/x.mkv`），保留 `+` 号与原始尾斜杠语义，
 * 避免搜索跳转构造重复 `/openlist/dav` 面包屑或在返回父目录时请求挂载点之外的路径。
 */
internal fun stripWebDavBaseMountPath(baseUrl: String, rawPath: String): String {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) return "/"
    val cleaned = trimmed.substringBefore('#').substringBefore('?')
    val extractedPath = if (cleaned.startsWith("http://", ignoreCase = true) ||
        cleaned.startsWith("https://", ignoreCase = true)
    ) {
        val afterScheme = cleaned.substringAfter("://")
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) "/" else afterScheme.substring(slashIdx)
    } else {
        cleaned
    }
    val hadTrailingSlash = extractedPath.endsWith('/')
    val pathSegments = extractedPath.trim('/').split('/').filter { it.isNotEmpty() }
    if (pathSegments.isEmpty()) return "/"

    val baseTrimmed = baseUrl.trim().substringBefore('#').substringBefore('?').trimEnd('/')
    val basePathRaw = if (baseTrimmed.contains("://")) {
        val afterScheme = baseTrimmed.substringAfter("://")
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) "" else afterScheme.substring(slashIdx)
    } else {
        ""
    }
    val baseDecodedSegments = basePathRaw.trim('/').split('/').filter { it.isNotEmpty() }
        .map { decodeUrlComponentPreservingPlus(it) }

    val remaining = if (baseDecodedSegments.isNotEmpty() && pathSegments.size >= baseDecodedSegments.size) {
        val matchesPrefix = baseDecodedSegments.indices.all { idx ->
            decodeUrlComponentPreservingPlus(pathSegments[idx]) == baseDecodedSegments[idx]
        }
        if (matchesPrefix) pathSegments.drop(baseDecodedSegments.size) else pathSegments
    } else {
        pathSegments
    }
    if (remaining.isEmpty()) return "/"
    val joined = "/" + remaining.joinToString("/")
    return if (hadTrailingSlash) "$joined/" else joined
}

internal fun resolveWebDavUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trimEnd('/')
    val safePath = sanitizeWebDavHref(baseUrl, path)
    return when {
        safePath.startsWith("http://", true) || safePath.startsWith("https://", true) -> {
            // E-P1-2 同源强制: 服务器返回的绝对 href 必须与 base 同源(协议+host+port),
            // 且禁 userinfo(N-3, 与 buildWebDavRequestUrl 共用 requireSafeAbsoluteHref)。
            // 否则后续请求(播放/哈希/下载/删除/上传)会携带 Basic 凭据发往第三方或明文链路。
            // 拒绝直接抛异常, 由调用方现有 catch(Throwable) 分支降级失败——宁可播失败不泄漏凭据。
            safePath
        }
        safePath.startsWith("/") -> {
            val afterScheme = base.substringAfter("://")
            val host = afterScheme.substringBefore('/')
            val basePath = afterScheme.substringAfter('/', "")
            val origin = "${base.substringBefore("://")}://$host"
            val normalized = normalizeWebDavPath(safePath)
            if (basePath.isNotEmpty() && (safePath == "/$basePath" || safePath.startsWith("/$basePath/"))) {
                "$origin$normalized"
            } else {
                "$base$normalized"
            }
        }
        else -> "$base/${normalizeWebDavPath(safePath)}"
    }
}

/** 使用 Ktor 结构化 URL 比较 origin；[Url.port] 会把省略端口归一为协议默认端口。 */
internal fun webDavUrlsHaveSameOrigin(first: String, second: String): Boolean {
    val firstUrl = runCatching { Url(first) }.getOrNull() ?: return false
    val secondUrl = runCatching { Url(second) }.getOrNull() ?: return false
    val firstProtocol = firstUrl.protocolOrNull
    val secondProtocol = secondUrl.protocolOrNull
    if (firstProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return false
    if (secondProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return false
    return firstProtocol == secondProtocol &&
        firstUrl.host.equals(secondUrl.host, ignoreCase = true) &&
        firstUrl.port == secondUrl.port
}

/** 解析 HTTP Location；去掉 fragment、规范化相对路径中的点段，并拒绝 userInfo/非 HTTP(S)。 */
internal fun resolveWebDavRedirectUrl(currentUrl: String, location: String?): String? {
    val target = location?.trim().orEmpty()
    if (target.isEmpty()) return null
    val base = runCatching { Url(currentUrl) }.getOrNull() ?: return null
    val baseProtocol = base.protocolOrNull
    if (baseProtocol !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return null
    val baseScheme = if (baseProtocol == URLProtocol.HTTPS) "https" else "http"

    val currentWithoutFragment = currentUrl.substringBefore('#')
    val schemeSeparator = currentWithoutFragment.indexOf("://")
    if (schemeSeparator < 0) return null
    val authorityEnd = currentWithoutFragment.indexOf('/', schemeSeparator + 3)
    val origin = if (authorityEnd < 0) currentWithoutFragment else currentWithoutFragment.substring(0, authorityEnd)
    val resolved = when {
        target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true) -> target
        target.startsWith("//") -> "$baseScheme:$target"
        target.startsWith('/') -> origin + normalizeRedirectPath(target)
        target.startsWith('?') -> origin + base.encodedPath + target
        target.startsWith('#') -> currentWithoutFragment
        else -> {
            val directory = base.encodedPath.substringBeforeLast('/', missingDelimiterValue = "") + "/"
            origin + normalizeRedirectPath(directory + target)
        }
    }.substringBefore('#')

    val parsed = runCatching { Url(resolved) }.getOrNull() ?: return null
    if (parsed.protocolOrNull !in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) return null
    if (parsed.user != null || parsed.password != null) return null
    if (baseProtocol == URLProtocol.HTTPS && parsed.protocolOrNull != URLProtocol.HTTPS) return null
    return parsed.toString().substringBefore('#')
}

private fun canonicalWebDavRedirectUrl(value: String): String = runCatching {
    val parsed = Url(value)
    val protocol = parsed.protocolOrNull?.name?.lowercase().orEmpty()
    "$protocol://${parsed.host.lowercase()}:${parsed.port}${parsed.encodedPath}" +
        parsed.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
}.getOrDefault(value.substringBefore('#'))

private fun normalizeRedirectPath(pathAndSuffix: String): String {
    val suffixIndex = pathAndSuffix.indexOfFirst { it == '?' || it == '#' }
    val rawPath = if (suffixIndex < 0) pathAndSuffix else pathAndSuffix.substring(0, suffixIndex)
    val suffix = if (suffixIndex < 0) "" else pathAndSuffix.substring(suffixIndex)
    val segments = mutableListOf<String>()
    rawPath.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments += segment
        }
    }
    val trailingSlash = rawPath.endsWith('/') && segments.isNotEmpty()
    return "/${segments.joinToString("/")}${if (trailingSlash) "/" else ""}$suffix"
}

/**
 * 绝对 href 安全校验(同源 + 禁 userinfo), 供 [resolveWebDavUrl]/[buildWebDavRequestUrl] 共用。
 * N-3: userinfo 注入(https://injected:token@host/...)在同源判定下会被放行, 注入文本随
 * playUrl 进入 mpv logcat(AAR 直写)/播放记录键; 与 MediaServerUrlPolicy 同款做法一律拒绝。
 * 错误文案不回显服务端 href(其中可能含敏感信息)。
 */
private fun requireSafeAbsoluteHref(path: String, baseUrl: String): String {
    val parsed = runCatching { Url(path) }.getOrNull()
    if (parsed?.user != null || parsed?.password != null) {
        throw WebDavException("WebDAV server returned a URL containing credentials, rejected")
    }
    if (!webDavUrlsHaveSameOrigin(path, baseUrl)) {
        throw WebDavException("WebDAV server returned a cross-origin URL, rejected to protect Basic credentials")
    }
    return path.substringBefore('#').substringBefore('?')
}

/**
 * PROPFIND href 是稳定资源身份，不能携带会话 query/fragment 进入 mediaKey、Intent、记录或同步数据。
 * 文件名中的问号必须以 `%3F` 表示，因此移除字面 query/fragment 不会破坏合法路径段。
 */
internal fun sanitizeWebDavHref(baseUrl: String, href: String): String {
    val trimmed = href.trim()
    val sanitized = when {
        trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) ->
            requireSafeAbsoluteHref(trimmed, baseUrl)
        ABSOLUTE_URI_SCHEME.containsMatchIn(trimmed) ->
            throw WebDavException("WebDAV server returned an unsupported absolute URL, rejected to protect Basic credentials")
        else -> trimmed.substringBefore('#').substringBefore('?')
    }
    if (sanitized.isEmpty()) {
        throw WebDavException("WebDAV server returned an invalid resource path")
    }
    return sanitized
}

/** 忽略查询、片段、尾斜杠、host 大小写与等价 percent-encoding，仅用于资源身份比较。 */
internal fun canonicalWebDavResourceUrl(url: String): String {
    val parsed = runCatching { Url(url) }.getOrNull()
    val protocol = parsed?.protocolOrNull
    if (parsed != null && protocol in setOf(URLProtocol.HTTP, URLProtocol.HTTPS)) {
        val scheme = if (protocol == URLProtocol.HTTPS) "https" else "http"
        return "$scheme|${parsed.host.lowercase()}|${parsed.port}|${canonicalWebDavPath(parsed.encodedPath)}"
    }
    val withoutFragment = url.substringBefore('#').substringBefore('?')
    val schemeIndex = withoutFragment.indexOf("://")
    if (schemeIndex < 0) return canonicalWebDavPath(withoutFragment)
    val scheme = withoutFragment.substring(0, schemeIndex).lowercase()
    val remainder = withoutFragment.substring(schemeIndex + 3)
    val authority = remainder.substringBefore('/').lowercase()
    val path = remainder.substringAfter('/', "")
    return "$scheme://$authority${canonicalWebDavPath("/$path")}"
}

private fun canonicalWebDavPath(path: String): String {
    val decoded = percentDecodeWebDav(path).replace('\\', '/')
    val normalized = decoded.split('/').fold(mutableListOf<String>()) { parts, segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(segment)
        }
        parts
    }
    return if (normalized.isEmpty()) "/" else "/${normalized.joinToString("/")}"
}

/**
 * 路径规范化：先 percent-decode，再按段重新编码，避免对服务器 href 重复编码。
 */
private fun normalizeWebDavPath(path: String): String =
    percentDecodeWebDav(path).split('/').joinToString("/") { percentEncodeWebDavSegment(it) }

private fun percentDecodeWebDav(value: String): String {
    val out = StringBuilder()
    val bytes = ArrayList<Byte>()
    fun flushBytes() {
        if (bytes.isNotEmpty()) {
            out.append(ByteArray(bytes.size) { bytes[it] }.decodeToString())
            bytes.clear()
        }
    }
    var index = 0
    while (index < value.length) {
        val char = value[index]
        if (char == '%' && index + 2 < value.length) {
            val byte = value.substring(index + 1, index + 3).toIntOrNull(16)
            if (byte != null) {
                bytes.add(byte.toByte())
                index += 3
                continue
            }
        }
        flushBytes()
        out.append(char)
        index++
    }
    flushBytes()
    return out.toString()
}

private val WEB_DAV_HEX_CHARS = "0123456789ABCDEF".toCharArray()

private fun percentEncodeWebDavSegment(segment: String): String {
    if (segment.isEmpty()) return ""
    val encoded = StringBuilder()
    for (byte in segment.encodeToByteArray()) {
        val unsigned = byte.toInt() and 0xFF
        val char = unsigned.toChar()
        val unreserved = unsigned in 0x30..0x39 || unsigned in 0x41..0x5A || unsigned in 0x61..0x7A ||
            char == '-' || char == '.' || char == '_' || char == '~'
        if (unreserved) {
            encoded.append(char)
        } else {
            encoded.append('%')
            encoded.append(WEB_DAV_HEX_CHARS[unsigned ushr 4])
            encoded.append(WEB_DAV_HEX_CHARS[unsigned and 0xF])
        }
    }
    return encoded.toString()
}

/**
 * WebDAV 异常。
 *
 * @param statusCode 失败对应的 HTTP 状态码(认证失败/不可重试响应/候选链耗尽时的最后响应码)。
 *   纯连接异常/超时/响应体超限等拿不到服务器响应的场景为 null。调用方应据此字段做分支(T2-m1),
 *   不要匹配 message 子串——失败消息内嵌 URL, 地址含 404/405 等数字时会误判。
 */
class WebDavException(
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null,
) : Exception(message, cause)

/** 从 WebDavConnection 构造客户端的便捷工厂。 */
fun WebDavConnection.toClient(httpClient: HttpClient): WebDavClient =
    WebDavClient(httpClient, baseUrl, username, password, customHeaders = customHeaders)
