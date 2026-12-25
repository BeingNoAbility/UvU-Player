package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.network.PlaybackOkHttpFactory
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineRouter
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.webdav.parsePropfindResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 协议中立的 HTTP(S) / 本地回环代理 / Ephemeral WebDAV 同目录资源发现器：
 * - 零第三方应用包名或私有路径硬编；
 * - Layer 1：1 RTT 尝试标准 WebDAV `PROPFIND Depth:1` 或 HTML autoindex 目录列表，一次枚举全部字幕、旁挂弹幕与同目录剧集；
 * - Layer 2：遇 `403`/`404` 时降级为有界并发 `HEAD`（`405` 降级 `Range: bytes=0-1023`）精准探测；
 * - 安全红线：禁透传视频 `?query`、跳过 `.m3u8`/`.mpd` 与签名链接、全部探测强制 `HttpRedirectPolicy.DENY`、
 *   完全忽略不可靠的 `Content-Type` 并强制执行三重反软 404（`CL != videoSize` + 随机 Canary + 首 1 KiB 魔数校验）。
 */
internal object HttpSiblingResourceDiscovery {

    private const val MAX_DIR_RESPONSE_BYTES = 256 * 1024
    private const val PROBE_CONNECT_TIMEOUT_MS = 1_500L
    private const val PROBE_READ_TIMEOUT_MS = 2_000L
    private const val PROBE_CALL_TIMEOUT_MS = 2_000L
    private const val LAYER2_TOTAL_BUDGET_MS = 3_000L
    private const val LAYER2_MAX_CONCURRENCY = 4
    private const val HEAD_SNIFF_BYTES = 1024

