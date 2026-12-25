package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.io.HttpRangeByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.extension.SidecarFile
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal typealias HttpProbeClientFactory =
    (String, Map<String, String>, Boolean, HttpRedirectPolicy) -> OkHttpClient

internal data class HttpSiblingProbeRequest(
    val playUrl: String,
    val headers: Map<String, String>,
    val allowInsecureTls: Boolean,
    val isEphemeralWebDav: Boolean,
    val videoSizeBytes: Long? = null,
    val cache: SiblingDiscoveryCache? = null,
    val clientFactory: HttpProbeClientFactory = HttpSiblingResourceDiscovery::defaultClient,
)

internal data class HttpSubtitleFetchContext(
    val mainUrl: String,
    val headers: Map<String, String>,
    val allowInsecureTls: Boolean,
    val clientFactory: HttpProbeClientFactory,
)

/**
 * HTTP 同目录资源发现 Layer 2 探测器：
 * - 负责有界并发 `HEAD`/`Range` 探测、随机 Canary 反软 404、首 1 KiB 魔数校验与字幕/旁挂下载构造；
 * - 统一经 [createProbeClient] 强制零空闲 `ConnectionPool(0, 1, MILLISECONDS)`、`Connection: close` 与 `HttpRedirectPolicy.DENY`，
 *   隔离探测连接池并彻底免疫违规在 HEAD 后发包体的嵌入式 HTTP 服务。
 */
internal object HttpSiblingLayer2Prober {

    private const val PROBE_CONNECT_TIMEOUT_MS = 1_500L
    private const val PROBE_READ_TIMEOUT_MS = 2_000L
    private const val PROBE_CALL_TIMEOUT_MS = 2_000L
    private const val LAYER2_TOTAL_BUDGET_MS = 3_000L
    private const val LAYER2_MAX_CONCURRENCY = 4
    internal const val HEAD_SNIFF_BYTES = 1024

    private data class HeadProbeOutcome(
        val contentLength: Long,
        val prefetchedHead: ByteArray? = null,
        val abortAll: Boolean = false,
        val transientIoError: Boolean = false,
    )

    internal fun createProbeClient(
        url: String,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        clientFactory: HttpProbeClientFactory,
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

    internal suspend fun probeLayer2Subtitles(
        target: HttpSiblingResourceDiscovery.EligibleHttpTarget,
        safeHeaders: Map<String, String>,
        preference: String,
        request: HttpSiblingProbeRequest,
    ): List<CachedHttpProbedResource> {
        val probeCacheKey = "${target.stemCacheKey}|${preference.lowercase()}"
        request.cache?.getProbedSubtitles(probeCacheKey)?.let { return it }

        val candidateSuffixes = buildLayer2SubtitleSuffixes(
            preference = preference,
            fullMode = target.isPrivateOrLoopback || request.isEphemeralWebDav,
        )
        if (candidateSuffixes.isEmpty()) return emptyList()

        val probeClient = createProbeClient(
            target.parentDirUrl,
            safeHeaders,
            request.allowInsecureTls,
            request.clientFactory,
        )
        val semaphore = Semaphore(LAYER2_MAX_CONCURRENCY)
        val abortAll = AtomicBoolean(false)
        val ioFailureCount = AtomicInteger(0)
        val canaryGate = Soft404CanaryGate(probeClient, target, safeHeaders, abortAll)

        val hits = withTimeoutOrNull(LAYER2_TOTAL_BUDGET_MS) {
            coroutineScope {
                candidateSuffixes.map { suffix ->
                    async(Dispatchers.IO) {
                        if (abortAll.get()) return@async null
                        semaphore.withPermit {
                            probeSingleSubtitleSuffix(
                                suffix = suffix,
                                target = target,
                                probeClient = probeClient,
                                safeHeaders = safeHeaders,
                                videoSizeBytes = request.videoSizeBytes,
                                abortAll = abortAll,
                                ioFailureCount = ioFailureCount,
                                canaryGate = canaryGate,
                            )
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        }.orEmpty()

        val result = if (canaryGate.soft404Detected.get()) emptyList() else hits
        PlaybackDiagLog.sibling(
            stage = "http_l2",
            result = when {
                canaryGate.soft404Detected.get() -> "canary_soft404"
                abortAll.get() -> "aborted"
                result.isNotEmpty() -> "ok"
                else -> "miss"
            },
            hits = result.size,
        )
        request.cache?.putProbedSubtitles(probeCacheKey, result)
        return result
    }

    private suspend fun probeSingleSubtitleSuffix(
        suffix: String,
        target: HttpSiblingResourceDiscovery.EligibleHttpTarget,
        probeClient: OkHttpClient,
        safeHeaders: Map<String, String>,
        videoSizeBytes: Long?,
        abortAll: AtomicBoolean,
        ioFailureCount: AtomicInteger,
        canaryGate: Soft404CanaryGate,
    ): CachedHttpProbedResource? {
        if (abortAll.get()) return null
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
        ) ?: return null
        if (headOutcome.abortAll) {
            abortAll.set(true)
            return null
        }
        if (headOutcome.transientIoError) {
            if (ioFailureCount.incrementAndGet() >= 2) abortAll.set(true)
            return null
        }
        if (canaryGate.checkOnce() || abortAll.get()) return null
        val headBytes = headOutcome.prefetchedHead
            ?: fetchHeadBytes(probeClient, candUrl, safeHeaders)
            ?: return null
        if (!SubtitleFormatSniffer.isValidSubtitlePayload(headBytes, ext)) {
            return null
        }
        return CachedHttpProbedResource(
            displayName = candName,
            url = candUrl,
            contentLength = headOutcome.contentLength,
        )
    }

    internal suspend fun probeLayer2Sidecar(
        target: HttpSiblingResourceDiscovery.EligibleHttpTarget,
        safeHeaders: Map<String, String>,
        normalizedSuffixes: List<String>,
        maxBytes: Long,
        request: HttpSiblingProbeRequest,
    ): SidecarFile? {
        // Layer 2 旁挂探测：仅限回环 / 私有局域网 / Ephemeral WebDAV（绝不对未知公网主机发盲猜请求）
        if (!target.isPrivateOrLoopback && !request.isEphemeralWebDav) return null

        val probeClient = createProbeClient(
            target.parentDirUrl,
            safeHeaders,
            request.allowInsecureTls,
            request.clientFactory,
        )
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
                videoSizeBytes = request.videoSizeBytes,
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
                allowInsecureTls = request.allowInsecureTls,
                maxBytes = maxBytes,
                redirectPolicy = HttpRedirectPolicy.DENY,
                clientFactory = request.clientFactory,
            ) ?: continue
            if (SubtitleFormatSniffer.isValidSidecarPayload(
                    fullBytes.copyOf(minOf(fullBytes.size, HEAD_SNIFF_BYTES)),
                    suffix,
                )
            ) {
                return SidecarFile(fileName = candName, matchedSuffix = suffix, bytes = fullBytes)
            }
        }
        return null
    }

    private class Soft404CanaryGate(
        private val probeClient: OkHttpClient,
        private val target: HttpSiblingResourceDiscovery.EligibleHttpTarget,
        private val safeHeaders: Map<String, String>,
        private val abortAll: AtomicBoolean,
    ) {
        val soft404Detected = AtomicBoolean(false)
        private val lock = Any()
        private var deferred: CompletableDeferred<Boolean>? = null

        suspend fun checkOnce(): Boolean {
            val (current, isLeader) = synchronized(lock) {
                val existing = deferred
                if (existing != null) {
                    existing to false
                } else {
                    val created = CompletableDeferred<Boolean>()
                    deferred = created
                    created to true
                }
            }
            if (!isLeader) return current.await()
            val soft404 = try {
                isServerSoft404Canary(probeClient, target, safeHeaders)
            } catch (ce: CancellationException) {
                current.cancel(ce)
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (soft404) {
                soft404Detected.set(true)
                abortAll.set(true)
            }
            current.complete(soft404)
            return soft404
        }
    }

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
        target: HttpSiblingResourceDiscovery.EligibleHttpTarget,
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

    internal suspend fun downloadBoundedPayload(
        url: String,
        safeHeaders: Map<String, String>,
        allowInsecureTls: Boolean,
        maxBytes: Long,
        redirectPolicy: HttpRedirectPolicy,
        clientFactory: HttpProbeClientFactory,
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
                val bytes = readLimitedResponseBytes(
                    resp.body.byteStream(),
                    maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    call,
                )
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

    internal fun buildHttpSubtitleCandidate(
        displayName: String,
        url: String,
        knownSize: Long,
        allEntries: List<MediaEntry>,
        fetchCtx: HttpSubtitleFetchContext,
    ): SiblingSubtitleCandidate {
        val companion = SiblingSubtitleMatcher.findCompanionSubEntry(allEntries, displayName)
        val sameOrigin = ExternalUriSecurityPolicy.sameOriginSchemeHostPort(fetchCtx.mainUrl, url)
        val safeHeaders = if (sameOrigin) fetchCtx.headers else emptyMap()
        val effectiveAllowInsecure = sameOrigin && fetchCtx.allowInsecureTls
        val redirectPolicy = if (safeHeaders.isNotEmpty()) HttpRedirectPolicy.FOLLOW_LIMITED else HttpRedirectPolicy.FOLLOW

        fun rangeFactory(targetUrl: String, size: Long): () -> MediaByteSource = {
            val client = fetchCtx.clientFactory(targetUrl, safeHeaders, effectiveAllowInsecure, redirectPolicy)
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
            val client = fetchCtx.clientFactory(url, safeHeaders, effectiveAllowInsecure, redirectPolicy).newBuilder()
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

    private fun parseTotalLengthFromHeaders(contentRange: String?, contentLength: String?): Long {
        if (!contentRange.isNullOrBlank()) {
            val totalStr = contentRange.substringAfter('/', "").trim()
            totalStr.toLongOrNull()?.let { return it }
        }
        return contentLength?.toLongOrNull() ?: -1L
    }

    private fun readUpToBytes(input: InputStream, maxBytes: Int, call: Call): ByteArray {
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

    internal fun readLimitedResponseBytes(input: InputStream, maxBytes: Int, call: Call): ByteArray? {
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