    private val PROPFIND_XML_BODY = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:">
          <d:prop>
            <d:displayname/>
            <d:resourcetype/>
            <d:getcontentlength/>
            <d:getlastmodified/>
          </d:prop>
        </d:propfind>
    """.trimIndent()

    private val HREF_REGEX = Regex("""(?i)<a\s+[^>]*href\s*=\s*["']([^"']+)["']""")

    internal data class EligibleHttpTarget(
        val origin: String,
        val host: String,
        val parentDirUrl: String,
        val parentDirPath: String,
        val encodedStemUrl: String,
        val decodedFileName: String,
        val decodedStem: String,
        val isPrivateOrLoopback: Boolean,
    ) {
        val dirCacheKey: String get() = parentDirUrl
        val stemCacheKey: String get() = encodedStemUrl
    }

    /** 校验 HTTP(S) 目标是否符合同目录发现准入条件（禁 query、禁 HLS/DASH、须有视频文件名后缀）。 */
    internal fun parseEligibleHttpTarget(rawUrl: String): EligibleHttpTarget? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        // 严禁对带 query 参数的动态/签名直链发起盲探测（防令牌重放/失效与误打公网 API）
        if ('?' in trimmed) return null
        val clean = trimmed.substringBefore('#')
        val schemeIdx = clean.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = clean.substring(0, schemeIdx).lowercase()
        val afterScheme = clean.substring(schemeIdx + 3)
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx <= 0) return null
        val authority = afterScheme.substring(0, slashIdx)
        if ('@' in authority) return null // 禁止内嵌 userInfo 直接进入探测 URL
        val rawPath = afterScheme.substring(slashIdx)
        if (rawPath.endsWith('/') || rawPath.length < 2) return null

        val lastSlash = rawPath.lastIndexOf('/')
        val parentDirPath = rawPath.substring(0, lastSlash + 1)
        val rawFileSegment = rawPath.substring(lastSlash + 1)
        if (rawFileSegment.isBlank()) return null

        val decodedFileName = decodeUrlComponentPreservingPlus(rawFileSegment)
        if ('/' in decodedFileName || '\\' in decodedFileName || decodedFileName == "." || decodedFileName == "..") {
            return null
        }
        if (PlaybackEngineRouter.isAdaptiveStreamingMedia(clean, decodedFileName)) return null
        if (!isVideoFile(decodedFileName)) return null

        val rawDot = rawFileSegment.lastIndexOf('.')
        val decodedDot = decodedFileName.lastIndexOf('.')
        if (rawDot <= 0 || decodedDot <= 0) return null

        val encodedStemSegment = rawFileSegment.substring(0, rawDot)
        val decodedStem = decodedFileName.substring(0, decodedDot)
        val origin = "$scheme://$authority"
        val host = extractHostOnly(authority) ?: return null
        return EligibleHttpTarget(
            origin = origin,
            host = host,
            parentDirUrl = "$origin$parentDirPath",
            parentDirPath = parentDirPath,
            encodedStemUrl = "$origin$parentDirPath$encodedStemSegment",
            decodedFileName = decodedFileName,
            decodedStem = decodedStem,
            isPrivateOrLoopback = isPrivateOrLoopbackHost(host),
        )
    }

    internal fun isPrivateOrLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim().trimStart('[').trimEnd(']').lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host.endsWith(".local")) return true
        if (host.startsWith("127.")) return true
        // 仅对纯 IP 字面量做 InetAddress 解析，绝不在主机名上触发阻塞 DNS 查询
        val looksLikeIp = host.all { it.isDigit() || it == '.' } || ':' in host
        if (!looksLikeIp) return false
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return when (addr) {
            is Inet4Address -> addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
            is Inet6Address -> {
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) {
                    true
                } else {
                    val b0 = addr.address[0].toInt() and 0xFF
                    // RFC 4193 IPv6 Unique Local Address (fc00::/7)
                    (b0 and 0xFE) == 0xFC
                }
            }
            else -> false
        }
    }

    /** 自动/偏好排序的同目录外挂字幕候选枚举（优先 Layer 1 目录枚举，失败降级 Layer 2 精准探测）。 */
    suspend fun listSiblingSubtitles(
        playUrl: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        preference: String,
        isEphemeralWebDav: Boolean,
        videoSizeBytes: Long? = null,
        cache: SiblingDiscoveryCache? = null,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient = ::defaultClient,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        val target = parseEligibleHttpTarget(playUrl) ?: return@withContext emptyList()
        val safeHeaders = sameOriginHeaders(playUrl, target.parentDirUrl, headers)

        val dirListing = discoverDirectoryListing(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            isEphemeralWebDav = isEphemeralWebDav,
            cache = cache,
            clientFactory = clientFactory,
        )
        if (dirListing.supported) {
            return@withContext SiblingSubtitleMatcher.automaticCandidates(
                entries = dirListing.entries,
                videoTitle = target.decodedFileName,
                preference = preference,
            ).map { entry ->
                buildHttpSubtitleCandidate(
                    displayName = entry.name,
                    url = entry.path,
                    knownSize = entry.size,
                    allEntries = dirListing.entries,
                    mainUrl = playUrl,
                    headers = safeHeaders,
                    allowInsecureTls = allowInsecureTls,
                    clientFactory = clientFactory,
                )
            }
        }

        val probed = probeLayer2Subtitles(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            preference = preference,
            isEphemeralWebDav = isEphemeralWebDav,
            videoSizeBytes = videoSizeBytes,
            cache = cache,
            clientFactory = clientFactory,
        )
        val entries = probed.map { MediaEntry(name = it.displayName, path = it.url, isDirectory = false, size = it.contentLength.coerceAtLeast(0L)) }
        SiblingSubtitleMatcher.automaticCandidates(entries, target.decodedFileName, preference).map { entry ->
            buildHttpSubtitleCandidate(
                displayName = entry.name,
                url = entry.path,
                knownSize = entry.size,
                allEntries = entries,
                mainUrl = playUrl,
                headers = safeHeaders,
                allowInsecureTls = allowInsecureTls,
                clientFactory = clientFactory,
            )
        }
    }

    /** 列出同目录全部字幕（供「从同目录选择字幕」弹窗；复用 Layer 1 目录快照或 Layer 2 探测缓存）。 */
    suspend fun listAllSiblingSubtitles(
        playUrl: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        preference: String = "sc",
        isEphemeralWebDav: Boolean,
        videoSizeBytes: Long? = null,
        cache: SiblingDiscoveryCache? = null,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient = ::defaultClient,
    ): List<SiblingSubtitleCandidate> = withContext(Dispatchers.IO) {
        val target = parseEligibleHttpTarget(playUrl) ?: return@withContext emptyList()
        val safeHeaders = sameOriginHeaders(playUrl, target.parentDirUrl, headers)

        val dirListing = discoverDirectoryListing(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            isEphemeralWebDav = isEphemeralWebDav,
            cache = cache,
            clientFactory = clientFactory,
        )
        if (dirListing.supported) {
            return@withContext SiblingSubtitleMatcher.allSubtitles(dirListing.entries).map { entry ->
                buildHttpSubtitleCandidate(
                    displayName = entry.name,
                    url = entry.path,
                    knownSize = entry.size,
                    allEntries = dirListing.entries,
                    mainUrl = playUrl,
                    headers = safeHeaders,
                    allowInsecureTls = allowInsecureTls,
                    clientFactory = clientFactory,
                )
            }
        }

        val probed = probeLayer2Subtitles(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            preference = preference,
            isEphemeralWebDav = isEphemeralWebDav,
            videoSizeBytes = videoSizeBytes,
            cache = cache,
            clientFactory = clientFactory,
        )
        val entries = probed.map { MediaEntry(name = it.displayName, path = it.url, isDirectory = false, size = it.contentLength.coerceAtLeast(0L)) }
        SiblingSubtitleMatcher.allSubtitles(entries).map { entry ->
            buildHttpSubtitleCandidate(
                displayName = entry.name,
                url = entry.path,
                knownSize = entry.size,
                allEntries = entries,
                mainUrl = playUrl,
                headers = safeHeaders,
                allowInsecureTls = allowInsecureTls,
                clientFactory = clientFactory,
            )
        }
    }

    /** 列出可枚举目录中的同目录视频条目（严格仅限 Layer 1 目录枚举成功时返回；严禁 Layer 2 猜文件名）。 */
    suspend fun listDirectoryVideosIfEnumerable(
        playUrl: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        isEphemeralWebDav: Boolean,
        cache: SiblingDiscoveryCache? = null,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient = ::defaultClient,
    ): List<MediaEntry> = withContext(Dispatchers.IO) {
        val target = parseEligibleHttpTarget(playUrl) ?: return@withContext emptyList()
        val safeHeaders = sameOriginHeaders(playUrl, target.parentDirUrl, headers)
        val dirListing = discoverDirectoryListing(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            isEphemeralWebDav = isEphemeralWebDav,
            cache = cache,
            clientFactory = clientFactory,
        )
        if (!dirListing.supported) return@withContext emptyList()
        dirListing.entries.filter { !it.isDirectory && isVideoFile(it.name) }
    }

    /** 探测并读取同目录旁挂文件（如 `.danmaku.xml` / `.xml` / `.danmaku.json`）。 */
    suspend fun loadSiblingSidecar(
        playUrl: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        suffixes: List<String>,
        maxBytes: Long,
        isEphemeralWebDav: Boolean,
        videoSizeBytes: Long? = null,
        cache: SiblingDiscoveryCache? = null,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient = ::defaultClient,
    ): SidecarFile? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L || suffixes.isEmpty()) return@withContext null
        val target = parseEligibleHttpTarget(playUrl) ?: return@withContext null
        val normalizedSuffixes = suffixes.mapNotNull { it.trim().trimStart('.').takeIf(String::isNotEmpty) }.distinct().take(4)
        if (normalizedSuffixes.isEmpty()) return@withContext null

        val sidecarCacheKey = "${target.stemCacheKey}|${normalizedSuffixes.joinToString(",")}"
        if (cache != null && cache.hasSidecarResult(sidecarCacheKey)) {
            return@withContext cache.getSidecarResult(sidecarCacheKey)
        }

        val safeHeaders = sameOriginHeaders(playUrl, target.parentDirUrl, headers)
        val dirListing = discoverDirectoryListing(
            target = target,
            safeHeaders = safeHeaders,
            allowInsecureTls = allowInsecureTls,
            isEphemeralWebDav = isEphemeralWebDav,
            cache = cache,
            clientFactory = clientFactory,
        )

        var found: SidecarFile? = null
        if (dirListing.supported) {
            for (suffix in normalizedSuffixes) {
                val wantedName = "${target.decodedStem}.$suffix"
                val matched = dirListing.entries.firstOrNull { !it.isDirectory && it.name.equals(wantedName, ignoreCase = true) }
                    ?: continue
                if (matched.size > maxBytes) continue
                val bytes = downloadBoundedPayload(
                    url = matched.path,
                    safeHeaders = safeHeaders,
                    allowInsecureTls = allowInsecureTls,
                    maxBytes = maxBytes,
                    redirectPolicy = HttpRedirectPolicy.FOLLOW_LIMITED,
                    clientFactory = clientFactory,
                ) ?: continue
                if (SubtitleFormatSniffer.isValidSidecarPayload(bytes.copyOf(minOf(bytes.size, HEAD_SNIFF_BYTES)), suffix)) {
                    found = SidecarFile(fileName = matched.name, matchedSuffix = suffix, bytes = bytes)
                    break
                }
            }
            cache?.putSidecarResult(sidecarCacheKey, found)
            return@withContext found
        }

        // Layer 2 旁挂探测：仅限回环 / 私有局域网 / Ephemeral WebDAV（绝不对未知公网主机发盲猜请求）
        if (!target.isPrivateOrLoopback && !isEphemeralWebDav) {
            cache?.putSidecarResult(sidecarCacheKey, null)
            return@withContext null
        }

        val probeClient = createProbeClient(target.parentDirUrl, safeHeaders, allowInsecureTls, clientFactory)
        var canaryChecked = false
        var canaryIsSoft404 = false
        for (suffix in normalizedSuffixes) {
            val candUrl = "${target.encodedStemUrl}.$suffix"
            val candName = "${target.decodedStem}.$suffix"
            val headOutcome = probeCandidateHeadOrRange(
                client = probeClient,
                url = candUrl,
                safeHeaders = safeHeaders,
                maxBytes = maxBytes,
                videoSizeBytes = videoSizeBytes,
            )
            if (headOutcome == null || headOutcome.abortAll) {
                if (headOutcome?.abortAll == true) break
                continue
            }
            if (!canaryChecked) {
                canaryChecked = true
                canaryIsSoft404 = isServerSoft404Canary(probeClient, target, safeHeaders)
            }
            if (canaryIsSoft404) break
            val headBytes = headOutcome.prefetchedHead ?: fetchHeadBytes(probeClient, candUrl, safeHeaders) ?: continue
            if (!SubtitleFormatSniffer.isValidSidecarPayload(headBytes, suffix)) continue
            val fullBytes = downloadBoundedPayload(
                url = candUrl,
                safeHeaders = safeHeaders,
                allowInsecureTls = allowInsecureTls,
                maxBytes = maxBytes,
                redirectPolicy = HttpRedirectPolicy.DENY,
                clientFactory = clientFactory,
            ) ?: continue
            if (SubtitleFormatSniffer.isValidSidecarPayload(fullBytes.copyOf(minOf(fullBytes.size, HEAD_SNIFF_BYTES)), suffix)) {
                found = SidecarFile(fileName = candName, matchedSuffix = suffix, bytes = fullBytes)
                break
            }
        }
        cache?.putSidecarResult(sidecarCacheKey, found)
        found
    }

    private sealed interface PropfindOutcome {
        data class Found(val entries: List<MediaEntry>) : PropfindOutcome
        data class Forbidden(val code: Int) : PropfindOutcome
        data class Unsupported(val code: Int) : PropfindOutcome
    }

    private suspend fun discoverDirectoryListing(
        target: EligibleHttpTarget,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        isEphemeralWebDav: Boolean,
        cache: SiblingDiscoveryCache?,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient,
    ): CachedHttpDirectoryListing {
        suspend fun fetchListing(): CachedHttpDirectoryListing {
            // 仅对 Ephemeral WebDAV、回环/局域网或无 query 路径直链尝试 1 RTT 目录枚举
            val probeClient = createProbeClient(target.parentDirUrl, safeHeaders, allowInsecureTls, clientFactory)
            val propfindOutcome = tryPropfindDirectory(probeClient, target, safeHeaders)
            if (propfindOutcome is PropfindOutcome.Found) {
                PlaybackDiagLog.sibling("http_l1", "propfind_ok", hits = propfindOutcome.entries.size, code = 207)
                return CachedHttpDirectoryListing(supported = true, entries = propfindOutcome.entries)
            }
            if (propfindOutcome is PropfindOutcome.Forbidden) {
                // 服务端已明确 401/403 禁止目录访问，直接跳过 HTML autoindex 进入 Layer 2
                PlaybackDiagLog.sibling("http_l1", "propfind_forbidden", hits = 0, code = propfindOutcome.code)
                return CachedHttpDirectoryListing(supported = false)
            }

            // PROPFIND 不可用（400/405/501 等）时试一次 HTML autoindex
            val htmlResult = if (!isEphemeralWebDav) {
                tryHtmlAutoindexDirectory(probeClient, target, safeHeaders)
            } else {
                null
            }
            return if (htmlResult != null) {
                PlaybackDiagLog.sibling("http_l1", "html_ok", hits = htmlResult.size, code = 200)
                CachedHttpDirectoryListing(supported = true, entries = htmlResult)
            } else {
                PlaybackDiagLog.sibling(
                    "http_l1",
                    "unsupported",
                    hits = 0,
                    code = (propfindOutcome as? PropfindOutcome.Unsupported)?.code ?: 0,
                )
                CachedHttpDirectoryListing(supported = false)
            }
        }
        return cache?.getOrComputeDirectoryListing(target.dirCacheKey) { fetchListing() } ?: fetchListing()
    }

    private suspend fun tryPropfindDirectory(
        client: OkHttpClient,
        target: EligibleHttpTarget,
        safeHeaders: Map<String, String>,
    ): PropfindOutcome {
        val reqBuilder = Request.Builder()
            .url(target.parentDirUrl)
            .method("PROPFIND", PROPFIND_XML_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .header("Depth", "1")
            // 强制 Connection: close 与 identity：防止嵌入式 HTTP 服务（如 NanoHTTPD）不读未知方法请求体就回 403/405 导致 keep-alive 粘包错位
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
        for ((k, v) in safeHeaders) reqBuilder.header(k, v)
        val call = client.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) return PropfindOutcome.Forbidden(resp.code)
                if (resp.code != 207 && resp.code != 200) return PropfindOutcome.Unsupported(resp.code)
                val rawBytes = readLimitedResponseBytes(resp.body.byteStream(), MAX_DIR_RESPONSE_BYTES, call)
                    ?: return PropfindOutcome.Unsupported(resp.code)
                val xml = rawBytes.toString(Charsets.UTF_8)
                val parsed = runCatching { parsePropfindResponse(xml) }.getOrNull()
                    ?: return PropfindOutcome.Unsupported(resp.code)
                val resolved = normalizePropfindChildren(parsed, target)
                if (resolved.isNotEmpty()) PropfindOutcome.Found(resolved) else PropfindOutcome.Unsupported(resp.code)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            PropfindOutcome.Unsupported(0)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun normalizePropfindChildren(
        parsed: List<MediaEntry>,
        target: EligibleHttpTarget,
    ): List<MediaEntry> {
        val parentNorm = decodeUrlComponentPreservingPlus(target.parentDirPath).trimEnd('/')
        val out = ArrayList<MediaEntry>(parsed.size)
        val seen = HashSet<String>()
        for (entry in parsed) {
            val rawHref = entry.path.trim()
            if (rawHref.isEmpty() || '?' in rawHref || '#' in rawHref) continue
            val resolvedPath = resolveSameOriginChildPath(rawHref, target) ?: continue
            val decodedChildPath = decodeUrlComponentPreservingPlus(resolvedPath).trimEnd('/')
            // 排除父目录自身与越出当前目录的条目
            if (decodedChildPath == parentNorm) continue
            val relPart = if (parentNorm.isEmpty()) {
                decodedChildPath.trimStart('/')
            } else {
                if (!decodedChildPath.startsWith("$parentNorm/")) continue
                decodedChildPath.removePrefix("$parentNorm/")
            }
            if (relPart.isEmpty() || '/' in relPart || relPart == "." || relPart == "..") continue
            val fullUrl = "${target.origin}$resolvedPath"
            if (!seen.add(fullUrl)) continue
            out += MediaEntry(
                name = relPart,
                path = fullUrl,
                isDirectory = entry.isDirectory,
                size = entry.size,
                lastModified = entry.lastModified,
            )
        }
        return out
    }

    private suspend fun tryHtmlAutoindexDirectory(
        client: OkHttpClient,
        target: EligibleHttpTarget,
        safeHeaders: Map<String, String>,
    ): List<MediaEntry>? {
        val reqBuilder = Request.Builder().url(target.parentDirUrl).get()
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
        for ((k, v) in safeHeaders) reqBuilder.header(k, v)
        val call = client.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code != 200) return null
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if ("text/html" !in ct && "application/xhtml" !in ct) return null
                val rawBytes = readLimitedResponseBytes(resp.body.byteStream(), MAX_DIR_RESPONSE_BYTES, call) ?: return null
                val html = rawBytes.toString(Charsets.UTF_8)
                parseHtmlAutoindexChildren(html, target)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    /** 严格解析 HTML `<a href>` 索引：仅采纳当前目录相对子项，严拒 `..`/`%2f`/`/`/跨源/query，且必须包含当前视频文件名。 */
    internal fun parseHtmlAutoindexChildren(html: String, target: EligibleHttpTarget): List<MediaEntry>? {
        val out = ArrayList<MediaEntry>()
        val seen = HashSet<String>()
        var containsCurrentVideo = false

        for (match in HREF_REGEX.findAll(html)) {
            val rawHref = match.groupValues[1].trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || '?' in rawHref || '#' in rawHref) continue
            if (rawHref.startsWith("javascript:", ignoreCase = true) ||
                rawHref.startsWith("mailto:", ignoreCase = true)
            ) {
                continue
            }
            val lower = rawHref.lowercase()
            if ("%2f" in lower || "%5c" in lower || '\\' in rawHref || ".." in rawHref) continue

            val childEncodedSegment: String = when {
                rawHref.startsWith("http://", ignoreCase = true) ||
                    rawHref.startsWith("https://", ignoreCase = true) ||
                    rawHref.startsWith("//") -> continue // 严拒绝对/跨源链接
                rawHref.startsWith("/") -> {
                    // 仅允许当前 parentDirPath 的直接单层子项
                    if (!rawHref.startsWith(target.parentDirPath)) continue
                    val rest = rawHref.removePrefix(target.parentDirPath)
                    if (rest.isEmpty() || rest.trimEnd('/').contains('/')) continue
                    rest
                }
                else -> {
                    val cleaned = rawHref.removePrefix("./")
                    if (cleaned.isEmpty() || cleaned.trimEnd('/').contains('/')) continue
                    cleaned
                }
            }
            val isDir = childEncodedSegment.endsWith('/')
            val segNoSlash = childEncodedSegment.trimEnd('/')
            if (segNoSlash.isEmpty() || segNoSlash == "." || segNoSlash == "..") continue
            val decodedName = decodeUrlComponentPreservingPlus(segNoSlash)
            if ('/' in decodedName || '\\' in decodedName || decodedName == "." || decodedName == "..") continue

            val fullUrl = "${target.parentDirUrl}$segNoSlash"
            if (!seen.add(fullUrl)) continue
            if (!isDir && decodedName.equals(target.decodedFileName, ignoreCase = true)) {
                containsCurrentVideo = true
            }
            out += MediaEntry(name = decodedName, path = fullUrl, isDirectory = isDir)
        }
        return out.takeIf { containsCurrentVideo && it.isNotEmpty() }
    }

    private suspend fun probeLayer2Subtitles(
        target: EligibleHttpTarget,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        preference: String,
        isEphemeralWebDav: Boolean,
        videoSizeBytes: Long?,
        cache: SiblingDiscoveryCache?,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient,
    ): List<CachedHttpProbedResource> {
        val probeCacheKey = "${target.stemCacheKey}|${preference.lowercase()}"
        cache?.getProbedSubtitles(probeCacheKey)?.let { return it }

        val candidateSuffixes = buildLayer2SubtitleSuffixes(
            preference = preference,
            fullMode = target.isPrivateOrLoopback || isEphemeralWebDav,
        )
        if (candidateSuffixes.isEmpty()) return emptyList()

        val probeClient = createProbeClient(target.parentDirUrl, safeHeaders, allowInsecureTls, clientFactory)
        val semaphore = Semaphore(LAYER2_MAX_CONCURRENCY)
        val abortAll = AtomicBoolean(false)
        val ioFailureCount = AtomicInteger(0)
        val canarySoft404Detected = AtomicBoolean(false)
        val canaryLock = Any()
        var canaryDeferred: CompletableDeferred<Boolean>? = null

        suspend fun checkCanarySoft404Once(): Boolean {
            val (deferred, isLeader) = synchronized(canaryLock) {
                val existing = canaryDeferred
                if (existing != null) {
                    existing to false
                } else {
                    val created = CompletableDeferred<Boolean>()
                    canaryDeferred = created
                    created to true
                }
            }
            if (!isLeader) return deferred.await()
            val soft404 = try {
                isServerSoft404Canary(probeClient, target, safeHeaders)
            } catch (ce: CancellationException) {
                deferred.cancel(ce)
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (soft404) {
                canarySoft404Detected.set(true)
                abortAll.set(true)
            }
            deferred.complete(soft404)
            return soft404
        }

        val hits = withTimeoutOrNull(LAYER2_TOTAL_BUDGET_MS) {
            coroutineScope {
                candidateSuffixes.map { suffix ->
                    async(Dispatchers.IO) {
                        if (abortAll.get()) return@async null
                        semaphore.withPermit {
                            if (abortAll.get()) return@withPermit null
                            val candUrl = "${target.encodedStemUrl}.$suffix"
                            val candName = "${target.decodedStem}.$suffix"
                            val ext = suffix.substringAfterLast('.').lowercase()
                            val maxBytes = maxExternalSubtitleBytesFor(candName)
                            val headOutcome = probeCandidateHeadOrRange(
                                client = probeClient,
                                url = candUrl,
                                safeHeaders = safeHeaders,
                                maxBytes = maxBytes,
                                videoSizeBytes = videoSizeBytes,
                            ) ?: return@withPermit null
                            if (headOutcome.abortAll) {
                                abortAll.set(true)
                                return@withPermit null
                            }
                            if (headOutcome.transientIoError) {
                                if (ioFailureCount.incrementAndGet() >= 2) abortAll.set(true)
                                return@withPermit null
                            }
                            if (checkCanarySoft404Once() || abortAll.get()) return@withPermit null
                            val headBytes = headOutcome.prefetchedHead
                                ?: fetchHeadBytes(probeClient, candUrl, safeHeaders)
                                ?: return@withPermit null
                            if (!SubtitleFormatSniffer.isValidSubtitlePayload(headBytes, ext)) {
                                return@withPermit null
                            }
                            CachedHttpProbedResource(
                                displayName = candName,
                                url = candUrl,
                                contentLength = headOutcome.contentLength,
                            )
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        }.orEmpty()

        val result = if (canarySoft404Detected.get()) {
            emptyList()
        } else {
            hits
        }
        PlaybackDiagLog.sibling(
            stage = "http_l2",
            result = when {
                canarySoft404Detected.get() -> "canary_soft404"
                abortAll.get() -> "aborted"
                result.isNotEmpty() -> "ok"
                else -> "miss"
            },
            hits = result.size,
        )
        cache?.putProbedSubtitles(probeCacheKey, result)
        return result
    }

    internal fun buildLayer2SubtitleSuffixes(preference: String, fullMode: Boolean): List<String> {
        if (!fullMode) {
            // 公网无 query 非 WebDAV 静态直链：最多 2 次精确同名探测，防触发 429/WAF
            return listOf("ass", "srt")
        }
        val exact = listOf("ass", "ssa", "srt", "vtt", "sup")
        val lang = when (preference.lowercase()) {
            "tc" -> listOf("tc.ass", "cht.ass", "sc.ass", "zh.ass", "tc.srt")
            else -> listOf("sc.ass", "chs.ass", "zh.ass", "tc.ass", "sc.srt")
        }
        return exact + lang
    }

    private data class HeadProbeOutcome(
        val contentLength: Long,
        val prefetchedHead: ByteArray? = null,
        val abortAll: Boolean = false,
        val transientIoError: Boolean = false,
    )

    private suspend fun probeCandidateHeadOrRange(
        client: OkHttpClient,
        url: String,
        safeHeaders: Map<String, String>,
        maxBytes: Long,
        videoSizeBytes: Long?,
    ): HeadProbeOutcome? {
        // 强制 Connection: close + identity：部分嵌入式 HTTP 服务（如 NanoHTTPD）会在 HEAD 200 后违规下发文件体，
        // 断连隔离可彻底杜绝连接池粘包污染后续 Range GET 与主播放连接池。
        val headReq = Request.Builder().url(url).head()
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
            .apply { for ((k, v) in safeHeaders) header(k, v) }
            .build()
        val call = client.newCall(headReq)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        val statusAndLen: Pair<Int, Long>? = try {
            call.execute().use { resp ->
                resp.code to (resp.header("Content-Length")?.toLongOrNull() ?: -1L)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return HeadProbeOutcome(contentLength = -1L, transientIoError = true)
        } catch (_: Throwable) {
            return null
        } finally {
            cancelHandle?.dispose()
        }

        val (code, cl) = statusAndLen ?: return null
        if (code == 429 || code == 503) {
            return HeadProbeOutcome(contentLength = -1L, abortAll = true)
        }
        if (code == 405 || code == 501) {
            // 服务端不支持 HEAD，降级单次 GET Range: bytes=0-1023
            return probeByRangeGet(client, url, safeHeaders, maxBytes, videoSizeBytes)
        }
        if (code != 200 && code != 206) return null
        if (cl == 0L) return null
        if (cl > maxBytes) return null
        if (videoSizeBytes != null && videoSizeBytes > 0L && cl == videoSizeBytes) return null
        return HeadProbeOutcome(contentLength = cl)
    }

    private suspend fun probeByRangeGet(
        client: OkHttpClient,
        url: String,
        safeHeaders: Map<String, String>,
        maxBytes: Long,
        videoSizeBytes: Long?,
    ): HeadProbeOutcome? {
        val req = Request.Builder().url(url).get()
            .header("Range", "bytes=0-${HEAD_SNIFF_BYTES - 1}")
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
            .apply { for ((k, v) in safeHeaders) header(k, v) }
            .build()
        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code == 429 || resp.code == 503) {
                    return HeadProbeOutcome(contentLength = -1L, abortAll = true)
                }
                if (resp.code != 200 && resp.code != 206) return null
                val totalLen = parseTotalLengthFromHeaders(resp.header("Content-Range"), resp.header("Content-Length"))
                if (totalLen == 0L || totalLen > maxBytes) return null
                if (videoSizeBytes != null && videoSizeBytes > 0L && totalLen == videoSizeBytes) return null
                val head = readUpToBytes(resp.body.byteStream(), HEAD_SNIFF_BYTES, call)
                if (head.isEmpty()) return null
                HeadProbeOutcome(contentLength = totalLen, prefetchedHead = head)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            HeadProbeOutcome(contentLength = -1L, transientIoError = true)
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun isServerSoft404Canary(
        client: OkHttpClient,
        target: EligibleHttpTarget,
        safeHeaders: Map<String, String>,
    ): Boolean {
        val rand = UUID.randomUUID().toString().take(8)
        val canaryUrl = "${target.encodedStemUrl}.__uvu_404_canary_$rand.ass"
        val req = Request.Builder().url(canaryUrl).head()
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
            .apply { for ((k, v) in safeHeaders) header(k, v) }
            .build()
        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code == 405 || resp.code == 501) {
                    val getReq = Request.Builder().url(canaryUrl).get()
                        .header("Range", "bytes=0-63")
                        .header("Connection", "close")
                        .header("Accept-Encoding", "identity")
                        .apply { for ((k, v) in safeHeaders) header(k, v) }
                        .build()
                    val getCall = client.newCall(getReq)
                    getCall.execute().use { getResp ->
                        val ok = getResp.code in 200..299
                        runCatching { getCall.cancel() }
                        ok
                    }
                } else {
                    resp.code in 200..299
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun fetchHeadBytes(
        client: OkHttpClient,
        url: String,
        safeHeaders: Map<String, String>,
    ): ByteArray? {
        val req = Request.Builder().url(url).get()
            .header("Range", "bytes=0-${HEAD_SNIFF_BYTES - 1}")
            .header("Connection", "close")
            .header("Accept-Encoding", "identity")
            .apply { for ((k, v) in safeHeaders) header(k, v) }
            .build()
        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) return null
                val bytes = readUpToBytes(resp.body.byteStream(), HEAD_SNIFF_BYTES, call)
                bytes.takeIf { it.isNotEmpty() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun downloadBoundedPayload(
        url: String,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        maxBytes: Long,
        redirectPolicy: HttpRedirectPolicy,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient,
    ): ByteArray? {
        val client = clientFactory(url, safeHeaders, allowInsecureTls, redirectPolicy).newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(url).get().apply {
            for ((k, v) in safeHeaders) header(k, v)
        }.build()
        val call = client.newCall(req)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        return try {
            call.execute().use { resp ->
                if (resp.code !in 200..299) return null
                val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (cl > maxBytes) {
                    runCatching { call.cancel() }
                    return null
                }
                val bytes = readLimitedResponseBytes(resp.body.byteStream(), maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), call)
                bytes?.takeIf { it.isNotEmpty() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun buildHttpSubtitleCandidate(
        displayName: String,
        url: String,
        knownSize: Long,
        allEntries: List<MediaEntry>,
        mainUrl: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient,
    ): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, displayName)
        val sameOrigin = ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainUrl, url)
        val safeHeaders = if (sameOrigin) headers else emptyMap()
        val effectiveAllowInsecure = sameOrigin && allowInsecureTls
        val redirectPolicy = if (safeHeaders.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW

        fun rangeFactory(targetUrl: String, size: Long): () -> MediaByteSource = {
            val client = clientFactory(targetUrl, safeHeaders, effectiveAllowInsecure, redirectPolicy)
            HttpRangeByteSource(
                url = targetUrl,
                headers = safeHeaders,
                client = client,
                knownLength = if (size > 0L) size else -1L,
            )
        }

        return SiblingSubtitleCandidate(
            displayName = displayName,
            byteSourceFactory = rangeFactory(url, knownSize),
            companionByteSourceFactory = companion?.let { c -> rangeFactory(c.path, c.size) },
        ) { dest ->
            val maxBytes = maxExternalSubtitleBytesFor(displayName)
            val client = clientFactory(url, safeHeaders, effectiveAllowInsecure, redirectPolicy).newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(url).get().apply {
                for ((k, v) in safeHeaders) header(k, v)
            }.build()
            val call = client.newCall(req)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
            try {
                call.execute().use { resp ->
                    if (resp.code !in 200..299) return@use false
                    resp.body.byteStream().use { ins ->
                        dest.outputStream().use { out -> ins.copyExternalSubtitleTo(out, maxBytes) }
                    }
                    dest.length() > 0L
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    private fun createProbeClient(
        url: String,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        clientFactory: (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient,
    ): OkHttpClient = clientFactory(url, safeHeaders, allowInsecureTls, HttpRedirectPolicy.DENY)
        .newBuilder()
        // 独立零空闲连接池：严禁探测连接污染主播放连接池，且彻底免疫违规在 HEAD 后发包体的嵌入式 HTTP 服务器
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .connectTimeout(PROBE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun defaultClient(
        url: String,
        headers: Map<String, String>,
        allowInsecureTls: Boolean,
        redirectPolicy: HttpRedirectPolicy,
    ): OkHttpClient = PlaybackOkHttpFactory.createPlaybackClient(
        initialUrl = url,
        redirectPolicy = redirectPolicy,
        allowInsecureTls = allowInsecureTls,
        headers = headers,
    )

    private fun sameOriginHeaders(mainUrl: String, targetUrl: String, headers: Map<String, String>): Map<String, String> =
        if (headers.isNotEmpty() && ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainUrl, targetUrl)) {
            headers
        } else {
            emptyMap()
        }

    private fun resolveSameOriginChildPath(rawHref: String, target: EligibleHttpTarget): String? {
        if (rawHref.startsWith("http://", ignoreCase = true) || rawHref.startsWith("https://", ignoreCase = true)) {
            if (!ExternalUriSecurityPolicy.sameOriginSchemeHostPort(target.origin, rawHref)) return null
            val afterScheme = rawHref.substringAfter("://")
            val slash = afterScheme.indexOf('/')
            return if (slash >= 0) afterScheme.substring(slash) else "/"
        }
        return if (rawHref.startsWith("/")) {
            rawHref
        } else {
            "${target.parentDirPath}${rawHref.removePrefix("./")}"
        }
    }

    private fun extractHostOnly(authority: String): String? {
        val noUser = authority.substringAfterLast('@')
        if (noUser.startsWith("[")) {
            val end = noUser.indexOf(']')
            return if (end > 1) noUser.substring(1, end) else null
        }
        return noUser.substringBefore(':').takeIf { it.isNotBlank() }
    }

    private fun parseTotalLengthFromHeaders(contentRange: String?, contentLength: String?): Long {
        if (!contentRange.isNullOrBlank()) {
            val totalStr = contentRange.substringAfter('/', "").trim()
            totalStr.toLongOrNull()?.let { return it }
        }
        return contentLength?.toLongOrNull() ?: -1L
    }

    private fun readUpToBytes(input: java.io.InputStream, maxBytes: Int, call: okhttp3.Call): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 1024))
        val buf = ByteArray(1024)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        if (remaining == 0) {
            // 若服务端无视 Range 返回整文件 200，读满首部即取消连接避免浪费带宽
            runCatching { call.cancel() }
        }
        return out.toByteArray()
    }

    private fun readLimitedResponseBytes(input: java.io.InputStream, maxBytes: Int, call: okhttp3.Call): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                runCatching { call.cancel() }
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
